#!/system/bin/sh
# Restore Android USB mode after disabling mass_storage.

gadget_locate || exit 1

# ConfigFS 根可能本身是链接；两端使用同一规范路径才能准确识别受管链接。
if ! CANONICAL_FUNC=$(readlink -f "$FUNC_PATH" 2>/dev/null); then
    echo "Error: Could not resolve mass_storage function"
    exit 1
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

OLD_STATE=$(udc_state)
unbind_gadget
if ! gadget_is_unbound; then
    echo "Error: Could not unbind USB controller"
    exit 1
fi
poll_until_success 5 udc_state_changed_from "$OLD_STATE" || true

# Remove only our mass_storage link (keep adb/ffs links).
for l in "$CONFIG_PATH"/*; do
    if [ -L "$l" ]; then
        T=$(readlink -f "$l" 2>/dev/null)
        if [ "$T" = "$CANONICAL_FUNC" ]; then
            if ! rm "$l" 2>/dev/null; then
                echo "Error: Could not remove mass_storage link"
                exit 1
            fi
        fi
    fi
done

# Hand the controller back to Android's USB HAL.
setprop sys.usb.config mtp,adb 2>/dev/null || true
echo "Success"
