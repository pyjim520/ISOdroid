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

# Run an official USB service call serially in a detached session and wait for completion.
# Switching to pure ADB or charging can restart USB/adbd and terminate the svc process itself
# after the binder call has already been delivered; waiting for the marker (bounded) avoids
# overlapping svc invocations while keeping the caller script alive in its own session.
hal_svc_usb() {
    local TARGET="$1"
    local MARK="/data/local/tmp/.isodroid_svc_done_$$"
    local SCRIPT="/data/local/tmp/.isodroid_svc_$$.sh"
    rm -f "$MARK" "$SCRIPT" 2>/dev/null || true
    if [ -n "$TARGET" ]; then
        printf '#!/system/bin/sh\nsvc usb setFunctions %s >/dev/null 2>&1\ntouch "%s"\n' "$TARGET" "$MARK" > "$SCRIPT"
    else
        printf '#!/system/bin/sh\nsvc usb setFunctions >/dev/null 2>&1\ntouch "%s"\n' "$MARK" > "$SCRIPT"
    fi
    chmod 755 "$SCRIPT" 2>/dev/null || true
    setsid sh "$SCRIPT" </dev/null >/dev/null 2>&1 &
    local TENTHS=80
    while [ "$TENTHS" -gt 0 ]; do
        [ -f "$MARK" ] && break
        sleep 0.1 2>/dev/null || sleep 1
        TENTHS=$((TENTHS - 1))
    done
    sleep 0.3 2>/dev/null || true
    rm -f "$MARK" "$SCRIPT" 2>/dev/null || true
    return 0
}

# Restore the user's pre-sharing USB base mode through the official UsbDeviceManager service
# (svc usb). Going through UsbDeviceManager updates its mCurrentFunctions state, which is the
# ONLY trigger that starts MtpService and broadcasts USB_STATE to the system and the host.
restore_user_usb_mode() {
    local VEND PROP_MODE TRY
    VEND=$(saved_vendor_usb_prop)
    PROP_MODE=$(saved_hal_base_mode)

    case "$PROP_MODE" in
        mtp) TRY=mtp ;;
        ptp) TRY=ptp ;;
        *) TRY=charging ;;
    esac

    local N=0
    while [ "$N" -lt 2 ]; do
        if [ "$(usb_hal_mode)" = "hal" ]; then
            # Clear vendor composition override and let the HAL settle before calling svc.
            # vendor.usb.config overrides the composition passed to the HAL independently of
            # mCurrentFunctions, so a composition change must finish before svc targets it.
            setprop vendor.usb.config '' 2>/dev/null || true
            sleep 2 2>/dev/null || sleep 2
            if [ "$TRY" != "charging" ]; then
                # mCurrentFunctions still records the user's pre-sharing mode even though the
                # vendor override changed the live links; UsbHandlerHal skips setEnabledFunctions
                # when mCurrentFunctions == target. Reset it to charging (FUNCTION_NONE) first.
                hal_svc_usb ""
            fi
        else
            setprop vendor.usb.config '' 2>/dev/null || true
        fi
        case "$TRY" in
            mtp) hal_svc_usb mtp || true ;;
            ptp) hal_svc_usb ptp || true ;;
            *) hal_svc_usb "" || true ;;
        esac

        TENTHS=50
        while [ "$TENTHS" -gt 0 ]; do
            if gadget_is_bound && ! our_link_present && base_topology_ok "$PROP_MODE"; then
                cleanup_stale_ms_links_for_charging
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

# On legacy ROMs where charging maps to sys.usb.config=adb, init links ffs.adb without
# removing other links. Once in the charging baseline, drop any stray mass_storage links.
cleanup_stale_ms_links_for_charging() {
    local l T BF A B KV KP
    [ -n "${CONFIG_PATH:-}" ] || return 0
    for l in "$CONFIG_PATH"/*; do
        [ -L "$l" ] || continue
        T=$(readlink "$l" 2>/dev/null || true)
        case "$T" in
            */functions/"$FUNC_NAME") rm -f "$l" 2>/dev/null || true ;;
        esac
    done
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

# Save the pre-sharing USB descriptor state (VID/PID and config symlinks) so
# turn_off_gadget.sh can restore it verbatim without relying on init re-runs.
# Stored in a regular filesystem directory: configfs forbids creating arbitrary files.
usb_state_backup_file() {
    if [ -n "${ISO_USB_STATE_FILE:-}" ]; then
        echo "$ISO_USB_STATE_FILE"
    else
        echo "/data/local/tmp/.isodroid_usb_state_$(basename "$G_DIR")"
    fi
}

# Save the pre-sharing USB base mode; when vendor.usb.config is empty, also record the user's
# pre-sharing non-mass_storage links so legacy mode restores exact topology.
save_usb_state() {
    local BF CUR_VID CUR_PID CUR_OSDESC FIELD VAL l L HM
    BF=$(usb_state_backup_file)
    CUR_VID=$(cat "$G_DIR/idVendor" 2>/dev/null | tr -d '\r\n')
    CUR_PID=$(cat "$G_DIR/idProduct" 2>/dev/null | tr -d '\r\n')
    CUR_OSDESC=$(cat "$G_DIR/os_desc/use" 2>/dev/null | tr -d '\r\n')
    CUR_SYS_USB_CFG=$(getprop sys.usb.config 2>/dev/null | tr -d '\r\n')
    HM=$(usb_hal_mode)
    printf 'VID\t%s\nPID\t%s\n' "$CUR_VID" "$CUR_PID" > "$BF" 2>/dev/null || true
    printf 'HALMODE\t%s\n' "$HM" >> "$BF" 2>/dev/null || true
    printf 'VMODE\t%s\n' "$(detect_base_function_mode)" >> "$BF" 2>/dev/null || true
    if [ "$HM" = "hal" ]; then
        CUR_VENDOR_PROP=$(getprop vendor.usb.config 2>/dev/null | tr -d '\r\n')
        case "$CUR_VENDOR_PROP" in *[!A-Za-z0-9,._-]*|none) CUR_VENDOR_PROP="" ;; esac
        printf 'VENDPROP\t%s\n' "$CUR_VENDOR_PROP" >> "$BF" 2>/dev/null || true
    fi
    case "$CUR_OSDESC" in 0|1) printf 'OSDESC\t%s\n' "$CUR_OSDESC" >> "$BF" 2>/dev/null || true ;; esac
    case "$CUR_SYS_USB_CFG" in *[!A-Za-z0-9,._-]*|"") ;; *) printf 'CFG\t%s\n' "$CUR_SYS_USB_CFG" >> "$BF" 2>/dev/null || true ;; esac
    for FIELD in manufacturer product serialnumber; do
        VAL=$(cat "$G_DIR/strings/0x409/$FIELD" 2>/dev/null || true)
        case "$VAL" in *"$(printf '\t')"*) continue ;; esac
        printf 'STR\t%s\t%s\n' "$FIELD" "$VAL" >> "$BF" 2>/dev/null || true
    done
    for l in "$CONFIG_PATH"/*; do
        [ -L "$l" ] || continue
        L=$(readlink "$l" 2>/dev/null) || continue
        printf 'LINK\t%s\t%s\n' "$(basename "$l")" "$L" >> "$BF" 2>/dev/null || true
    done
}

restore_usb_state() {
    local BF MS_REAL KIND A B l
    BF=$(usb_state_backup_file)
    if [ -f "$BF" ]; then
        MS_REAL=$(basename "$FUNC_PATH")
        # Clear current links so the restored set matches the snapshot 1:1.
        for l in "$CONFIG_PATH"/*; do
            [ -L "$l" ] && rm -f "$l" 2>/dev/null || true
        done
        while IFS="$(printf '\t')" read -r KIND A B; do
            case "$KIND" in
                VID) case "$A" in 0x*) echo "$A" > "$G_DIR/idVendor" 2>/dev/null || true ;; esac ;;
                PID) case "$A" in 0x*) echo "$A" > "$G_DIR/idProduct" 2>/dev/null || true ;; esac ;;
                OSDESC) case "$A" in 0|1) echo "$A" > "$G_DIR/os_desc/use" 2>/dev/null || true ;; esac ;;
                STR)
                    case "$A" in manufacturer|product|serialnumber) printf '%s' "$B" > "$G_DIR/strings/0x409/$A" 2>/dev/null || true ;; esac
                    ;;
                LINK)
                    case "$A" in *[!A-Za-z0-9._-]*|"") continue ;; esac
                    case "$B" in
                        */functions/"$MS_REAL") continue ;;
                        */functions/*) ln -s "$B" "$CONFIG_PATH/$A" 2>/dev/null || true ;;
                    esac
                    ;;
            esac
        done < "$BF"
        rm -f "$BF" 2>/dev/null || true
    fi
}

# Return the user baseline mode (mtp / ptp / charging) saved for HAL mode.
saved_hal_base_mode() {
    local BF
    BF=$(usb_state_backup_file)
    [ -f "$BF" ] || { echo "mtp"; return 0; }
    while IFS="$(printf '\t')" read -r KIND A; do
        if [ "$KIND" = "VMODE" ]; then
            case "$A" in mtp|ptp|charging) echo "$A"; return 0 ;; esac
        fi
    done < "$BF"
    echo "mtp"
}

# Return saved vendor.usb.config override (empty if unset).
saved_vendor_usb_prop() {
    local BF
    BF=$(usb_state_backup_file)
    [ -f "$BF" ] || return 0
    while IFS="$(printf '\t')" read -r KIND A; do
        [ "$KIND" = "VENDPROP" ] && { printf '%s\n' "$A"; return 0; }
    done < "$BF"
}

# Return the sys.usb.config saved at start of sharing (empty if unavailable).
saved_usb_config() {
    local BF
    BF=$(usb_state_backup_file)
    [ -f "$BF" ] || return 0
    while IFS="$(printf '\t')" read -r KIND A; do
        if [ "$KIND" = "CFG" ]; then
            printf '%s\n' "$A"
            return 0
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
        [ -e "$l" ] || continue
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
