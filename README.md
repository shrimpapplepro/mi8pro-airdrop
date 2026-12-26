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
| Speed, Apple → Mi 8 | a 40 MB file from a Mac in 3–5 s, accepting included; raw TCP 13–20 MB/s |
| Speed, Mi 8 → Apple | raw TCP 6.5–9 MB/s |
| Turning it on | about 1 s; Wi-Fi is usually back 3–5 s after turning it off, now and then after 10 s or more |
| Normal Wi-Fi while AirDrop is on | **off**: WCN3990 cannot run monitor + station at once, so AirDrop is a mode you toggle |
| Persistence | survives reboot (kernel is flashed); AirDrop on/off from a Quick Settings tile |

## How it works

```
iPhone / Mac  <-- AWDL, 5 GHz ch 149 -->  WCN3990 firmware (stock)
                                              │  global monitor mode (con_mode=4)
                                   patched qcacld-3.0 (built into the kernel)
                                     awdlmon0 = NAN data interface:
                                       RX: radiotap from the monitor self-peer
                                       TX: raw 802.11 via the WMI mgmt-tx path,
                                           faster with mi8_awdl_tx.ko
                                       HW ACK: WMI rx MAC filter on its address
                                              │
              owly (AWDL node, static aarch64) ── TAP awdl0 (IPv6) ── AirDrop send/receive
                                              │
              airdropctl (Magisk module) ── Android app (tile, share target, notifications, BLE wake)
```

The kernel exposes Razr-compatible controls in `/sys/module/wlan/parameters/`: `awdl_enable`, `awdl_status`,
`awdl_freq`, `awdl_mac`, plus `awdlp_data_rate` (data-frame TX rate: `307` = VHT MCS7 at 80 MHz, `207` = HT
MCS7 at 20 MHz, `0` = legacy 6 Mbps).

Two small kernel modules, loaded when AirDrop is first turned on, make it fast: `mi8_awdl_tx.ko` (transmit path, 80 MHz)
and `tcp_awdl.ko` (a congestion control for AWDL's on-and-off radio). They need no new boot image, but only fit a
kernel built from the same sources and configuration. Without them AirDrop still works, at 20 MHz and slower. Nothing runs in the background while AirDrop
is off.

## Install

You need a Mi 8 Pro on a LineageOS-22.2-based ROM (or a GSI on top of it) with Magisk.

1. **Kernel.** Take the `Image` from
   [release v1.0.0](https://github.com/shrimpapplepro/mi8pro-airdrop/releases/tag/v1.0.0), which later releases use too
   (or build it, below). Put it into *your* Magisk-patched boot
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

Leave the channel at 149. Tested with a Mac that couldn't find the phone at all on 44 or 6, although an iPhone did on 44.

Apple side: AirDrop set to "Everyone" (or "Everyone for 10 minutes"). iPhones only see the phone after the app's BLE
wake; open the app's share target to send.

## Build

- **Kernel:** `CLANG=<aosp clang-r536225> CONFIG=config.gz kernel/build.sh` (fetches the LineageOS source at the
  tested commit, applies `kernel/0001-mi8pro-qcacld-awdl.patch`, builds with the phone's own `/proc/config.gz`).
- **Kernel modules:** `WORK=<kernel/build.sh's work dir> CLANG=<same clang> kernel-modules/build.sh`, in the tree the
  kernel was built in. Also builds `mi8radio`, which loads them.
- **owly:** `owly/build_owly.sh` (Linux or macOS): [t4t5/owly](https://github.com/t4t5/owly) at a fixed commit plus
  `owly/patches`, as a static `aarch64-unknown-linux-musl` binary.
- **Magisk module:** `./package-module.sh`. The two scripts above put their results where it looks for them.
- **App:** `cd android-app && gradle assembleRelease` (Gradle 8.10+, JDK 17+, Android SDK 36; signed with your debug key).
  Package name stays `com.th0rgal.razrairdrop` and module id `razr-airdrop` for compatibility with upstream.

## Recovery

- AirDrop stuck: `airdropctl stop`, or reboot.
- Kernel problem: `fastboot flash boot <your original boot.img>`.

## Credits and license

- [Th0rgal/qualcomm-airdrop](https://github.com/Th0rgal/qualcomm-airdrop): the original port, Magisk module, app and
  owly patches this builds on.
- [t4t5/owly](https://github.com/t4t5/owly), [seemoo-lab/owl](https://github.com/seemoo-lab/owl) and the
  [Open Wireless Link](https://owlink.org/) research: the AWDL / AirDrop implementation.
- Scripts, module and app: MIT. Kernel patch: GPL-2.0, like the files it modifies. See [LICENSE](LICENSE).
