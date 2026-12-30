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

# 清掉共享时写入的自定义 inquiry_string。
for ld in "$FUNC_PATH"/lun "$FUNC_PATH"/lun.*; do
    [ -d "$ld" ] || continue
    echo "" > "$ld/inquiry_string" 2>/dev/null || true
done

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

clear_ms_links() {
    for l in "$CONFIG_PATH"/*; do
        [ -L "$l" ] || continue
        T=$(readlink "$l" 2>/dev/null || true)
        case "$T" in
            */functions/"$FUNC_BASENAME") rm -f "$l" 2>/dev/null || true ;;
        esac
    done
}

# 回写开启前保存的 VID/PID/os_desc 与字符串描述符（不动链接，不删快照）。
restore_saved_descriptors() {
    BF=$(usb_state_backup_file 2>/dev/null || true)
    [ -n "$BF" ] && [ -f "$BF" ] || return 0
    while IFS="$(printf '\t')" read -r KIND A B; do
        case "$KIND" in
            VID) case "$A" in 0x*) echo "$A" > "$G_DIR/idVendor" 2>/dev/null || true ;; esac ;;
            PID) case "$A" in 0x*) echo "$A" > "$G_DIR/idProduct" 2>/dev/null || true ;; esac ;;
            OSDESC) case "$A" in 0|1) echo "$A" > "$G_DIR/os_desc/use" 2>/dev/null || true ;; esac ;;
            STR)
                case "$A" in manufacturer|product|serialnumber) printf '%s' "$B" > "$G_DIR/strings/0x409/$A" 2>/dev/null || true ;; esac
                ;;
        esac
    done < "$BF"
}

clear_ms_links
restore_saved_descriptors

HAS_ANY_LINK=0
for l in "$CONFIG_PATH"/*; do [ -L "$l" ] && HAS_ANY_LINK=1; done
if [ "$HAS_ANY_LINK" -eq 0 ]; then
    echo "" > "$UDC_FILE" 2>/dev/null || true
    poll_until_success 10 udc_is_free || true
    restore_usb_state
    restore_saved_descriptors
    clear_ms_links
    if gadget_is_unbound; then
        bind_gadget || true
    fi
fi

link_to_non_ms_present() {
    WANT=$1
    for l in "$CONFIG_PATH"/*; do
        [ -L "$l" ] || continue
        T=$(readlink "$l" 2>/dev/null || true)
        case "$T" in */functions/"$FUNC_BASENAME") continue ;; esac
        case "$T" in
            */functions/"$WANT") return 0 ;;
        esac
    done
    return 1
}

has_adb_link() {
    [ -d "$G_DIR/functions/ffs.adb" ] || return 0
    link_to_non_ms_present "ffs.adb"
}

has_main_link_for_prev_cfg() {
    case "$PREV_CFG" in
        mtp,adb)
            if [ -d "$G_DIR/functions/mtp.gs0" ]; then
                link_to_non_ms_present mtp.gs0
            elif [ -d "$G_DIR/functions/ffs.mtp" ]; then
                link_to_non_ms_present ffs.mtp
            else
                return 0
            fi
            ;;
        ptp,adb)
            if [ -d "$G_DIR/functions/ptp.gs1" ]; then
                link_to_non_ms_present ptp.gs1
            elif [ -d "$G_DIR/functions/ffs.ptp" ]; then
                link_to_non_ms_present ffs.ptp
            else
                return 0
            fi
            ;;
        *) return 0 ;;
    esac
}

restore_ok() {
    for l in "$CONFIG_PATH"/*; do
        [ -L "$l" ] || continue
        T=$(readlink "$l" 2>/dev/null || true)
        case "$T" in */functions/"$FUNC_BASENAME") return 1 ;; esac
    done
    gadget_is_bound || return 1
    HAS_OTHER_FUNC=0
    for fd in "$G_DIR"/functions/*; do
        [ -d "$fd" ] || continue
        case "$(basename "$fd")" in "$FUNC_BASENAME") continue ;; esac
        HAS_OTHER_FUNC=1
        break
    done
    if [ "$HAS_ANY_LINK" -eq 0 ] && [ "$HAS_OTHER_FUNC" -eq 0 ]; then
        return 0
    fi
    if [ -d "$G_DIR/functions/ffs.adb" ]; then
        has_adb_link || return 1
    fi
    has_main_link_for_prev_cfg || return 1
    return 0
}

if ! restore_ok; then
    echo "" > "$UDC_FILE" 2>/dev/null || true
    poll_until_success 10 udc_is_free || true

    IDX=1
    while [ "$IDX" -le 9 ]; do
        [ -L "$CONFIG_PATH/f$IDX" ] && rm -f "$CONFIG_PATH/f$IDX" 2>/dev/null || true
        IDX=$((IDX + 1))
    done

    IDX=1
    case "$PREV_CFG" in
        mtp,adb)
            for MF in mtp.gs0 ffs.mtp; do
                if [ -d "$G_DIR/functions/$MF" ]; then
                    ln -s "$G_DIR/functions/$MF" "$CONFIG_PATH/f$IDX" 2>/dev/null || true
                    IDX=$((IDX + 1))
                    break
                fi
            done
            [ -d "$G_DIR/functions/ffs.adb" ] && ln -s "$G_DIR/functions/ffs.adb" "$CONFIG_PATH/f$IDX" 2>/dev/null || true
            ;;
        ptp,adb)
            for PF in ptp.gs1 ffs.ptp; do
                if [ -d "$G_DIR/functions/$PF" ]; then
                    ln -s "$G_DIR/functions/$PF" "$CONFIG_PATH/f$IDX" 2>/dev/null || true
                    IDX=$((IDX + 1))
                    break
                fi
            done
            [ -d "$G_DIR/functions/ffs.adb" ] && ln -s "$G_DIR/functions/ffs.adb" "$CONFIG_PATH/f$IDX" 2>/dev/null || true
            ;;
        adb) [ -d "$G_DIR/functions/ffs.adb" ] && ln -s "$G_DIR/functions/ffs.adb" "$CONFIG_PATH/f$IDX" 2>/dev/null || true ;;
        mtp)
            for MF in mtp.gs0 ffs.mtp; do
                if [ -d "$G_DIR/functions/$MF" ]; then
                    ln -s "$G_DIR/functions/$MF" "$CONFIG_PATH/f$IDX" 2>/dev/null || true
                    break
                fi
            done
            ;;
        ptp)
            for PF in ptp.gs1 ffs.ptp; do
                if [ -d "$G_DIR/functions/$PF" ]; then
                    ln -s "$G_DIR/functions/$PF" "$CONFIG_PATH/f$IDX" 2>/dev/null || true
                    break
                fi
            done
            ;;
    esac

    setprop sys.usb.config "$PREV_CFG" 2>/dev/null || true
    restore_saved_descriptors
    if gadget_is_unbound; then
        bind_gadget || true
    fi
fi

rm -f "$(usb_state_backup_file 2>/dev/null || true)" 2>/dev/null || true

if ! restore_ok; then
    gadget_dump_state
    echo "Error: USB config did not restore cleanly"
    exit 1
fi
echo "Success"
