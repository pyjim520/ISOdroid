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
    case "$(getprop sys.usb.configfs 2>/dev/null | tr -d '\r\n')" in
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

# Restore the user's pre-sharing USB base mode through the official UsbDeviceManager service
# (svc usb). Going through UsbDeviceManager updates its mCurrentFunctions state, which is the
# ONLY trigger that starts MtpService and broadcasts USB_STATE to the system and the host.
restore_user_usb_mode() {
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
        if [ "$(usb_hal_mode)" = "hal" ]; then
            # Clearing vendor.usb.config triggers init's usbd service to apply the charging
            # composition through the USB Gadget HAL in a single re-enumeration. For the
            # charging baseline that transition alone restores the charging topology; issuing
            # an extra svc call on top of it re-enumerates the host a second time and breaks
            # active host device sessions.
            setprop vendor.usb.config '' 2>/dev/null || true
            TENTHS=20
            while [ "$TENTHS" -gt 0 ]; do
                [ -z "$(getprop vendor.usb.config 2>/dev/null | tr -d '\r\n')" ] && break
                sleep 0.1 2>/dev/null || sleep 1
                TENTHS=$((TENTHS - 1))
            done
            if [ "$TRY" = "charging" ]; then
                TENTHS=40
                while [ "$TENTHS" -gt 0 ]; do
                    if ! our_link_present && base_topology_ok "charging" && gadget_is_bound; then
                        sleep 1.5 2>/dev/null || sleep 1
                        break
                    fi
                    sleep 0.2 2>/dev/null || sleep 1
                    TENTHS=$((TENTHS - 1))
                done
                clear_managed_ms_links
                TENTHS=20
                while [ "$TENTHS" -gt 0 ]; do
                    if ! our_link_present && base_topology_ok "charging" && { gadget_is_bound || bind_gadget; }; then
                        restore_saved_vids_and_strings
                        restore_saved_strings
                        rm -f "$(usb_state_backup_file 2>/dev/null || true)" 2>/dev/null || true
                        return 0
                    fi
                    sleep 0.2 2>/dev/null || sleep 1
                    TENTHS=$((TENTHS - 1))
                done
                # Fallback for ROMs where clearing vendor.usb.config did not yield charging.
                hal_svc_usb "" || true
                clear_managed_ms_links
                N=$((N + 1))
                continue
            fi
            # MTP/PTP baseline: UsbDeviceManager skips setEnabledFunctions when
            # mCurrentFunctions already equals the target, so reset it to charging (0)
            # first. Clearing vendor.usb.config above already moved the live links to
            # charging, so this svc updates mCurrentFunctions without another switch.
            hal_svc_usb "" || true
            TENTHS=30
            while [ "$TENTHS" -gt 0 ]; do
                if base_topology_ok "charging" && ! our_link_present; then
                    sleep 1.5 2>/dev/null || sleep 1
                    break
                fi
                sleep 0.2 2>/dev/null || sleep 1
                TENTHS=$((TENTHS - 1))
            done
        else
            setprop vendor.usb.config '' 2>/dev/null || true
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
    ensure_modules
    ensure_configfs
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
    echo "[diag] selinux=$(getenforce 2>/dev/null)"
    echo "[diag] avc='$(dmesg 2>/dev/null | grep 'avc:' | tail -6 | tr '\n' '|')'"
}
