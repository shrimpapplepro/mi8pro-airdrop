#!/system/bin/sh
# Mi 8 Pro Native AirDrop — Magisk / KernelSU late_start service
# Strictly RAM-only: never modifies /vendor, /vendor_dlkm, or /boot.

MODDIR="${0%/*}"
RUN_DIR="/data/local/tmp/awdl"
CFG_DIR="/data/adb/razr-airdrop"
LOG="$RUN_DIR/service.log"

mkdir -p "$RUN_DIR" "$CFG_DIR"
chmod 0755 "$RUN_DIR" "$CFG_DIR"

log() {
  echo "$(date '+%Y-%m-%d %H:%M:%S') [service] $*" >> "$LOG"
}

# 1. Wait for Android boot completion
log "Waiting for sys.boot_completed=1"
i=0
while [ "$(getprop sys.boot_completed)" != "1" ]; do
  sleep 2
  i=$((i + 1))
  [ "$i" -ge 90 ] && break
done
log "Boot completed (waited $((i * 2))s)"

# 2-3. Mi 8: AWDL support is built into the kernel (nothing to load)

# 4. Launch lightweight control & supervision daemon
if [ -x "$MODDIR/bin/airdropd" ]; then
  log "Starting airdropd"
  nohup "$MODDIR/bin/airdropd" >> "$RUN_DIR/airdropd.log" 2>&1 &
fi

# 5. Optionally auto-start AWDL + receiver if user enabled auto-start in config
if [ -f "$CFG_DIR/config.env" ]; then
  # shellcheck disable=SC1090
  . "$CFG_DIR/config.env"
fi
if [ "${AUTO_START:-0}" = "1" ] && [ "${RECEIVE_MODE:-off}" != "off" ]; then
  log "AUTO_START=1 (mode=${RECEIVE_MODE}); starting AirDrop"
  "$MODDIR/bin/airdropctl" start "$RECEIVE_MODE" >> "$LOG" 2>&1 || log "WARN: auto-start returned $?"
else
  "$MODDIR/bin/airdropctl" status > "$RUN_DIR/state.json" 2>/dev/null || true
  chmod 0644 "$RUN_DIR/state.json" 2>/dev/null || true
fi
