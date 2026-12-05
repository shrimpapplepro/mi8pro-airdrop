#!/system/bin/sh
# Magisk / KernelSU module installer for Mi 8 Pro Native AirDrop
SKIPUNZIP=0

ui_print "*************************************************"
ui_print " Mi 8 Pro — Native AirDrop (AWDL / owly)"
ui_print " Needs the Mi 8 AWDL kernel"
ui_print "*************************************************"

if [ ! -e /sys/module/wlan/parameters/awdl_enable ]; then
  ui_print "! Warning: running kernel has no AWDL support yet"
fi

if [ ! -f "$MODPATH/bin/owly" ]; then
  abort "! Missing bin/owly in module zip"
fi

set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/service.sh" 0 0 0755
set_perm "$MODPATH/uninstall.sh" 0 0 0755
set_perm "$MODPATH/bin/owly" 0 0 0755
set_perm "$MODPATH/bin/airdropctl" 0 0 0755
set_perm "$MODPATH/bin/airdropd" 0 0 0755

mkdir -p /data/adb/razr-airdrop
chmod 0755 /data/adb/razr-airdrop

ui_print "- Installed to $MODPATH"
ui_print "- Reboot to start airdropd"
