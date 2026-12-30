#!/system/bin/sh
# 配置 gadget、在**绑定前**预装选中的镜像，然后只绑定一次。
#
# 为什么要在绑定前装：先绑空 LUN 再逐个写介质，主机会先枚举出一个「空驱动器」，
# 随后介质逐个出现，导致盘符跳动、可能弹出「请插入磁盘」。一次性装好再绑定，
# 主机首次枚举就得到完整设备。
#
# 参数（固定元组）：
#   $1            maxDevices
#   $2 $3 $4      manufacturer / product / serial（空 = 用 Android 默认）
#   $5            count（镜像数量，0 表示只开启不装介质）
#   $6..          每个镜像一个元组，字段用 TAB 分隔：backing<TAB>name<TAB>ro<TAB>cdrom
#
# 全部前置验证在任何 configfs 写入之前完成。

MAX_DEVICES=$1
case "$MAX_DEVICES" in
    ''|*[!0-9]*) MAX_DEVICES=1 ;;
esac
if [ "$MAX_DEVICES" -lt 1 ]; then MAX_DEVICES=1; fi

USB_MANUFACTURER=$2
USB_PRODUCT=$3
USB_SERIAL=$4

COUNT=$5
case "$COUNT" in
    ''|*[!0-9]*) COUNT=0 ;;
esac
shift 5

if [ "$COUNT" -gt "$MAX_DEVICES" ]; then
    echo "Error: Selection exceeds LUN limit ($MAX_DEVICES)"
    exit 1
fi

# ---------- 前置验证：全部镜像先检查一遍，任何一条不合法都不碰 configfs ----------
VALIDATED=0
for tuple in "$@"; do
    VALIDATED=$((VALIDATED + 1))
    [ "$VALIDATED" -gt "$COUNT" ] && break

    T_BACKING=$(printf '%s' "$tuple" | cut -f1)
    T_NAME=$(printf '%s' "$tuple" | cut -f2)
    T_RO=$(printf '%s' "$tuple" | cut -f3)
    T_CDROM=$(printf '%s' "$tuple" | cut -f4)

    if [ -z "$T_BACKING" ]; then
        echo "Error: Missing backing path in selection"
        exit 1
    fi
    if [ ! -f "$T_BACKING" ] && [ ! -b "$T_BACKING" ]; then
        echo "Error: Backing file not found: $T_BACKING"
        exit 1
    fi
    case "$T_RO" in
        ''|0|1) ;;
        *) echo "Error: Invalid read-only flag in selection"; exit 1 ;;
    esac
    case "$T_CDROM" in
        ''|0|1) ;;
        *) echo "Error: Invalid cdrom flag in selection"; exit 1 ;;
    esac
done
if [ "$VALIDATED" -ne "$COUNT" ]; then
    echo "Error: Selection argument count mismatch"
    exit 1
fi

# ---------- 组装 LUN ----------
gadget_locate || exit 1

# 内核启用 ro.boot.ramdump=enable 时，init 会在 mtp 类配置下自动装载 ramdump 分区。
# 有 resetprop 时临时关闭该运行时规则（只改内存属性，重启后恢复原值）。
if [ "$(getprop ro.boot.ramdump 2>/dev/null)" = "enable" ] && command -v resetprop >/dev/null 2>&1; then
    resetprop ro.boot.ramdump disable 2>/dev/null || true
fi

HAL_MODE=$(usb_hal_mode)

# Pre-create empty LUNs before bind to avoid EBUSY on stock kernels
if ! gadget_ensure_function; then
    gadget_dump_state
    echo "Error: Could not set up mass_storage (toggle off and retry)"
    exit 1
fi
i=0
while [ $i -lt "$MAX_DEVICES" ]; do
    LUN_DIR=$(lun_dir_for "$i")
    mkdir -p "$LUN_DIR" 2>/dev/null || true
    echo 1 > "$LUN_DIR/removable" 2>/dev/null || true
    i=$((i + 1))
done

# ---------- 绑定前拒绝任何非本次选中的旧介质 ----------
#
# 只重写本次要用的槽位是不够的：异常残留的 lun.1（甚至超出 MAX_DEVICES 的
# 更高编号）会随整个 function 一起重新发布给主机，用户会看到一个从未选择过的
# 镜像被共享出去。发现旧占用就先拒绝启动，让用户明确地关闭共享再重开。
# 扫描全部现存 lun*，不只是 0..MAX_DEVICES-1。
for lun_dir in "$FUNC_PATH"/lun "$FUNC_PATH"/lun.*; do
    [ -d "$lun_dir" ] || continue
    case "$lun_dir" in
        "$FUNC_PATH"/lun) LUN_INDEX=0 ;;
        *) LUN_INDEX=${lun_dir##*/lun.} ;;
    esac
    # 本次会覆写的槽位由下面的预装逻辑接管，不需要在这里拒绝。
    if [ "$LUN_INDEX" -lt "$COUNT" ] 2>/dev/null; then
        continue
    fi
    OLD_BACKING=$(cat "$lun_dir/file" 2>/dev/null)
    OLD_BACKING=$(printf '%s' "$OLD_BACKING" | tr -d '\r\n')
    if [ -n "$OLD_BACKING" ]; then
        gadget_dump_state
        echo "Error: LUN $LUN_INDEX still holds media (turn USB sharing off, then on)"
        exit 1
    fi
done

# ---------- 绑定前预装：把选中的镜像写进 LUN ----------
INSTALLED=0
for tuple in "$@"; do
    [ "$INSTALLED" -ge "$COUNT" ] && break

    T_BACKING=$(printf '%s' "$tuple" | cut -f1)
    T_NAME=$(printf '%s' "$tuple" | cut -f2)
    T_RO=$(printf '%s' "$tuple" | cut -f3)
    T_CDROM=$(printf '%s' "$tuple" | cut -f4)

    LUN_DIR=$(lun_dir_for "$INSTALLED")
    mkdir -p "$LUN_DIR" 2>/dev/null || true
    FILE_NODE="$LUN_DIR/file"

    # 空 LUN 上先定 flags，再写 backing（与 mount_item.sh 同一顺序与理由）。
    echo "" > "$FILE_NODE" 2>/dev/null || true
    echo 1 > "$LUN_DIR/removable" 2>/dev/null || true

    if [ "$T_CDROM" = "1" ]; then CDROM_VALUE=1; else CDROM_VALUE=0; fi
    if [ "$T_RO" = "0" ]; then RO_VALUE=0; else RO_VALUE=1; fi
    # CD-ROM 强制只读，与单项挂载保持一致。
    if [ "$CDROM_VALUE" = "1" ]; then RO_VALUE=1; fi

    # ro/cdrom 决定主机把它当可写盘还是只读盘。写失败却继续绑定，会让用户
    # 以为得到一个可写 U 盘、实际却写不进去（或反过来）。失败立即终止。
    if ! echo "$RO_VALUE" > "$LUN_DIR/ro" 2>/dev/null; then
        cleanup_all_luns "$MAX_DEVICES"
        gadget_dump_state
        echo "Error: Could not set read-only flag on LUN $INSTALLED"
        exit 1
    fi
    if ! echo "$CDROM_VALUE" > "$LUN_DIR/cdrom" 2>/dev/null; then
        cleanup_all_luns "$MAX_DEVICES"
        gadget_dump_state
        echo "Error: Could not set cdrom flag on LUN $INSTALLED"
        exit 1
    fi
    # 写入成功不等于生效：回读实际值，与请求不一致就不绑定。
    ACTUAL_RO=$(cat "$LUN_DIR/ro" 2>/dev/null | tr -d '\r\n')
    ACTUAL_CDROM=$(cat "$LUN_DIR/cdrom" 2>/dev/null | tr -d '\r\n')
    if [ "$ACTUAL_RO" != "$RO_VALUE" ] || [ "$ACTUAL_CDROM" != "$CDROM_VALUE" ]; then
        cleanup_all_luns "$MAX_DEVICES"
        gadget_dump_state
        echo "Error: LUN $INSTALLED flags did not take effect"
        exit 1
    fi

    printf '%s' "$T_NAME" 2>/dev/null | cut -c1-16 > "$LUN_DIR/inquiry_string" 2>/dev/null || true

    if ! echo "$T_BACKING" > "$FILE_NODE" 2>/dev/null; then
        # 失败清理：清空所有 LUN，绝不绑定半配置的设备。
        cleanup_all_luns "$MAX_DEVICES"
        gadget_dump_state
        echo "Error: Could not install $T_BACKING"
        exit 1
    fi
    INSTALLED=$((INSTALLED + 1))
done

# Drop stale LUNs beyond the new limit; only empty ones are removed and the bare lun dir is never touched.
i=$MAX_DEVICES
while [ $i -le 31 ]; do
    STALE_DIR="$FUNC_PATH/lun.$i"
    if [ -d "$STALE_DIR" ]; then
        CONTENT=$(cat "$STALE_DIR/file" 2>/dev/null | tr -d '[:space:]')
        if [ -z "$CONTENT" ]; then
            rmdir "$STALE_DIR" 2>/dev/null || true
        fi
    fi
    i=$((i + 1))
done

# Pre-install LUN media and flags first; until this point no links, strings or topology
# have been touched, so a validation/write failure exits cleanly without rollback.
save_usb_state

if [ "$HAL_MODE" != "hal" ]; then
    clear_managed_ms_links
    rm -f "$CONFIG_PATH/f100" 2>/dev/null || true

    # USB identity: blank fields fall back to Android ro.product.* / ro.serialno defaults.
    if [ -n "$USB_MANUFACTURER" ]; then
        ID_MANUFACTURER=$USB_MANUFACTURER
    else
        ID_MANUFACTURER=$(getprop ro.product.manufacturer 2>/dev/null)
        [ -z "$ID_MANUFACTURER" ] && ID_MANUFACTURER=$(getprop ro.product.brand 2>/dev/null)
    fi
    if [ -n "$USB_PRODUCT" ]; then
        ID_PRODUCT=$USB_PRODUCT
    else
        ID_PRODUCT=$(getprop ro.product.model 2>/dev/null)
        [ -z "$ID_PRODUCT" ] && ID_PRODUCT=$(getprop ro.product.device 2>/dev/null)
    fi
    if [ -n "$USB_SERIAL" ]; then
        ID_SERIAL=$USB_SERIAL
    else
        ID_SERIAL=$(getprop ro.serialno 2>/dev/null)
        [ -z "$ID_SERIAL" ] && ID_SERIAL=$(getprop ro.boot.serialno 2>/dev/null)
    fi
    mkdir -p "$G_DIR/strings/0x409" 2>/dev/null || true
    if [ -n "$ID_MANUFACTURER" ]; then
        printf '%s' "$ID_MANUFACTURER" | cut -c1-64 > "$G_DIR/strings/0x409/manufacturer" 2>/dev/null || true
    fi
    if [ -n "$ID_PRODUCT" ]; then
        printf '%s' "$ID_PRODUCT" | cut -c1-64 > "$G_DIR/strings/0x409/product" 2>/dev/null || true
    fi
    if [ -n "$ID_SERIAL" ]; then
        printf '%s' "$ID_SERIAL" | cut -c1-64 > "$G_DIR/strings/0x409/serialnumber" 2>/dev/null || true
    fi
fi

# Switch topology according to who manages USB on this ROM.
if [ "$HAL_MODE" = "hal" ]; then
    # USB Gadget HAL V2 (sys.usb.configfs=2): setting vendor.usb.config=mass_storage triggers
    # init's usbd service to compose mass_storage+ADB through the USB Gadget HAL in one switch.
    # Fall back to an official no-arg svc request (resolved to ADB by getChargingFunctions)
    # only if usbd does not apply it in time, avoiding double USB re-enumeration.
    hal_request_sharing() {
        if [ "$(getprop vendor.usb.config 2>/dev/null | tr -d '\r\n')" = "mass_storage" ]; then
            setprop vendor.usb.config '' 2>/dev/null || true
            sleep 0.5 2>/dev/null || sleep 1
        fi
        setprop vendor.usb.config mass_storage 2>/dev/null || true
        TENTHS=20
        while [ "$TENTHS" -gt 0 ]; do
            hal_sharing_ok && return 0
            sleep 0.2 2>/dev/null || sleep 1
            TENTHS=$((TENTHS - 1))
        done
        hal_svc_usb "" || true
    }
    hal_sharing_ok() {
        gadget_is_bound && our_link_present
    }

    hal_request_sharing
    TENTHS=60
    while [ "$TENTHS" -gt 0 ]; do
        hal_sharing_ok && break
        sleep 0.2 2>/dev/null || sleep 1
        TENTHS=$((TENTHS - 1))
    done
    if ! hal_sharing_ok; then
        sleep 1 2>/dev/null || true
        hal_request_sharing
        TENTHS=40
        while [ "$TENTHS" -gt 0 ]; do
            hal_sharing_ok && break
            sleep 0.2 2>/dev/null || sleep 1
            TENTHS=$((TENTHS - 1))
        done
    fi

    await_live_gadget 10
    RC=$?
    if [ "$RC" -eq 0 ] || [ "$RC" -eq 2 ]; then
        if hal_sharing_ok; then
            if [ "$RC" -eq 2 ]; then
                echo "Success:waiting-host"
            else
                echo "Success"
            fi
            exit 0
        fi
    fi

    gadget_dump_state
    cleanup_all_luns "$MAX_DEVICES"
    # Restore user's previous base mode since enable failed.
    restore_user_usb_mode || true
    echo "Error: Could not enable USB sharing through system USB service"
    exit 1
fi

# Legacy mode (sys.usb.configfs=1). UsbDeviceManager restores its last mCurrentFunctions
# whenever USB disconnects (AOSP UsbHandlerLegacy MSG_UPDATE_STATE -> setEnabledFunctions).
# If it is holding MTP/PTP, rewriting sys.usb.config or unbinding UDC triggers that restore
# and overwrites mass_storage. Align UsbDeviceManager to the charging baseline first via the
# official service, then compose f1=ADB + f2=mass_storage atomically while unbound.
PRE_BASE=$(saved_hal_base_mode)
charging_prop_settled() {
    local C
    C=$(getprop sys.usb.config 2>/dev/null | tr -d '\r\n')
    case "$C" in mtp|mtp,*|ptp|ptp,*|""|none) return 1 ;; esac
    [ "$(getprop sys.usb.ffs.ready 2>/dev/null | tr -d '\r\n')" = "1" ]
}

if [ "$PRE_BASE" != "charging" ] || ! charging_prop_settled; then
    hal_svc_usb ""
    TENTHS=60
    while [ "$TENTHS" -gt 0 ]; do
        if charging_prop_settled; then
            # Allow pending init property triggers from the adbd restart to finish.
            sleep 1.5 2>/dev/null || sleep 1
            charging_prop_settled && break
        fi
        sleep 0.2 2>/dev/null || sleep 1
        TENTHS=$((TENTHS - 1))
    done
fi

manual_relink() {
    echo "" > "$UDC_FILE" 2>/dev/null || true
    poll_until_success 15 gadget_is_unbound || return 1
    for l in "$CONFIG_PATH"/*; do
        [ -L "$l" ] && rm -f "$l" 2>/dev/null || true
    done
    for adb_func in "$G_DIR/functions/ffs.adb" "$G_DIR/functions/adb"; do
        if [ -d "$adb_func" ]; then
            ln -s "$adb_func" "$CONFIG_PATH/f1" 2>/dev/null || return 1
            break
        fi
    done
    ln -s "$FUNC_PATH" "$CONFIG_PATH/f2" 2>/dev/null || return 1
    our_link_present || return 1
    apply_sharing_usb_ids
    B=0
    while [ "$B" -lt 2 ]; do
        if bind_gadget; then
            # Hold briefly to confirm no queued init rule removes the mass_storage link.
            if poll_until_success 15 legacy_link_stable; then
                sleep 1.5 2>/dev/null || sleep 1
                legacy_link_stable && return 0
            fi
        fi
        B=$((B + 1))
        echo "" > "$UDC_FILE" 2>/dev/null || true
        sleep 0.2 2>/dev/null || sleep 1
    done
    return 1
}

legacy_link_stable() {
    gadget_is_bound && our_link_present
}

ATTEMPT=0
LEGACY_OK=0
while [ "$ATTEMPT" -lt 2 ]; do
    ATTEMPT=$((ATTEMPT + 1))
    if manual_relink && poll_until_success 15 legacy_link_stable; then
        LEGACY_OK=1
        break
    fi
    sleep 0.3 2>/dev/null || sleep 1
done

if [ "$LEGACY_OK" != "1" ]; then
    # Roll back to the user's pre-sharing baseline so no empty mass_storage link or
    # custom string descriptor is left behind without a UI recovery entry point.
    cleanup_all_luns "$MAX_DEVICES"
    clear_managed_ms_links
    restore_user_usb_mode || true
    gadget_dump_state
    echo "Error: Could not enable USB sharing on legacy USB stack"
    exit 1
fi

# Wait briefly for host configuration; an unplugged cable must not block the toggle.
await_live_gadget 10
RC=$?
if [ "$RC" -eq 0 ]; then
    echo "Success"
elif [ "$RC" -eq 2 ]; then
    echo "Success:waiting-host"
else
    gadget_dump_state
    echo "Error: Bind did not stick (unplug cable, enable, replug)"
    exit 1
fi
exit 0
