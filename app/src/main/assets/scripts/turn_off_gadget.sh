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

# 清掉共享时写入的自定义 inquiry_string，避免下次共享或切回 MTP 时沿用旧型号缓存。
for ld in "$FUNC_PATH"/lun "$FUNC_PATH"/lun.*; do
    [ -d "$ld" ] || continue
    echo "" > "$ld/inquiry_string" 2>/dev/null || true
done

# 清理 init 属性规则管理的 f1..f9 槽位（部分 init 的 mtp,adb 规则只 symlink 不先 rm，旧链接占位会导致失败）。
for l in "$CONFIG_PATH"/*; do
    [ -L "$l" ] || continue
    case "$(basename "$l")" in
        f[1-9]) rm -f "$l" 2>/dev/null || true ;;
    esac
done

# 恢复开启前用户所处的 USB 模式（如 mtp,adb / ptp,adb / adb），ro.boot.ramdump 已在开启时设为 disable。
# 若原值缺失或为 none（停用 adbd 的模式），退回通用 mtp,adb 让 init 规则接管链接。
PREV_CFG=$(saved_usb_config | tr -d '\r\n')
case "$PREV_CFG" in
    ""|none|*mass_storage*) PREV_CFG=mtp,adb ;;
esac
CUR_CFG=$(getprop sys.usb.config 2>/dev/null | tr -d '\r\n')
if [ "$CUR_CFG" != "$PREV_CFG" ]; then
    setprop sys.usb.config "$PREV_CFG" 2>/dev/null || true
else
    setprop sys.usb.config adb 2>/dev/null || true
    sleep 0.2 2>/dev/null || sleep 1
    setprop sys.usb.config "$PREV_CFG" 2>/dev/null || true
fi
sleep 0.3 2>/dev/null || sleep 1

# 若 ROM 没有处理目标配置的属性规则（链接未恢复，或仍残留本 mass_storage 链接），
# 清理本 mass_storage 链接并回退到快照恢复链接与手动绑定。
HAS_MS_LINK=0
for l in "$CONFIG_PATH"/*; do
    [ -L "$l" ] || continue
    T=$(readlink "$l" 2>/dev/null || true)
    case "$T" in
        */functions/"$FUNC_BASENAME") HAS_MS_LINK=1; rm -f "$l" 2>/dev/null || true ;;
    esac
done

HAS_ANY_LINK=0
for l in "$CONFIG_PATH"/*; do [ -L "$l" ] && HAS_ANY_LINK=1; done
if [ "$HAS_MS_LINK" -eq 1 ] || [ "$HAS_ANY_LINK" -eq 0 ]; then
    echo "" > "$UDC_FILE" 2>/dev/null || true
    restore_usb_state
    if gadget_is_unbound; then
        bind_gadget || true
    fi
fi
echo "Success"
