# mi8pro-airdrop

Apple **AirDrop (AWDL)** on the **Xiaomi Mi 8 Pro** (`equuleus`, SDM845, Wi-Fi **WCN3990**), on the phone's own
Wi-Fi chip. No USB adapter and no Apple hardware involved.

This is a port of [Th0rgal/qualcomm-airdrop](https://github.com/Th0rgal/qualcomm-airdrop) (Razr 60 Ultra / WCN7851)
to a 2018 phone, whose older chip and kernel needed a different design (see [docs/NOTES.md](docs/NOTES.md)).

> **Experimental. Needs root (Magisk) and a custom kernel.** Built and tested on LineageOS kernel 4.9.337
> (`lineage-22.2`, commit `aa8adfe9`), Wi-Fi firmware `WLAN.HL.2.0.c3-00534`. Not affiliated with Apple, Xiaomi or
> Qualcomm.

## Status

| | |
|---|---|
| Mac → Mi 8, iPhone → Mi 8 | works (files saved to the gallery, links open in the browser) |
| Mi 8 → Mac, Mi 8 → iPhone | works (share sheet "AirDrop" target) |
| Shows up on Apple devices as | "Mi 8 Pro" (configurable) |
| Speed, Mi 8 → Apple | ~1.0–1.5 MB/s (HT MCS7) |
| Speed, Apple → Mi 8 | ~0.6 MB/s (the Mac picks a low rate with no aggregation, see notes) |
| Normal Wi-Fi while AirDrop is on | **off**: WCN3990 cannot run monitor + station at once, so AirDrop is a mode you toggle |
| Persistence | survives reboot (kernel is flashed); AirDrop on/off from a Quick Settings tile |

## How it works

```
iPhone / Mac  <-- AWDL, 5 GHz ch 149 -->  WCN3990 firmware (stock)
                                              │  global monitor mode (con_mode=4)
                                   patched qcacld-3.0 (built into the kernel)
                                     awdlmon0 = NAN data interface:
                                       RX: radiotap from the monitor self-peer
                                       TX: raw 802.11 via the WMI mgmt-tx path
                                       HW ACK: WMI rx MAC filter on its address
                                              │
              owly (AWDL node, static aarch64) ── TAP awdl0 (IPv6) ── AirDrop send/receive
                                              │
              airdropd / airdropctl (Magisk module) ── Android app (tile, share target, notifications, BLE wake)
```

The kernel exposes Razr-compatible controls in `/sys/module/wlan/parameters/`: `awdl_enable`, `awdl_status`,
`awdl_freq`, `awdl_mac`, plus `awdlp_data_rate` (data-frame TX rate: `207` = HT MCS7 default, `0` = legacy 6 Mbps).

## Install

You need a Mi 8 Pro on a LineageOS-22.2-based ROM (or a GSI on top of it) with Magisk.

1. **Kernel.** Take the `Image` from the release (or build it, below). Put it into *your* Magisk-patched boot
   image with `kernel/repack-on-phone.sh`, then **test first**:
   ```sh
   fastboot boot awdl-boot.img          # temporary; a reboot returns to your old kernel
   adb shell ls /sys/module/wlan/parameters/awdl_enable
   ```
   If Wi-Fi and the file are there, flash it: `fastboot flash boot awdl-boot.img`.
   **Keep a copy of your current boot.img** to go back.
2. **Magisk module.** Install `mi8pro-airdrop-magisk.zip` in Magisk, reboot.
3. **App.** Install `mi8pro-airdrop.apk`, grant it root in Magisk, add the **AirDrop** Quick Settings tile.

Turning the tile on switches Wi-Fi off and AirDrop on; turning it off restores Wi-Fi.
From a shell: `su -c /data/adb/modules/razr-airdrop/bin/airdropctl {start ask|stop|status|browse|send ...}`.

Apple side: AirDrop set to "Everyone" (or "Everyone for 10 minutes"). iPhones only see the phone after the app's BLE
wake; open the app's share target to send.

## Build

- **Kernel:** `CLANG=<aosp clang-r536225> CONFIG=config.gz kernel/build.sh` (fetches the LineageOS source at the
  tested commit, applies `kernel/0001-mi8pro-qcacld-awdl.patch`, builds with the phone's own `/proc/config.gz`).
- **owly:** `owly/build_owly.sh` (Linux, static `aarch64-unknown-linux-musl`), copy `owly-aarch64-musl` to
  `magisk-module/bin/owly`, then `./package-module.sh`.
- **App:** `cd android-app && gradle assembleDebug` (Gradle 8.10+, JDK 17+, Android SDK 35).
  Package name stays `com.th0rgal.razrairdrop` and module id `razr-airdrop` for compatibility with upstream.

## Recovery

- AirDrop stuck: `airdropctl stop`, or reboot.
- Kernel problem: `fastboot flash boot <your original boot.img>`.

## Credits and license

- [Th0rgal/qualcomm-airdrop](https://github.com/Th0rgal/qualcomm-airdrop): the original port, Magisk module, app and
  owly patches this builds on.
- [t4t5/omdrop-owl](https://github.com/t4t5/omdrop-owl), [seemoo-lab/owl](https://github.com/seemoo-lab/owl) and the
  [Open Wireless Link](https://owlink.org/) research: the AWDL / AirDrop implementation.
- Scripts, module and app: MIT. Kernel patch: GPL-2.0, like the files it modifies. See [LICENSE](LICENSE).
