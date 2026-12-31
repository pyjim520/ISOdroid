#!/system/bin/sh
# Eject a LUN WITHOUT touching UDC/configs.

LUN_ID=$1
# Clear the file path to eject the item
CLEAN_ID=$(printf '%s' "$LUN_ID" | tr -cd '0-9')
if [ -z "$CLEAN_ID" ]; then
    echo "Error: Invalid LUN id"
    exit 1
fi

usb_lock_acquire "eject" || {
    echo "Error: Another USB operation is still in progress"
    exit 1
}
trap 'usb_lock_release' EXIT
trap 'exit 1' INT TERM

gadget_locate || exit 1

# 已绑定和未绑定的 LUN 都直接通过写入 file 节点清空介质。
TARGET=$(lun_dir_for "$CLEAN_ID")
LUN_FILE="$TARGET/file"

if [ ! -f "$LUN_FILE" ]; then
    echo "Error: LUN not found"
    exit 1
fi

if echo "" > "$LUN_FILE" 2>/dev/null; then
    # Reset the LUN flags as well. Leaving cdrom=1 (or ro=1) on a LUN with no
    # medium makes the host enumerate a permanent *empty* optical drive, and
    # repeated mounts/ejects then shuffle the drive letters it assigns.
    echo 0 > "$TARGET/cdrom" 2>/dev/null || true
    echo 0 > "$TARGET/ro" 2>/dev/null || true
    echo "Success:$CLEAN_ID"
else
    echo "Error: Host locked this LUN (eject/unmount on the PC first, then retry)"
    exit 1
fi
