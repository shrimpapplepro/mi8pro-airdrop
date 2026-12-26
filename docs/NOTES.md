# Technical notes

## Hardware findings (Gate 0)

- Firmware `WLAN.HL.2.0.c3-00534`, driver qcacld-3.0 `5.2.03.31L` **built into** the kernel
  (`CONFIG_QCA_CLD_WLAN=y`), so a loadable-module approach is impossible: the kernel has to be rebuilt.
- WMI services: `mgmt_tx_wmi`, `offchan_tx_wmi`, `nan`, `nan_data` = yes; `vdev_rx_filter` not advertised.
- Via `wlan_mgmt_txrx_mgmt_frame_tx`: Apple `00:17:f2` action frames and `0x0088` QoS data
  (`tx_params_valid`, frame type DATA) are transmitted. `WMI_VDEV_ADD_MAC_ADDR_TO_RX_FILTER_CMDID` works
  (event status 1) despite not being advertised.
- The stock nl80211 path is useless: cfg80211 rejects the frames before the driver.

## Why not the Razr design

- **No monitor + station concurrency** on WCN3990: AirDrop has to be an exclusive mode.
- **NAN data interfaces (NDI) cannot be `vdev_up`'d with a BSSID**: the firmware asserts in `_wlan_vdev_up`.

Working design: the driver goes to global monitor mode (`con_mode=4`) on channel 149, and an NDI named
`awdlmon0` is started on a social channel. In monitor mode all RX lands on `pdev->self_peer`, which is the NDI's, so
the NDI receives radiotap frames through `hdd_mon_rx_packet_cbk`. Its `ndo_start_xmit` is swapped for a worker that
sends each frame through `wlan_mgmt_txrx_mgmt_frame_tx` (in-flight cap 32).

## Fixes needed for clean on/off

1. Tear the NDI down with `hdd_ndi_delete` (under rtnl) before leaving monitor mode; `hdd_close_ndi` triggers an SSR.
2. NULL-vdev guard in `hdd_ndp_event_handler` (kernel panic otherwise).
3. Monitor self-peer kept host-only: the stock driver asserts the firmware (`_RATE_peer_ctxt_free`) on
   `con_mode` 4 → 0 even without AWDL.
4. The monitor-mode "ignore vdev stop response" path applied only to the monitor vdev, otherwise NDI deletion times
   out and the host restarts the firmware.

## Hardware ACK

In monitor mode the NDI does not ACK its own MAC: 91% of the Mac's frames were retries and transfers stalled
("Declined" on the Mac). `airdropctl` writes `"<ndi vdev> <freq> <mac> 1"` to `awdlp_rxf` after enabling AWDL,
which sends `WMI_VDEV_ADD_MAC_ADDR_TO_RX_FILTER_CMDID`; duplicates drop to ~0.

## Speed

Raw TCP over `awdl0` against a Mac mini (M4), both devices close together. On macOS a socket on `awdl0` needs
`SO_RECV_ANYIF` (`0x1104`) and `IPV6_BOUND_IF` (`125`).

| Direction | 1.0 | 1.1 |
|---|---|---|
| Mi 8 → Mac | 1.0–1.5 MB/s | 6.5–9 MB/s |
| Mac → Mi 8 | ~0.6 MB/s | 13–20 MB/s |

A real AirDrop of 40 MB from the Mac takes 3–5 s from the click to the saved file.

What it took, about in order of effect:

- **Block Ack in Owly.** The Mac then sends A-MPDUs. The hardware acknowledges them once the interface's address is in
  the RX filter, and Owly puts the frames back in order.
- **80 MHz.** The width bits for management-frame TX are 20 = `BIT0`, 40 = `BIT1`, 80 = `BIT2`, not what the driver's
  header says; a wrong one silently means 20 MHz. VHT MCS 7 with two streams is best. MCS 9 isn't acknowledged.
- **A-MSDUs.** A Mac takes at most 5 packets in one.
- **`mi8_awdl_tx.ko`.** Frames as long as the MTU, each at the rate its radiotap header asks for, and a frame that
  wasn't acknowledged is kept until the peer is back on the channel. The firmware takes one 7.3 KB frame per 368 µs,
  which limits sending to about 9 MB/s.
- **Timing.** An idle Mac is on the AWDL channel for a part of each second only, and its TCP gives up on an answer after
  about 230 ms. So `tcp_awdl.ko` keeps a fixed window on this one route, and Owly's ACKs echo older timestamps
  (`--echo-age`).
- **Big cores.** Frames arrive at up to 40 MB/s. The small cores are too slow, and late ACKs cost more than lost ones.

Traps:

- More than 32 frames or 256 KB in flight breaks the firmware until AirDrop mode is started again.
- WCN3990 marks all frames of an A-MPDU alike in radiotap, good or bad. Check each frame's own checksum.
- Android sets the TCP buffer limits anew for each network it joins. On mobile data they are small enough to halve the
  speed, so Owly asks for a buffer of its own.
- After some restarts the firmware takes every frame and sends none. `airdropctl` notices and starts over.

## Names and requests

- A Mac sends decomposed (NFD) names in the `/Ask`, and names as they are on disk in the archive. Compare them composed.
- A Mac opens its AirDrop port when it hears a sender's Bluetooth advert, and closes it 20–33 s later unless the advert
  changes. The app changes its tag every 5 s while it searches or waits for an answer.

## Known issues

- Unrelated to AirDrop, also on the stock kernel: on roughly half of boots the station scan never sees 5 GHz
  channels 36–48, while monitor mode hears them. Looks firmware-internal; a reboot usually clears it.
- Apple AWDL MAC addresses rotate and AWDL carries no device name. The sender's name is in its request.
- After AirDrop, Wi-Fi is sometimes back only after 10 s or more: the first 5 GHz login after the driver's mode change
  may fail, also with nothing but the mode change done. Android tries again by itself.
- An iPhone set to "Contacts Only" can't be found, since the phone has no sender record signed by Apple.
