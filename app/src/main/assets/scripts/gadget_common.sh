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
# whose function target directory exists (the topology currently applied to the gadget);
# fall back to sys.usb.config when no live mtp/ptp symlink is present.
detect_base_function_mode() {
    local CFG l L OUT
    OUT=""
    for l in "$CONFIG_PATH"/*; do
        [ -L "$l" ] || continue
        L=$(readlink "$l" 2>/dev/null || true)
        case "$L" in
            */functions/mtp.gs0|*/functions/ffs.mtp)
                if [ -d "$l" ]; then echo "mtp"; return 0; fi
                ;;
            */functions/ptp.gs1|*/functions/ffs.ptp)
                if [ -d "$l" ]; then OUT="ptp"; fi
                ;;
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

saved_legacy_sys_cfg() {
    local BF KIND A
    BF=$(usb_state_backup_file 2>/dev/null || true)
    [ -n "$BF" ] && [ -f "$BF" ] || return 0
    while IFS="$(printf '\t')" read -r KIND A _; do
        if [ "$KIND" = "SYSCFG" ]; then echo "$A"; return 0; fi
    done < "$BF"
}

saved_legacy_links() {
    local BF KIND A
    BF=$(usb_state_backup_file 2>/dev/null || true)
    [ -n "$BF" ] && [ -f "$BF" ] || return 0
    while IFS="$(printf '\t')" read -r KIND A _; do
        if [ "$KIND" = "BASELINKS" ]; then echo "$A"; return 0; fi
    done < "$BF"
}

# Bounded synchronous svc call with stdio detached from the caller's pipes.
legacy_no_adb_svc_once() {
    local T="${1:-}"
    local TO_CMD=""
    command -v timeout >/dev/null 2>&1 && TO_CMD="timeout 8"
    if [ -n "$T" ]; then
        $TO_CMD svc usb setFunctions "$T" </dev/null >/dev/null 2>&1
    else
        $TO_CMD svc usb setFunctions </dev/null >/dev/null 2>&1
    fi
}

# Prints "charging" (mCurrentFunctions=0, no current_functions= line in dump), "mtp", "ptp",
# or another lowercase token for other non-zero function sets. Returns 2 only when dumpsys
# itself fails or handler block is unreadable.
legacy_fw_current_mode() {
    local D T
    D=$(dumpsys usb 2>/dev/null) || return 2
    printf '%s\n' "$D" | grep -q 'handler=' || return 2
    T=$(printf '%s\n' "$D" | grep -m1 'current_functions=' | tr 'A-Z' 'a-z') || true
    case "$T" in
        "") echo charging ;;
        *current_functions=mtp) echo mtp ;;
        *current_functions=ptp) echo ptp ;;
        *current_functions=?*) echo "${T#*current_functions=}" ;;
        *current_functions=*) echo charging ;;
        *) return 2 ;;
    esac
}

# Read-only check of no-ADB Legacy baseline topology, VID/PID and Framework target.
legacy_no_adb_topology_ok() {
    local ORIG_LINKS="$1" SAVED_PID="$2" SVC_ARG="$3" ORIG_SYSCFG="${4:-}" SAVED_VID="${5:-}"
    local CUR_LINKS="" l UDC_CUR FW_T CUR_PID CUR_VID
    for l in "$CONFIG_PATH"/*; do
        [ -L "$l" ] || continue
        case "$CUR_LINKS" in
            "") CUR_LINKS="$(basename "$(readlink "$l" 2>/dev/null)")" ;;
            *) CUR_LINKS="$CUR_LINKS,$(basename "$(readlink "$l" 2>/dev/null)")" ;;
        esac
    done
    [ "$ORIG_LINKS" = "$CUR_LINKS" ] || return 1
    if [ -z "$ORIG_LINKS" ] && [ "$ORIG_SYSCFG" = "none" ]; then
        [ "$(getprop sys.usb.config 2>/dev/null | tr -d '\r\n')" = "none" ] || return 1
    fi
    CUR_PID=$(cat "$G_DIR/idProduct" 2>/dev/null | tr -d '\r\n')
    CUR_VID=$(cat "$G_DIR/idVendor" 2>/dev/null | tr -d '\r\n')
    if [ -n "$SAVED_VID" ]; then [ "$CUR_VID" = "$SAVED_VID" ] || return 1; fi
    [ "$CUR_PID" = "$SAVED_PID" ] || return 1
    our_link_present && return 1
    FW_T=$(legacy_fw_current_mode) || return 1
    if [ -n "$SVC_ARG" ]; then [ "$FW_T" = "$SVC_ARG" ] || return 1
    else [ "$FW_T" = "charging" ] || return 1; fi
    UDC_CUR=$(cat "$UDC_FILE" 2>/dev/null | tr -d '\r\n')
    case "$UDC_CUR" in ""|none|"(none)") UDC_CUR="" ;; esac

    if [ -n "$ORIG_LINKS" ]; then [ -n "$UDC_CUR" ] || return 1
    else [ -z "$UDC_CUR" ] || return 1; fi
    return 0
}

# Legacy 下开启前未开 USB 调试时，按记录的原链接集合精确还原链接与 VID/PID。
legacy_restore_no_adb_links() {
    local WANT_LINKS="$1" l OLD_IFS ITEM
    echo "" > "$UDC_FILE" 2>/dev/null || true
    poll_until_success 15 gadget_is_unbound >/dev/null 2>&1 || sleep 0.3 2>/dev/null || sleep 1
    for l in "$CONFIG_PATH"/*; do [ -L "$l" ] && rm -f "$l" 2>/dev/null || true; done
    if [ -n "$WANT_LINKS" ]; then
        OLD_IFS="$IFS"
        IFS=','
        local SLOT=1
        for ITEM in $WANT_LINKS; do
            case "$ITEM" in
                mtp.gs0|ffs.mtp|ptp.gs1|ffs.ptp)
                    [ -d "$G_DIR/functions/$ITEM" ] && ln -s "$G_DIR/functions/$ITEM" "$CONFIG_PATH/f$SLOT" 2>/dev/null
                    SLOT=$((SLOT + 1))
                    ;;
            esac
        done
        IFS="$OLD_IFS"
    fi
    restore_saved_vids_and_strings
    if [ -z "$WANT_LINKS" ]; then
        echo "" > "$UDC_FILE" 2>/dev/null || true
    elif [ -z "$(cat "$UDC_FILE" 2>/dev/null | tr -d '\r\n')" ]; then
        bind_gadget >/dev/null 2>&1 || true
    fi
}

# Restore USB mode on Legacy (sys.usb.configfs=1) ROMs through the official UsbDeviceManager
# service (svc usb).
restore_legacy_usb_mode() {
    local PROP_MODE TRY TENTHS ORIG_SYSCFG ORIG_LINKS OLD_IFS l
    PROP_MODE=$(saved_hal_base_mode)
    ORIG_SYSCFG=$(saved_legacy_sys_cfg)
    ORIG_LINKS=$(saved_legacy_links)
    if [ -z "$PROP_MODE" ]; then
        # No snapshot (e.g. cleaning up residual media from an interrupted run): do not
        # force a different mode than what the user currently has.
        PROP_MODE=$(detect_base_function_mode)
    fi

    # USB 调试关闭的基线（sys.usb.config 不含 adb）：按快照记录的 Framework 目标（mtp/ptp/charging）
    # 与链接集合精确还原。若共享期间用户打开了 USB 调试（adb_enabled=1），交回通用恢复路径。
    if [ -n "$ORIG_SYSCFG" ] &&
       { case "$ORIG_SYSCFG" in *adb*) false ;; *) true ;; esac; } &&
       [ "$(settings get global adb_enabled 2>/dev/null | tr -d '\r\n')" != "1" ]; then
        local LINKS_KNOWN=1 ITEM_L
        OLD_IFS="$IFS"; IFS=','
        for ITEM_L in $ORIG_LINKS; do
            case "$ITEM_L" in mtp.gs0|ffs.mtp|ptp.gs1|ffs.ptp|"") ;; *) LINKS_KNOWN=0 ;; esac
        done
        IFS="$OLD_IFS"

        if [ "$LINKS_KNOWN" = "1" ]; then
            local SVC_ARG SAVED_PID SAVED_VID FW_T
            case "$PROP_MODE" in
                mtp) SVC_ARG=mtp ;;
                ptp) SVC_ARG=ptp ;;
                *) SVC_ARG="" ;;
            esac
            SAVED_PID=$(grep -m1 '^PID' "$(usb_state_backup_file)" 2>/dev/null | cut -f2)
            SAVED_VID=$(grep -m1 '^VID' "$(usb_state_backup_file)" 2>/dev/null | cut -f2)

            if [ -n "$SVC_ARG" ]; then
                # 无 ADB 下充电（假 MTP）也会拉起一个不带存储目录的 MtpServer（广播 mtp=true, unlocked=false），
                # 旧 sServerHolder 未销毁前重新 startService 不会挂载存储。必须先解绑并保持解绑，让旧 MtpServer
                # 的 read 报错退出并在 OnServerTerminated 回调里清空 sServerHolder；随后干净对齐物理链接与
                # VID/PID 并绑回 UDC，经固定静默窗口等待连接枚举与断连防抖落定后，再发最后一次 svc 切到目标，
                # 此后不再触碰 UDC。
                clear_managed_ms_links
                echo "" > "$UDC_FILE" 2>/dev/null || true
                TENTHS=0
                while [ "$TENTHS" -lt 20 ]; do
                    local M_TH
                    M_TH=$(ps -T -A -o COMM 2>/dev/null | grep -c '^MtpServer$')
                    [ "$M_TH" = "0" ] && break
                    sleep 0.1 2>/dev/null || sleep 1
                    TENTHS=$((TENTHS + 1))
                done
                # 额外留 1.5s 给 DISCONNECTED 后的 Framework 充电重设与 init 规则执行完毕
                sleep 1.5 2>/dev/null || sleep 1
                # 仍处于解绑状态：删除残留链接、按快照建链、恢复身份后再绑 UDC（此时 Framework 已是充电 0，重绑不会打乱目标）
                for l in "$CONFIG_PATH"/*; do [ -L "$l" ] && rm -f "$l" 2>/dev/null || true; done
                if [ -n "$ORIG_LINKS" ]; then
                    local SLOT=1 ITEM_L OLD_IFS2
                    OLD_IFS2="$IFS"; IFS=','
                    for ITEM_L in $ORIG_LINKS; do
                        case "$ITEM_L" in
                            mtp.gs0|ffs.mtp|ptp.gs1|ffs.ptp)
                                [ -d "$G_DIR/functions/$ITEM_L" ] && ln -s "$G_DIR/functions/$ITEM_L" "$CONFIG_PATH/f$SLOT" 2>/dev/null || true
                                SLOT=$((SLOT + 1))
                                ;;
                        esac
                    done
                    IFS="$OLD_IFS2"
                    restore_saved_vids_and_strings
                    restore_saved_strings
                    bind_gadget >/dev/null 2>&1 || true
                    # 等绑定后内核枚举与 Framework 连接状态稳定
                    sleep 2.5 2>/dev/null || sleep 2
                else
                    restore_saved_vids_and_strings
                    restore_saved_strings
                fi
                legacy_no_adb_svc_once "$SVC_ARG" || true
                TENTHS=60
                while [ "$TENTHS" -gt 0 ]; do
                    if legacy_no_adb_topology_ok "$ORIG_LINKS" "$SAVED_PID" "$SVC_ARG" "$ORIG_SYSCFG" "$SAVED_VID"; then
                        restore_saved_vids_and_strings
                        restore_saved_strings
                        rm -f "$(usb_state_backup_file 2>/dev/null || true)" 2>/dev/null || true
                        return 0
                    fi
                    sleep 0.2 2>/dev/null || sleep 1
                    TENTHS=$((TENTHS - 1))
                done
                restore_saved_vids_and_strings
                restore_saved_strings
                return 1
            fi

            # 充电目标：先确保 Framework mCurrentFunctions 已是 0（若仍是 MTP/PTP 则发一次充电 svc）。
            FW_T=$(legacy_fw_current_mode) || FW_T="unreadable"
            case "$FW_T" in
                mtp|ptp)
                    legacy_no_adb_svc_once "" || true
                    TENTHS=25
                    while [ "$TENTHS" -gt 0 ]; do
                        FW_T=$(legacy_fw_current_mode) || FW_T="unreadable"
                        [ "$FW_T" != "mtp" ] && [ "$FW_T" != "ptp" ] && break
                        sleep 0.2 2>/dev/null || sleep 1
                        TENTHS=$((TENTHS - 1))
                    done
                    case "$FW_T" in mtp|ptp|unreadable) return 1 ;; esac
                    ;;
            esac
            legacy_restore_no_adb_links "$ORIG_LINKS"
            restore_saved_strings
            # 原基线为纯 none（零链接未绑定）时同步还原属性字符串，避免残留 mtp 触发下次重连自动拉链。
            if [ "$ORIG_SYSCFG" = "none" ] && [ -z "$ORIG_LINKS" ]; then
                setprop sys.usb.config none 2>/dev/null || true
            fi
            TENTHS=25
            while [ "$TENTHS" -gt 0 ]; do
                if legacy_no_adb_topology_ok "$ORIG_LINKS" "$SAVED_PID" "$SVC_ARG" "$ORIG_SYSCFG" "$SAVED_VID"; then
                    rm -f "$(usb_state_backup_file 2>/dev/null || true)" 2>/dev/null || true
                    return 0
                fi
                sleep 0.2 2>/dev/null || sleep 1
                TENTHS=$((TENTHS - 1))
            done
            return 1
        fi
    fi

    case "$PROP_MODE" in
        mtp) TRY=mtp ;;
        ptp) TRY=ptp ;;
        *) TRY=charging ;;
    esac

    local N=0
    while [ "$N" -lt 2 ]; do
        setprop vendor.usb.config '' 2>/dev/null || true
        clear_dangling_mtp_links
        # AOSP UsbDeviceManager.trySetEnabledFunctions skips setUsbConfig when the requested
        # functions string already equals mCurrentFunctionsStr (mCurrentFunctionsApplied=true).
        # After round 1 failed to rebuild links, a missing link cannot be restored by a bare
        # same-mode svc; bounce through charging once so init/UsbDeviceManager rebuild links.
        # Only runs when Framework reports the target mode already active (never on normal success).
        if [ "$N" -gt 0 ] && [ "$TRY" != "charging" ] &&
           [ "$(legacy_fw_current_mode 2>/dev/null || true)" = "$TRY" ]; then
            hal_svc_usb "" || true
            TENTHS=25
            while [ "$TENTHS" -gt 0 ]; do
                [ "$(legacy_fw_current_mode 2>/dev/null || true)" != "$TRY" ] && break
                sleep 0.2 2>/dev/null || sleep 1
                TENTHS=$((TENTHS - 1))
            done
        fi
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

# Remove Legacy symlinks pointing to a missing ffs.mtp/ffs.ptp function directory.
# UsbDeviceManager's svc usb setFunctions only rebuilds links in normal transitions;
# a dangling ffs.mtp left by an aborted relink must be removed explicitly so it is
# neither mistaken for a live MTP link nor carried into the next sharing session.
clear_dangling_mtp_links() {
    local l T
    [ -n "${CONFIG_PATH:-}" ] || return 0
    for l in "$CONFIG_PATH"/*; do
        [ -L "$l" ] || continue
        T=$(readlink "$l" 2>/dev/null || true)
        case "$T" in
            */functions/ffs.mtp|*/functions/ffs.ptp)
                if [ ! -d "$l" ]; then
                    rm -f "$l" 2>/dev/null || true
                fi
                ;;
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
            */functions/mtp.gs0|*/functions/ffs.mtp)
                [ -d "$l" ] && HAS_MTP=1
                ;;
            */functions/ptp.gs1|*/functions/ffs.ptp)
                [ -d "$l" ] && HAS_PTP=1
                ;;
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

# 准入被拒绝时报告具体原因：锁屏、解锁默认偏好、状态未核验或基线不受支持。
hal_admission_error() {
    if [ "${FW_LOCKED:-}" = true ]; then
        echo "Error: USB screen locked"
    elif [ "${FW_UNLOCKED:-}" = NON_ZERO ]; then
        echo "Error: USB default functions enabled"
    elif [ "${FW_APP:-}" != 1 ]; then
        echo "Error: Could not verify USB state"
    else
        echo "Error: Unsupported USB baseline"
    fi
}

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
    [ "$1" = mtp ] && [ -z "${ISO_USB_ORIG_PERSIST:-}" ] && [ "${ISO_USB_ORIG_MTP:-0}" = 0 ]
}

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
    [ "$V" = "$ISO_USB_ORIG_VENDOR" ] && hal_links_mtp_ok && hal_mtp_identity_ok && gadget_is_bound
}

hal_mtp_baseline_supported() {
    hal_mtp_policy_ok && [ "$FW_CUR" = MTP ] && [ "$FW_APP" = 1 ] && hal_mtp_topology_ok
}

# 静默写之后、派发 Framework svc 之前的只读复核：属性仍是我们写下的值，
# 并且物理拓扑与 Framework 目标都没有被外部改过。
# hal_links_mtp_ok 只认「恰好一个 ffs.mtp + 一个 ffs.adb、没有其它链接」，
# 因此 ROM 未跳过 usbd 而抢先链出 mass_storage.0（或外部插入 RNDIS）时会拦下。
hal_mtp_prepared_stable() {
    local V
    V=$(getprop vendor.usb.config 2>/dev/null) || return 1
    [ "$V" = "mass_storage" ] || return 1
    hal_links_mtp_ok && hal_mtp_identity_ok && gadget_is_bound || return 1
    hal_read_adb && [ "$FW_ADB" = 1 ] &&
        hal_read_framework && [ "$FW_LOCKED" = false ] && [ "$FW_UNLOCKED" = NONE ] &&
        [ "$FW_CUR" = MTP ] && [ "$FW_APP" = 1 ]
}

hal_mtp_restored_ok() {
    hal_mtp_topology_ok && hal_all_luns_empty && hal_mtp_policy_ok && [ "$FW_CUR" = MTP ] && [ "$FW_APP" = 1 ]
}

# 允许本次共享、纯 ADB 或仍在原 MTP 的中断现场，不在断线时重开文件传输。
hal_mtp_recovery_allowed() {
    hal_mtp_policy_ok && gadget_is_bound || return 1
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
    local VMODE_VAL
    VMODE_VAL=$(detect_base_function_mode)
    if [ "$(usb_hal_mode 2>/dev/null)" != "hal" ]; then
        local SYS_CFG CUR_LINKS L
        SYS_CFG=$(getprop sys.usb.config 2>/dev/null | tr -d '\r\n')
        # Legacy 无 ADB 时充电与 MTP 都映射到 mtp 字符串和 mtp.gs0 链接，按 Framework 目标区分。
        case "$SYS_CFG" in
            *adb*) ;;
            *)
                local FW_FN
                FW_FN=$(legacy_fw_current_mode) || FW_FN=""
                case "$FW_FN" in
                    mtp) VMODE_VAL="mtp" ;;
                    ptp) VMODE_VAL="ptp" ;;
                    charging) VMODE_VAL="charging" ;;
                esac
                ;;
        esac
        printf 'VMODE\t%s\n' "$VMODE_VAL" >> "$TMP" 2>/dev/null || true
        printf 'SYSCFG\t%s\n' "$SYS_CFG" >> "$TMP" 2>/dev/null || true
        CUR_LINKS=""
        for L in "$CONFIG_PATH"/*; do
            [ -L "$L" ] || continue
            L=$(basename "$(readlink "$L" 2>/dev/null)")
            case "$CUR_LINKS" in
                "") CUR_LINKS="$L" ;;
                *) CUR_LINKS="$CUR_LINKS,$L" ;;
            esac
        done
        printf 'BASELINKS\t%s\n' "$CUR_LINKS" >> "$TMP" 2>/dev/null || true
    else
        printf 'VMODE\t%s\n' "$VMODE_VAL" >> "$TMP" 2>/dev/null || true
    fi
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
    local TENTHS=$1; shift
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
