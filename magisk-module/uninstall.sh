#!/system/bin/sh
# Leaves AirDrop mode and removes what we made outside the module.
"${0%/*}/bin/airdropctl" stop > /dev/null 2>&1
rm -rf /data/local/tmp/awdl /data/adb/razr-airdrop
