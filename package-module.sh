#!/usr/bin/env bash
# Zip the Magisk module. Needs the static owly binary (owly/build_owly.sh) at magisk-module/bin/owly.
set -euo pipefail
cd "$(dirname "$0")/magisk-module"
[ -f bin/owly ] || { echo "missing magisk-module/bin/owly (run owly/build_owly.sh)" >&2; exit 1; }
rm -f ../mi8pro-airdrop-magisk.zip
zip -qr ../mi8pro-airdrop-magisk.zip . -x '.*'
echo "../mi8pro-airdrop-magisk.zip"
