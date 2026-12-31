#!/system/bin/sh
# Restore Android USB mode after disabling mass_storage.

# $1: "normal" or "recover" (HAL only distinguishes recover; Legacy always runs its 2 rounds)
# $2: optional HAL budget in centiseconds (Controller passes remaining shared budget)
STOP_MODE=${1:-normal}
case "$STOP_MODE" in
    normal|recover) ;;
    *) STOP_MODE=normal ;;
esac
BUDGET_CS=${2:-}

usb_lock_acquire "turn_off" || {
    echo "Error: Another USB operation is still in progress"
    exit 1
}
trap 'usb_lock_release' EXIT
trap 'exit 1' INT TERM

HAL_MODE=$(usb_hal_mode) || { echo "Error: Could not verify USB state"; exit 1; }
case "${ISO_USB_RESTORE_KIND:-}" in
    ""|mtp|no_adb) ;;
    *) echo "Error: Could not verify USB state"; exit 1 ;;
esac
if [ -n "${ISO_USB_RESTORE_KIND:-}" ] && ! hal_mtp_target_valid; then
    echo "Error: Could not verify USB state"
    exit 1
fi
if [ "$HAL_MODE" = "hal" ]; then
    if [ -z "$BUDGET_CS" ]; then
        if [ "$STOP_MODE" = "recover" ]; then BUDGET_CS=500; else BUDGET_CS=800; fi
    fi
    usb_deadline_init "$BUDGET_CS" || exit 1
fi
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

# Return the system to the expected base USB mode.
if [ "$HAL_MODE" = "hal" ]; then
    if [ "${ISO_USB_RESTORE_KIND:-}" = "mtp" ]; then
        # 恢复目标来自会话记录（整个关闭操作内固定），不会把 MTP 回落到充电。
        if restore_hal_mtp_mode; then
            echo "Success"
            exit 0
        fi
        gadget_dump_state
        echo "Error: USB mode did not restore cleanly"
        exit 1
    elif [ "${ISO_USB_RESTORE_KIND:-}" = "no_adb" ]; then
        if restore_hal_no_adb_mode; then
            echo "Success"
            exit 0
        fi
        gadget_dump_state
        echo "Error: USB mode did not restore cleanly"
        exit 1
    fi
    if restore_hal_usb_mode "$STOP_MODE"; then
        echo "Success"
        exit 0
    fi
    gadget_dump_state
    echo "Error: USB mode did not restore cleanly"
    exit 1
fi

if restore_legacy_usb_mode; then
    echo "Success"
    exit 0
fi
gadget_dump_state
echo "Error: USB config did not restore cleanly"
exit 1
