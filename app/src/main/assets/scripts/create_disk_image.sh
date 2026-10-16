#!/system/bin/sh
# 在**显式临时路径**上创建并格式化磁盘镜像。
#
# 为什么必须只操作临时路径：truncate 与 mkfs 会破坏目标内容。直接在最终文件上做，
# 一旦中途失败就会留下一个半格式化的成品，而它看起来像正常镜像。
# 调用方在格式化精确成功后才把它发布为最终文件名（publish_file.sh）。
#
# 参数：
#   $1 TEMP_PATH   临时文件绝对路径，必须以 .part 结尾
#   $2 SIZE_BYTES  字节数
#   $3 FSTYPE      exfat / vfat32 / ntfs / ext4 / f2fs / none

TEMP_PATH=$1
SIZE_BYTES=$2
FSTYPE=$3

# 安全闸门：拒绝任何不像临时路径的目标，避免误格式化已有镜像。
case "$TEMP_PATH" in
    *.part) ;;
    *)
        echo "Error: Refusing to format a non-temporary path"
        exit 1
        ;;
esac
if [ -z "$TEMP_PATH" ]; then
    echo "Error: Missing temporary path"
    exit 1
fi

case "$SIZE_BYTES" in
    ''|*[!0-9]*)
        echo "Error: Invalid size"
        exit 1
        ;;
esac
if [ "$SIZE_BYTES" -le 0 ]; then
    echo "Error: Invalid size"
    exit 1
fi

case "$FSTYPE" in
    vfat32|ntfs|ext4|f2fs|none) ;;
    *) FSTYPE=exfat ;;
esac

# 失败清理只作用于本次的临时文件：不使用通配符，不递归。
#
# 注意：文件**挂在 loop 上时它删不掉**（ETXTBSY，连 root 都失败），所以任何
# 错误分支都必须先 detach_loop 再调用本函数，否则残留会永久占用户空间。
cleanup_temp() {
    rm -f "$TEMP_PATH" 2>/dev/null || true
}

if ! truncate -s "$SIZE_BYTES" "$TEMP_PATH" 2>/dev/null; then
    echo "Error: Failed to create image with truncate"
    cleanup_temp
    exit 1
fi

# Raw image, historical behavior: no filesystem.
if [ "$FSTYPE" = "none" ]; then
    echo "Success"
    exit 0
fi

# First match wins: absolute vendor path, then PATH lookup.
resolve_tool() {
    if [ -x "/vendor/bin/$1" ]; then
        echo "/vendor/bin/$1"
        return 0
    fi
    command -v "$1" 2>/dev/null
}

# losetup 可执行文件，集中解析一次（多处使用）。
LOSETUP_BIN=$(command -v losetup 2>/dev/null)
if [ -z "$LOSETUP_BIN" ]; then LOSETUP_BIN=/system/bin/losetup; fi

# 该 loop 设备是否已绑定到指定文件。
#
# 只比对 (设备号, inode)：真机上出现过 `losetup -a` 的路径字段为空的情况
# （FUSE 上的临时文件解析不到 backing path），按路径匹配会在最需要它的场景失效。
loop_bound_to() {
    DEV=$1
    FILE=$2
    SET=$(stat -c '%d %i' "$FILE" 2>/dev/null) || return 1
    case "$SET" in
        ''|*[!0-9\ ]*) return 1 ;;
    esac
    FDEV=${SET%% *}
    FINO=${SET##* }
    [ -n "$FDEV" ] && [ -n "$FINO" ] || return 1
    "$LOSETUP_BIN" -a 2>/dev/null | grep -q "^$DEV: \[$FDEV\]:$FINO[[:space:]]"
}

# 把 $2 挂到 $1；返回 0 表示「已确认绑定」。
#
# 不能只看 losetup 的退出码：实测出现过「已挂载成功却返回非 0」。把它判成失败会
# 走进错误分支，而设备其实被占用 —— 临时文件随后删不掉（ETXTBSY），残留无法清理。
attach_verified() {
    DEV=$1
    FILE=$2
    if "$LOSETUP_BIN" "$DEV" "$FILE" 2>/dev/null; then
        return 0
    fi
    loop_bound_to "$DEV" "$FILE"
}

# 摘除后以内核列表确认结果；仍绑定或无法核验时保留临时文件并报错，由调用方处理。
detach_loop() {
    "$LOSETUP_BIN" -d "$1" 2>/dev/null || true
    if LOOP_STATE=$("$LOSETUP_BIN" -a 2>/dev/null); then
        if ! printf '%s\n' "$LOOP_STATE" | grep -q "^$1:"; then
            return 0
        fi
    fi
    echo "loop detach unconfirmed: device=$1 temp=$TEMP_PATH format_rc=${2:-not-run}" >&2
    echo "Error: Could not detach loop device"
    exit 1
}

# 在主 shell 内设置 LOOPDEV，让摘除失败直接终止整个创建流程。
attach_loop() {
    LOOPDEV=$("$LOSETUP_BIN" -f 2>/dev/null)
    if [ -z "$LOOPDEV" ]; then return 1; fi
    if ! attach_verified "$LOOPDEV" "$1"; then
        detach_loop "$LOOPDEV"
        return 1
    fi
    return 0
}

case "$FSTYPE" in
    exfat)
        TOOL=$(resolve_tool mkfs.exfat)
        if [ -z "$TOOL" ]; then
            echo "Error: exFAT formatting needs a missing tool (mkfs.exfat)"
            cleanup_temp
            exit 1
        fi
        if "$TOOL" "$TEMP_PATH" >/dev/null 2>&1; then
            echo "Success"
        else
            echo "Error: mkfs.exfat failed"
            cleanup_temp
            exit 1
        fi
        ;;
    vfat32)
        TOOL=$(resolve_tool newfs_msdos)
        if [ -z "$TOOL" ]; then
            TOOL=$(resolve_tool mkfs.vfat)
        fi
        if [ -z "$TOOL" ]; then
            echo "Error: FAT32 formatting needs a missing tool (newfs_msdos/mkfs.vfat)"
            cleanup_temp
            exit 1
        fi
        case "$TOOL" in
            *newfs_msdos)
                # newfs_msdos needs a block device: attach the image via loop.
                if ! attach_loop "$TEMP_PATH"; then
                    echo "Error: FAT32 formatting needs a free loop device"
                    cleanup_temp
                    exit 1
                fi
                # Sectors-per-cluster so small images still reach the 65525-cluster minimum.
                SECTORS=$((SIZE_BYTES / 512))
                SPC=1
                while [ $((SECTORS / SPC)) -gt 131072 ] && [ "$SPC" -lt 128 ]; do
                    SPC=$((SPC * 2))
                done
                "$TOOL" -F 32 -c "$SPC" "$LOOPDEV" >/dev/null 2>&1
                RC=$?
                detach_loop "$LOOPDEV" "$RC"
                if [ "$RC" -eq 0 ]; then
                    echo "Success"
                elif [ "$SIZE_BYTES" -lt 35651584 ]; then
                    echo "Error: FAT32_TOO_SMALL"
                    cleanup_temp
                    exit 1
                else
                    echo "Error: FAT32 formatting failed"
                    cleanup_temp
                    exit 1
                fi
                ;;
            *)
                # dosfstools mkfs.vfat works directly on files.
                if "$TOOL" -F 32 "$TEMP_PATH" >/dev/null 2>&1; then
                    echo "Success"
                elif [ "$SIZE_BYTES" -lt 35651584 ]; then
                    echo "Error: FAT32_TOO_SMALL"
                    cleanup_temp
                    exit 1
                else
                    echo "Error: FAT32 formatting failed"
                    cleanup_temp
                    exit 1
                fi
                ;;
        esac
        ;;
    ext4)
        TOOL=$(resolve_tool mkfs.ext4)
        if [ -z "$TOOL" ]; then
            TOOL=$(resolve_tool mke2fs)
        fi
        if [ -z "$TOOL" ]; then
            echo "Error: ext4 formatting needs a missing tool (mkfs.ext4)"
            cleanup_temp
            exit 1
        fi
        case "$TOOL" in
            *mke2fs*) set -- "$TOOL" -t ext4 -F "$TEMP_PATH" ;;
            *) set -- "$TOOL" -F "$TEMP_PATH" ;;
        esac
        if "$@" >/dev/null 2>&1; then
            echo "Success"
        else
            echo "Error: mkfs.ext4 failed"
            cleanup_temp
            exit 1
        fi
        ;;
    ntfs)
        TOOL=$(resolve_tool mkfs.ntfs)
        if [ -z "$TOOL" ]; then
            TOOL=$(resolve_tool mkntfs)
        fi
        if [ -z "$TOOL" ]; then
            echo "Error: NTFS formatting needs a missing tool (mkfs.ntfs)"
            cleanup_temp
            exit 1
        fi
        # -f 跳过清零，GB 级镜像也很快。
        #
        # 但 ntfs-3g 的 mkntfs（真机实测 v2017.3.23）对**普通文件**会直接拒绝：
        #   "t.img is not a block device. Refusing to make a filesystem here!"
        # 必须再加 -F（force）才肯写。其他实现的 mkfs.ntfs 可能不认识 -F，
        # 所以按「先 -f，失败再 -F -f」尝试，两种变体都能覆盖。
        if "$TOOL" -f "$TEMP_PATH" >/dev/null 2>&1; then
            echo "Success"
        elif "$TOOL" -F -f "$TEMP_PATH" >/dev/null 2>&1; then
            echo "Success"
        else
            echo "Error: mkfs.ntfs failed"
            cleanup_temp
            exit 1
        fi
        ;;
    f2fs)
        TOOL=$(resolve_tool mkfs.f2fs)
        if [ -z "$TOOL" ]; then
            echo "Error: F2FS formatting needs a missing tool (mkfs.f2fs)"
            cleanup_temp
            exit 1
        fi
        # Needs a block device: attach the image via loop.
        if ! attach_loop "$TEMP_PATH"; then
            echo "Error: F2FS formatting needs a free loop device"
            cleanup_temp
            exit 1
        fi
        "$TOOL" "$LOOPDEV" >/dev/null 2>&1
        RC=$?
        detach_loop "$LOOPDEV" "$RC"
        if [ "$RC" -eq 0 ]; then
            echo "Success"
        else
            echo "Error: mkfs.f2fs failed"
            cleanup_temp
            exit 1
        fi
        ;;
esac
exit 0
