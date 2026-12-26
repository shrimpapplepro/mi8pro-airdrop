#!/usr/bin/env bash
# Zip the Magisk module. Everything it needs has to be built first:
#   bin/owly       owly/build_owly.sh
#   bin/mi8radio   kernel-modules/build.sh
#   lib/*.ko       kernel-modules/build.sh
set -euo pipefail
cd "$(dirname "$0")/magisk-module"
for f in bin/owly bin/mi8radio lib/mi8_awdl_tx.ko lib/tcp_awdl.ko; do
  [ -f "$f" ] || { echo "missing magisk-module/$f (see the top of this script)" >&2; exit 1; }
done
rm -f ../mi8pro-airdrop-magisk.zip
zip -qr ../mi8pro-airdrop-magisk.zip . -x '.*' '*/.*'
echo "../mi8pro-airdrop-magisk.zip"
