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

# Serialize against any other USB writer (including a lingering orphan from an
# earlier timed-out invocation). A live lock holder is never preempted.
usb_lock_acquire "turn_on" || {
    echo "Error: Another USB operation is still in progress"
    exit 1
}
trap 'usb_lock_release' EXIT
trap 'exit 1' INT TERM
HAL_MODE=$(usb_hal_mode) || { echo "Error: Could not verify USB state"; exit 1; }
HAL_BASE_KIND="charging"
case "${ISO_USB_BASE_KIND:-}" in
    ""|charging) HAL_BASE_KIND="charging" ;;
    mtp)
        hal_mtp_target_valid || { echo "Error: Could not verify USB state"; exit 1; }
        HAL_BASE_KIND="mtp" ;;
    no_adb)
        hal_mtp_target_valid || { echo "Error: Could not verify USB state"; exit 1; }
        HAL_BASE_KIND="no_adb" ;;
    *) echo "Error: Unsupported USB baseline (use charging mode with USB debugging enabled)"; exit 1 ;;
esac
if [ "$HAL_MODE" = "hal" ]; then
    usb_deadline_init "${ISO_USB_BUDGET_CS:-1000}" || exit 1
    if [ "$HAL_BASE_KIND" != "no_adb" ] && [ "$(getprop persist.sys.usb.config 2>/dev/null | tr -d '\r\n')" != "adb" ]; then
        echo "Error: Unsupported USB baseline (use charging mode with USB debugging enabled)"
        exit 1
    fi
    PV=$(getprop persist.vendor.usb.config 2>/dev/null | tr -d '\r\n')
    if [ -n "$PV" ] && [ "$PV" != "adb" ]; then
        echo "Error: Unsupported vendor USB composition override"
        exit 1
    fi
    VC=$(getprop vendor.usb.config 2>/dev/null | tr -d '\r\n')
    case "$VC" in
        ""|adb|mass_storage) ;;
        *)
            echo "Error: Unsupported vendor USB composition override"
            exit 1
            ;;
    esac
    RO_GDIR=$(hal_ro_gadget_dir || true)
    if [ "$HAL_BASE_KIND" = "mtp" ]; then
        # 严格临时 MTP 准入：MTP+ADB 物理拓扑、非锁屏、Framework=MTP applied、解锁偏好为 0、支持 resetprop -n。
        # 预检在预装任何介质之前完成，任何一项失败都是零 configfs 写入。
        gadget_locate readonly || exit 1
        if ! hal_silent_prop_supported || ! hal_mtp_baseline_supported; then
            echo "Error: Switch USB mode to charging in system settings before enabling sharing"
            exit 1
        fi
    elif [ "$HAL_BASE_KIND" = "no_adb" ]; then
        gadget_locate readonly || exit 1
        if ! hal_no_adb_baseline_supported || ! hal_all_luns_empty; then
            echo "Error: Switch USB mode to charging in system settings before enabling sharing"
            exit 1
        fi
    elif [ -n "$RO_GDIR" ]; then
        for RO_CFG in "$RO_GDIR"/configs/*; do
            [ -d "$RO_CFG" ] || continue
            for RO_L in "$RO_CFG"/*; do
                [ -L "$RO_L" ] || continue
                RO_T=$(readlink "$RO_L" 2>/dev/null || true)
                case "$RO_T" in
                    */functions/mtp.gs*|*/functions/ffs.mtp|*/functions/ptp.gs*|*/functions/ffs.ptp)
                        echo "Error: Switch USB mode to charging in system settings before enabling sharing"
                        exit 1
                        ;;
                esac
            done
        done
    fi
fi

# ---------- 组装 LUN ----------
gadget_locate || exit 1

# Match the same emulated-storage aliases as BackingPath before publishing or clearing a slot.
hal_backing_key() {
    case "$1" in
        /storage/emulated/0/*) printf '/0/%s' "${1#/storage/emulated/0/}" ;;
        /storage/self/primary/*) printf '/0/%s' "${1#/storage/self/primary/}" ;;
        /mnt/sdcard/*) printf '/0/%s' "${1#/mnt/sdcard/}" ;;
        /sdcard/*) printf '/0/%s' "${1#/sdcard/}" ;;
        *) printf '%s' "$1" ;;
    esac
}

hal_same_backing() {
    [ -n "$1" ] && { [ "$1" = "$2" ] || [ "$(hal_backing_key "$1")" = "$(hal_backing_key "$2")" ]; }
}

hal_luns_match_selection() {
    local IDX=0 TUPLE LD B EXPECTED A_RO A_CD WANT_RO WANT_CD T_RO T_CD
    for TUPLE in "$@"; do
        EXPECTED=$(printf '%s' "$TUPLE" | cut -f1)
        T_RO=$(printf '%s' "$TUPLE" | cut -f3)
        T_CD=$(printf '%s' "$TUPLE" | cut -f4)
        [ "$T_CD" = 1 ] && WANT_CD=1 || WANT_CD=0
        [ "$WANT_CD" = 0 ] && [ "$T_RO" = 0 ] && WANT_RO=0 || WANT_RO=1
        LD=$(lun_dir_for "$IDX")
        B=$(cat "$LD/file" 2>/dev/null) || return 1
        hal_same_backing "$B" "$EXPECTED" || return 1
        A_RO=$(cat "$LD/ro" 2>/dev/null) || return 1
        A_CD=$(cat "$LD/cdrom" 2>/dev/null) || return 1
        [ "$A_RO" = "$WANT_RO" ] && [ "$A_CD" = "$WANT_CD" ] || return 1
        IDX=$((IDX + 1))
    done
    [ "$IDX" -eq "$COUNT" ]
}

hal_has_override() {
    [ "$(getprop vendor.usb.config 2>/dev/null)" = "mass_storage" ]
}

hal_published_luns_read_only() {
    local D CURRENT
    for D in "$FUNC_PATH"/lun "$FUNC_PATH"/lun.*; do
        [ -d "$D" ] || continue
        CURRENT=$(cat "$D/file" 2>/dev/null) || return 1
        [ -n "$CURRENT" ] || continue
        [ "$WRITABLE_REQUESTED" = 0 ] && [ "$(cat "$D/ro" 2>/dev/null)" = 1 ] || return 1
    done
    return 0
}

# ---------- HAL 幂等：已在共享同一组镜像时不重复切换拓扑 ----------
if [ "$HAL_MODE" = "hal" ]; then
    if hal_has_override && gadget_is_bound && hal_links_ok 1; then
        IDEM_OK=1
        for lun_dir in "$FUNC_PATH"/lun "$FUNC_PATH"/lun.*; do
            [ -d "$lun_dir" ] || continue
            case "$lun_dir" in
                "$FUNC_PATH"/lun) LUN_INDEX=0 ;;
                *) LUN_INDEX=${lun_dir##*/lun.} ;;
            esac
            if [ "$LUN_INDEX" -ge "$COUNT" ] 2>/dev/null; then
                OLD_B=$(cat "$lun_dir/file" 2>/dev/null | tr -d '\r\n')
                [ -z "$OLD_B" ] || IDEM_OK=0
            fi
        done
        if [ "$IDEM_OK" = "1" ] && hal_luns_match_selection "$@" && hal_has_override && gadget_is_bound && hal_links_ok 1; then
            if [ "$(udc_state)" = "configured" ]; then
                echo "Success"
            else
                echo "Success:waiting-host"
            fi
            exit 0
        fi
        echo "Error: USB sharing is already active with different media"
        exit 1
    fi
    # 未完成的上次请求不属于本次；只允许从已核验的空闲基线预装。
    if [ "$HAL_BASE_KIND" = "mtp" ]; then
        if ! hal_mtp_topology_ok || ! hal_all_luns_empty; then
            echo "Error: Recover USB mode before enabling sharing"
            exit 1
        fi
    elif [ "$HAL_BASE_KIND" = "no_adb" ]; then
        if ! hal_no_adb_baseline_supported || ! hal_all_luns_empty; then
            echo "Error: Recover USB mode before enabling sharing"
            exit 1
        fi
    elif ! hal_charging_topology_ok; then
        echo "Error: Recover USB mode before enabling sharing"
        exit 1
    fi
fi

# 内核启用 ro.boot.ramdump=enable 时，init 会在 mtp 类配置下自动装载 ramdump 分区。
# 有 resetprop 时临时关闭该运行时规则（只改内存属性，重启后恢复原值）。
if [ "$(getprop ro.boot.ramdump 2>/dev/null)" = "enable" ] && command -v resetprop >/dev/null 2>&1; then
    resetprop ro.boot.ramdump disable 2>/dev/null || true
fi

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

# Slot numbers can be reused by another writer. Clear only our still-matching,
# unpublished backing. A read failure or another medium must leave that slot alone.
cleanup_installed_hal_luns() {
    local SLOT=0 TUPLE D CURRENT EXPECTED
    our_link_present && return 1
    for TUPLE in "$@"; do
        [ "$SLOT" -lt "$PREPARED" ] || break
        D=$(lun_dir_for "$SLOT")
        SLOT=$((SLOT + 1))
        CURRENT=$(cat "$D/file" 2>/dev/null) || continue
        if [ -n "$CURRENT" ]; then
            EXPECTED=$(printf '%s' "$TUPLE" | cut -f1)
            hal_same_backing "$CURRENT" "$EXPECTED" || continue
            echo "" > "$D/file" 2>/dev/null || continue
        fi
        echo 0 > "$D/cdrom" 2>/dev/null || true
        echo 0 > "$D/ro" 2>/dev/null || true
    done
}

fail_preinstall() {
    local MESSAGE=$1
    shift
    if [ "$HAL_MODE" = "hal" ]; then
        cleanup_installed_hal_luns "$@"
    else
        cleanup_all_luns "$MAX_DEVICES"
    fi
    gadget_dump_state
    echo "$MESSAGE"
    exit 1
}

# ---------- 绑定前预装：把选中的镜像写进 LUN ----------
INSTALLED=0
PREPARED=0
WRITABLE_REQUESTED=0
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
    if [ "$HAL_MODE" = "hal" ]; then
        if ! CURRENT=$(cat "$FILE_NODE" 2>/dev/null) || [ -n "$CURRENT" ]; then
            fail_preinstall "Error: A LUN still holds media (turn USB sharing off first)" "$@"
        fi
    else
        echo "" > "$FILE_NODE" 2>/dev/null || true
    fi
    echo 1 > "$LUN_DIR/removable" 2>/dev/null || true

    if [ "$T_CDROM" = "1" ]; then CDROM_VALUE=1; else CDROM_VALUE=0; fi
    if [ "$T_RO" = "0" ]; then RO_VALUE=0; else RO_VALUE=1; fi
    # CD-ROM 强制只读，与单项挂载保持一致。
    if [ "$CDROM_VALUE" = "1" ]; then RO_VALUE=1; fi

    # 注意：当前槽位在写 backing 之前先登记为本次拥有，保证写 backing 失败时也能清掉它的 flags。
    PREPARED=$((INSTALLED + 1))

    # ro/cdrom 决定主机把它当可写盘还是只读盘。写失败却继续绑定，会让用户
    # 以为得到一个可写 U 盘、实际却写不进去（或反过来）。失败立即终止。
    if ! echo "$RO_VALUE" > "$LUN_DIR/ro" 2>/dev/null; then
        fail_preinstall "Error: Could not set read-only flag on LUN $INSTALLED" "$@"
    fi
    if ! echo "$CDROM_VALUE" > "$LUN_DIR/cdrom" 2>/dev/null; then
        fail_preinstall "Error: Could not set cdrom flag on LUN $INSTALLED" "$@"
    fi
    # 写入成功不等于生效：回读实际值，与请求不一致就不绑定。
    ACTUAL_RO=$(cat "$LUN_DIR/ro" 2>/dev/null | tr -d '\r\n')
    ACTUAL_CDROM=$(cat "$LUN_DIR/cdrom" 2>/dev/null | tr -d '\r\n')
    if [ "$ACTUAL_RO" != "$RO_VALUE" ] || [ "$ACTUAL_CDROM" != "$CDROM_VALUE" ]; then
        fail_preinstall "Error: LUN $INSTALLED flags did not take effect" "$@"
    fi

    printf '%s' "$T_NAME" 2>/dev/null | cut -c1-16 > "$LUN_DIR/inquiry_string" 2>/dev/null || true

    if ! echo "$T_BACKING" > "$FILE_NODE" 2>/dev/null; then
        # 失败清理：只清本次已登记的槽位，绝不绑定半配置的设备。
        fail_preinstall "Error: Could not install $T_BACKING" "$@"
    fi
    [ "$RO_VALUE" = 0 ] && WRITABLE_REQUESTED=1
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
# HAL V2 identity and baseline are owned by HAL/UsbDeviceManager: no identity snapshot.
if [ "$HAL_MODE" != "hal" ]; then
    save_usb_state
fi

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
    HAL_ENABLE_END=$((USB_DEADLINE_END - 500))
    HAL_ROLLBACK_END=$((USB_DEADLINE_END - 20))

    # 预装期间外部可能新增任意槽位，必须复查全部实际存在的 LUN。
    for D in "$FUNC_PATH"/lun "$FUNC_PATH"/lun.*; do
        [ -d "$D" ] || continue
        case "$D" in "$FUNC_PATH"/lun) I=0 ;; *) I=${D##*/lun.} ;; esac
        [ "$I" -lt "$COUNT" ] 2>/dev/null && continue
        if ! B=$(cat "$D/file" 2>/dev/null) || [ -n "$B" ]; then
            fail_preinstall "Error: LUN $I still holds media (turn USB sharing off, then on)" "$@"
        fi
    done
    if ! hal_luns_match_selection "$@"; then
        fail_preinstall "Error: Could not verify USB state" "$@"
    fi
    if [ "$HAL_BASE_KIND" = "mtp" ]; then
        if ! hal_mtp_baseline_supported; then
            fail_preinstall "Error: USB mode changed during preparation; aborted without overriding" "$@"
        fi
    elif [ "$HAL_BASE_KIND" = "no_adb" ]; then
        if ! hal_no_adb_baseline_supported; then
            fail_preinstall "Error: USB mode changed during preparation; aborted without overriding" "$@"
        fi
    elif ! hal_persist_supported || ! hal_base_topology_ok; then
        fail_preinstall "Error: USB mode changed during preparation; aborted without overriding" "$@"
    fi
    # Keep 500cs for rollback and at least 150cs for the enable transition.
    LEFT=$(usb_deadline_left_cs) || fail_preinstall "Error: Monotonic clock unavailable" "$@"
    if [ "$LEFT" -le 650 ]; then
        fail_preinstall "Error: Not enough budget left to enable USB sharing safely" "$@"
    fi
    if [ "$HAL_BASE_KIND" = "mtp" ]; then
        # 1) 静默准备厂商组合（失败绝不派 svc，也不回退普通 setprop）。
        if ! hal_silent_vendor "$ISO_USB_ORIG_VENDOR" mass_storage; then
            fail_preinstall "Error: Could not set vendor USB composition" "$@"
        fi
        echo "[usb] phase=request source=silent_vendor target=mass_storage" >&2
        # 2) 单次有界 Framework 请求（切到充电 0 -> param_2=1 -> HAL 读 vendor=mass_storage）。
        SVC_LIMIT=$((LEFT - 550))
        [ "$SVC_LIMIT" -gt 250 ] && SVC_LIMIT=250
        hal_svc_usb_once "" "$SVC_LIMIT" || echo "[usb] phase=request svc_rc_nonzero_waiting_readback" >&2
    elif [ "$HAL_BASE_KIND" = "no_adb" ]; then
        # 仅在内存中临时写 persist.sys.usb.config=adb（不写持久存储、不改用户 USB 调试开关），
        # 让官方 usbd 按 param_2=1 路径读取 vendor.usb.config 拼出 mass_storage 组合。
        if ! hal_silent_persist_sys "$ISO_USB_ORIG_PERSIST" adb; then
            fail_preinstall "Error: Could not set vendor USB composition" "$@"
        fi
        if ! setprop vendor.usb.config mass_storage 2>/dev/null; then
            hal_silent_persist_sys adb "$ISO_USB_ORIG_PERSIST" || true
            fail_preinstall "Error: Could not set vendor USB composition" "$@"
        fi
        echo "[usb] phase=request source=silent_persist_vendor target=mass_storage" >&2
    elif ! setprop vendor.usb.config mass_storage 2>/dev/null; then
        fail_preinstall "Error: Could not set vendor USB composition" "$@"
    else
        echo "[usb] phase=request source=vendor target=mass_storage" >&2
    fi

    STABLE_END=-1
    while true; do
        NOW=$(usb_now_cs) || break
        [ "$NOW" -ge "$HAL_ENABLE_END" ] && break
        # 一旦观察到外部接管，不能因为之后又读到同值就认领新的组合。
        if ! hal_has_override; then
            echo "[usb] phase=rollback skipped=override_changed" >&2
            echo "Error: USB mode changed during preparation; aborted without overriding"
            exit 1
        fi
        if [ "$HAL_BASE_KIND" = "mtp" ]; then
            READY_NOW=0
            if gadget_is_bound && hal_links_ok 1 && hal_luns_match_selection "$@" && hal_fw_sharing_applied_ok; then
                READY_NOW=1
            fi
        else
            if gadget_is_bound && hal_links_ok 1 && hal_luns_match_selection "$@"; then
                READY_NOW=1
            else
                READY_NOW=0
            fi
        fi
        if [ "$READY_NOW" = "1" ]; then
            if [ "$STABLE_END" -lt 0 ]; then STABLE_END=$((NOW + 60)); fi
            if [ "$NOW" -ge "$STABLE_END" ]; then
                if [ "$(udc_state)" = "configured" ]; then
                    echo "Success"
                else
                    echo "Success:waiting-host"
                fi
                exit 0
            fi
            STEP=$((STABLE_END - NOW))
            [ "$STEP" -gt 20 ] && STEP=20
            LEFT_E=$((HAL_ENABLE_END - NOW))
            [ "$STEP" -gt "$LEFT_E" ] && STEP=$LEFT_E
            usb_sleep_cs "$STEP" || break
        else
            STABLE_END=-1
            LEFT_E=$((HAL_ENABLE_END - NOW))
            STEP=20
            [ "$STEP" -gt "$LEFT_E" ] && STEP=$LEFT_E
            usb_sleep_cs "$STEP" || break
        fi
    done

    echo "[usb] phase=rollback reason=enable_not_converged" >&2
    if [ "$HAL_BASE_KIND" = "mtp" ]; then
        # MTP 开启超时回滚：恢复原始基础厂商值并单次请求回 MTP。
        if gadget_is_bound && our_link_present && ! hal_published_luns_read_only; then
            echo "[usb] phase=rollback kept_media=writable_or_unknown" >&2
            echo "Error: A LUN still holds media (eject it before stopping)"
            exit 1
        fi
        if ! hal_mtp_recovery_allowed; then
            echo "[usb] phase=rollback skipped=mode_changed_or_unverified" >&2
        elif ! hal_silent_vendor mass_storage "$ISO_USB_ORIG_VENDOR"; then
            echo "[usb] phase=rollback failed=resetprop_silent" >&2
        else
            LEFT_RB=$(usb_deadline_left_cs) || LEFT_RB=0
            SVC_RB=$((LEFT_RB - 60))
            [ "$SVC_RB" -gt 200 ] && SVC_RB=200
            if [ "$SVC_RB" -ge 50 ]; then
                hal_svc_usb_once mtp "$SVC_RB" || true
            fi
            RB_STABLE=-1
            RB_TOPO_OK=0
            while true; do
                NOW=$(usb_now_cs) || break
                [ "$NOW" -ge "$HAL_ROLLBACK_END" ] && break
                if hal_mtp_topology_ok; then
                    [ "$RB_STABLE" -lt 0 ] && RB_STABLE=$((NOW + 20))
                    # 旧 MTP 链接可能一直没拆过，不能把旧拓扑当成本轮 Framework 回调。
                    if [ "$NOW" -ge "$RB_STABLE" ] && hal_mtp_baseline_supported; then
                        RB_TOPO_OK=1
                        break
                    fi
                else
                    RB_STABLE=-1
                fi
                STEP=20
                LEFT_R=$((HAL_ROLLBACK_END - NOW))
                [ "$STEP" -gt "$LEFT_R" ] && STEP=$LEFT_R
                [ "$STEP" -gt 0 ] && usb_sleep_cs "$STEP" || break
            done
            if [ "$RB_TOPO_OK" = "1" ] && ! our_link_present; then
                cleanup_installed_hal_luns "$@"
                if hal_mtp_restored_ok; then
                    echo "[usb] phase=rollback kind=mtp_clean" >&2
                else
                    echo "[usb] phase=rollback warn=mtp_topology_or_media_incomplete" >&2
                fi
            elif our_link_present; then
                echo "[usb] phase=rollback kept_media=link_still_present" >&2
            else
                echo "[usb] phase=rollback kept_media=mtp_topology_not_stable" >&2
            fi
        fi
        gadget_dump_state
        echo "Error: Could not enable USB sharing through vendor USB HAL"
        exit 1
    fi
    if [ "$HAL_BASE_KIND" = "no_adb" ]; then
        # 无 ADB 开启超时回滚：内存 persist 恢复原值 + 厂商属性恢复开启前原值，回到原拓扑后再清本次介质。
        if gadget_is_bound && our_link_present && ! hal_published_luns_read_only; then
            echo "[usb] phase=rollback kept_media=writable_or_unknown" >&2
            echo "Error: A LUN still holds media (eject it before stopping)"
            exit 1
        fi
        CUR_V=$(getprop vendor.usb.config 2>/dev/null || true)
        case "$CUR_V" in ""|adb|mass_storage) ;; *) CUR_V="foreign" ;; esac
        if [ "$CUR_V" = "foreign" ] || ! hal_silent_persist_sys adb "$ISO_USB_ORIG_PERSIST"; then
            echo "[usb] phase=rollback skipped=persist_or_vendor_changed" >&2
        elif ! setprop vendor.usb.config "$ISO_USB_ORIG_VENDOR" 2>/dev/null; then
            echo "[usb] phase=rollback failed=setprop_restore" >&2
        else
            RB_STABLE=-1
            RB_TOPO_OK=0
            while true; do
                NOW=$(usb_now_cs) || break
                [ "$NOW" -ge "$HAL_ROLLBACK_END" ] && break
                if hal_no_adb_topology_ok; then
                    [ "$RB_STABLE" -lt 0 ] && RB_STABLE=$((NOW + 20))
                    if [ "$NOW" -ge "$RB_STABLE" ]; then RB_TOPO_OK=1; break; fi
                else
                    RB_STABLE=-1
                fi
                STEP=20
                LEFT_R=$((HAL_ROLLBACK_END - NOW))
                [ "$STEP" -gt "$LEFT_R" ] && STEP=$LEFT_R
                [ "$STEP" -gt 0 ] && usb_sleep_cs "$STEP" || break
            done
            if [ "$RB_TOPO_OK" = "1" ] && ! our_link_present; then
                cleanup_installed_hal_luns "$@"
                hal_no_adb_restored_ok && echo "[usb] phase=rollback kind=no_adb_clean" >&2
            fi
        fi
        gadget_dump_state
        echo "Error: Could not enable USB sharing through vendor USB HAL"
        exit 1
    fi
    # 已经发布过的可写盘不能仅凭当前 ro=1 就自动断开。
    if gadget_is_bound && our_link_present && ! hal_published_luns_read_only; then
        echo "[usb] phase=rollback kept_media=writable_or_unknown" >&2
        echo "Error: A LUN still holds media (eject it before stopping)"
        exit 1
    fi
    # Revoke only the composition we submitted, never a newer external mode.
    if ! hal_persist_supported || ! hal_links_ok recover || ! hal_has_override; then
        echo "[usb] phase=rollback skipped=mode_changed_or_unverified" >&2
    elif ! setprop vendor.usb.config '' 2>/dev/null; then
        echo "[usb] phase=rollback failed=setprop_clear" >&2
    else
        # Phase 1: wait for physical charging topology WITHOUT requiring LUNs empty yet
        # (our preinstalled media are still in LUNs at this point; kernel does not clear backing).
        RB_STABLE=-1
        RB_TOPO_OK=0
        while true; do
            NOW=$(usb_now_cs) || break
            [ "$NOW" -ge "$HAL_ROLLBACK_END" ] && break
            if hal_base_topology_ok; then
                [ "$RB_STABLE" -lt 0 ] && RB_STABLE=$((NOW + 20))
                if [ "$NOW" -ge "$RB_STABLE" ]; then RB_TOPO_OK=1; break; fi
            else
                RB_STABLE=-1
            fi
            STEP=20
            LEFT_R=$((HAL_ROLLBACK_END - NOW))
            [ "$STEP" -gt "$LEFT_R" ] && STEP=$LEFT_R
            usb_sleep_cs "$STEP" || break
        done
        # Phase 2: clear ONLY slots this run installed once physical charging topology is back
        # and mass_storage link is released; Phase 3: verify full hal_charging_topology_ok.
        if [ "$RB_TOPO_OK" = "1" ] && ! our_link_present; then
            cleanup_installed_hal_luns "$@"
            if hal_charging_topology_ok; then
                echo "[usb] phase=rollback kind=clean" >&2
            else
                echo "[usb] phase=rollback warn=topology_or_media_incomplete" >&2
            fi
        elif our_link_present; then
            echo "[usb] phase=rollback kept_media=link_still_present" >&2
        else
            echo "[usb] phase=rollback kept_media=base_topology_not_stable" >&2
        fi
    fi

    gadget_dump_state
    echo "Error: Could not enable USB sharing through vendor USB HAL"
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
    restore_legacy_usb_mode || true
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
