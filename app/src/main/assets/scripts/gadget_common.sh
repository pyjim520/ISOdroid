#!/system/bin/sh
# Shared helpers for ISOdroid USB gadget scripts.
# This file is prepended by RootManager before every script, so do NOT
# execute it directly.
#
# Hard-won rules:
# - SINGLE bind/unbind each, NEVER unbounded retry loops: hammering UDC writes
#   races the HAL and panics the kernel (use-after-free in android_work -> reboot).
#   A single bounded relink fallback is used when native init rules do not apply.
# - Operate INSIDE Android's g1: creating a g2 gadget fails with ENOMEM
#   while g1 holds the controller, and the HAL anchors ADB there anyway.
# - Protocol status is parsed from the LAST non-empty stdout line; RootManager
#   captures stdout and stderr separately, and stderr is diagnostics only.

# Detect who owns USB topology configuration on this device:
#   "hal"    -> sys.usb.configfs=2 (USB Gadget HAL V2 manages links and VID/PID)
#   "legacy" -> otherwise (init property rules in init.usb.configfs.rc)
usb_hal_mode() {
    local MODE
    MODE=$(getprop sys.usb.configfs 2>/dev/null) || return 1
    case "$MODE" in
        2) echo "hal" ;;
        *) echo "legacy" ;;
    esac
}

# Detect the user's non-mass_storage function baseline. Prefer live non-mass_storage symlinks
# (the topology currently applied to the gadget); fall back to sys.usb.config when no mtp/ptp
# symlink is present.
detect_base_function_mode() {
    local CFG l L OUT
    OUT=""
    for l in "$CONFIG_PATH"/*; do
        [ -L "$l" ] || continue
        L=$(readlink "$l" 2>/dev/null || true)
        case "$L" in
            */functions/mtp.gs0|*/functions/ffs.mtp) echo "mtp"; return 0 ;;
            */functions/ptp.gs1|*/functions/ffs.ptp) OUT="ptp" ;;
        esac
    done
    if [ -n "$OUT" ]; then
        echo "$OUT"
        return 0
    fi
    CFG=$(getprop sys.usb.config 2>/dev/null | tr -d '\r\n')
    case "$CFG" in
        mtp|mtp,adb) echo "mtp"; return 0 ;;
        ptp|ptp,adb) echo "ptp"; return 0 ;;
    esac
    echo "charging"
}

# Run an official USB service call in a detached session and wait until its binder request
# has been dispatched. svc only enqueues a message in system_server; actual topology changes
# are verified by polling configfs at each call site. Each invocation uses a unique marker
# so a late completion from a timed-out call can never wake up a later invocation.
hal_svc_usb() {
    local TARGET="$1"
    case "$TARGET" in ""|mtp|ptp) ;; *) return 1 ;; esac
    local N
    N=$(cat /proc/sys/kernel/random/uuid 2>/dev/null | tr -d '\r\n-')
    case "$N" in *[!A-Za-z0-9]*|"") N=$(date +%s%N 2>/dev/null) ;; esac
    local MARK="/data/local/tmp/.isodroid_svc_done_${$}_$N"
    local SCRIPT="/data/local/tmp/.isodroid_svc_${$}_$N.sh"
    rm -f "$MARK" "$SCRIPT" 2>/dev/null || true
    if [ -n "$TARGET" ]; then
        printf '#!/system/bin/sh\nsvc usb setFunctions %s >/dev/null 2>&1\necho $? > "%s"\n' "$TARGET" "$MARK" > "$SCRIPT"
    else
        printf '#!/system/bin/sh\nsvc usb setFunctions >/dev/null 2>&1\necho $? > "%s"\n' "$MARK" > "$SCRIPT"
    fi
    chmod 755 "$SCRIPT" 2>/dev/null || true
    setsid sh "$SCRIPT" </dev/null >/dev/null 2>&1 &
    local TENTHS=80
    while [ "$TENTHS" -gt 0 ]; do
        [ -f "$MARK" ] && break
        sleep 0.1 2>/dev/null || sleep 1
        TENTHS=$((TENTHS - 1))
    done
    local RC=1
    if [ -f "$MARK" ]; then
        RC=$(cat "$MARK" 2>/dev/null | tr -d '\r\n')
        case "$RC" in 0) RC=0 ;; *) RC=1 ;; esac
    fi
    rm -f "$MARK" "$SCRIPT" 2>/dev/null || true
    return "$RC"
}

# Restore USB mode on Legacy (sys.usb.configfs=1) ROMs through the official UsbDeviceManager
# service (svc usb). Kept identical to the legacy behavior verified on Mi 10 Ultra (cas).
restore_legacy_usb_mode() {
    local PROP_MODE TRY TENTHS
    PROP_MODE=$(saved_hal_base_mode)
    if [ -z "$PROP_MODE" ]; then
        # No snapshot (e.g. cleaning up residual media from an interrupted run): do not
        # force a different mode than what the user currently has.
        PROP_MODE=$(detect_base_function_mode)
    fi

    case "$PROP_MODE" in
        mtp) TRY=mtp ;;
        ptp) TRY=ptp ;;
        *) TRY=charging ;;
    esac

    local N=0
    while [ "$N" -lt 2 ]; do
        setprop vendor.usb.config '' 2>/dev/null || true
        case "$TRY" in
            mtp) hal_svc_usb mtp || true ;;
            ptp) hal_svc_usb ptp || true ;;
            *) hal_svc_usb "" || true ;;
        esac
        # Explicitly remove our own mass_storage symlinks. In the charging baseline
        # (sys.usb.config=adb), svc usb setFunctions with no args can be a no-op in
        # UsbHandlerLegacy and init's adb rule links ffs.adb without deleting other links.
        clear_managed_ms_links

        TENTHS=50
        while [ "$TENTHS" -gt 0 ]; do
            if ! our_link_present && base_topology_ok "$PROP_MODE" && { [ "$TRY" = "charging" ] || gadget_is_bound; } && { gadget_is_bound || bind_gadget; }; then
                restore_saved_vids_and_strings
                restore_saved_strings
                rm -f "$(usb_state_backup_file 2>/dev/null || true)" 2>/dev/null || true
                return 0
            fi
            sleep 0.2 2>/dev/null || sleep 1
            TENTHS=$((TENTHS - 1))
        done
        N=$((N + 1))
    done
    # Legacy keeps its original two-round behavior (including explicit recover): no extra round.
    return 1
}

# Remove symlinks pointing to our managed mass_storage function (including dangling links).
clear_managed_ms_links() {
    local l T
    [ -n "${CONFIG_PATH:-}" ] || return 0
    for l in "$CONFIG_PATH"/*; do
        [ -L "$l" ] || continue
        T=$(readlink "$l" 2>/dev/null || true)
        case "$T" in
            */functions/"$FUNC_NAME") rm -f "$l" 2>/dev/null || true ;;
        esac
    done
}

# Restore saved idVendor/idProduct after topology links match, so the host enumerates
# the original non-sharing USB identity rather than the sharing 05C6:9015 pair.
restore_saved_vids_and_strings() {
    local BF A B KV KP
    BF=$(usb_state_backup_file 2>/dev/null || true)
    if [ -n "$BF" ] && [ -f "$BF" ]; then
        KV=""; KP=""
        while IFS="$(printf '\t')" read -r A B _; do
            case "$A" in VID) KV="$B" ;; PID) KP="$B" ;; esac
        done < "$BF"
        [ -n "$KV" ] && echo "$KV" > "$G_DIR/idVendor" 2>/dev/null || true
        [ -n "$KP" ] && echo "$KP" > "$G_DIR/idProduct" 2>/dev/null || true
    fi
}

# Restore saved USB string descriptors (manufacturer / product / serialnumber) from snapshot.
restore_saved_strings() {
    local BF KIND A B
    BF=$(usb_state_backup_file)
    [ -f "$BF" ] || return 0
    while IFS="$(printf '\t')" read -r KIND A B; do
        [ "$KIND" = "STR" ] || continue
        case "$A" in manufacturer|product|serialnumber)
            printf '%s' "$B" > "$G_DIR/strings/0x409/$A" 2>/dev/null || true ;;
        esac
    done < "$BF"
}

# Check non-mass_storage topology matches the expected baseline mode (mtp / ptp / charging).
base_topology_ok() {
    local WANT="$1" l L HAS_MTP HAS_PTP
    HAS_MTP=0; HAS_PTP=0
    for l in "$CONFIG_PATH"/*; do
        [ -L "$l" ] || continue
        L=$(readlink "$l" 2>/dev/null || true)
        case "$L" in
            */functions/mtp.gs0|*/functions/ffs.mtp) HAS_MTP=1 ;;
            */functions/ptp.gs1|*/functions/ffs.ptp) HAS_PTP=1 ;;
        esac
    done
    case "$WANT" in
        mtp) [ "$HAS_MTP" = "1" ] && [ "$HAS_PTP" = "0" ] ;;
        ptp) [ "$HAS_PTP" = "1" ] && [ "$HAS_MTP" = "0" ] ;;
        *) [ "$HAS_MTP" = "0" ] && [ "$HAS_PTP" = "0" ] ;;
    esac
}

# True when an ADB link (ffs.adb or adb function dir) exists in $CONFIG_PATH.
adb_link_present() {
    local l L
    for l in "$CONFIG_PATH"/*; do
        [ -L "$l" ] || continue
        L=$(readlink "$l" 2>/dev/null || true)
        case "$L" in
            */functions/ffs.adb|*/functions/adb) return 0 ;;
        esac
    done
    return 1
}

# True when MTP or PTP link exists.
transfer_link_present() {
    local l L
    for l in "$CONFIG_PATH"/*; do
        [ -L "$l" ] || continue
        L=$(readlink "$l" 2>/dev/null || true)
        case "$L" in
            */functions/mtp.gs*|*/functions/ffs.mtp|*/functions/ptp.gs*|*/functions/ffs.ptp) return 0 ;;
        esac
    done
    return 1
}

# All LUNs (any index) have empty backing. Read failure returns non-zero.
hal_all_luns_empty() {
    local ld BACKING
    for ld in "$FUNC_PATH"/lun "$FUNC_PATH"/lun.*; do
        [ -d "$ld" ] || continue
        if ! BACKING=$(cat "$ld/file" 2>/dev/null); then return 1; fi
        BACKING=$(printf '%s' "$BACKING" | tr -d '\r\n')
        [ -z "$BACKING" ] || return 1
    done
    return 0
}

# Only the known ADB or ADB + owned mass_storage layout is safe to publish.
hal_links_ok() {
    local WANT_MS=$1 ADB=0 MS=0 L TARGET
    for L in "$CONFIG_PATH"/*; do
        [ -L "$L" ] || continue
        TARGET=$(readlink "$L" 2>/dev/null) || return 1
        [ -d "$L" ] || return 1
        case "$TARGET" in
            */functions/ffs.adb|*/functions/adb) ADB=$((ADB + 1)) ;;
            */functions/"$FUNC_NAME") MS=$((MS + 1)) ;;
            *) return 1 ;;
        esac
    done
    # Recovery may start from a partial layout, but never from another USB function.
    if [ "$WANT_MS" = recover ]; then
        [ "$ADB" -le 1 ] && [ "$MS" -le 1 ]
        return
    fi
    [ "$ADB" -eq 1 ] && [ "$MS" -eq "$WANT_MS" ]
}

# usbd selects ADB only for persist.sys=adb; clearing the override exposes persist.vendor.
hal_persist_supported() {
    local SYS V
    SYS=$(getprop persist.sys.usb.config 2>/dev/null) || return 1
    V=$(getprop persist.vendor.usb.config 2>/dev/null) || return 1
    [ "$SYS" = adb ] && { [ -z "$V" ] || [ "$V" = adb ]; }
}

# Rollback checks physical topology before clearing the media it installed.
hal_base_topology_ok() {
    hal_is_base_vendor_config || return 1
    hal_links_ok 0 || return 1
    gadget_is_bound || return 1
    # 已知 MTP/PTP PID 与纯 ADB 拓扑冲突（例如 0xff48 却只有 ffs.adb）：判未恢复，但不限定其它 ROM 的自定义充电 PID。
    local PID
    PID=$(cat "$G_DIR/idProduct" 2>/dev/null | tr -d '\r\n' | tr 'A-F' 'a-f')
    case "$PID" in ""|0xff40|0xff48|0xff10|0xff18) return 1 ;; esac
    return 0
}

# HAL charging baseline physically restored (hal_base_topology_ok + all LUNs empty).
hal_charging_topology_ok() {
    hal_base_topology_ok || return 1
    hal_all_luns_empty || return 1
    return 0
}

# Only HAL writes links and UDC. Explicit recovery may switch between equivalent base values.
restore_hal_usb_mode() {
    local MODE=${1:-normal} RO_POLL_END STABLE_END STABLE_CS
    RO_POLL_END=$USB_DEADLINE_END
    # Require 80cs (0.8s) of continuous healthy state.
    STABLE_CS=80
    STABLE_END=-1

    # Idempotent success before writing anything.
    if hal_charging_topology_ok; then
        rm -f "$(usb_state_backup_file 2>/dev/null || true)" 2>/dev/null || true
        echo "[usb] phase=complete kind=idempotent" >&2
        return 0
    fi

    # These guards apply to clearing a stale override as well as a base-value toggle.
    hal_persist_supported || return 1
    hal_links_ok recover && hal_all_luns_empty || return 1
    local VC LEFT
    LEFT=$(usb_deadline_left_cs) || return 1
    [ "$LEFT" -gt "$STABLE_CS" ] || return 1
    VC=$(getprop vendor.usb.config 2>/dev/null) || return 1
    if [ -n "$VC" ] && [ "$VC" != "adb" ]; then
        if [ "$VC" != "mass_storage" ]; then
            # Someone else's vendor composition override; never clear it.
            echo "[usb] phase=request skipped=foreign_vendor_config value=$VC" >&2
            return 1
        fi
        if ! setprop vendor.usb.config '' 2>/dev/null; then
            echo "[usb] phase=request failed=setprop_clear" >&2
            return 1
        fi
        echo "[usb] phase=request source=vendor target=''" >&2
    elif [ "$MODE" = "recover" ]; then
        if [ "$VC" = "adb" ]; then
            if ! setprop vendor.usb.config '' 2>/dev/null; then return 1; fi
        else
            if ! setprop vendor.usb.config adb 2>/dev/null; then return 1; fi
        fi
        echo "[usb] phase=request recover=vendor_base_toggle" >&2
    else
        echo "[usb] phase=request source=none reason=already_base_waiting_topology" >&2
    fi

    while true; do
        local NOW
        NOW=$(usb_now_cs) || { echo "[usb] phase=failed reason=clock_unavailable" >&2; return 1; }
        [ "$NOW" -ge "$RO_POLL_END" ] && break
        if hal_charging_topology_ok; then
            [ "$STABLE_END" -lt 0 ] && STABLE_END=$((NOW + STABLE_CS))
            if [ "$NOW" -ge "$STABLE_END" ]; then
                rm -f "$(usb_state_backup_file 2>/dev/null || true)" 2>/dev/null || true
                echo "[usb] phase=complete kind=stable" >&2
                return 0
            fi
            local LEFT_TO_STABLE
            LEFT_TO_STABLE=$((STABLE_END - NOW))
            local STEP=20
            [ "$STEP" -gt "$LEFT_TO_STABLE" ] && STEP=$LEFT_TO_STABLE
            local LEFT_ALL=$((RO_POLL_END - NOW))
            [ "$STEP" -gt "$LEFT_ALL" ] && STEP=$LEFT_ALL
            [ "$STEP" -gt 0 ] && usb_sleep_cs "$STEP" || break
        else
            STABLE_END=-1
            local LEFT_ALL=$((RO_POLL_END - NOW))
            local STEP=20
            [ "$STEP" -gt "$LEFT_ALL" ] && STEP=$LEFT_ALL
            usb_sleep_cs "$STEP" || true
        fi
    done
    echo "[usb] phase=failed reason=charging_not_converged" >&2
    return 1
}

# ---- 临时 MTP + ADB 基线扩展（HAL V2 专用；不影响充电与 Legacy 路径） ----

# 只读检查声明的选项；真正的静默写入仅随用户操作执行并回读。
hal_silent_prop_supported() {
    local HELP
    command -v timeout >/dev/null 2>&1 || return 1
    HELP=$(hal_mtp_timed 100 resetprop --help 2>&1 || true)
    case "$HELP" in *"--skip-svc"*) return 0 ;; *) return 1 ;; esac
}

# MTP 不允许没有 timeout 时退化成无限等待。只读快照没有操作 deadline。
hal_mtp_timed() {
    local CAP=$1 LEFT
    shift
    if [ -n "${USB_DEADLINE_END:-}" ]; then
        LEFT=$(usb_deadline_left_cs) || return 1
        [ "$LEFT" -gt 5 ] || return 1
        [ "$CAP" -lt "$LEFT" ] || CAP=$((LEFT - 5))
    fi
    timeout "$(printf '%d.%02d' "$((CAP / 100))" "$((CAP % 100))")" "$@"
}

# 快照和写脚本只接受同一个完整 device_manager.handler，缺失的位掩码才表示 0。
hal_fw_dump_parse() {
    local D
    D=$(hal_mtp_timed 200 dumpsys usb 2>/dev/null) || return 1
    printf '%s\n' "$D" | awk '
        /^[[:space:]]*device_manager=\{[[:space:]]*$/ { dm=1; ndm++; next }
        /^[[:space:]]*handler=\{[[:space:]]*$/ { if (!dm || in_h) bad=1; in_h=1; nh++; next }
        /^[[:space:]]*\}[[:space:]]*$/ {
            if (in_h) in_h=0
            else if (dm) dm=0
            next
        }
        in_h {
            sub(/^[[:space:]]*/, "")
            eq=index($0, "=")
            if (eq <= 1) bad=1
            k=substr($0, 1, eq-1)
            v=substr($0, eq+1)
            if (k == "current_functions") { ncf++; cf=v }
            else if (k == "current_functions_applied") { nap++; app=v }
            else if (k == "screen_unlocked_functions") { nul++ }
            else if (k == "screen_locked") { nsl++; sl=v }
            else if (k ~ /^(screen_unlocked_functions|current_functions)[[:space:]]/) bad=1
        }
        END {
            if (ndm != 1 || nh != 1 || dm || in_h || bad || ncf > 1 || nap != 1 || nsl != 1 || nul > 1 ||
                (ncf && cf == "") || (app != "true" && app != "false") || (sl != "true" && sl != "false")) exit 1
            printf "%s\n%d\n%s\n%s\n", (ncf ? cf : "CHARGING"), (app == "true" ? 1 : 0), (nul ? "NON_ZERO" : "NONE"), sl
        }
    '
}

hal_read_framework() {
    local OUT
    OUT=$(hal_fw_dump_parse) || return 1
    {
        IFS= read -r FW_CUR && IFS= read -r FW_APP &&
        IFS= read -r FW_UNLOCKED && IFS= read -r FW_LOCKED
    } <<EOF
$OUT
EOF
}

hal_read_adb() {
    FW_ADB=$(hal_mtp_timed 200 settings get global adb_enabled 2>/dev/null) || return 1
    [ "$FW_ADB" = 0 ] || [ "$FW_ADB" = 1 ]
}

# 共享中物理链接可能仍未跟上用户的模式切换，不能仅凭旧链接抢回 MTP。
hal_mtp_policy_ok() {
    hal_persist_supported && hal_read_adb && [ "$FW_ADB" = 1 ] &&
        hal_read_framework && [ "$FW_LOCKED" = false ] && [ "$FW_UNLOCKED" = NONE ] &&
        { [ "$FW_CUR" = MTP ] || [ "$FW_CUR" = CHARGING ]; }
}

hal_fw_sharing_applied_ok() {
    hal_read_framework && [ "$FW_APP" = 1 ] && [ "$FW_CUR" = CHARGING ]
}

# 不相信 resetprop 退出码；改写前确认属性仍为预期值，改写后确认已生效。
hal_silent_vendor() {
    local V
    V=$(getprop vendor.usb.config 2>/dev/null) || return 1
    [ "$V" = "$1" ] || return 1
    [ "$V" = "$2" ] && return 0
    hal_mtp_timed 100 resetprop -n vendor.usb.config "$2" >/dev/null 2>&1 || return 1
    V=$(getprop vendor.usb.config 2>/dev/null) && [ "$V" = "$2" ]
}

# 本路径只支持同一配置下的 FunctionFS 组合。
hal_links_mtp_ok() {
    local L TARGET ADB=0 MTP=0
    for L in "$CONFIG_PATH"/*; do
        [ -L "$L" ] || continue
        TARGET=$(readlink "$L" 2>/dev/null) || return 1
        [ -d "$L" ] || return 1
        case "$TARGET" in
            */functions/ffs.adb) ADB=$((ADB + 1)) ;;
            */functions/ffs.mtp) MTP=$((MTP + 1)) ;;
            *) return 1 ;;
        esac
    done
    [ "$ADB" -eq 1 ] && [ "$MTP" -eq 1 ]
}

hal_mtp_target_valid() {
    [ "$HAL_MODE" = hal ] && [ -n "${ISO_USB_EXPECTED_VIDPID:-}" ] || return 1
    case "${ISO_USB_ORIG_VENDOR-unset}" in ""|adb) ;; *) return 1 ;; esac
    case "${ISO_USB_BASE_KIND:-}" in mtp|"") return 0 ;; no_adb) ;; *) return 1 ;; esac
    case "${ISO_USB_RESTORE_KIND:-}" in ""|mtp) return 0 ;; no_adb) ;; *) return 1 ;; esac
    # no_adb 会话必须携带原始的 persist.sys.usb.config（非空且非 adb）与原始 MTP 链接标记。
    if [ "${ISO_USB_BASE_KIND:-}" = no_adb ] || [ "${ISO_USB_RESTORE_KIND:-}" = no_adb ]; then
        case "${ISO_USB_ORIG_PERSIST-unset}" in ""|unset|adb|*[!A-Za-z0-9_,.-]*) return 1 ;; esac
        case "${ISO_USB_ORIG_MTP:-}" in 0|1) return 0 ;; *) return 1 ;; esac
    fi
    return 0
}

# 内存静默写 persist.sys.usb.config（绝不加 -p，绝不写持久存储，重启自动回到磁盘值），并回读确认。
hal_silent_persist_sys() {
    local CUR
    CUR=$(getprop persist.sys.usb.config 2>/dev/null) || return 1
    [ "$CUR" = "$1" ] || return 1
    [ "$CUR" = "$2" ] && return 0
    hal_mtp_timed 100 resetprop -n persist.sys.usb.config "$2" >/dev/null 2>&1 || return 1
    CUR=$(getprop persist.sys.usb.config 2>/dev/null) && [ "$CUR" = "$2" ]
}

# 无 ADB 充电基线的物理拓扑核验：不含 mass_storage，仅 1 个有效链接（ADB 或开启前的 MTP 链接）且 UDC 已配置。
hal_no_adb_topology_ok() {
    local COUNT=0 HAS_MTP=0 HAS_ADB=0 L TARGET V
    for L in "$CONFIG_PATH"/*; do
        [ -L "$L" ] || continue
        TARGET=$(readlink "$L" 2>/dev/null) || return 1
        [ -d "$L" ] || return 1
        case "$TARGET" in
            */functions/ffs.adb) COUNT=$((COUNT + 1)); HAS_ADB=$((HAS_ADB + 1)) ;;
            */functions/ffs.mtp) COUNT=$((COUNT + 1)); HAS_MTP=$((HAS_MTP + 1)) ;;
            *) return 1 ;;
        esac
    done
    [ "$COUNT" -le 1 ] || return 1
    [ "${ISO_USB_ORIG_MTP:-0}" = 1 ] && [ "$HAS_MTP" != 1 ] && return 1
    [ "${ISO_USB_ORIG_MTP:-0}" = 0 ] && [ "$HAS_ADB" != 1 ] && return 1
    V=$(getprop vendor.usb.config 2>/dev/null) || return 1
    [ "$V" = "${ISO_USB_ORIG_VENDOR:-}" ] || return 1
    [ "$(getprop persist.sys.usb.config 2>/dev/null)" = "${ISO_USB_ORIG_PERSIST:-}" ] || return 1
    gadget_is_bound && [ "$(udc_state)" = configured ]
}

# 无 ADB 基线开启准入（预装前 LUN 空、提交前允许已预装介质）：
# USB 调试设置关闭（adb_enabled=0）、Framework 记录为充电（未打印 current_functions）且 applied=true、
# 解锁默认偏好为 0、当前未锁屏、支持 resetprop -n。
hal_no_adb_baseline_supported() {
    local P
    P=$(getprop persist.sys.usb.config 2>/dev/null) || return 1
    [ -n "$P" ] && [ "$P" != adb ] || return 1
    [ "$P" = "${ISO_USB_ORIG_PERSIST:-}" ] || return 1
    local PV V
    PV=$(getprop persist.vendor.usb.config 2>/dev/null) || return 1
    [ -z "$PV" ] || [ "$PV" = adb ] || return 1
    V=$(getprop vendor.usb.config 2>/dev/null) || return 1
    [ "$V" = "${ISO_USB_ORIG_VENDOR:-}" ] || return 1
    hal_no_adb_topology_ok || return 1
    hal_silent_prop_supported || return 1
    hal_read_adb && [ "$FW_ADB" = 0 ] || return 1
    hal_read_framework && [ "$FW_LOCKED" = false ] && [ "$FW_UNLOCKED" = NONE ] || return 1
    [ "$FW_CUR" = CHARGING ] && [ "$FW_APP" = 1 ]
}

# 无 ADB 会话恢复完整判据：物理拓扑 + 内存属性回到原值 + LUN 空 + Framework 仍为充电(applied)。
hal_no_adb_restored_ok() {
    hal_no_adb_topology_ok && hal_all_luns_empty || return 1
    hal_read_framework && [ "$FW_CUR" = CHARGING ] && [ "$FW_APP" = 1 ]
}

# 恢复到无 ADB 开启前的原始状态：先弹空 LUN（调用方已保证），恢复内存 persist 与 vendor 原值，
# 若物理拓扑已是原样（如静默准备后中断）则 0 切换直接成功；否则单次恢复厂商属性触发官方重组回到原组合。
restore_hal_no_adb_mode() {
    local STABLE_CS=60 STABLE_END=-1 LEFT LIMIT_SVC VC
    if hal_no_adb_restored_ok; then
        echo "[usb] phase=complete kind=no_adb_idempotent" >&2
        return 0
    fi
    hal_silent_prop_supported && hal_all_luns_empty || return 1
    # 不覆盖外部新增的陌生功能（如 PTP/RNDIS）：只允许我们的 mass_storage 或原始拓扑链接。
    local L TARGET SAFE=1
    for L in "$CONFIG_PATH"/*; do
        [ -L "$L" ] || continue
        TARGET=$(readlink "$L" 2>/dev/null || echo bad)
        case "$TARGET" in
            */functions/ffs.adb|*/functions/"$FUNC_NAME") ;;
            */functions/ffs.mtp) [ "${ISO_USB_ORIG_MTP:-0}" = 1 ] || SAFE=0 ;;
            *) SAFE=0 ;;
        esac
    done
    [ "$SAFE" = 1 ] || { echo "[usb] phase=request skipped=external_mode" >&2; return 1; }

    LEFT=$(usb_deadline_left_cs) || return 1
    [ "$LEFT" -gt $((STABLE_CS + 50)) ] || return 1

    VC=$(getprop vendor.usb.config 2>/dev/null) || return 1
    case "$VC" in ""|adb|mass_storage) ;; *) return 1 ;; esac

    # 先把内存 persist 恢复原值，再恢复 vendor 原值触发官方 usbd 按原 persist 值重组（回到原拓扑，包括 ff40 默认组合）。
    local CUR_P
    CUR_P=$(getprop persist.sys.usb.config 2>/dev/null) || return 1
    if [ "$CUR_P" != "$ISO_USB_ORIG_PERSIST" ]; then
        hal_silent_persist_sys "$CUR_P" "$ISO_USB_ORIG_PERSIST" || return 1
    fi
    if [ "$VC" = "$ISO_USB_ORIG_VENDOR" ]; then
        # vendor 已等于原值但物理未恢复：做一次基础值切换触发官方 usbd 回到原组合（受统一预算约束）。
        if [ -z "$VC" ]; then
            setprop vendor.usb.config adb >/dev/null 2>&1 || return 1
        else
            setprop vendor.usb.config "" >/dev/null 2>&1 || return 1
        fi
        usb_sleep_cs 50 || true
    fi
    if ! setprop vendor.usb.config "$ISO_USB_ORIG_VENDOR" >/dev/null 2>&1; then
        return 1
    fi

    while true; do
        local NOW STEP LEFT_ALL
        NOW=$(usb_now_cs) || return 1
        [ "$NOW" -ge "$USB_DEADLINE_END" ] && break
        if hal_no_adb_topology_ok; then
            [ "$STABLE_END" -lt 0 ] && STABLE_END=$((NOW + STABLE_CS))
            if [ "$NOW" -ge "$STABLE_END" ] && hal_no_adb_restored_ok; then
                echo "[usb] phase=complete kind=no_adb_stable" >&2
                return 0
            fi
            STEP=$((STABLE_END - NOW))
            [ "$STEP" -gt 20 ] && STEP=20
            [ "$STEP" -le 0 ] && STEP=20
        else
            STABLE_END=-1
            STEP=20
        fi
        LEFT_ALL=$((USB_DEADLINE_END - NOW))
        [ "$STEP" -gt "$LEFT_ALL" ] && STEP=$LEFT_ALL
        [ "$STEP" -gt 0 ] && usb_sleep_cs "$STEP" || break
    done
    echo "[usb] phase=failed reason=no_adb_not_converged" >&2
    return 1
}

hal_mtp_identity_ok() {
    local VID PID
    VID=$(cat "$G_DIR/idVendor" 2>/dev/null) || return 1
    PID=$(cat "$G_DIR/idProduct" 2>/dev/null) || return 1
    [ -n "$VID" ] && [ -n "$PID" ] && [ "$PID" != "0x9015" ] &&
        [ "$VID:$PID" = "$ISO_USB_EXPECTED_VIDPID" ]
}

# 回滚尚有预装的 LUN，先验拓扑，卸下后再验完整基线。
hal_mtp_topology_ok() {
    local V
    V=$(getprop vendor.usb.config 2>/dev/null) || return 1
    [ "$V" = "$ISO_USB_ORIG_VENDOR" ] && hal_links_mtp_ok && hal_mtp_identity_ok &&
        gadget_is_bound && [ "$(udc_state)" = configured ]
}

hal_mtp_baseline_supported() {
    hal_mtp_policy_ok && [ "$FW_CUR" = MTP ] && [ "$FW_APP" = 1 ] && hal_mtp_topology_ok
}

hal_mtp_restored_ok() {
    hal_mtp_topology_ok && hal_all_luns_empty && hal_mtp_policy_ok && [ "$FW_CUR" = MTP ] && [ "$FW_APP" = 1 ]
}

# 允许本次共享、纯 ADB 或仍在原 MTP 的中断现场，不在断线时重开文件传输。
hal_mtp_recovery_allowed() {
    hal_mtp_policy_ok && gadget_is_bound && [ "$(udc_state)" = configured ] || return 1
    hal_links_ok 1 || hal_links_ok 0 || { hal_links_mtp_ok && hal_mtp_identity_ok; }
}

hal_svc_usb_once() {
    case "$1" in
        mtp) hal_mtp_timed "$2" svc usb setFunctions mtp >/dev/null 2>&1 ;;
        "")  hal_mtp_timed "$2" svc usb setFunctions >/dev/null 2>&1 ;;
        *) return 1 ;;
    esac
}

# 目标由 App 的同 boot 会话提供。脚本不删除记录，不回落到 Charging。
restore_hal_mtp_mode() {
    local STABLE_CS=60 STABLE_END=-1 LEFT LIMIT_SVC VC
    if hal_mtp_restored_ok; then
        echo "[usb] phase=complete kind=mtp_idempotent" >&2
        return 0
    fi

    hal_silent_prop_supported && hal_mtp_recovery_allowed && hal_all_luns_empty || return 1
    LEFT=$(usb_deadline_left_cs) || return 1
    [ "$LEFT" -gt $((STABLE_CS + 40)) ] || return 1
    VC=$(getprop vendor.usb.config 2>/dev/null) || return 1
    case "$VC" in ""|adb|mass_storage) ;; *) return 1 ;; esac
    hal_silent_vendor "$VC" "$ISO_USB_ORIG_VENDOR" || return 1

    # 中断在静默写之后时，撤回覆盖即可，无需 Framework 再切一次。
    if hal_mtp_restored_ok; then
        echo "[usb] phase=complete kind=mtp_after_silent_only" >&2
        return 0
    fi
    hal_mtp_recovery_allowed && hal_all_luns_empty || return 1
    VC=$(getprop vendor.usb.config 2>/dev/null) || return 1
    [ "$VC" = "$ISO_USB_ORIG_VENDOR" ] || return 1

    LEFT=$(usb_deadline_left_cs) || return 1
    LIMIT_SVC=$((LEFT - STABLE_CS - 20))
    [ "$LIMIT_SVC" -gt 300 ] && LIMIT_SVC=300
    [ "$LIMIT_SVC" -ge 80 ] || return 1

    # 单次 Framework 请求（即使 svc 退出非零，只要 Binder 可能已提交，仍进入只读收敛轮询）。
    hal_svc_usb_once mtp "$LIMIT_SVC" || echo "[usb] phase=request svc_rc_nonzero_waiting_readback" >&2

    while true; do
        local NOW STEP LEFT_ALL
        NOW=$(usb_now_cs) || return 1
        [ "$NOW" -ge "$USB_DEADLINE_END" ] && break
        if hal_mtp_topology_ok; then
            [ "$STABLE_END" -lt 0 ] && STABLE_END=$((NOW + STABLE_CS))
            if [ "$NOW" -ge "$STABLE_END" ]; then
                if hal_mtp_restored_ok; then
                    echo "[usb] phase=complete kind=mtp_stable" >&2
                    return 0
                fi
                # 物理已稳但 Framework 尚未标记 applied，重置稳定窗口继续观察，绝不重发 svc。
                STABLE_END=-1
            fi
            STEP=$((STABLE_END - NOW))
            [ "$STEP" -gt 20 ] && STEP=20
            [ "$STEP" -le 0 ] && STEP=20
        else
            STABLE_END=-1
            STEP=20
        fi
        LEFT_ALL=$((USB_DEADLINE_END - NOW))
        [ "$STEP" -gt "$LEFT_ALL" ] && STEP=$LEFT_ALL
        [ "$STEP" -gt 0 ] && usb_sleep_cs "$STEP" || break
    done
    echo "[usb] phase=failed reason=mtp_not_converged" >&2
    return 1
}

# Snapshot location for the pre-sharing USB baseline (configfs forbids creating regular files).
usb_state_backup_file() {
    if [ -n "${ISO_USB_STATE_FILE:-}" ]; then
        echo "$ISO_USB_STATE_FILE"
    else
        echo "/data/local/tmp/.isodroid_usb_state_$(basename "$G_DIR")"
    fi
}

# Save the pre-sharing USB baseline. If a previous run left our sharing topology behind
# (PID 0x9015 or managed mass_storage link present) along with an existing snapshot, keep
# that original snapshot so a failed session never overwrites the user's true baseline.
save_usb_state() {
    local BF CUR_VID CUR_PID CUR_OSDESC FIELD VAL TMP BF_VMODE
    BF=$(usb_state_backup_file)
    if [ -f "$BF" ]; then
        BF_VMODE=$(saved_hal_base_mode)
        if [ -n "$BF_VMODE" ]; then
            CUR_PID=$(cat "$G_DIR/idProduct" 2>/dev/null | tr -d '\r\n')
            if [ "$CUR_PID" = "0x9015" ] || our_link_present; then
                return 0
            fi
        fi
    fi
    CUR_VID=$(cat "$G_DIR/idVendor" 2>/dev/null | tr -d '\r\n')
    CUR_PID=$(cat "$G_DIR/idProduct" 2>/dev/null | tr -d '\r\n')
    TMP="${BF}.tmp.$$"
    rm -f "$TMP" 2>/dev/null || true
    printf 'VID\t%s\nPID\t%s\n' "$CUR_VID" "$CUR_PID" > "$TMP" 2>/dev/null || true
    printf 'VMODE\t%s\n' "$(detect_base_function_mode)" >> "$TMP" 2>/dev/null || true
    for FIELD in manufacturer product serialnumber; do
        VAL=$(cat "$G_DIR/strings/0x409/$FIELD" 2>/dev/null | tr -d '\r\n' || true)
        VAL=$(printf '%s' "$VAL" | cut -c1-64)
        case "$VAL" in *"$(printf '\t')"*) continue ;; esac
        printf 'STR\t%s\t%s\n' "$FIELD" "$VAL" >> "$TMP" 2>/dev/null || true
    done
    mv -f "$TMP" "$BF" 2>/dev/null || rm -f "$TMP" 2>/dev/null || true
}

# Return the saved user baseline mode (mtp / ptp / charging), or empty if none recorded.
saved_hal_base_mode() {
    local BF
    BF=$(usb_state_backup_file)
    [ -f "$BF" ] || return 0
    while IFS="$(printf '\t')" read -r KIND A; do
        if [ "$KIND" = "VMODE" ]; then
            case "$A" in mtp|ptp|charging) echo "$A"; return 0 ;; esac
        fi
    done < "$BF"
}

# Use Qualcomm's standard ADB+mass_storage pair (05C6:9015) so host composite drivers bind
# ADB on interface 0 and mass storage on interface 1 without OEM MTP PID interface overrides.
apply_sharing_usb_ids() {
    echo "0x05C6" > "$G_DIR/idVendor" 2>/dev/null || true
    echo "0x9015" > "$G_DIR/idProduct" 2>/dev/null || true
}

# Load the kernel modules required for USB gadget and mass storage support.
ensure_modules() {
    for mod in loop libcomposite usb_f_mass_storage; do
        modprobe "$mod" >/dev/null 2>&1 || true
    done
}

# Mount ConfigFS if the USB gadget tree is not already available.
ensure_configfs() {
    if [ ! -d /sys/kernel/config/usb_gadget ] && [ ! -d /config/usb_gadget ]; then
        mount -t configfs configfs /sys/kernel/config >/dev/null 2>&1 || true
    fi
}

# Resolve $CONFIG_ROOT to the configfs mount that holds usb_gadget.
detect_config_root() {
    if [ -d /sys/kernel/config/usb_gadget ]; then
        CONFIG_ROOT=/sys/kernel/config
        return 0
    fi
    if [ -d /config/usb_gadget ]; then
        CONFIG_ROOT=/config
        return 0
    fi
    # Try mounting, then re-check.
    mount -t configfs configfs /sys/kernel/config >/dev/null 2>&1 || true
    if [ -d /sys/kernel/config/usb_gadget ]; then
        CONFIG_ROOT=/sys/kernel/config
        return 0
    fi
    if [ -d /config/usb_gadget ]; then
        CONFIG_ROOT=/config
        return 0
    fi
    return 1
}

# Detect the active USB controller for binding the gadget.
detect_udc_name() {
    # Prefer the live UDC list over the (often stale) system property.
    UDC_NAME=$(ls -1 /sys/class/udc 2>/dev/null | head -n1 | tr -d '[:space:]')
    if [ -z "$UDC_NAME" ]; then
        UDC_NAME=$(getprop sys.usb.controller 2>/dev/null | tr -d '[:space:]')
    fi
}

# Initialize the USB gadget paths and metadata needed for all later operations.
gadget_locate() {
    if [ "${1:-}" != readonly ]; then
        ensure_modules
        ensure_configfs
    fi
    if ! detect_config_root; then
        echo "Error: ConfigFS usb_gadget not found"
        return 1
    fi

    # Reuse existing gadget if the ROM already created one, else g1.
    if [ -d "$CONFIG_ROOT/usb_gadget/g1" ]; then
        G_DIR="$CONFIG_ROOT/usb_gadget/g1"
    else
        FIRST=$(ls -1 "$CONFIG_ROOT/usb_gadget" 2>/dev/null | head -n1 | tr -d '[:space:]')
        if [ -z "$FIRST" ]; then
            echo "Error: No USB gadget found"
            return 1
        fi
        G_DIR="$CONFIG_ROOT/usb_gadget/$FIRST"
    fi

    # Resolve mass_storage function (do NOT create here; turn_on owns that).
    EXISTING_FUNC=$(ls -1 "$G_DIR/functions" 2>/dev/null | grep '^mass_storage' | head -n1 | tr -d '[:space:]')
    if [ -n "$EXISTING_FUNC" ]; then
        FUNC_NAME="$EXISTING_FUNC"
    else
        FUNC_NAME="mass_storage.0"
    fi
    FUNC_PATH="$G_DIR/functions/$FUNC_NAME"

    # Resolve config (b.1 on most devices, first child otherwise).
    EXISTING_CFG=$(ls -1 "$G_DIR/configs" 2>/dev/null | head -n1 | tr -d '[:space:]')
    if [ -n "$EXISTING_CFG" ]; then
        CONFIG_NAME="$EXISTING_CFG"
    else
        CONFIG_NAME="b.1"
    fi
    CONFIG_PATH="$G_DIR/configs/$CONFIG_NAME"

    UDC_FILE="$G_DIR/UDC"
    detect_udc_name
    return 0
}

# Create our mass_storage instance (call only while unbound).
gadget_ensure_function() {
    mkdir -p "$FUNC_PATH" >/dev/null 2>&1 || true
    if [ ! -d "$FUNC_PATH" ]; then
        echo "Error: Cannot set up mass_storage (unbind first)"
        return 1
    fi
    return 0
}

# True when the UDC node holds no controller ("none" is written by some init rules).
udc_is_free() {
    CUR=$(cat "$UDC_FILE" 2>/dev/null | tr -d '[:space:]')
    [ -z "$CUR" ] || [ "$CUR" = "none" ] || [ "$CUR" = "(none)" ]
}

# Monotonic clock in centiseconds, using a POSIX read builtin (no fork).
# Leading zeros are stripped before arithmetic so ".08"/".09" never hit octal parsing.
usb_now_cs() {
    local UP_FILE UP SECS FRAC
    UP_FILE="${ISO_UPTIME_FILE:-/proc/uptime}"
    UP=""
    [ -r "$UP_FILE" ] || { echo 0; return 1; }
    read -r UP _ < "$UP_FILE" 2>/dev/null || { echo 0; return 1; }
    case "$UP" in
        *.*) SECS=${UP%%.*}; FRAC=${UP#*.} ;;
        ''|*[!0-9.]*) echo 0; return 1 ;;
        *) SECS=$UP; FRAC=00 ;;
    esac
    case "$SECS" in ''|*[!0-9]*) echo 0; return 1 ;; esac
    FRAC="${FRAC}00"
    FRAC=${FRAC%"${FRAC#??}"}
    while [ "${SECS#0}" != "$SECS" ]; do SECS=${SECS#0}; done
    [ -z "$SECS" ] && SECS=0
    while [ "${FRAC#0}" != "$FRAC" ]; do FRAC=${FRAC#0}; done
    [ -z "$FRAC" ] && FRAC=0
    echo $((SECS * 100 + FRAC))
    return 0
}

# Remaining budget in centiseconds (floor 0). Init with USB_DEADLINE_END.
usb_deadline_left_cs() {
    local NOW
    NOW=$(usb_now_cs) || { echo 0; return 1; }
    if [ -z "${USB_DEADLINE_END:-}" ] || [ "$NOW" -ge "$USB_DEADLINE_END" ]; then
        echo 0
    else
        echo $((USB_DEADLINE_END - NOW))
    fi
}

usb_deadline_init() {
    local TOTAL_CS NOW
    TOTAL_CS=$1
    case "$TOTAL_CS" in
        ''|*[!0-9]*|0*) echo "Error: Invalid USB budget"; return 1 ;;
    esac
    NOW=$(usb_now_cs) || { echo "Error: Monotonic clock unavailable"; return 1; }
    USB_DEADLINE_END=$((NOW + TOTAL_CS))
    return 0
}

# Sleep at most $1 centiseconds, also capped by remaining deadline (if initialized).
# Uses shell arithmetic to format sleep argument (supports decimals via awk-free integer division).
usb_sleep_cs() {
    local WANT=$1 LEFT
    LEFT=$(usb_deadline_left_cs) || return 1
    [ "$LEFT" -le 0 ] && return 1
    [ "$WANT" -gt "$LEFT" ] && WANT=$LEFT
    local WHOLE FRAC
    WHOLE=$((WANT / 100))
    FRAC=$((WANT % 100))
    # Format as N.NN without spawning sed/cut; avoid leading zero on fractional part issues (printf handles decimals fine).
    if [ "$FRAC" -lt 10 ]; then
        sleep "${WHOLE}.0${FRAC}" 2>/dev/null || sleep 1
    else
        sleep "${WHOLE}.${FRAC}" 2>/dev/null || sleep 1
    fi
    return 0
}

usb_proc_start_id() {
    local PID=$1 PROC_ROOT STAT REST FIELD
    PROC_ROOT="${ISO_PROC_ROOT:-/proc}"
    [ -r "$PROC_ROOT/$PID/stat" ] || return 1
    STAT=$(cat "$PROC_ROOT/$PID/stat" 2>/dev/null) || return 1
    # Skip past comm "(...)" which can contain spaces.
    REST=${STAT#*) }
    # After comm, fields start at 3 (state). Field 22 = starttime -> 20th token of REST.
    FIELD=1
    while [ "$FIELD" -lt 20 ]; do
        REST=${REST#* }
        FIELD=$((FIELD + 1))
    done
    echo "${REST%% *}"
}

# Device-level mutual exclusion across all USB write scripts (HAL and Legacy).
# Live owner is NEVER preempted, even past its expected duration.
usb_lock_acquire() {
    local OP=$1 LOCK_DIR ATTEMPT LPID LSTART CSTART LTOKEN STALE_DIR
    LOCK_DIR="${ISO_USB_LOCK_DIR:-/data/local/tmp/.isodroid_usb.lock}"
    mkdir -p "$(dirname "$LOCK_DIR")" 2>/dev/null || true
    USB_LOCK_DIR="$LOCK_DIR"
    USB_LOCK_TOKEN=""
    ATTEMPT=0
    while [ "$ATTEMPT" -lt 3 ]; do
        if mkdir "$LOCK_DIR" 2>/dev/null; then
            local N TOKEN OWNER_TMP NOW_AT
            N=$(cat /proc/sys/kernel/random/uuid 2>/dev/null | tr -d '\r\n' || true)
            [ -n "$N" ] || N="$$$(date +%s 2>/dev/null || echo 0)"
            TOKEN="$$:$N"
            OWNER_TMP="$LOCK_DIR/.owner.tmp.$$"
            NOW_AT=$(usb_now_cs || true)
            if printf 'PID=%s\nSTART=%s\nOP=%s\nAT=%s\nTOKEN=%s\n' \
                "$$" "$(usb_proc_start_id "$$" || true)" "$OP" "$NOW_AT" "$TOKEN" > "$OWNER_TMP" 2>/dev/null &&
                [ -s "$OWNER_TMP" ] &&
                mv -f "$OWNER_TMP" "$LOCK_DIR/owner" 2>/dev/null &&
                [ -s "$LOCK_DIR/owner" ]; then
                USB_LOCK_TOKEN="$TOKEN"
                return 0
            fi
            rm -f "$OWNER_TMP" "$LOCK_DIR/owner.tmp.$$" 2>/dev/null || true
            rmdir "$LOCK_DIR" 2>/dev/null || true
            echo "[usb] lock metadata publication failed" >&2
            return 1
        fi

        # Lock directory exists. Read owner metadata; missing metadata means creator
        # is still writing it -> do not preempt.
        [ -f "$LOCK_DIR/owner" ] || return 1
        LPID="" LSTART="" LTOKEN=""
        while IFS='=' read -r K V; do
            case "$K" in
                PID) LPID=$V ;;
                START) LSTART=$V ;;
                TOKEN) LTOKEN=$V ;;
            esac
        done < "$LOCK_DIR/owner"
        [ -n "$LPID" ] || return 1

        if [ -d "${ISO_PROC_ROOT:-/proc}/$LPID" ] && kill -0 "$LPID" 2>/dev/null; then
            CSTART=$(usb_proc_start_id "$LPID" || true)
            # Same start id, or start id unreadable -> conservatively treat as live owner.
            if [ -z "$CSTART" ] || [ -z "$LSTART" ] || [ "$CSTART" = "$LSTART" ]; then
                echo "[usb] lock held by live pid=$LPID" >&2
                return 1
            fi
        fi

        # Owner process is dead or PID was reused: reap stale lock under a reaper mutex
        # and re-verify ownership before removing, so a brand-new lock is never deleted.
        STALE_DIR="${LOCK_DIR}.reap"
        if mkdir "$STALE_DIR" 2>/dev/null; then
            if [ -f "$LOCK_DIR/owner" ]; then
                local NOW_TOKEN
                NOW_TOKEN=$(grep '^TOKEN=' "$LOCK_DIR/owner" 2>/dev/null | head -n1)
                if [ "$NOW_TOKEN" = "TOKEN=$LTOKEN" ]; then
                    rm -f "$LOCK_DIR/owner" 2>/dev/null || true
                    rmdir "$LOCK_DIR" 2>/dev/null || true
                fi
            else
                rmdir "$LOCK_DIR" 2>/dev/null || true
            fi
            rmdir "$STALE_DIR" 2>/dev/null || true
            ATTEMPT=$((ATTEMPT + 1))
            continue
        fi
        return 1
    done
    return 1
}

usb_lock_release() {
    [ -n "${USB_LOCK_TOKEN:-}" ] || return 0
    [ -n "${USB_LOCK_DIR:-}" ] || return 0
    if [ -f "$USB_LOCK_DIR/owner" ]; then
        local CUR_TOKEN
        CUR_TOKEN=$(grep '^TOKEN=' "$USB_LOCK_DIR/owner" 2>/dev/null | head -n1)
        if [ "$CUR_TOKEN" = "TOKEN=$USB_LOCK_TOKEN" ]; then
            rm -f "$USB_LOCK_DIR/owner" 2>/dev/null || true
            rmdir "$USB_LOCK_DIR" 2>/dev/null || true
        fi
    fi
    USB_LOCK_TOKEN=""
}

# Read-only discovery of Android's gadget directory (no modprobe, mount or mkdir).
hal_ro_gadget_dir() {
    local ROOT
    if [ -d /sys/kernel/config/usb_gadget ]; then ROOT=/sys/kernel/config/usb_gadget
    elif [ -d /config/usb_gadget ]; then ROOT=/config/usb_gadget
    else echo ""; return 1; fi
    if [ -d "$ROOT/g1" ]; then echo "$ROOT/g1"; return 0; fi
    echo ""
    return 1
}

hal_is_base_vendor_config() {
    local V
    V=$(getprop vendor.usb.config 2>/dev/null) || return 1
    if [ -z "$V" ]; then
        V=$(getprop persist.vendor.usb.config 2>/dev/null) || return 1
    fi
    [ -z "$V" ] || [ "$V" = "adb" ]
}

# Check if the gadget is currently bound to the UDC.
gadget_is_bound() {
    udc_is_free && return 1
    CUR=$(cat "$UDC_FILE" 2>/dev/null | tr -d '[:space:]')
    [ -n "$CUR" ] && [ "$CUR" = "$UDC_NAME" ]
}

# Check if the gadget is currently unbound.
gadget_is_unbound() {
    udc_is_free
}

# Read the raw UDC driver state.
udc_state() {
    if [ -z "$UDC_NAME" ]; then return 1; fi
    cat "/sys/class/udc/$UDC_NAME/state" 2>/dev/null | tr -d '[:space:]'
}

# Poll a check function until it succeeds or the timeout runs out.
poll_until_success() {
    TENTHS=$1; shift
    while [ "$TENTHS" -gt 0 ]; do
        if "$@" >/dev/null 2>&1; then return 0; fi
        sleep 0.1 2>/dev/null || sleep 1
        TENTHS=$((TENTHS - 1))
    done
    return 1
}

# Wait for a live bind (bound + our link present + host configured).
await_live_gadget() {
    TENTHS=$1
    BAD=0
    while [ "$TENTHS" -gt 0 ]; do
        if gadget_is_bound && our_link_present; then
            BAD=0
            if [ "$(udc_state)" = "configured" ]; then
                return 0
            fi
        else
            BAD=$((BAD + 1))
            if [ "$BAD" -ge 3 ]; then
                return 1
            fi
        fi
        sleep 0.1 2>/dev/null || sleep 1
        TENTHS=$((TENTHS - 1))
    done
    if gadget_is_bound && our_link_present; then
        return 2
    fi
    return 1
}

# Check if a link resolving to our mass_storage function is present in the config.
# Link names vary (mass_storage.0, f1, f2, ...), so match by resolved target.
our_link_present() {
    local l L
    for l in "$CONFIG_PATH"/*; do
        [ -L "$l" ] || continue
        L=$(readlink "$l" 2>/dev/null) || continue
        case "$L" in
            */functions/"$FUNC_NAME") return 0 ;;
        esac
    done
    return 1
}

# Bind the UDC once and verify it stuck.
bind_gadget() {
    if [ -z "$UDC_NAME" ]; then
        echo "Error: No UDC controller found"
        return 1
    fi
    echo "$UDC_NAME" > "$UDC_FILE" 2>/dev/null || true
    if gadget_is_bound; then
        return 0
    fi
    echo "Error: Cannot bind UDC $UDC_NAME (controller busy)"
    return 1
}

# Find the first free LUN slot that is empty or not yet assigned.
find_free_lun() {
    MAX=$1
    i=0
    while [ $i -le "$MAX" ]; do
        if [ "$i" -eq 0 ] && [ -f "$FUNC_PATH/lun/file" ]; then
            NODE="$FUNC_PATH/lun/file"
        else
            NODE="$FUNC_PATH/lun.$i/file"
        fi
        if [ -f "$NODE" ]; then
            CONTENT=$(cat "$NODE" 2>/dev/null | tr -d '[:space:]')
            if [ -z "$CONTENT" ]; then
                echo "$i"
                return 0
            fi
        fi
        i=$((i + 1))
    done
    echo ""
    return 1
}

# Resolve the backing directory for a given LUN index across kernel variants.
lun_dir_for() {
    IDX=$1
    if [ "$IDX" -eq 0 ] && [ -d "$FUNC_PATH/lun" ]; then
        echo "$FUNC_PATH/lun"
    else
        echo "$FUNC_PATH/lun.$IDX"
    fi
}

# 清空前 maxDevices 个 LUN 的介质与标志。
#
# 批量启动失败时调用：绝不绑定一个「装了一半」的设备 —— 那会让主机看到一个
# 缺介质的驱动器，用户还会以为共享成功了。
cleanup_all_luns() {
    LIMIT=$1
    case "$LIMIT" in
        ''|*[!0-9]*) LIMIT=1 ;;
    esac
    I=0
    while [ "$I" -lt "$LIMIT" ]; do
        D=$(lun_dir_for "$I")
        if [ -d "$D" ]; then
            echo "" > "$D/file" 2>/dev/null || true
            echo 0 > "$D/cdrom" 2>/dev/null || true
            echo 0 > "$D/ro" 2>/dev/null || true
        fi
        I=$((I + 1))
    done
}

# Dump the whole USB gadget state to stdout so a failed bind can be diagnosed
# from the app log alone (diagnostic lines go to stdout before the final status line).
#
# Answers the questions that actually matter when a bind "does not stick":
#   - did the UDC stay bound, or did something unbind it?
#   - is our mass_storage link still in the config?
#   - did another gadget / the vendor HAL re-compose the config?
gadget_dump_state() {
    echo "[diag] udc_file='$(cat "$UDC_FILE" 2>/dev/null | tr -d '[:space:]')' expected='$UDC_NAME'"
    echo "[diag] udc_list='$(ls -1 /sys/class/udc 2>/dev/null | tr '\n' ' ')'"
    for u in /sys/class/udc/*; do
        [ -e "$u" ] && echo "[diag] udc $(basename "$u") state='$(cat "$u/state" 2>/dev/null | tr -d '[:space:]')'"
    done
    echo "[diag] config_path='$CONFIG_PATH' exists=$([ -d "$CONFIG_PATH" ] && echo yes || echo no)"
    echo "[diag] func_path='$FUNC_PATH' exists=$([ -d "$FUNC_PATH" ] && echo yes || echo no)"
    echo "[diag] link_present=$(our_link_present && echo yes || echo no)"
    echo "[diag] config_links='$(ls -l "$CONFIG_PATH" 2>/dev/null | awk '/->/{print $(NF-2)"->"$NF}' | tr '\n' ' ')'"
    echo "[diag] g_dir='$G_DIR' configs='$(ls -1 "$G_DIR/configs" 2>/dev/null | tr '\n' ' ')'"
    echo "[diag] functions='$(ls -1 "$G_DIR/functions" 2>/dev/null | tr '\n' ' ')'"
    echo "[diag] other_gadgets='$(ls -1 "$CONFIG_ROOT/usb_gadget" 2>/dev/null | tr '\n' ' ')'"
    echo "[diag] prop config='$(getprop sys.usb.config)' state='$(getprop sys.usb.state)' controller='$(getprop sys.usb.controller)'"
    echo "[diag] vendor_config='$(getprop vendor.usb.config 2>/dev/null | tr -d '\r\n')' persist_vendor='$(getprop persist.vendor.usb.config 2>/dev/null | tr -d '\r\n')' persist_sys='$(getprop persist.sys.usb.config 2>/dev/null | tr -d '\r\n')'"
    echo "[diag] vid='$(cat "$G_DIR/idVendor" 2>/dev/null | tr -d '\r\n')' pid='$(cat "$G_DIR/idProduct" 2>/dev/null | tr -d '\r\n')' adb_link=$(adb_link_present && echo yes || echo no) transfer_link=$(transfer_link_present && echo yes || echo no)"
    echo "[diag] selinux=$(getenforce 2>/dev/null)"
    echo "[diag] avc='$(dmesg 2>/dev/null | grep 'avc:' | tail -6 | tr '\n' '|')'"
}
