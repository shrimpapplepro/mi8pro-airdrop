#!/system/bin/sh
# Mi 8 Pro AirDrop: once Android has started, puts right what an earlier run
# left behind, and turns AirDrop on if it's set to start with the phone.
# Nothing keeps running for it while AirDrop is off.
MODDIR=${0%/*}
RUN=/data/local/tmp/awdl

mkdir -p $RUN
i=0
while [ "$(getprop sys.boot_completed)" != 1 ] && [ $i -lt 90 ]; do
  sleep 2
  i=$((i + 1))
done
"$MODDIR/bin/airdropctl" boot > $RUN/service.log 2>&1
