// SPDX-License-Identifier: GPL-2.0
/*
 * mi8_awdl_tx.c - a faster, steadier transmit path for AirDrop mode on the
 * Xiaomi Mi 8 Pro (WCN3990, qcacld-3.0 built into the kernel).
 *
 * The AWDL kernel's own path (wlan_hdd_awdlp.h, wma_awdl_probe.h) sends
 * every frame at one fixed rate on 20 MHz, takes at most 1600 bytes, naps
 * between frames, and forgets the ones nobody acknowledged. This module
 * takes over ndo_start_xmit of the AWDL interface while it is up:
 *
 *   - frames as long as the interface's MTU, so A-MSDUs fit
 *   - each at the rate its radiotap header asks for (OFDM, HT or VHT, one
 *     or two streams, 20, 40 or 80 MHz)
 *   - a data frame that wasn't acknowledged is kept and sent again. An AWDL
 *     peer is on our channel for part of the time only, so a failure mostly
 *     means that it left: its frames then wait, one of them asking every few
 *     milliseconds, until it is back
 *   - a peer that is there but misses frames gets slower ones for a while,
 *     down to what one far away can still hear
 *   - every peer has a queue of its own, and a full one stops only its own
 *     queue of the interface; AWDL's action frames never wait for data
 *
 * It attaches itself whenever the interface comes up and lets go before it
 * goes away. Nothing of the kernel is patched: the driver's functions are
 * looked up by name, so it only fits a kernel built from the same sources
 * and configuration (the version check refuses others).
 */

#include <linux/module.h>
#include <linux/kernel.h>
#include <linux/kallsyms.h>
#include <linux/kthread.h>
#include <linux/netdevice.h>
#include <linux/rtnetlink.h>
#include <linux/skbuff.h>
#include <linux/wait.h>
#include <linux/ktime.h>
#include <linux/if_arp.h>
#include <linux/etherdevice.h>
#include <linux/list.h>
#include <linux/slab.h>
#include <linux/spinlock.h>
#include <linux/mutex.h>
#include <linux/delay.h>
#include <asm/unaligned.h>

#include "wma.h"
#include "wlan_hdd_main.h"
#include "wlan_mgmt_txrx_utils_api.h"
#include "wlan_objmgr_psoc_obj.h"
#include "wlan_objmgr_vdev_obj.h"
#include "wlan_objmgr_peer_obj.h"

/* The firmware's frame length is 16 bits, but no peer takes more. */
#define FAST_MAX_FRAME 11500

static char *ifname = "awdlmon0";
module_param(ifname, charp, 0444);
MODULE_PARM_DESC(ifname, "interface to take over");
static unsigned int inflight_max = 24;
module_param(inflight_max, uint, 0644);
MODULE_PARM_DESC(inflight_max, "frames the firmware may hold (its table has 64)");
static unsigned int inflight_kb = 256;
module_param(inflight_kb, uint, 0644);
MODULE_PARM_DESC(inflight_kb, "KB the firmware may hold");
static unsigned int queue_max = 8;
module_param(queue_max, uint, 0644);
MODULE_PARM_DESC(queue_max, "frames waiting in a queue before it stops");
static unsigned int retries = 7;
module_param(retries, uint, 0644);
MODULE_PARM_DESC(retries, "times the hardware sends a data frame until it is acknowledged");
static unsigned int keep_ms = 1500;
module_param(keep_ms, uint, 0644);
MODULE_PARM_DESC(keep_ms, "how long a frame nobody acknowledged is kept, 0 = not at all");
static unsigned int probe_us = 4000;
module_param(probe_us, uint, 0644);
MODULE_PARM_DESC(probe_us, "time between frames that ask whether a peer is back");
static unsigned int kinds;
module_param(kinds, uint, 0644);
MODULE_PARM_DESC(kinds, "for experiments: 0 = data frames marked as data, 1 = every other one, 2 = none");
static unsigned int chains;
module_param(chains, uint, 0644);
MODULE_PARM_DESC(chains, "antenna mask, 0 = the firmware's choice");
static unsigned int deaf;
module_param(deaf, uint, 0644);
MODULE_PARM_DESC(deaf, "for experiments: data frames fewer steps down than this go at 780 Mbit/s, which no peer hears, as if it were too far away for them");
/* For experiments: replaces the rate of data frames, or of the others. */
static int force_action = -1;
module_param(force_action, int, 0644);
MODULE_PARM_DESC(force_action, "like force_rate, for action frames and multicast");
static int force_rate = -1;
module_param(force_rate, int, 0644);
MODULE_PARM_DESC(force_rate,
	"-1 = as radiotap says, else <pream><streams><width><mcs> as decimal digits: 3 2 8 07 = VHT, 2 streams, 80 MHz, MCS 7");

/* The driver's functions, by name. */
static typeof(&cds_get_context) f_get_context;
static QDF_STATUS (*f_packet_alloc)(uint16_t size, void **data, void **pkt);
static void (*f_packet_free)(void *pkt);
static typeof(&wlan_objmgr_get_vdev_by_id_from_psoc) f_get_vdev;
static typeof(&wlan_objmgr_vdev_release_ref) f_put_vdev;
static typeof(&wlan_objmgr_peer_try_get_ref) f_get_peer;
static typeof(&wlan_objmgr_peer_release_ref) f_put_peer;
static typeof(&wlan_mgmt_txrx_mgmt_frame_tx) f_frame_tx;

/* The interface's TX queues: the first for action frames and multicast, the
 * others for data, peers sharing them out.
 */
#define TX_QUEUES 5
#define DESTS 16

/* Steps from the fastest rate to the slowest (slower_rate). */
#define SLOWEST 8
/* How long until a faster step is tried, at first and at most, in ms. */
#define FIRST_PATIENCE 50U
#define MAX_PATIENCE 3200U

struct rate {
	u16 mcs;
	u8 nss, bw, pream;
	bool no_ack;
};

/* The channel width, as this firmware counts its bits (its interface header
 * says 20 MHz is bit 2). It sends on 20 MHz when it doesn't know the bit, so
 * a wrong one only shows in the speed.
 */
#define BW20 BIT(0)
#define BW40 BIT(1)
#define BW80 BIT(2)

static const struct rate basic = { BIT(4), BIT(0), BW20, BIT(0), false };

static struct rate rate_forced(int n)
{
	struct rate r = basic;
	unsigned int width = n / 100 % 10;

	r.mcs = BIT(n % 100 % 12);
	r.bw = width == 8 ? BW80 : width == 4 ? BW40 : BW20;
	r.nss = BIT(n / 1000 % 10 == 2);
	r.pream = BIT(n / 10000 % 5);
	return r;
}

/* Radiotap fields, by their bit: size and alignment. Its header file clashes
 * with the driver's own.
 */
static const struct { u8 size, align; } rtap[] = {
	{ 8, 8 }, { 1, 1 }, { 1, 1 }, { 4, 2 }, { 2, 2 }, { 1, 1 }, { 1, 1 },
	{ 2, 2 }, { 2, 2 }, { 2, 2 }, { 1, 1 }, { 1, 1 }, { 1, 1 }, { 1, 1 },
	{ 2, 2 }, { 2, 2 }, { 1, 1 }, { 1, 1 }, { 8, 4 }, { 3, 1 }, { 8, 4 },
	{ 12, 2 },
};
#define RTAP_RATE 2
#define RTAP_TX_FLAGS 15
#define RTAP_MCS 19
#define RTAP_VHT 21

/* The rate a radiotap header asks for; 6 Mbit/s when it names none. */
static struct rate rate_of(struct sk_buff *skb, unsigned int rtlen)
{
	u32 present = get_unaligned_le32(skb->data + 4);
	unsigned int at = 8, i;
	struct rate r = basic;

	for (i = 0; i < ARRAY_SIZE(rtap) && !(present & BIT(31)); i++) {
		const u8 *a;

		if (!(present & BIT(i)))
			continue;
		at = ALIGN(at, rtap[i].align);
		a = skb->data + at;
		at += rtap[i].size;
		if (at > rtlen)
			break;
		switch (i) {
		case RTAP_RATE: {
			static const u8 ofdm[] = { 12, 18, 24, 36, 48, 72, 96, 108 };
			int n;

			for (n = 0; n < ARRAY_SIZE(ofdm); n++)
				if (ofdm[n] == *a)
					r.mcs = BIT(4 + n);
			break;
		}
		case RTAP_TX_FLAGS:
			r.no_ack = get_unaligned_le16(a) & 0x0008;
			break;
		case RTAP_MCS:			/* known, flags, MCS */
			r.pream = BIT(2);
			r.mcs = BIT(a[2] % 8);
			r.nss = BIT(a[2] / 8 & 1);
			r.bw = (a[1] & 3) == 1 ? BW40 : BW20;
			break;
		case RTAP_VHT:			/* known (2), flags, width, MCS and streams, ... */
			r.pream = BIT(3);
			r.mcs = BIT(min(a[4] >> 4, 9));
			r.nss = BIT((a[4] & 0xf) == 2);
			r.bw = a[3] == 4 ? BW80 : a[3] == 1 ? BW40 : BW20;
			break;
		}
	}
	return r;
}

/* A peer data frames go to. */
struct dest {
	u8 addr[ETH_ALEN];
	struct list_head queue;		/* frames waiting, oldest first */
	unsigned int inflight;
	unsigned long used;		/* jiffies */
	bool away;			/* it acknowledged nothing lately */
	bool back;			/* it answered since, but no full-speed frame yet */
	unsigned int probes;		/* asked in vain since it went */
	ktime_t probe_at;		/* when to ask again */
	unsigned int slower;		/* steps below the rate asked for */
	unsigned int good;		/* acknowledged since the last step */
	unsigned int debt;		/* MISS for each frame missed while it was
					 * there, less one for each acknowledged */
	bool sampling;			/* a sample is on its way */
	unsigned int samples;		/* that arrived in a row */
	unsigned int patience;		/* ms between samples that don't arrive */
	ktime_t sample_at;
};

struct frame {
	struct list_head list;
	struct dest *to;		/* NULL for action frames and multicast */
	struct sk_buff *skb;		/* as the interface got it, until it's sent */
	struct sk_buff *buf;		/* the 802.11 frame, in a buffer of the driver's */
	struct rate rate;
	unsigned int len;
	u32 nr;				/* order of arrival */
	u32 session;
	ktime_t first, sent;
	bool probe;			/* asks whether its peer is back */
	bool sample;			/* tries the next faster rate */
	u8 steps;			/* below the rate asked for */
	u8 txq;
};

/* Guards everything below up to the counters. */
static DEFINE_SPINLOCK(lock);
static LIST_HEAD(control);		/* action frames and multicast */
static struct dest dests[DESTS];
static unsigned int turn;		/* the peer whose turn it is */
static struct { unsigned int waiting; bool stopped; } txqs[TX_QUEUES];
static unsigned int in_frames, in_data, in_bytes;	/* with the firmware */
static u32 next_nr, session;
static ktime_t last_done;		/* when the firmware last finished a frame */
static bool kick;			/* something changed for the thread */
static struct net_device *tx_dev;	/* the interface taken over */

/* Held while a frame is handed to the driver, so that letting go of the
 * interface waits for it.
 */
static DEFINE_MUTEX(tx_lock);
static DECLARE_WAIT_QUEUE_HEAD(tx_wait);
static struct task_struct *tx_thread;
static const struct net_device_ops *old_ops;
static struct net_device_ops fast_ops;

/* Counters, for the `stats` parameter. */
static struct {
	u32 sent, refused, lost, again, away, probes, slower, stops, stuck;
	u32 status[5];			/* data frames, by outcome */
	u32 others[5];			/* action frames and multicast */
	u32 took[8];			/* submit to done: <.25 <.5 <1 <2 <4 <8 <16 ms, more */
	u32 at_step[SLOWEST + 1];	/* data frames acknowledged, by steps below the rate */
	u64 bytes;			/* data acknowledged */
} st;

static void mark_change(void)
{
	WRITE_ONCE(kick, true);
	wake_up(&tx_wait);
}

/* Both with the lock held. */
static void queue_grew(u8 q)
{
	if (++txqs[q].waiting >= READ_ONCE(queue_max) && !txqs[q].stopped && tx_dev && q) {
		txqs[q].stopped = true;
		st.stops++;
		netif_stop_subqueue(tx_dev, q);
	}
}

static void queue_shrank(u8 q)
{
	if (--txqs[q].waiting <= READ_ONCE(queue_max) / 2 && txqs[q].stopped) {
		txqs[q].stopped = false;
		if (tx_dev)
			netif_wake_subqueue(tx_dev, q);
	}
}

static void free_frame(struct frame *f)
{
	if (f->skb)
		dev_kfree_skb_any(f->skb);
	if (f->buf)
		f_packet_free(f->buf);
	kfree(f);
}

/* The peer with this address, a free entry for it, or NULL. */
static struct dest *dest_of(const u8 *addr)
{
	struct dest *d, *idle = NULL;

	for (d = dests; d < dests + DESTS; d++) {
		if (ether_addr_equal(d->addr, addr)) {
			d->used = jiffies;
			return d;
		}
		if (list_empty(&d->queue) && !d->inflight &&
		    (!idle || time_before(d->used, idle->used)))
			idle = d;
	}
	if (!idle)
		return NULL;
	ether_addr_copy(idle->addr, addr);
	idle->used = jiffies;
	idle->away = idle->back = false;
	idle->sampling = false;
	idle->probes = idle->good = idle->debt = idle->samples = 0;
	idle->slower = 1;		/* the rate asked for has to prove itself */
	idle->patience = FIRST_PATIENCE;
	idle->sample_at = ktime_get();
	return idle;
}

/* A rate this many steps below another. The firmware spends some 180 us on
 * each frame whatever its rate, so a second stream gains little. It's also
 * the first thing to fail: with the phone lying in the wrong place, none of
 * its frames may arrive while a single stream does as well as ever. So the
 * steps go from two streams to one at its fastest, and then down.
 */
static struct rate slower_rate(struct rate r, unsigned int steps)
{
	/* Data bits per symbol of one stream, relative to MCS 0, in thirds. */
	static const u8 speed[] = { 3, 6, 9, 12, 18, 24, 27, 30, 36, 40 };
	static const u8 one_stream[] = { 9, 7, 5, 4, 3, 2, 1, 0 };
	int mcs = __ffs(r.mcs), asked, i;

	if (r.pream == BIT(0)) {	/* 6 to 54 Mbit/s are bits 4 to 11 */
		r.mcs = BIT(max(mcs - (int)steps, 4));
		return r;
	}
	if (!steps)
		return r;
	asked = speed[min(mcs, 9)] * (r.nss == BIT(1) ? 2 : 1);
	for (i = 0; i < ARRAY_SIZE(one_stream) - 1; i++) {
		if (one_stream[i] > 7 && r.pream != BIT(3))
			continue;	/* HT ends at MCS 7 */
		if (speed[one_stream[i]] < asked && !--steps)
			break;
	}
	r.nss = BIT(0);
	r.mcs = BIT(one_stream[i]);
	return r;
}

/* Back in line, before the frames that came after it. */
static void put_back(struct frame *f)
{
	struct frame *other;

	list_for_each_entry(other, &f->to->queue, list)
		if ((s32)(other->nr - f->nr) > 0)
			break;
	list_add_tail(&f->list, &other->list);
	queue_grew(f->txq);
}

/* A frame is missed only after `retries` attempts, so losing one or two in a
 * hundred means that more than half of the attempts fail.
 */
#define MISS 64

static void slow_down(struct dest *d, unsigned int steps, ktime_t now)
{
	if (d->slower < SLOWEST) {
		/* A faster step that didn't last: longer until the next. */
		d->patience = d->good < 2 * MISS ?
			min(2 * d->patience, MAX_PATIENCE) : FIRST_PATIENCE;
		d->slower = min(d->slower + steps, (unsigned int)SLOWEST);
		st.slower++;
	}
	d->good = d->debt = d->samples = 0;
	d->sample_at = ktime_add_ms(now, d->patience);
}

/* Now and then one frame goes a step faster than the others. When several
 * have arrived in a row, the others follow.
 */
static void sampled(struct dest *d, bool ok, ktime_t now)
{
	d->sampling = false;
	if (!ok) {
		d->patience = min(2 * d->patience, MAX_PATIENCE);
	} else if (++d->samples < 4) {
		return;
	} else {
		if (d->slower)
			d->slower--;
		d->good = d->debt = 0;
		d->patience = FIRST_PATIENCE;
	}
	d->samples = 0;
	d->sample_at = ktime_add_ms(now, d->patience);
}

/* What a data frame's outcome says about its peer. */
static void learn(struct dest *d, bool ok, ktime_t now)
{
	if (ok) {
		if (d->away) {
			d->away = false;
			/* Acknowledging the first frame that asks, or another
			 * one meanwhile, it had been there all along.
			 */
			if (d->probes > 1) {
				d->back = true;
			} else {
				d->debt += MISS;
				if (d->debt > 2 * MISS)
					slow_down(d, 1, now);
			}
			return;
		}
		d->back = false;
		d->good++;
		if (d->debt)
			d->debt--;
		return;
	}
	if (!d->away) {
		/* It hears the slower frames that ask, but not the others. */
		if (d->back)
			slow_down(d, 2, now);
		d->away = true;
		d->back = false;
		d->probes = 0;
		st.away++;
	}
	d->probe_at = ktime_add_us(now, READ_ONCE(probe_us));
}

/* How far below the rate asked for a frame goes. One that asks whether its
 * peer is back is slower than the others would be, and every fourth of them
 * slower still, step by step, in case it's far away.
 */
static unsigned int steps_down(const struct dest *d, const struct frame *f)
{
	unsigned int steps = d->slower;

	if (f->sample)
		return steps - 1;
	if (f->probe) {
		steps += 2;
		if (d->probes % 4 == 0)
			steps += d->probes / 4;
	}
	return min(steps, (unsigned int)SLOWEST);
}

/* The firmware is done with a frame. Holds a reference to this module. */
static QDF_STATUS tx_done(void *ctx, qdf_nbuf_t buf, uint32_t status, void *params)
{
	ktime_t now = ktime_get();
	unsigned long flags;
	struct frame *f;
	s64 us;

	if (!buf)
		goto out;
	f = (struct frame *)(uintptr_t)buf->tstamp.tv64;
	us = ktime_us_delta(now, f->sent);
	spin_lock_irqsave(&lock, flags);
	if (f->session == session) {
		last_done = now;
		in_frames--;
		if (f->to) {
			f->to->inflight--;
			in_data--;
			in_bytes -= f->len;
		}
	}
	if (f->to) {
		st.status[min(status, 4U)]++;
		st.took[us < 250 ? 0 : min(fls((int)us / 250), 7)]++;
		if (!status) {
			st.bytes += f->len;
			st.at_step[min_t(int, f->steps, SLOWEST)]++;
		}
	} else {
		st.others[min(status, 4U)]++;
	}
	if (f->to && f->session == session) {
		if (f->sample)
			sampled(f->to, !status, now);
		if (!status || !f->sample)
			learn(f->to, !status, now);
		if (status && ktime_ms_delta(now, f->first) < READ_ONCE(keep_ms)) {
			st.again++;
			put_back(f);
			f = NULL;
		} else if (status) {
			st.lost++;
		}
	}
	spin_unlock_irqrestore(&lock, flags);
	if (f)
		free_frame(f);
	mark_change();
out:
	module_put(THIS_MODULE);
	return QDF_STATUS_SUCCESS;
}

/* Hands a frame to the firmware. Its buffer is made at the first try. */
static int send_frame(struct net_device *dev, struct frame *f, const struct rate *rate,
		      unsigned int tries)
{
	tp_wma_handle wma = f_get_context(QDF_MODULE_ID_WMA);
	struct hdd_adapter *adapter = netdev_priv(dev);
	struct wlan_objmgr_vdev *vdev;
	struct wlan_objmgr_peer *peer;
	struct wmi_mgmt_params mgmt;
	QDF_STATUS status;

	if (!wma || !wma->psoc)
		return -ENODEV;
	if (!f->buf) {
		uint8_t *data;
		qdf_nbuf_t buf;

		if (QDF_IS_STATUS_ERROR(f_packet_alloc(f->len, (void **)&data, (void **)&buf)))
			return -ENOMEM;
		skb_copy_bits(f->skb, f->skb->len - f->len, data, f->len);
		buf->tstamp.tv64 = (s64)(uintptr_t)f;
		f->buf = buf;
		consume_skb(f->skb);
		f->skb = NULL;
	}
	vdev = f_get_vdev(wma->psoc, adapter->session_id, WLAN_MGMT_NB_ID);
	if (!vdev)
		return -ENOENT;
	peer = wlan_vdev_get_selfpeer(vdev);
	if (!peer || QDF_IS_STATUS_ERROR(f_get_peer(peer, WLAN_MGMT_NB_ID))) {
		f_put_vdev(vdev, WLAN_MGMT_NB_ID);
		return -ENOENT;
	}

	memset(&mgmt, 0, sizeof(mgmt));
	mgmt.tx_frame = f->buf;
	mgmt.frm_len = f->len;
	mgmt.vdev_id = adapter->session_id;
	mgmt.pdata = f->buf->data;
	mgmt.macaddr = f->buf->data + 4;
	mgmt.qdf_ctx = f_get_context(QDF_MODULE_ID_QDF_DEVICE);
	mgmt.use_6mbps = 1;
	mgmt.tx_type = GENERIC_NODOWLOAD_ACK_COMP_INDEX;
	mgmt.tx_params_valid = true;
	mgmt.tx_param.mcs_mask = rate->mcs;
	mgmt.tx_param.nss_mask = rate->nss;
	mgmt.tx_param.bw_mask = rate->bw;
	mgmt.tx_param.preamble_type = rate->pream;
	mgmt.tx_param.chain_mask = READ_ONCE(chains);
	mgmt.tx_param.frame_type = f->to && (READ_ONCE(kinds) == 0 ||
					     (READ_ONCE(kinds) == 1 && (f->nr & 1)));
	mgmt.tx_param.retry_limit = clamp(tries, 1U, 15U);

	__module_get(THIS_MODULE);
	status = f_frame_tx(peer, wma, f->buf, NULL, tx_done, WLAN_UMAC_COMP_MLME, &mgmt);
	if (QDF_IS_STATUS_ERROR(status))
		module_put(THIS_MODULE);
	f_put_peer(peer, WLAN_MGMT_NB_ID);
	f_put_vdev(vdev, WLAN_MGMT_NB_ID);
	return QDF_IS_STATUS_ERROR(status) ? -EIO : 0;
}

/* The next frame to send, taken from its queue, or NULL and in how many µs
 * to look again. With the lock held.
 */
static struct frame *next_frame(ktime_t now, s64 *wait_us)
{
	struct frame *f;
	unsigned int i;

	/* Its table has 64, and the driver's own frames need some. */
	if (in_frames >= 60)
		return NULL;
	f = list_first_entry_or_null(&control, struct frame, list);
	if (f) {
		list_del(&f->list);
		return f;
	}
	/* One frame may always go, however long. */
	if (in_data && (in_data >= min(READ_ONCE(inflight_max), 50U) ||
			in_bytes >= READ_ONCE(inflight_kb) * 1024))
		return NULL;
	for (i = 0; i < DESTS; i++) {
		struct dest *d = &dests[(turn + i) % DESTS];

		if (list_empty(&d->queue))
			continue;
		if (d->away) {
			s64 left = ktime_us_delta(d->probe_at, now);

			if (d->inflight)
				continue;
			if (left > 0) {
				*wait_us = min(*wait_us, left);
				continue;
			}
			d->probes++;
			st.probes++;
		}
		turn = (turn + i + 1) % DESTS;
		f = list_first_entry(&d->queue, struct frame, list);
		f->probe = d->away;
		/* Short ones arrive at rates that long ones don't, and a
		 * connection's first few had better not be overtaken.
		 */
		f->sample = !d->away && d->slower && !d->sampling && f->len > 1000 &&
			    ktime_us_delta(now, d->sample_at) >= 0;
		if (f->sample)
			d->sampling = true;
		list_del(&f->list);
		queue_shrank(f->txq);
		return f;
	}
	return NULL;
}

static void send_waiting(s64 *wait_us)
{
	struct net_device *dev;
	struct frame *f;
	struct rate rate;
	unsigned int tries;
	ktime_t now;
	int ret;

	for (;;) {
		now = ktime_get();
		spin_lock_irq(&lock);
		dev = tx_dev;
		f = dev ? next_frame(now, wait_us) : NULL;
		if (!f) {
			spin_unlock_irq(&lock);
			return;
		}
		if (f->to && f->first.tv64 && ktime_ms_delta(now, f->first) >= READ_ONCE(keep_ms)) {
			st.lost++;
			spin_unlock_irq(&lock);
			free_frame(f);
			continue;
		}
		if (!f->first.tv64)
			f->first = now;
		f->sent = now;
		f->session = session;
		rate = f->rate;
		tries = 1;
		if (!in_frames++)
			last_done = now;
		if (f->to) {
			in_data++;
			in_bytes += f->len;
			f->to->inflight++;
			if (READ_ONCE(force_rate) >= 0)
				rate = rate_forced(READ_ONCE(force_rate));
			else
				rate = slower_rate(rate, f->steps = steps_down(f->to, f));
			if (f->steps < READ_ONCE(deaf))
				rate = rate_forced(32809);
			if (!f->rate.no_ack)
				tries = f->probe ? 2 : READ_ONCE(retries);
		} else if (READ_ONCE(force_action) >= 0) {
			rate = rate_forced(READ_ONCE(force_action));
		}
		spin_unlock_irq(&lock);

		ret = send_frame(dev, f, &rate, tries);
		if (!ret) {
			st.sent++;
			continue;
		}
		/* The driver has no room, or is going away. */
		spin_lock_irq(&lock);
		in_frames--;
		st.refused++;
		if (f->to) {
			in_data--;
			in_bytes -= f->len;
			f->to->inflight--;
			if (f->sample)
				f->to->sampling = false;
			f->to->away = true;
			f->to->probe_at = ktime_add_us(now, READ_ONCE(probe_us));
			put_back(f);
			f = NULL;
		}
		spin_unlock_irq(&lock);
		if (f)
			free_frame(f);
	}
}

/* The firmware answers for a frame within milliseconds, or never. The room
 * those take would be lost for as long as AirDrop mode lasts.
 */
#define STUCK_MS 3000

static void forget_stuck(s64 *wait_us)
{
	int i;

	spin_lock_irq(&lock);
	if (in_frames) {
		if (ktime_ms_delta(ktime_get(), last_done) < STUCK_MS) {
			*wait_us = min_t(s64, *wait_us, USEC_PER_SEC);
		} else {
			st.stuck += in_frames;
			session++;
			in_frames = in_data = in_bytes = 0;
			for (i = 0; i < DESTS; i++) {
				dests[i].inflight = 0;
				dests[i].sampling = false;
			}
			*wait_us = 0;
		}
	}
	spin_unlock_irq(&lock);
}

static int tx_loop(void *unused)
{
	while (!kthread_should_stop()) {
		s64 wait_us = S64_MAX;

		WRITE_ONCE(kick, false);
		smp_mb();
		mutex_lock(&tx_lock);
		send_waiting(&wait_us);
		mutex_unlock(&tx_lock);
		forget_stuck(&wait_us);
		if (wait_us == S64_MAX)
			wait_event_interruptible(tx_wait,
					READ_ONCE(kick) || kthread_should_stop());
		else
			wait_event_interruptible_hrtimeout(tx_wait,
					READ_ONCE(kick) || kthread_should_stop(),
					ns_to_ktime(max_t(s64, wait_us, 100) * NSEC_PER_USEC));
	}
	return 0;
}

/* Where the 802.11 header starts, or 0 when there is none. */
static unsigned int header_at(struct sk_buff *skb)
{
	unsigned int at;

	if (!pskb_may_pull(skb, 8) || skb->data[0])
		return 0;
	at = get_unaligned_le16(skb->data + 2);
	if (at < 8 || skb->len < at + 24 || skb->len - at > FAST_MAX_FRAME ||
	    !pskb_may_pull(skb, at + 24))
		return 0;
	return at;
}

/* Whether it's data to one peer, which frames to others needn't wait for. */
static bool is_data(const u8 *hdr)
{
	return (hdr[0] & 0x0c) == 0x08 && !(hdr[4] & 1);
}

static netdev_tx_t fast_xmit(struct sk_buff *skb, struct net_device *dev)
{
	unsigned int at = header_at(skb);
	unsigned long flags;
	struct frame *f;

	f = at ? kzalloc(sizeof(*f), GFP_ATOMIC) : NULL;
	if (!f) {
		dev_kfree_skb_any(skb);
		return NETDEV_TX_OK;
	}
	/* It keeps counting towards its socket's buffer until it's sent. */
	f->skb = skb;
	f->len = skb->len - at;
	f->rate = rate_of(skb, at);
	f->txq = min_t(u16, skb_get_queue_mapping(skb), TX_QUEUES - 1);
	spin_lock_irqsave(&lock, flags);
	f->nr = next_nr++;
	if (is_data(skb->data + at)) {
		f->to = dest_of(skb->data + at + 4);
		if (f->to) {
			list_add_tail(&f->list, &f->to->queue);
			queue_grew(f->txq);
			f = NULL;
		}
	} else {
		list_add_tail(&f->list, &control);
		f = NULL;
	}
	spin_unlock_irqrestore(&lock, flags);
	if (f)
		free_frame(f);
	mark_change();
	return NETDEV_TX_OK;
}

static u16 fast_queue(struct net_device *dev, struct sk_buff *skb,
		      void *accel_priv, select_queue_fallback_t fallback)
{
	unsigned int at = header_at(skb), n = dev->real_num_tx_queues;

	if (!at || !is_data(skb->data + at) || n < 2)
		return 0;
	n = min(n, (unsigned int)TX_QUEUES) - 1;
	/* The last byte of an address differs the most. */
	return 1 + skb->data[at + 9] % n;
}

/* Both with rtnl held. */
static int attach(struct net_device *dev)
{
	unsigned long flags;

	if (tx_dev)
		return tx_dev == dev ? 0 : -EBUSY;
	/* The kernel's bridge made it a radiotap interface; not before that. */
	if (dev->type != ARPHRD_IEEE80211_RADIOTAP)
		return -EAGAIN;
	old_ops = dev->netdev_ops;
	fast_ops = *old_ops;
	fast_ops.ndo_start_xmit = fast_xmit;
	fast_ops.ndo_select_queue = fast_queue;
	spin_lock_irqsave(&lock, flags);
	/* Frames of an earlier session the firmware never answered for. */
	session++;
	in_frames = in_data = in_bytes = 0;
	tx_dev = dev;
	spin_unlock_irqrestore(&lock, flags);
	netif_tx_lock_bh(dev);
	dev->netdev_ops = &fast_ops;
	netif_tx_unlock_bh(dev);
	pr_info("mi8_awdl_tx: sending for %s\n", dev->name);
	return 0;
}

static void detach(void)
{
	struct net_device *dev = tx_dev;
	struct frame *f, *next;
	unsigned long flags;
	LIST_HEAD(old);
	int i;

	if (!dev)
		return;
	netif_tx_lock_bh(dev);
	if (dev->netdev_ops == &fast_ops)
		dev->netdev_ops = old_ops;
	netif_tx_unlock_bh(dev);
	synchronize_net();
	mutex_lock(&tx_lock);
	spin_lock_irqsave(&lock, flags);
	tx_dev = NULL;
	session++;
	list_splice_init(&control, &old);
	for (i = 0; i < DESTS; i++) {
		list_splice_init(&dests[i].queue, &old);
		eth_zero_addr(dests[i].addr);
		dests[i].inflight = 0;
	}
	for (i = 0; i < TX_QUEUES; i++) {
		txqs[i].waiting = 0;
		if (txqs[i].stopped)
			netif_wake_subqueue(dev, i);
		txqs[i].stopped = false;
	}
	spin_unlock_irqrestore(&lock, flags);
	mutex_unlock(&tx_lock);
	list_for_each_entry_safe(f, next, &old, list)
		free_frame(f);
	pr_info("mi8_awdl_tx: let go of %s\n", dev->name);
}

static int on_netdev(struct notifier_block *nb, unsigned long event, void *ptr)
{
	struct net_device *dev = netdev_notifier_info_to_dev(ptr);

	if (strcmp(dev->name, ifname))
		return NOTIFY_DONE;
	if (event == NETDEV_UP || event == NETDEV_CHANGEMTU)
		attach(dev);
	else if ((event == NETDEV_GOING_DOWN || event == NETDEV_UNREGISTER) && dev == tx_dev)
		detach();
	return NOTIFY_DONE;
}

static struct notifier_block netdev_nb = { .notifier_call = on_netdev };

static int stats_get(char *b, const struct kernel_param *kp)
{
	static const char * const upto[] = { ".25", ".5", "1", "2", "4", "8", "16", "more" };
	unsigned long flags;
	int i, n;

	spin_lock_irqsave(&lock, flags);
	n = scnprintf(b, PAGE_SIZE,
		"on=%d inflight=%u/%u KB sent=%u acked=%llu KB again=%u lost=%u refused=%u away=%u probes=%u slower=%u stops=%u stuck=%u\nstatus",
		tx_dev != NULL, in_frames, in_bytes / 1024, st.sent, st.bytes >> 10, st.again,
		st.lost, st.refused, st.away, st.probes, st.slower, st.stops, st.stuck);
	for (i = 0; i < ARRAY_SIZE(st.status); i++)
		n += scnprintf(b + n, PAGE_SIZE - n, " %d:%u", i, st.status[i]);
	n += scnprintf(b + n, PAGE_SIZE - n, "\nothers");
	for (i = 0; i < ARRAY_SIZE(st.others); i++)
		n += scnprintf(b + n, PAGE_SIZE - n, " %d:%u", i, st.others[i]);
	n += scnprintf(b + n, PAGE_SIZE - n, "\ndone within ms");
	for (i = 0; i < ARRAY_SIZE(st.took); i++)
		n += scnprintf(b + n, PAGE_SIZE - n, " %s:%u", upto[i], st.took[i]);
	n += scnprintf(b + n, PAGE_SIZE - n, "\nacked at each step down");
	for (i = 0; i < ARRAY_SIZE(st.at_step); i++)
		n += scnprintf(b + n, PAGE_SIZE - n, " %d:%u", i, st.at_step[i]);
	n += scnprintf(b + n, PAGE_SIZE - n, "\n");
	for (i = 0; i < DESTS; i++)
		if (!is_zero_ether_addr(dests[i].addr))
			n += scnprintf(b + n, PAGE_SIZE - n, "%pM away=%d slower=%u inflight=%u\n",
				dests[i].addr, dests[i].away, dests[i].slower, dests[i].inflight);
	spin_unlock_irqrestore(&lock, flags);
	return n;
}

static int stats_set(const char *val, const struct kernel_param *kp)
{
	unsigned long flags;

	spin_lock_irqsave(&lock, flags);
	memset(&st, 0, sizeof(st));
	spin_unlock_irqrestore(&lock, flags);
	return 0;
}

/* 0 lets go of the interface (needed before the module can be unloaded,
 * since frames in flight hold it), 1 takes it over again.
 */
static int attached_set(const char *val, const struct kernel_param *kp)
{
	struct net_device *dev;
	bool on;
	int ret = kstrtobool(val, &on);

	if (ret)
		return ret;
	rtnl_lock();
	dev = __dev_get_by_name(&init_net, ifname);
	if (!on)
		detach();
	else
		ret = dev && netif_running(dev) ? attach(dev) : -ENODEV;
	rtnl_unlock();
	return ret;
}

static int attached_get(char *b, const struct kernel_param *kp)
{
	return scnprintf(b, PAGE_SIZE, "%d\n", READ_ONCE(tx_dev) != NULL);
}

static const struct kernel_param_ops attached_ops = { .get = attached_get, .set = attached_set };
module_param_cb(attached, &attached_ops, NULL, 0644);

static const struct kernel_param_ops stats_ops = { .get = stats_get, .set = stats_set };
module_param_cb(stats, &stats_ops, NULL, 0644);

static int __init fast_init(void)
{
	struct net_device *dev;
	int ret, i;

#define FIND(var, name) do {						\
		var = (void *)kallsyms_lookup_name(name);		\
		if (!var) {						\
			pr_err("mi8_awdl_tx: this kernel has no %s\n", name); \
			return -ENOENT;					\
		}							\
	} while (0)
	FIND(f_get_context, "cds_get_context");
	FIND(f_packet_alloc, "cds_packet_alloc");
	FIND(f_packet_free, "cds_packet_free");
	FIND(f_get_vdev, "wlan_objmgr_get_vdev_by_id_from_psoc");
	FIND(f_put_vdev, "wlan_objmgr_vdev_release_ref");
	FIND(f_get_peer, "wlan_objmgr_peer_try_get_ref");
	FIND(f_put_peer, "wlan_objmgr_peer_release_ref");
	FIND(f_frame_tx, "wlan_mgmt_txrx_mgmt_frame_tx");
#undef FIND

	for (i = 0; i < DESTS; i++)
		INIT_LIST_HEAD(&dests[i].queue);
	tx_thread = kthread_run(tx_loop, NULL, "mi8_awdl_tx");
	if (IS_ERR(tx_thread))
		return PTR_ERR(tx_thread);
	sched_setscheduler(tx_thread, SCHED_FIFO,
			   &(struct sched_param){ .sched_priority = 1 });
	ret = register_netdevice_notifier(&netdev_nb);
	if (ret) {
		kthread_stop(tx_thread);
		return ret;
	}
	rtnl_lock();
	dev = __dev_get_by_name(&init_net, ifname);
	if (dev && netif_running(dev))
		attach(dev);
	rtnl_unlock();
	return 0;
}

static void __exit fast_exit(void)
{
	unregister_netdevice_notifier(&netdev_nb);
	rtnl_lock();
	detach();
	rtnl_unlock();
	kthread_stop(tx_thread);
	/* Every frame in flight held a reference, so none is left; the last
	 * tx_done may still be returning.
	 */
	synchronize_sched();
	msleep(20);
}

module_init(fast_init);
module_exit(fast_exit);
MODULE_LICENSE("GPL");
MODULE_DESCRIPTION("Faster, steadier AWDL transmit path for the Mi 8 Pro's WCN3990");
