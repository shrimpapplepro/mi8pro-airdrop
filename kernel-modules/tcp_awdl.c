// SPDX-License-Identifier: GPL-2.0
/*
 * tcp_awdl.c - TCP "congestion control" for AWDL, a direct radio link.
 *
 * Nobody else's traffic shares the way between two AWDL peers, so there is
 * no congestion to avoid: the receiver's window and the sender's own queue
 * hold the data back. But a peer answers in only some of the 16 slots of a
 * one-second cycle, so whatever may be unacknowledged is what one second
 * can carry, and a control that halves its window at every lost frame
 * crawls. This one keeps a fixed, large window.
 *
 * Meant for one route only:
 *   ip -6 route replace fe80::/64 dev awdl0 congctl awdl rto_min 1s
 */
#include <linux/module.h>
#include <net/tcp.h>

static unsigned int window __read_mostly = 6000;
module_param(window, uint, 0644);
MODULE_PARM_DESC(window, "segments that may be unacknowledged");

static void awdl_set(struct sock *sk)
{
	struct tcp_sock *tp = tcp_sk(sk);

	tp->snd_cwnd = clamp(READ_ONCE(window), 10U, tp->snd_cwnd_clamp);
	tp->snd_ssthresh = TCP_INFINITE_SSTHRESH;
}

static void awdl_control(struct sock *sk, const struct rate_sample *rs)
{
	awdl_set(sk);
}

static u32 awdl_ssthresh(struct sock *sk)
{
	return TCP_INFINITE_SSTHRESH;
}

static u32 awdl_undo(struct sock *sk)
{
	return tcp_sk(sk)->snd_cwnd;
}

static struct tcp_congestion_ops awdl_ops __read_mostly = {
	.flags		= TCP_CONG_NON_RESTRICTED,
	.name		= "awdl",
	.owner		= THIS_MODULE,
	.init		= awdl_set,
	.cong_control	= awdl_control,
	.ssthresh	= awdl_ssthresh,
	.undo_cwnd	= awdl_undo,
};

static int __init awdl_register(void)
{
	return tcp_register_congestion_control(&awdl_ops);
}

static void __exit awdl_unregister(void)
{
	tcp_unregister_congestion_control(&awdl_ops);
}

module_init(awdl_register);
module_exit(awdl_unregister);
MODULE_LICENSE("GPL");
MODULE_DESCRIPTION("Fixed-window TCP for AWDL links");
