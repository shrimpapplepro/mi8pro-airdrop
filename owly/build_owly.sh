#!/usr/bin/env bash
# Build Owly for the phone (a static aarch64 binary) and put it into the Magisk module as bin/owly:
# one upstream commit with owly/patches on top. 0001-0008 are ZeroDrop's, the rest are for the Mi 8.
#
# Needs git, the internet, clang and llvm-ar (any recent LLVM; not Apple's), and rustup's cargo with
#   rustup target add aarch64-unknown-linux-musl
# Works on Linux and macOS. WORK is where the source and the build go.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
WORK="${WORK:-$PWD/work}"
MODULE="${MODULE:-$HERE/../magisk-module}"
REV=b611c3024924cf9fa20a048dfeaaafd3ce1e39c2
SRC="$WORK/owly"

LLVM="${LLVM:-}"   # its bin directory, if it isn't on the PATH
[ -n "$LLVM" ] || [ ! -d /opt/homebrew/opt/llvm/bin ] || LLVM=/opt/homebrew/opt/llvm/bin
clang="${LLVM:+$LLVM/}clang" ar="${LLVM:+$LLVM/}llvm-ar"
command -v "$clang" > /dev/null && command -v "$ar" > /dev/null || { echo "clang and llvm-ar not found (set LLVM)" >&2; exit 1; }

want="$REV $(cat "$HERE"/patches/*.patch | git hash-object --stdin)"
if [ "$(cat "$SRC/.patched" 2>/dev/null)" != "$want" ]; then
  rm -rf "$SRC"
  git init -q "$SRC"
  git -C "$SRC" fetch -q --depth 1 https://github.com/t4t5/owly "$REV"
  git -C "$SRC" -c advice.detachedHead=false checkout -q FETCH_HEAD
  git -C "$SRC" apply --whitespace=nowarn "$HERE"/patches/*.patch
  echo "$want" > "$SRC/.patched"
fi

cd "$SRC"
export CC_aarch64_unknown_linux_musl="$clang" AR_aarch64_unknown_linux_musl="$ar"
export CFLAGS_aarch64_unknown_linux_musl="--target=aarch64-unknown-linux-musl"
export CARGO_TARGET_AARCH64_UNKNOWN_LINUX_MUSL_RUSTFLAGS="-C linker=rust-lld -C linker-flavor=ld.lld -C target-feature=+crt-static -C link-self-contained=yes --remap-path-prefix=$HOME=/build --remap-path-prefix=$SRC=/owly"
CARGO_TARGET_DIR="$WORK/owly-target" cargo build --release --target aarch64-unknown-linux-musl -p owly-cli
mkdir -p "$MODULE/bin"
cp "$WORK/owly-target/aarch64-unknown-linux-musl/release/owly" "$MODULE/bin/owly"
ls -l "$MODULE/bin/owly"
