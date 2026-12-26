#!/system/bin/sh
# Magisk installer
SKIPUNZIP=0

ui_print "- AirDrop for the Mi 8 Pro (AWDL / Owly)"

[ -f "$MODPATH/bin/owly" ] || abort "! bin/owly is missing in this zip"
if [ ! -e /sys/module/wlan/parameters/awdlp_ndi ]; then
  ui_print "! The running kernel can't do AirDrop yet. Flash the Mi 8 AWDL kernel."
fi

set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm_recursive "$MODPATH/bin" 0 0 0755 0755
set_perm "$MODPATH/service.sh" 0 0 0755
set_perm "$MODPATH/uninstall.sh" 0 0 0755

ui_print "- Restart the phone to finish"
