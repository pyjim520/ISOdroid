#!/system/bin/sh
#!/system/bin/sh
# Shared helpers for ISOdroid USB gadget scripts.
# This file is prepended by RootManager before every script, so do NOT
# execute it directly.
#
# Hard-won rules:
# - SINGLE bind/unbind each, NEVER retry loops: hammering UDC writes races
#   the HAL and panics the kernel (use-after-free in android_work -> reboot).
# - Operate INSIDE Android's g1: creating a g2 gadget fails with ENOMEM
#   while g1 holds the controller, and the HAL anchors ADB there anyway.
# - Status is always the LAST stdout line: RootManager merges stderr after
#   stdout, so keep helper stderr silent (2>/dev/null) or parsing breaks.

# Log a gadget-related message to stderr.
gadget_log() {
    echo "[isodroid] $1" >&2
}

# Find the running vendor USB HAL init service name (e.g. vendor.usb-hal-1-2).
detect_usb_hal_service() {
    USB_HAL_SERVICE=$(getprop 2>/dev/null | grep '^\[init\.svc\.vendor\.usb-hal' | grep '\]: \[running\]' | head -n1 | sed 's/^\[init\.svc\.//' | sed 's/\].*//')
    if [ -z "$USB_HAL_SERVICE" ]; then
        USB_HAL_SERVICE=$(getprop 2>/dev/null | grep '^\[init\.svc\.android\.hardware\.usb' | grep '\]: \[running\]' | head -n1 | sed 's/^\[init\.svc\.//' | sed 's/\].*//')
    fi
}

# Temporarily quiesce the vendor USB HAL so configfs links stay deterministic.
quiesce_usb_hal() {
    HAL_QUIESCED=0
    detect_usb_hal_service
    if [ -n "$USB_HAL_SERVICE" ]; then
        stop "$USB_HAL_SERVICE" >/dev/null 2>&1 || true
        sleep 0.3 2>/dev/null || sleep 1
        HAL_QUIESCED=1
    fi
}

# Restart the vendor USB HAL after gadget configuration settles.
resume_usb_hal() {
    if [ "${HAL_QUIESCED:-0}" = "1" ] && [ -n "${USB_HAL_SERVICE:-}" ]; then
        start "$USB_HAL_SERVICE" >/dev/null 2>&1 || true
        sleep 0.5 2>/dev/null || sleep 1
    fi
    HAL_QUIESCED=0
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

save_usb_state() {
    local BF CUR_VID CUR_PID CUR_OSDESC FIELD VAL l L
    BF=$(usb_state_backup_file)
    CUR_VID=$(cat "$G_DIR/idVendor" 2>/dev/null | tr -d '\r\n')
    CUR_PID=$(cat "$G_DIR/idProduct" 2>/dev/null | tr -d '\r\n')
    CUR_OSDESC=$(cat "$G_DIR/os_desc/use" 2>/dev/null | tr -d '\r\n')
    printf 'VID\t%s\nPID\t%s\n' "$CUR_VID" "$CUR_PID" > "$BF" 2>/dev/null || true
    case "$CUR_OSDESC" in 0|1) printf 'OSDESC\t%s\n' "$CUR_OSDESC" >> "$BF" 2>/dev/null || true ;; esac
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

# Select a PID distinct from the everyday MTP pair so host drivers do not
# apply cached or PID-specific composite bindings (e.g. PID_ff48 MI_01 fixed to ADB).
apply_sharing_usb_ids() {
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

# Clear the active UDC binding to detach the gadget from the host controller.
unbind_gadget() {
    if [ -f "$UDC_FILE" ]; then
        echo "" > "$UDC_FILE" 2>/dev/null || true
    fi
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

# Check if the UDC state matches the expected value.
udc_state_is() {
    CUR=$(udc_state) || return 1
    [ "$CUR" = "$1" ]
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
# from the app log alone (the UI only shows the first line).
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
