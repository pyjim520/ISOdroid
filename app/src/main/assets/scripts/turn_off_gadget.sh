#!/system/bin/sh
# Restore Android USB mode after disabling mass_storage.

gadget_locate || exit 1

FUNC_BASENAME=$(basename "$FUNC_PATH")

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

quiesce_usb_hal
unbind_gadget

# Remove links pointing to this mass_storage function; restore_usb_state recreates the
# pre-sharing link set that did not point at this mass_storage function.
for l in "$CONFIG_PATH"/*; do
    [ -L "$l" ] || continue
    T=$(readlink "$l" 2>/dev/null || true)
    case "$T" in
        */functions/"$FUNC_BASENAME") rm -f "$l" 2>/dev/null || true ;;
    esac
done

# 清掉共享时写入的自定义 inquiry_string，避免下次共享或切回 MTP 时沿用旧型号缓存。
for ld in "$FUNC_PATH"/lun "$FUNC_PATH"/lun.*; do
    [ -d "$ld" ] || continue
    echo "" > "$ld/inquiry_string" 2>/dev/null || true
done

# 在 USB HAL 仍处于停止状态时恢复开启前的链接与 VID/PID，并完成一次绑定，
# 保证主机端读到的是最终链接组合（避免 HAL 启动后再改已绑定 gadget 的链接）。
restore_usb_state
resume_usb_hal

if gadget_is_unbound; then
    bind_gadget || true
fi
echo "Success"
