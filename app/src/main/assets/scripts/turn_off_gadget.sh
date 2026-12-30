#!/system/bin/sh
# Restore Android USB mode after disabling mass_storage.

gadget_locate || exit 1

# Prevent init's mtp/mtp,adb ramdump rules from re-mounting ramdump into LUN 0 during restore.
if [ "$(getprop ro.boot.ramdump 2>/dev/null)" = "enable" ] && command -v resetprop >/dev/null 2>&1; then
    resetprop ro.boot.ramdump disable 2>/dev/null || true
fi

# 控制器已逐 LUN 安全弹出；仍有介质或读取失败时拒绝解绑，不绕过主机锁定。
# 手机端无法替电脑发送尚未提交的写缓存，停止前仍需在电脑安全弹出。
for f in "$FUNC_PATH"/lun*/file; do
    [ -e "$f" ] || continue
    if ! BACKING=$(cat "$f" 2>/dev/null); then
        echo "Error: Could not read LUN media before stopping"
        exit 1
    fi
    if [ -n "$BACKING" ]; then
        echo "Error: A LUN still holds media (eject it before stopping)"
        exit 1
    fi
done

# 清掉共享时写入的自定义 inquiry_string。
for ld in "$FUNC_PATH"/lun "$FUNC_PATH"/lun.*; do
    [ -d "$ld" ] || continue
    echo "" > "$ld/inquiry_string" 2>/dev/null || true
done

# Return the system to the user's pre-sharing USB base mode via the official UsbDeviceManager
# service so MtpService / notifications / USB_STATE match the selected mode on all ROMs.
if restore_user_usb_mode; then
    echo "Success"
    exit 0
fi

gadget_dump_state
echo "Error: USB config did not restore cleanly"
exit 1
