#!/system/bin/sh
# Read-only bug report snapshot. Never writes properties, configfs, or block nodes.

echo "=== system ==="
echo "date=$(date 2>/dev/null)"
echo "kernel=$(uname -r 2>/dev/null)"
echo "selinux=$(getenforce 2>/dev/null)"
for p in sys.usb.config sys.usb.state persist.sys.usb.config sys.usb.controller \
         sys.usb.ffs.ready ro.boot.ramdump ro.boot.ramdump.prop vendor.usb.use_ffs_mtp \
         ro.product.manufacturer ro.product.model ro.product.device ro.build.version.release \
         ro.build.fingerprint; do
    echo "$p=$(getprop "$p" 2>/dev/null | tr -d '\r\n')"
done
echo "settings_adb_enabled=$(settings get global adb_enabled 2>/dev/null | tr -d '\r\n')"
echo "cmdline_ramdump=$(cat /proc/cmdline 2>/dev/null | tr ' ' '\n' | grep -i 'ramdump' | tr '\n' ' ')"

CFG=""
if [ -d /sys/kernel/config/usb_gadget ]; then
    CFG=/sys/kernel/config/usb_gadget
elif [ -d /config/usb_gadget ]; then
    CFG=/config/usb_gadget
fi
echo "configfs_gadget_root=${CFG:-missing}"

if [ -n "$CFG" ]; then
    for g in "$CFG"/*; do
        [ -d "$g" ] || continue
        echo "=== gadget $(basename "$g") ==="
        echo "idVendor=$(cat "$g/idVendor" 2>/dev/null) idProduct=$(cat "$g/idProduct" 2>/dev/null) UDC=$(cat "$g/UDC" 2>/dev/null | tr -d '\r\n')"
        echo "os_desc.use=$(cat "$g/os_desc/use" 2>/dev/null)"
        echo "manufacturer=$(cat "$g/strings/0x409/manufacturer" 2>/dev/null) product=$(cat "$g/strings/0x409/product" 2>/dev/null)"
        for cfg in "$g"/configs/*; do
            [ -d "$cfg" ] || continue
            echo "config $(basename "$cfg"):"
            ls -l "$cfg" 2>/dev/null | grep -- '->' || echo "  (no symlinks)"
        done
        echo "functions: $(ls -1 "$g/functions" 2>/dev/null | tr '\n' ' ')"
        for ms in "$g"/functions/mass_storage*; do
            [ -d "$ms" ] || continue
            echo "mass_storage $(basename "$ms"):"
            for lun in "$ms"/lun "$ms"/lun.*; do
                [ -d "$lun" ] || continue
                f=$(cat "$lun/file" 2>/dev/null)
                ro=$(cat "$lun/ro" 2>/dev/null)
                cd=$(cat "$lun/cdrom" 2>/dev/null)
                rem=$(cat "$lun/removable" 2>/dev/null)
                echo "  $(basename "$lun"): file=${f:-<empty>} ro=$ro cdrom=$cd removable=$rem"
            done
        done
    done
fi

echo "=== udc sysfs ==="
for u in /sys/class/udc/*; do
    [ -e "$u" ] || continue
    echo "$(basename "$u"): state=$(cat "$u/state" 2>/dev/null) function=$(cat "$u/function" 2>/dev/null)"
done

echo "=== dmesg tail (usb/gadget/configfs/avc) ==="
dmesg 2>/dev/null | grep -iE 'usb|dwc3|configfs|gadget|mass_storage|avc:' | tail -n 150 || echo "(dmesg unavailable)"
