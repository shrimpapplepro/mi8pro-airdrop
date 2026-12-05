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

Measured with raw TCP over `awdl0` (8 MB). On macOS a socket on `awdl0` needs `SO_RECV_ANYIF` (`0x1104`) and
`IPV6_BOUND_IF` (`125`); on the phone allow the port with `ip6tables -I INPUT -i awdl0 -p tcp --dport N -j ACCEPT`.

| Direction | Before | Now |
|---|---|---|
| Mi 8 → Mac | 212 KB/s (legacy 6 Mbps) | 1,035–1,548 KB/s (`awdlp_data_rate=207`, HT MCS7) |
| Mac → Mi 8 | ~625 KB/s | ~625–680 KB/s |

- VHT rates (`3xx`) were worse than HT MCS7 (~410 KB/s).
- Mac → Mi 8 is limited by the Mac choosing HT MCS1, one frame at a time, no Block-Ack (2.8% retries, so the link is
  fine). Neither our TX rate, owly's presence mode nor moving AWDL to channel 44 changed that; the Mac's AWDL only
  uses channels 149 and 6. The remaining lever is Block-Ack / A-MPDU, which needs a firmware peer for each Apple
  device. Not done.

## Known issues

- Unrelated to AirDrop, also on the stock kernel: on roughly half of boots the station scan never sees 5 GHz
  channels 36–48, while monitor mode hears them. Looks firmware-internal; a reboot usually clears it.
- Apple AWDL MAC addresses rotate and AWDL carries no device name; `airdropd` maps the sender through the
  receiver's EUI-64 link-local address.
