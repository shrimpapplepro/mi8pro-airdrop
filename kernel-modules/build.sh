#!/usr/bin/env bash
# Build what AirDrop mode loads into the running kernel, and put it into the Magisk module:
#   lib/mi8_awdl_tx.ko   a faster, steadier transmit path
#   lib/tcp_awdl.ko      TCP without congestion control, for AWDL's route only
#   bin/mi8radio         loads the two, and sets how wide the monitor listens
#
# Needs the tree kernel/build.sh made (the modules only fit the kernel built from it), the same clang, and rustc with
# the aarch64-unknown-linux-musl target.
#   WORK=~/mi8k CLANG=~/mi8k/clang-r536225 ./kernel-modules/build.sh
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
WORK="${WORK:-$PWD/work}"
CLANG="${CLANG:?set CLANG to an AOSP clang dir (e.g. clang-r536225)}"
MODULE="${MODULE:-$HERE/../magisk-module}"
QCACLD="$WORK/kernel/drivers/staging/qcacld-3.0"
[ -f "$WORK/out/vmlinux" ] || { echo "no kernel in $WORK/out (run kernel/build.sh)" >&2; exit 1; }
mkdir -p "$MODULE/bin" "$MODULE/lib"

export KBUILD_BUILD_USER=builder KBUILD_BUILD_HOST=localhost
for m in mi8_awdl_tx tcp_awdl; do
  # In the driver's directory, for its headers and flags
  cp "$HERE/$m.c" "$QCACLD/"
  grep -q "$m\.o" "$QCACLD/Kbuild" || printf '\nobj-m += %s.o\n' "$m" >> "$QCACLD/Kbuild"
  PATH="$CLANG/bin:$PATH" make -C "$WORK/kernel" O="$WORK/out" ARCH=arm64 LLVM=1 LLVM_IAS=1 CC=clang \
    CROSS_COMPILE=aarch64-linux-gnu- CROSS_COMPILE_ARM32=arm-linux-gnueabi- CLANG_TRIPLE=aarch64-linux-gnu- \
    -j"$(nproc)" "drivers/staging/qcacld-3.0/$m.ko"
  "$CLANG/bin/llvm-strip" -g -o "$MODULE/lib/$m.ko" "$WORK/out/drivers/staging/qcacld-3.0/$m.ko"
done

rustc --edition 2024 --target aarch64-unknown-linux-musl -C opt-level=s -C panic=abort -C lto -C strip=symbols \
  -C linker=rust-lld -C linker-flavor=ld.lld -C target-feature=+crt-static -C link-self-contained=yes \
  --remap-path-prefix="$HERE"=. --remap-path-prefix="$HOME"=~ -o "$MODULE/bin/mi8radio" "$HERE/mi8radio.rs"
ls -l "$MODULE/lib" "$MODULE/bin/mi8radio"
