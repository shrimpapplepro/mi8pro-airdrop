#!/system/bin/sh
# Run as root ON THE PHONE. Swaps the kernel inside your current Magisk-patched boot image
# for the AWDL kernel; keeps the stock kernel_dtb and the Magisk ramdisk.
#   adb push Image magiskboot repack-on-phone.sh /data/local/tmp/
#   adb shell su -c sh /data/local/tmp/repack-on-phone.sh /data/local/tmp/magisk_patched.img
# magiskboot: from the Magisk APK (lib/arm64-v8a/libmagiskboot.so).
set -e
IN="${1:?usage: repack-on-phone.sh <magisk-patched-boot.img> [Image]}"
IMG="${2:-/data/local/tmp/Image}"
MB="${MAGISKBOOT:-/data/local/tmp/magiskboot}"
W=/data/local/tmp/awdl-repack
rm -rf "$W" && mkdir -p "$W" && cd "$W"
"$MB" unpack "$IN"
cp "$IMG" kernel
"$MB" repack "$IN" /data/local/tmp/awdl-boot.img
sha256sum /data/local/tmp/awdl-boot.img
echo "Done: /data/local/tmp/awdl-boot.img  (test with 'fastboot boot' before flashing)"
