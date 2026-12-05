#!/usr/bin/env bash
# Build the Mi 8 Pro (equuleus) LineageOS kernel with the AWDL patch.
# Needs: AOSP clang (tested r536225), aarch64-linux-gnu binutils, the phone's /proc/config.gz.
#   WORK=~/mi8k CLANG=~/mi8k/clang-r536225 CONFIG=./config.gz ./kernel/build.sh
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
WORK="${WORK:-$PWD/work}"
CLANG="${CLANG:?set CLANG to an AOSP clang dir (e.g. clang-r536225)}"
CONFIG="${CONFIG:?set CONFIG to the phone /proc/config.gz (adb shell su -c cat /proc/config.gz > config.gz)}"
COMMIT=aa8adfe9bf212c6e93238a86980b4024da4f819a   # LineageOS lineage-22.2

mkdir -p "$WORK"
if [ ! -d "$WORK/kernel/.git" ]; then
  git init -q "$WORK/kernel"
  git -C "$WORK/kernel" fetch -q --depth 1 https://github.com/LineageOS/android_kernel_xiaomi_sdm845 "$COMMIT"
  git -C "$WORK/kernel" checkout -q FETCH_HEAD
  git -C "$WORK/kernel" apply "$HERE/0001-mi8pro-qcacld-awdl.patch"
fi
mkdir -p "$WORK/out"
zcat "$CONFIG" > "$WORK/out/.config"

export PATH="$CLANG/bin:$PATH"
export KBUILD_BUILD_USER=builder KBUILD_BUILD_HOST=localhost
M="make -C $WORK/kernel O=$WORK/out ARCH=arm64 LLVM=1 LLVM_IAS=1 CC=clang \
   CROSS_COMPILE=aarch64-linux-gnu- CROSS_COMPILE_ARM32=arm-linux-gnueabi- CLANG_TRIPLE=aarch64-linux-gnu-"
$M olddefconfig
$M -j"$(nproc)" Image.gz-dtb
ls -l "$WORK/out/arch/arm64/boot/Image"
echo "Raw kernel: $WORK/out/arch/arm64/boot/Image  (use it as 'kernel' in the boot image)"
