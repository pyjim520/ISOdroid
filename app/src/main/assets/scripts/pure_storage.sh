#!/system/bin/sh
# Pure F000 storage for HAL V2 ROMs where FF40 serves both charging and real MTP.
# RootManager prepends gadget_common.sh. Every transition goes through the vendor USB HAL F000 interface.
fail() { echo "Error: $1"; exit 1; }

client() {
    local result
    result=$(hal_mtp_timed 470 env CLASSPATH="$ISO_GADGET_APK" app_process /system/bin \
        io.github.pyjim520.isodroid.usb.GadgetClient "$1") || return 1
    echo "[usb] f000 $1 $result" >&2
    [ "$result" = "$2" ]
}

# shortcut: only the measured houji implementation; add profiles after independent device tests.
profile() {
    local digest
    [ "$(getprop ro.product.device)" = houji ] && [ "$(usb_hal_mode)" = hal ] || return 1
    digest=$(sha256sum /vendor/bin/hw/android.hardware.usb.gadget-service.qti) || return 1
    [ "${digest%% *}" = 5bbbe759f98daddd6f98bd6f13a89180d77009e0b73b4ad5a9e2798c0c6bd743 ] || return 1
    gadget_locate readonly || return 1
    [ "$G_DIR" = "$CONFIG_ROOT/usb_gadget/g1" ] && [ "$CONFIG_NAME" = b.1 ] &&
        [ "$FUNC_NAME" = mass_storage.0 ] && [ "$UDC_NAME" = a600000.dwc3 ] &&
        [ "$(getprop sys.usb.controller)" = "$UDC_NAME" ] &&
        [ "$(ls -d "$G_DIR"/configs/*)" = "$CONFIG_PATH" ] &&
        [ "$(ls -d "$G_DIR"/functions/mass_storage*)" = "$FUNC_PATH" ] &&
        [ "$(ls -d "$FUNC_PATH"/lun*)" = "$FUNC_PATH/lun.0" ] &&
        [ "$(cat "$FUNC_PATH/lun.0/removable")" = 1 ]
}

policy() {
    local vc pv
    vc=$(getprop vendor.usb.config) && pv=$(getprop persist.vendor.usb.config) &&
        [ -z "$vc$pv" ] && [ "$(getprop persist.sys.usb.config)" = none ] &&
        [ "$(getprop init.svc.usbd)" = stopped ] &&
        [ "$(getprop init.svc.vendor.usbgadget-hal)" = running ] &&
        hal_read_adb && [ "$FW_ADB" = 0 ] && hal_read_framework &&
        [ "$FW_UNLOCKED" = NONE ] && [ "$FW_APP" = 1 ] && [ "$FW_CUR" = "$1" ]
}

unlocked() {
    [ "$FW_LOCKED" = false ] || fail "USB screen locked"
}

# Reject extra, dangling or replaced functions. The HAL itself removes function0.
only_link() {
    local entry seen=0
    for entry in "$CONFIG_PATH"/*; do
        [ -L "$entry" ] || continue
        [ "$entry" = "$CONFIG_PATH/function0" ] && [ -n "$1" ] &&
            [ "$entry" -ef "$G_DIR/functions/$1" ] || return 1
        seen=1
    done
    if [ -z "$1" ]; then [ "$seen" = 0 ]; else [ "$seen" = 1 ]; fi
}

identity() {
    [ "$(cat "$G_DIR/idVendor")" = "$1" ] && [ "$(cat "$G_DIR/idProduct")" = "$2" ]
}

# UDC bound is sufficient: sharing may be started before a host cable is plugged in.
ff40() {
    gadget_is_bound && identity 0x2717 0xff40 &&
        only_link ffs.mtp && [ -L "$G_DIR/os_desc/b.1" ]
}

idle() {
    local u
    u=$(cat "$UDC_FILE") && [ -z "$u" ] && only_link "" && [ ! -L "$G_DIR/os_desc/b.1" ]
}

disc() {
    identity 0x05c6 0xf000 && only_link mass_storage.0 && [ ! -L "$G_DIR/os_desc/b.1" ]
}

medium() {
    local path
    path=$(cat "$L/file") && hal_same_backing "$path" "$IMAGE" &&
        [ "$(cat "$L/ro")" = 1 ] && [ "$(cat "$L/cdrom")" = 1 ]
}

# A callback alone is insufficient. Verify two separated physical + logical samples.
settle() {
    local ready=0
    while [ "$(usb_deadline_left_cs)" -gt 20 ]; do
        if ff40 && hal_all_luns_empty && policy "$1" && ff40; then
            [ "$ready" = 0 ] || return 0
            ready=1
        else
            ready=0
        fi
        usb_sleep_cs 25 || break
    done
    return 1
}

# An interrupted activation rolls back to charging.
cleanup() {
    trap - EXIT INT TERM
    if [ "$RELEASED" = 1 ] && policy CHARGING && client get 0:3; then
        if idle; then
            if ! hal_all_luns_empty && medium; then echo "" > "$L/file"; fi
            if hal_all_luns_empty; then
                echo 0 > "$L/cdrom"
                echo 0 > "$L/ro"
                client restore 4:0 || echo "[usb] f000 rollback needs recovery" >&2
            fi
        fi
    fi
    usb_lock_release
}

start_disc() {
    [ -f "$IMAGE" ] || fail "Missing backing path in selection"
    [ "$(usb_deadline_left_cs)" -ge 850 ] || fail "Not enough budget left to enable USB sharing safely"
    hal_all_luns_empty && ff40 && policy "$TARGET" || fail "USB mode conflict"
    unlocked
    client get 4:2 || fail "USB root capability unavailable"
    if [ "$TARGET" = MTP ]; then
        ff40 && policy MTP || fail "USB mode conflict"
        unlocked
        hal_svc_usb_once "" 250 || fail "USB mode did not restore cleanly"
        settle CHARGING || fail "USB mode did not restore cleanly"
    fi
    [ "$(usb_deadline_left_cs)" -ge 600 ] || fail "Not enough budget left to enable USB sharing safely"
    policy CHARGING && ff40 && hal_all_luns_empty || fail "USB mode conflict"
    unlocked
    client none 0:0 || fail "Could not verify USB state"
    RELEASED=1
    idle && client get 0:3 && policy CHARGING && idle && hal_all_luns_empty || fail "USB mode conflict"
    unlocked
    echo 1 > "$L/ro" && echo 1 > "$L/cdrom" && [ "$(cat "$L/ro")" = 1 ] &&
        [ "$(cat "$L/cdrom")" = 1 ] && echo "$IMAGE" > "$L/file" && medium ||
        fail "LUN flags did not match the requested values"
    policy CHARGING && idle && medium || fail "USB mode conflict"
    unlocked
    [ "$(usb_deadline_left_cs)" -ge 180 ] || fail "Not enough budget left to enable USB sharing safely"
    echo msc > "$CONFIG_PATH/strings/0x409/configuration" &&
        echo 0x05c6 > "$G_DIR/idVendor" && echo 0xf000 > "$G_DIR/idProduct" &&
        idle && ln -s "$FUNC_PATH" "$CONFIG_PATH/function0" && disc && medium ||
        fail "Could not enable USB gadget"
    # Once linked, the session decides the timeout outcome; media stays published until reconciled.
    RELEASED=0
    local u
    u=$(cat "$UDC_FILE") && [ -z "$u" ] && echo "$UDC_NAME" > "$UDC_FILE" ||
        fail "Could not enable USB gadget"
    local since=-1 now
    while [ "$(usb_deadline_left_cs)" -gt 0 ]; do
        now=$(usb_now_cs) || break
        disc && gadget_is_bound && medium || fail "USB mode conflict"
        [ "$since" -ge 0 ] || since=$now
        if [ "$now" -ge $((since + 60)) ]; then
            if policy CHARGING && disc && medium && gadget_is_bound; then
                if [ "$(udc_state)" = configured ]; then
                    echo "Success"
                else
                    echo "Success:waiting-host"
                fi
                return 0
            fi
            break
        fi
        usb_sleep_cs 20 || break
    done
    fail "Could not verify USB state after starting sharing"
}

stop_disc() {
    hal_all_luns_empty || fail "A LUN still holds media (eject it before stopping)"
    if ff40 && policy "$TARGET"; then return 0; fi
    policy CHARGING || fail "USB mode conflict"
    if ! ff40; then
        # Both published and interrupted NONE sessions require the same HAL handback.
        client get 0:3 && policy CHARGING && hal_all_luns_empty || fail "USB mode conflict"
        disc || idle || fail "USB mode conflict"
        [ "$(usb_deadline_left_cs)" -ge 300 ] || fail "USB mode did not restore cleanly"
        client restore 4:0 || fail "USB mode did not restore cleanly"
    fi
    settle CHARGING || fail "USB mode did not restore cleanly"
    if [ "$TARGET" = MTP ]; then
        # A direct F000 -> MTP leaves the old locked MtpServer alive on houji.
        client get 4:2 && policy CHARGING && ff40 && hal_all_luns_empty || fail "USB mode conflict"
        unlocked
        [ "$(usb_deadline_left_cs)" -ge 300 ] || fail "USB mode did not restore cleanly"
        hal_svc_usb_once mtp 250 && settle MTP || fail "USB mode did not restore cleanly"
    fi
}

[ -n "${ISO_GADGET_APK:-}" ] || fail "USB root capability unavailable"
if [ "$1" = probe ]; then
    profile && client get 4:2 || fail "USB root capability unavailable"
    echo Success
    exit 0
fi
case "$2" in
    f000_charge) TARGET=CHARGING ;;
    f000_mtp) TARGET=MTP ;;
    *) fail "Unsupported USB baseline" ;;
esac
usb_deadline_init "$3" || exit 1
usb_lock_acquire f000 || fail "Another USB operation is still in progress"
RELEASED=0
IMAGE=${4:-}
trap cleanup EXIT
trap 'exit 1' INT TERM
profile || fail "Unsupported USB baseline"
L="$FUNC_PATH/lun.0"
case "$1" in
    on) start_disc ;;
    off) stop_disc ;;
    *) fail "Unsupported USB baseline" ;;
esac
echo Success
