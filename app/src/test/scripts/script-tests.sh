#!/usr/bin/env bash
# 脚本级测试台：在假 configfs 与工具替身上验证 USB 控制、格式化与 loop 释放。
#
# 为什么需要它：这两处缺陷（链接缺失时漏报占用、批量启动带着旧介质一起绑定）
# 都只在「configfs 处于异常残留状态」时出现，真机很难构造。用假树可以把这些
# 状态精确造出来，并把「必须拒绝」的行为钉成断言。
#
# 生产调用方式：RootManager 把 gadget_common.sh 与本脚本**拼接**后交给 sh 执行，
# 所以测试台也必须拼接，否则 gadget_locate 等函数不存在。
#
# 用法：bash app/src/test/scripts/script-tests.sh
set -u

SRC_DIR="$(cd "$(dirname "$0")/../../main/assets/scripts" && pwd)"
WORK="$(mktemp -d)"
PASS=0
FAIL=0

# 收尾：清临时树；并清掉子脚本可能在 CWD 留下的相对路径文件（如 UDC），
# 避免测试污染仓库根。
cleanup() { rm -rf "$WORK"; rm -f "$PWD/UDC"; }
trap cleanup EXIT

# 测试树中的状态推进由替身文件与轮询计数决定，无需真实等待；
# PATH 级替身确保 sh 子进程同样命中，使超时分支与成功分支都按计数走完。
mkdir -p "$WORK/test-bin"
printf '#!/bin/sh\nexit 0\n' > "$WORK/test-bin/sleep"
# Legacy tests run with configfs=1 fake trees. Provide a generic svc usb / setsid stub that
# simulates official UsbDeviceManager restoring symlinks per $ISO_FAKE_MODE_FILE (default mtp).
cat > "$WORK/test-bin/setsid" <<'SHIM'
#!/bin/sh
exec "$@"
SHIM
cat > "$WORK/test-bin/svc" <<'SHIM'
#!/bin/sh
[ "$1" = "usb" ] || exit 0
ROOT="$FAKE_ROOT"
if [ -n "${FAKE_SVC_COUNT_FILE:-}" ]; then
    N=$(cat "$FAKE_SVC_COUNT_FILE" 2>/dev/null || echo 0)
    printf '%s' "$((N + 1))" > "$FAKE_SVC_COUNT_FILE"
fi
G="$ROOT/usb_gadget/g1"
CFG="$G/configs/b.1"
MODE="${3:-charging}"
for l in "$CFG"/*; do [ -L "$l" ] && rm -f "$l"; done
if [ -f "$ROOT/hal_marker" ]; then
    case "$MODE" in
        mtp) ln -s "$G/functions/ffs.mtp" "$CFG/function0"; ln -s "$G/functions/ffs.adb" "$CFG/function1"; printf '0xff48' > "$G/idProduct" ;;
        ptp) ln -s "$G/functions/ffs.ptp" "$CFG/function0"; ln -s "$G/functions/ffs.adb" "$CFG/function1"; printf '0xff18' > "$G/idProduct" ;;
        adb|charging)
            VP=$(cat "$ROOT/props/vendor.usb.config" 2>/dev/null)
            if [ "$VP" = "mass_storage" ]; then
                ln -s "$G/functions/ffs.adb" "$CFG/function0"
                ln -s "$G/functions/mass_storage.0" "$CFG/function2"
                printf '0x9015' > "$G/idProduct"
            else
                ln -s "$G/functions/ffs.adb" "$CFG/function0"
                printf '0x4e11' > "$G/idProduct"
            fi
            ;;
    esac
    printf 'fake-udc' > "$G/UDC"
    printf 'configured' > "$ROOT/class/udc/fake-udc/state"
else
    mkdir -p "$G/functions/ffs.adb" "$G/functions/mtp.gs0"
    case "$MODE" in
        mtp)
            ln -s "../../functions/mtp.gs0" "$CFG/f1"
            ln -s "../../functions/ffs.adb" "$CFG/f2"
            printf '0xff48' > "$G/idProduct"
            printf 'mtp,adb' > "$ROOT/sys_cfg"
            ;;
        ptp)
            mkdir -p "$G/functions/ffs.ptp"
            ln -s "../../functions/ffs.ptp" "$CFG/f1"
            ln -s "../../functions/ffs.adb" "$CFG/f2"
            printf '0xff18' > "$G/idProduct"
            printf 'ptp,adb' > "$ROOT/sys_cfg"
            ;;
        *)
            ln -s "../../functions/ffs.adb" "$CFG/f1"
            printf '0x4ee7' > "$G/idProduct"
            printf 'adb' > "$ROOT/sys_cfg"
            ;;
    esac
    U=$(ls "$ROOT/class/udc" 2>/dev/null | head -n 1)
    [ -z "$U" ] && U="fake-udc"
    printf '%s' "$U" > "$G/UDC"
    [ -d "$ROOT/class/udc/$U" ] && printf 'configured' > "$ROOT/class/udc/$U/state"
fi
exit 0
SHIM
cat > "$WORK/test-bin/getprop" <<'SHIM'
#!/bin/sh
ROOT="$FAKE_ROOT"
if [ "$1" = "sys.usb.config" ] && [ -f "$ROOT/sys_cfg" ]; then cat "$ROOT/sys_cfg"; exit 0; fi
[ -n "$ROOT" ] && [ -f "$ROOT/prop_$1" ] && { cat "$ROOT/prop_$1"; exit 0; }
exit 0
SHIM
chmod +x "$WORK/test-bin/"*
export PATH="$WORK/test-bin:$PATH"

# 把脚本里的绝对根路径替换成假树。
# 注意 /config 只在其后紧跟 / 或位于行尾时替换：写成 s#/config#...#g 会把
# "$G_DIR"/configs/* 也改掉，链接扫描就会静默失配。
ROOT_SUBST() {
    sed -e "s#/sys/class/udc#$1/class/udc#g" \
        -e "s#/data/local/tmp#$1/tmp#g" \
        -e "s#/sys/kernel/config#$1#g" \
        -e "s#/config/#$1/#g" \
        -e "s#/config\$#$1#g"
}

# 造一棵可用的假 configfs 树。$1 根目录  $2 是否建立受管链接(yes/no)
make_tree() {
    local root="$1" link="$2"
    rm -rf "$root"
    mkdir -p "$root/tmp" \
             "$root/usb_gadget/g1/functions/mass_storage.0" \
             "$root/usb_gadget/g1/configs/b.1" \
             "$root/usb_gadget/g1/strings/0x409"
    export FAKE_ROOT="$root" FAKE_SYS_USB_CFG_FILE="$root/sys_cfg"
    printf '1' > "$root/prop_sys.usb.configfs"
    printf 'mtp,adb' > "$root/sys_cfg"
    rm -f "$root/hal_marker"
    printf 'ORIG_SERIAL' > "$root/usb_gadget/g1/strings/0x409/serialnumber"
    : > "$root/usb_gadget/g1/UDC"
    # 假 UDC：detect_udc_name 从 /sys/class/udc 取第一个名字，
    # bind_gadget 之后靠 udc_state 轮询绑定结果。
    mkdir -p "$root/class/udc/fake-udc"
    printf 'not attached' > "$root/class/udc/fake-udc/state"
    if [ "$link" = "yes" ]; then
        ln -s "../../functions/mass_storage.0" \
              "$root/usb_gadget/g1/configs/b.1/mass_storage.0"
        if [ ! -L "$root/usb_gadget/g1/configs/b.1/mass_storage.0" ]; then
            echo "测试环境必须支持符号链接；Git Bash 请使用 MSYS=winsymlinks:nativestrict" >&2
            exit 1
        fi
    fi
    printf 'mtp' > "$root/fake_mode"
    : > "$root/legacy_prop_cfg"
    export FAKE_COMMON_ROOT="$root"
    export FAKE_COMMON_ROOT="$root"
}

TAB=$(printf '	')

# 用 printf 构造固定元组，避免脚本里写制表符被编辑器/工具改成空格。
# 生产端 RootManager 就是用 \t 连接的，这里是同一契约。
tuple() { printf '%s	%s	%s	%s' "$1" "$2" "$3" "$4"; }

LUN_DIR() { printf '%s' "$1/usb_gadget/g1/functions/mass_storage.0/lun.$2"; }

add_lun() {
    local root="$1" idx="$2" backing="$3" d
    d="$(LUN_DIR "$root" "$idx")"
    mkdir -p "$d"
    printf '%s' "$backing" > "$d/file"
    printf '1' > "$d/ro"
    printf '0' > "$d/cdrom"
}

# 造一个真实存在的 backing 文件；脚本会校验它存在。
mkbacking() {
    mkdir -p "$WORK/media"
    : > "$WORK/media/$1"
    printf '%s' "$WORK/media/$1"
}

# 与 RootManager 相同，快照与写脚本复用同一套 Framework 解析。
mk_read() {
    { ROOT_SUBST "$1" < "$SRC_DIR/gadget_common.sh"; ROOT_SUBST "$1" < "$SRC_DIR/read_gadget_state.sh"; } > "$2"
}

# 组装可执行的 turn_on_gadget.sh：先 common，再脚本（与生产一致）
mk_on() {
    { ROOT_SUBST "$1" < "$SRC_DIR/gadget_common.sh"; ROOT_SUBST "$1" < "$SRC_DIR/turn_on_gadget.sh"; } > "$2"
}

mk_mount() {
    { ROOT_SUBST "$1" < "$SRC_DIR/gadget_common.sh"; ROOT_SUBST "$1" < "$SRC_DIR/mount_item.sh"; } > "$2"
}

mk_off() {
    { ROOT_SUBST "$1" < "$SRC_DIR/gadget_common.sh"; ROOT_SUBST "$1" < "$SRC_DIR/turn_off_gadget.sh"; } > "$2"
}

mk_eject() {
    { ROOT_SUBST "$1" < "$SRC_DIR/gadget_common.sh"; ROOT_SUBST "$1" < "$SRC_DIR/eject_item.sh"; } > "$2"
}

check() {
    local label="$1" expected="$2" actual="$3"
    if [ "$expected" = "$actual" ]; then
        echo "  PASS  $label"; PASS=$((PASS + 1))
    else
        echo "  FAIL  $label"
        echo "        expected: [$expected]"
        echo "        actual  : [$actual]"
        FAIL=$((FAIL + 1))
    fi
}

contains() {
    local label="$1" needle="$2" haystack="$3"
    case "$haystack" in
        *"$needle"*) echo "  PASS  $label"; PASS=$((PASS + 1)) ;;
        *) echo "  FAIL  $label"; echo "        missing: $needle"
           echo "        output : $(printf '%s' "$haystack" | tr '\n' '|')"; FAIL=$((FAIL + 1)) ;;
    esac
}

# 协议字段（相对 STATE 行 1-based）：1=STATE 2=udcBound 3=managedLinkPresent 4=udcState 5=lunCount
field() {
    local SLINE
    SLINE=$(printf '%s\n' "$1" | grep -n '^STATE$' | tail -n1 | cut -d: -f1)
    [ -z "$SLINE" ] && SLINE=1
    printf '%s' "$1" | sed -n "$((SLINE + $2 - 1))p"
}

# A2 协议（23 + 5N 行、单行 Success 收尾、无 EXT/EndEXT）的命名字段 helper。
#
# dev_field <快照> <1..11>：设备块第 k 行（k=1 即 dev[0]）。
#   设备块起始行 = STATE行 + 4 + 5*lunCount + 1，故第 k 个字段 = STATE行 + 4 + 5*lunCount + k。
#   dev 索引：1=vendorUsbConfig 2=persistVendorUsbConfig 3=sysUsbConfigfs 4=sysUsbConfig
#             5=adbShape 6=mtpLinkCount 7=mtpLinkForm 8=ptpLinkPresent
#             9=otherFunctionPresent 10=vidPid 11=persistSysUsbConfig
dev_field() {
    local SLINE LC
    SLINE=$(printf '%s\n' "$1" | grep -n '^STATE$' | tail -n1 | cut -d: -f1)
    [ -z "$SLINE" ] && SLINE=1
    LC=$(printf '%s\n' "$1" | sed -n "$((SLINE + 4))p")
    case "$LC" in ''|*[!0-9]*) LC=0 ;; esac
    printf '%s\n' "$1" | sed -n "$((SLINE + 4 + 5 * LC + $2))p"
}

# fw_field <快照> <1..6>：Framework 块第 k 行（k=1 即 fw[0]）。
#   协议末尾固定是 fw 6 行 + Success 1 行，末行 Success 行号为 ENDL 时 fw[k] = ENDL - 7 + k。
#   fw 索引：1=fwValid 2=fwCurrentFunctions 3=fwCurrentApplied 4=fwUnlockedMode
#            5=fwScreenLocked 6=fwAdbEnabled
fw_field() {
    local ENDL
    ENDL=$(printf '%s\n' "$1" | grep -n '^Success$' | tail -n1 | cut -d: -f1)
    [ -z "$ENDL" ] && { printf '%s\n' "<missing>"; return 0; }
    printf '%s\n' "$1" | sed -n "$((ENDL - 7 + $2))p"
}

# snap_total_lines <快照>：从 STATE 行到末尾的行数，成功协议应等于 23 + 5*lunCount。
snap_total_lines() {
    printf '%s\n' "$1" | awk '/^STATE$/ && !s { s = NR } END { if (s) print NR - s + 1; else print 0 }'
}

echo "=== 缺陷 1：链接缺失时仍必须报告 function 的占用 ==="
R="$WORK/t1"; make_tree "$R" no
mk_read "$R" "$WORK/read1.sh"
add_lun "$R" 0 "/media/keep.iso"
OUT=$(sh "$WORK/read1.sh" 2>&1)
contains "链接缺失但 lun.0 有介质时仍报出该路径" "/media/keep.iso" "$OUT"
check "lunCount 为 1" "1" "$(field "$OUT" 5)"
check "managedLinkPresent 如实为 0" "0" "$(field "$OUT" 3)"

echo
echo "=== 缺陷 1b：链接存在时行为不变 ==="
R="$WORK/t2"; make_tree "$R" yes
mk_read "$R" "$WORK/read2.sh"
add_lun "$R" 0 "/media/keep.iso"
OUT=$(sh "$WORK/read2.sh" 2>&1)
contains "链接存在时报告介质" "/media/keep.iso" "$OUT"
check "managedLinkPresent 为 1" "1" "$(field "$OUT" 3)"
check "lunCount 为 1" "1" "$(field "$OUT" 5)"

echo
echo "=== 缺陷 1c：多个 mass_storage function 且无链接 -> 必须报错 ==="
R="$WORK/t3"; make_tree "$R" no
mkdir -p "$R/usb_gadget/g1/functions/mass_storage.1"
mk_read "$R" "$WORK/read3.sh"
OUT=$(sh "$WORK/read3.sh" 2>&1)
contains "候选不唯一时明确报错而不是任选" "Error: Multiple mass_storage functions" "$OUT"

echo
echo "=== 缺陷 2：批量启动必须拒绝非本次选中的旧介质 ==="
R="$WORK/t4"; make_tree "$R" yes
add_lun "$R" 1 "/media/leftover.img"
mk_on "$R" "$WORK/on4.sh"
NEW=$(mkbacking new.iso)
OUT=$(sh "$WORK/on4.sh" 1 mfr prod ser 1 "$(tuple "$NEW" new.iso 0 0)" 2>&1)
contains "发现 lun.1 旧介质时拒绝启动" "Error: LUN 1 still holds media" "$OUT"
check "被拒绝时 UDC 仍为空（未绑定）" "" "$(cat "$R/usb_gadget/g1/UDC")"
check "lun.1 的旧介质未被改写" "/media/leftover.img" "$(cat "$(LUN_DIR "$R" 1)/file")"

echo
echo "=== 缺陷 2b：仅本次要用的槽位有旧介质 -> 允许覆写 ==="
R="$WORK/t5"; make_tree "$R" yes
add_lun "$R" 0 "/media/old.img"
mk_on "$R" "$WORK/on5.sh"
NEW=$(mkbacking new2.iso)
OUT=$(sh "$WORK/on5.sh" 1 mfr prod ser 1 "$(tuple "$NEW" new2.iso 0 0)" 2>&1)
check "lun.0 被覆写为本次选中" "$NEW" "$(cat "$(LUN_DIR "$R" 0)/file")"
check "ro 为 0（可写）" "0" "$(cat "$(LUN_DIR "$R" 0)/ro")"

echo
echo "=== 缺陷 2c：超出本次范围的更高编号槽位同样必须被拒绝 ==="
R="$WORK/t9"; make_tree "$R" yes
add_lun "$R" 3 "/media/high.img"
mk_on "$R" "$WORK/on9.sh"
F=$(mkbacking f.iso)
OUT=$(sh "$WORK/on9.sh" 1 mfr prod ser 1 "$(tuple "$F" f.iso 0 0)" 2>&1)
contains "lun.3 的旧介质触发拒绝" "Error: LUN 3 still holds media" "$OUT"
check "lun.3 未被改写" "/media/high.img" "$(cat "$(LUN_DIR "$R" 3)/file")"

echo
echo "=== 缺陷 5：CD-ROM 必须强制只读，且 flags 必须核验 ==="
R="$WORK/t6"; make_tree "$R" yes
mk_on "$R" "$WORK/on6.sh"
ISO=$(mkbacking a.iso)
OUT=$(sh "$WORK/on6.sh" 1 mfr prod ser 1 "$(tuple "$ISO" a.iso 0 1)" 2>&1)
check "cdrom=1 时 ro 被强制为 1" "1" "$(cat "$(LUN_DIR "$R" 0)/ro")"
check "cdrom 为 1" "1" "$(cat "$(LUN_DIR "$R" 0)/cdrom")"

echo
echo "=== 缺陷 5b：可写请求必须真的可写（空值不再被当只读）==="
R="$WORK/t7"; make_tree "$R" yes
mk_on "$R" "$WORK/on7.sh"
IMG=$(mkbacking w.img)
OUT=$(sh "$WORK/on7.sh" 1 mfr prod ser 1 "$(tuple "$IMG" w.img 0 0)" 2>&1)
check "ro=0 请求得到 ro=0" "0" "$(cat "$(LUN_DIR "$R" 0)/ro")"

echo
echo "=== 缺陷 5c：只读请求得到只读 ==="
R="$WORK/t10"; make_tree "$R" yes
mk_on "$R" "$WORK/on10.sh"
IMG2=$(mkbacking r.img)
OUT=$(sh "$WORK/on10.sh" 1 mfr prod ser 1 "$(tuple "$IMG2" r.img 1 0)" 2>&1)
check "ro=1 请求得到 ro=1" "1" "$(cat "$(LUN_DIR "$R" 0)/ro")"

echo
echo "=== 前置校验：不存在的 backing 必须在触碰设备前被拒绝 ==="
R="$WORK/t8"; make_tree "$R" yes
mk_on "$R" "$WORK/on8.sh"
OUT=$(sh "$WORK/on8.sh" 1 mfr prod ser 1 "$(tuple /media/nope.iso nope.iso 0 0)" 2>&1)
contains "拒绝不存在的 backing" "Error: Backing file not found" "$OUT"
check "拒绝时 UDC 仍为空" "" "$(cat "$R/usb_gadget/g1/UDC")"

echo
echo "=== 启用：gadget 已 bound 时 configfs 拒绝建链接（EINVAL），必须解绑后重链 ==="
# 背景（真机实测）：configfs 在 gadget 已 bound 时对 configs/ 下的 ln -s 返回 EINVAL
# （root 也一样）；Android USB HAL 会在解绑约 300ms 后自行把 g1 重绑回 UDC。
# 旧实现把解绑放在流程最前面，走到 ln 时已 bound，启用必然失败。
R="$WORK/relink-bound"; make_tree "$R" no
printf 'fake-udc' > "$R/usb_gadget/g1/UDC"
mkdir -p "$WORK/lnbin"
REAL_LN=$(command -v ln)
cat > "$WORK/lnbin/ln" <<SHIM
#!/bin/sh
# 只有 UDC 为空（未 bound）时才允许在 configs/ 下建链接，否则模拟内核 EINVAL。
# 注意：解绑是 `echo "" > UDC`，文件里仍有一个换行，所以判「去掉空白后是否还有内容」。
if [ -n "$(cat "\${FAKE_UDC_FILE:-/dev/null}" 2>/dev/null | tr -d '[:space:]')" ]; then
    case "\$*" in
        *configs*) echo "ln: Invalid argument" >&2; exit 1 ;;
    esac
fi
exec "$REAL_LN" "\$@"
SHIM
chmod +x "$WORK/lnbin/ln"
mk_on "$R" "$WORK/on-relink.sh"
RL=$(mkbacking relink.img)
OUT=$(cd "$WORK" && PATH="$WORK/lnbin:$PATH" FAKE_UDC_FILE="$R/usb_gadget/g1/UDC" \
      sh "$WORK/on-relink.sh" 1 mfr prod ser 1 "$(tuple "$RL" relink.img 0 0)" 2>&1)
contains "bound 状态下仍能完成链接" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
check "链接已建立在 f2" "yes" "$([ -L "$R/usb_gadget/g1/configs/b.1/f2" ] && echo yes || echo no)"
check "结束后重新绑定 UDC" "fake-udc" "$(cat "$R/usb_gadget/g1/UDC")"

echo
echo "=== 启用：原生属性规则未生效时回退手动建链接，单次失败可在重试中恢复 ==="
R="$WORK/relink-retry"; make_tree "$R" no
printf 'fake-udc' > "$R/usb_gadget/g1/UDC"
mkdir -p "$WORK/lnretry" "$WORK/emptybin"
cat > "$WORK/emptybin/setprop" <<'SETPROP_SHIM'
#!/bin/sh
exit 0
SETPROP_SHIM
chmod +x "$WORK/emptybin/setprop"
cat > "$WORK/lnretry/ln" <<SHIM
#!/bin/sh
case "\$*" in
    */configs/b.1/f2)
        printf 'x\n' >> "\${FAKE_LN_COUNT:?}"
        if [ "\$(wc -l < "\$FAKE_LN_COUNT" | tr -d ' ')" -eq 1 ]; then exit 1; fi
        ;;
esac
exec "$REAL_LN" "\$@"
SHIM
chmod +x "$WORK/lnretry/ln"
mk_on "$R" "$WORK/on-retry.sh"
RT=$(mkbacking retry.img)
CNT="$WORK/ln-count"; rm -f "$CNT"
OUT=$(cd "$WORK" && PATH="$WORK/lnretry:$WORK/emptybin:$PATH" FAKE_LN_COUNT="$CNT" \
      sh "$WORK/on-retry.sh" 1 mfr prod ser 1 "$(tuple "$RT" retry.img 0 0)" 2>&1)
contains "一次失败后重试成功" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
check "重试后链接已建立在 f2" "yes" "$([ -L "$R/usb_gadget/g1/configs/b.1/f2" ] && echo yes || echo no)"


echo
echo "=== 单项挂载：关键标志写失败必须在发布介质前终止 ==="
for FLAG in ro cdrom; do
    R="$WORK/mount-$FLAG"; make_tree "$R" yes
    add_lun "$R" 0 ""
    D=$(LUN_DIR "$R" 0)
    rm "$D/$FLAG"
    mkdir "$D/$FLAG"
    printf 'fake-udc' > "$R/usb_gadget/g1/UDC"
    mk_mount "$R" "$WORK/mount-$FLAG.sh"
    IMG=$(mkbacking "mount-$FLAG.img")
    OUT=$(sh "$WORK/mount-$FLAG.sh" "$IMG" data Disk "$IMG" 0 0 0 2>&1)
    contains "$FLAG 拒写返回错误" "Error: Could not set" "$OUT"
    check "$FLAG 拒写不得装入 backing" "" "$(cat "$D/file")"
done

echo
echo "=== 停止：有介质时不得直接解绑 ==="
R="$WORK/stop"; make_tree "$R" yes
add_lun "$R" 0 "/media/locked.img"
printf 'fake-udc' > "$R/usb_gadget/g1/UDC"
mk_off "$R" "$WORK/off.sh"
OUT=$(sh "$WORK/off.sh" 2>&1)
contains "介质未弹出时拒绝关闭" "Error: A LUN still holds media" "$OUT"
check "拒绝关闭保留 UDC" "fake-udc" "$(cat "$R/usb_gadget/g1/UDC")"
check "拒绝关闭保留介质" "/media/locked.img" "$(cat "$(LUN_DIR "$R" 0)/file")"

echo
echo "=== 停止：移除本 mass_storage 链接并保留无关 function 链接 ==="
printf '\n' > "$(LUN_DIR "$R" 0)/file"
mkdir -p "$R/usb_gadget/g1/functions/mass_storage.1"
ln -s '../../functions/mass_storage.1' "$R/usb_gadget/g1/configs/b.1/other"
printf 'unrelated' > "$R/usb_gadget/g1/configs/b.1/f100"
OUT=$(sh "$WORK/off.sh" 2>&1)
check "介质已清空后关闭成功" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
check "无 HAL 环境下关闭后重新绑定 UDC" "fake-udc" "$(cat "$R/usb_gadget/g1/UDC")"
check "无关 f100 文件保留" "unrelated" "$(cat "$R/usb_gadget/g1/configs/b.1/f100")"
check "受管关闭后无残留 mass_storage 链接" "0" "$(ls -l "$R/usb_gadget/g1/configs/b.1/" | grep -c mass_storage)"
check "准确受管链接已移除" "no" "$([ -L "$R/usb_gadget/g1/configs/b.1/mass_storage.0" ] && echo yes || echo no)"

echo
echo "=== 停止：ConfigFS 根为符号链接时同样准确移除受管链接 ==="
REAL="$WORK/config-real"; make_tree "$REAL" yes
add_lun "$REAL" 0 ""
ln -s config-real "$WORK/config-alias"
R="$WORK/config-alias"
printf 'fake-udc' > "$R/usb_gadget/g1/UDC"
mk_off "$R" "$WORK/off-alias.sh"
OUT=$(sh "$WORK/off-alias.sh" 2>&1)
check "别名根路径关闭成功" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
check "别名根路径受管链接已移除" "no" "$([ -L "$REAL/usb_gadget/g1/configs/b.1/mass_storage.0" ] && echo yes || echo no)"

echo
echo "=== 启停使用原生属性规则切换，绝不使用 none，并关闭 ramdump 自动装载规则 ==="
mkdir -p "$WORK/propsbin"
cat > "$WORK/propsbin/getprop" <<'SHIM'
#!/bin/sh
# Simulate MIUI kernel booting with ro.boot.ramdump=enable
if [ "$1" = "ro.boot.ramdump" ]; then
    echo "enable"
    exit 0
fi
exit 0
SHIM
cat > "$WORK/propsbin/setprop" <<'SHIM'
#!/bin/sh
echo "setprop $1 $2" >> "$FAKE_PROP_LOG"
SHIM
cat > "$WORK/propsbin/resetprop" <<'SHIM'
#!/bin/sh
echo "resetprop $1 $2" >> "$FAKE_PROP_LOG"
SHIM
chmod +x "$WORK/propsbin/getprop" "$WORK/propsbin/setprop" "$WORK/propsbin/resetprop"

R="$WORK/prop-on"; make_tree "$R" no
mk_on "$R" "$WORK/on-prop.sh"
F_PROP=$(mkbacking prop.iso)
export FAKE_PROP_LOG="$WORK/prop-on.log"; : > "$FAKE_PROP_LOG"
OUT=$(PATH="$WORK/propsbin:$PATH" sh "$WORK/on-prop.sh" 1 mfr prod ser 1 "$(tuple "$F_PROP" prop.iso 1 1)" 2>&1)
contains "启用成功" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
check "启用绝不使用 sys.usb.config none" "0" "$(grep -c '^setprop sys.usb.config none$' "$FAKE_PROP_LOG" || true)"
contains "ramdump=enable 时通过 resetprop 临时关闭" "resetprop ro.boot.ramdump disable" "$(cat "$FAKE_PROP_LOG")"

R="$WORK/prop-off"; make_tree "$R" yes
add_lun "$R" 0 ""
printf 'fake-udc' > "$R/usb_gadget/g1/UDC"
mk_off "$R" "$WORK/off-prop.sh"
export FAKE_PROP_LOG="$WORK/prop-off.log"; : > "$FAKE_PROP_LOG"
OUT=$(PATH="$WORK/propsbin:$PATH" sh "$WORK/off-prop.sh" 2>&1)
contains "关闭成功" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
check "关闭绝不使用 sys.usb.config none" "0" "$(grep -c '^setprop sys.usb.config none$' "$FAKE_PROP_LOG" || true)"

echo
echo "=== 启停：开启时切换到专用 MSC PID 0x9015（保留原厂商 VID），关闭时恢复原 VID/PID 与链接快照 ==="
R="$WORK/vidpid"; make_tree "$R" yes
add_lun "$R" 0 ""
printf 'fake-udc' > "$R/usb_gadget/g1/UDC"
printf '0x2717' > "$R/usb_gadget/g1/idVendor"
printf '0xff48' > "$R/usb_gadget/g1/idProduct"
printf 'ORIG_SERIAL' > "$R/usb_gadget/g1/strings/0x409/serialnumber"
mkdir -p "$R/usb_gadget/g1/functions/ffs.adb"
mk_on "$R" "$WORK/on-vidpid.sh"
mk_off "$R" "$WORK/off-vidpid.sh"
F_VP=$(mkbacking vp.iso)
OUT=$(sh "$WORK/on-vidpid.sh" 1 mfr prod ser 1 "$(tuple "$F_VP" vp.iso 1 1)" 2>&1)
contains "开启成功" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
check "开启时使用标准 MSC+ADB 组合 idVendor 0x05C6" "0x05C6" "$(cat "$R/usb_gadget/g1/idVendor")"
check "开启时切换到专用 MSC idProduct 0x9015" "0x9015" "$(cat "$R/usb_gadget/g1/idProduct")"
ADB_TARGET=$(readlink -f "$R/usb_gadget/g1/configs/b.1/f1")
MS_TARGET=$(readlink -f "$R/usb_gadget/g1/configs/b.1/f2")
check "开启时 ADB 链接位于 f1（接口 0）" "$R/usb_gadget/g1/functions/ffs.adb" "$ADB_TARGET"
check "开启时 mass_storage 链接位于 f2（接口 1）" "$R/usb_gadget/g1/functions/mass_storage.0" "$MS_TARGET"

echo "" > "$(LUN_DIR "$R" 0)/file"
OUT=$(sh "$WORK/off-vidpid.sh" 2>&1)
contains "关闭成功" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
check "关闭后恢复原 idVendor" "0x2717" "$(cat "$R/usb_gadget/g1/idVendor")"
check "关闭后恢复原 idProduct" "0xff48" "$(cat "$R/usb_gadget/g1/idProduct")"
check "关闭后恢复原 serialnumber" "ORIG_SERIAL" "$(cat "$R/usb_gadget/g1/strings/0x409/serialnumber")"
check "关闭后受管 mass_storage.0 链接已移除" "no" "$(ls -l "$R/usb_gadget/g1/configs/b.1/" | grep -- '->' | grep -q 'mass_storage.0' && echo yes || echo no)"

echo
echo "=== 启停全程保持原 os_desc/use 不变（ADB 依赖其 WINUSB 兼容 ID） ==="
R="$WORK/osdesc"; make_tree "$R" yes
add_lun "$R" 0 ""
printf 'fake-udc' > "$R/usb_gadget/g1/UDC"
printf '0x2717' > "$R/usb_gadget/g1/idVendor"
printf '0xff48' > "$R/usb_gadget/g1/idProduct"
mkdir -p "$R/usb_gadget/g1/os_desc" "$R/usb_gadget/g1/functions/ffs.adb"
printf '1' > "$R/usb_gadget/g1/os_desc/use"
mk_on "$R" "$WORK/on-osdesc.sh"
mk_off "$R" "$WORK/off-osdesc.sh"
F_OD=$(mkbacking od.iso)
OUT=$(sh "$WORK/on-osdesc.sh" 1 mfr prod ser 1 "$(tuple "$F_OD" od.iso 1 1)" 2>&1)
contains "开启成功" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
check "共享期间 os_desc/use 保持为 1" "1" "$(cat "$R/usb_gadget/g1/os_desc/use")"
echo "" > "$(LUN_DIR "$R" 0)/file"
OUT=$(sh "$WORK/off-osdesc.sh" 2>&1)
contains "关闭成功" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
check "关闭后 os_desc/use 恢复为 1" "1" "$(cat "$R/usb_gadget/g1/os_desc/use")"

echo
echo "=== UDC 字面量 none 视为未绑定 ==="
R="$WORK/udc-none"; make_tree "$R" yes
add_lun "$R" 0 ""
printf 'none\n' > "$R/usb_gadget/g1/UDC"
mk_off "$R" "$WORK/off-udc-none.sh"
OUT=$(sh "$WORK/off-udc-none.sh" 2>&1)
contains "UDC 为字面量 none 时允许正常关闭（不被误判为仍绑定且介质残留）" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
unset FAKE_PROP_LOG
rm -rf "$WORK/propsbin"

echo
echo "=== 关闭共享恢复开启前的 sys.usb.config 模式（非写死 mtp,adb） ==="
R="$WORK/restore-cfg"; make_tree "$R" yes
add_lun "$R" 0 ""
printf 'fake-udc' > "$R/usb_gadget/g1/UDC"
mkdir -p "$R/usb_gadget/g1/functions/ffs.adb" "$R/usb_gadget/g1/functions/ffs.ptp"
rm -f "$R/usb_gadget/g1/configs/b.1/mass_storage.0"
ln -s "../../functions/ffs.ptp" "$R/usb_gadget/g1/configs/b.1/f1"
ln -s "../../functions/ffs.adb" "$R/usb_gadget/g1/configs/b.1/f2"
printf '0xff18' > "$R/usb_gadget/g1/idProduct"
printf 'ptp,adb' > "$R/sys_cfg"
mk_on "$R" "$WORK/on-restore-cfg.sh"
mk_off "$R" "$WORK/off-restore-cfg.sh"
F_RC=$(mkbacking rc.iso)
OUT=$(sh "$WORK/on-restore-cfg.sh" 1 mfr prod ser 1 "$(tuple "$F_RC" rc.iso 1 1)" 2>&1)
contains "开启成功" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
check "开启期间属性已归位到充电基线 adb 以稳定挂载" "adb" "$(cat "$R/sys_cfg")"
echo "" > "$(LUN_DIR "$R" 0)/file"
OUT=$(sh "$WORK/off-restore-cfg.sh" 2>&1)
contains "关闭成功" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
check "关闭后 sys.usb.config 恢复为开启前的 ptp,adb" "ptp,adb" "$(cat "$R/sys_cfg")"

echo
echo "=== 弹出：未绑定状态下同样支持清空 LUN 介质 ==="
R="$WORK/eject-unbound"; make_tree "$R" yes
add_lun "$R" 0 "/dev/block/ramdump"
mk_eject "$R" "$WORK/eject-unbound.sh"
OUT=$(sh "$WORK/eject-unbound.sh" 0 2>&1)
contains "未绑定状态下弹出返回成功" "Success:0" "$(printf '%s\n' "$OUT" | tail -n1)"
check "残留介质已被清空" "" "$(cat "$(LUN_DIR "$R" 0)/file")"

echo
echo "=== 创建镜像：loop 挂载的退出码不可信，且任何错误分支都不得泄漏 loop ==="
# 背景（MuMu 实测）：`losetup DEV FILE` 可能**挂载成功却返回非 0**（backing path
# 一时解析不到）。旧实现只看退出码 → 走错误分支 → 设备仍被占用 → 临时文件变成
# ETXTBSY，连 root 都删不掉，残留永久占用户空间。下面的 shim 精确造出这三种形态。
mkdir -p "$WORK/bin"
cat > "$WORK/bin/losetup" <<'SHIM'
#!/bin/sh
case "$1" in
    -f)
        [ -n "${FAKE_NO_FREE:-}" ] && exit 0
        printf '%s\n' "${FAKE_DEV:-/dev/block/loop34}"
        exit 0 ;;
    -a)
        [ -n "${FAKE_LIST_FAILS:-}" ] && exit 1
        [ -f "$FAKE_STATE" ] && cat "$FAKE_STATE"
        exit 0 ;;
    -d)
        printf 'detach %s\n' "$2" >> "$FAKE_LOG"
        [ -n "${FAKE_DETACH_STUCK:-}" ] || : > "$FAKE_STATE"
        exit "${FAKE_DETACH_RC:-0}" ;;
    *)
        DEV="$1"; FILE="$2"
        SET=$(stat -c '%d %i' "$FILE" 2>/dev/null)
        printf 'attach %s %s\n' "$DEV" "$FILE" >> "$FAKE_LOG"
        if [ -n "$SET" ] && [ -z "${FAKE_ATTACH_FAILS:-}" ]; then
            printf '%s: [%s]:%s%s ()\n' "$DEV" "${SET%% *}" "${SET##* }" "${FAKE_INODE_SUFFIX:-}" > "$FAKE_STATE"
            exit "${FAKE_ATTACH_RC:-0}"
        fi
        exit 1 ;;
esac
SHIM
printf '#!/bin/sh\nprintf "newfs %%s\\n" "$*" >> "$FAKE_LOG"\nexit "${FAKE_MKFS_RC:-0}"\n' > "$WORK/bin/newfs_msdos"
printf '#!/bin/sh\nprintf "mkfs.f2fs %%s\\n" "$*" >> "$FAKE_LOG"\nexit "${FAKE_MKFS_RC:-0}"\n' > "$WORK/bin/mkfs.f2fs"
chmod +x "$WORK/bin/losetup" "$WORK/bin/newfs_msdos" "$WORK/bin/mkfs.f2fs"

mk_cdi() {
    { ROOT_SUBST "$1" < "$SRC_DIR/gadget_common.sh"; cat "$SRC_DIR/create_disk_image.sh"; } > "$2"
}
mk_cdi "$WORK/t-cdi" "$WORK/cdi.sh"

# 形态 A：已挂载但返回非 0 —— 必须按「已挂载」继续，而不是报「没有空闲 loop」
export FAKE_LOG="$WORK/loopA.log" FAKE_STATE="$WORK/loopA.state"
: > "$FAKE_LOG"; : > "$FAKE_STATE"
export FAKE_ATTACH_RC=1
PA="$WORK/a.part"
OUT=$(PATH="$WORK/bin:$PATH" sh "$WORK/cdi.sh" "$PA" 50000000 vfat32 2>&1)
check "挂载成功却返回非 0 时仍算成功" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
contains "确实执行了格式化" "newfs" "$(cat "$FAKE_LOG")"
contains "成功后摘掉 loop" "detach /dev/block/loop34" "$(cat "$FAKE_LOG")"
check "成功后保留临时文件（由调用方发布）" "yes" "$([ -f "$PA" ] && echo yes || echo no)"

# 形态 B：没有空闲 loop 设备 —— 报明确错误，且不产生任何挂载
export FAKE_LOG="$WORK/loopB.log" FAKE_STATE="$WORK/loopB.state"
: > "$FAKE_LOG"; : > "$FAKE_STATE"
unset FAKE_ATTACH_RC
export FAKE_NO_FREE=1
PB="$WORK/b.part"
OUT=$(PATH="$WORK/bin:$PATH" sh "$WORK/cdi.sh" "$PB" 50000000 vfat32 2>&1)
check "无空闲设备时报明确错误" "Error: FAT32 formatting needs a free loop device" "$(printf '%s\n' "$OUT" | tail -n1)"
check "无空闲设备时不产生挂载" "" "$(grep -c attach "$FAKE_LOG" 2>/dev/null | sed 's/^0$//')"
check "无空闲设备时清理临时文件" "no" "$([ -f "$PB" ] && echo yes || echo no)"

# 形态 C：挂载真的失败且未绑定 —— 仍必须尝试摘除并清理，绝不留下残留
export FAKE_LOG="$WORK/loopC.log" FAKE_STATE="$WORK/loopC.state"
: > "$FAKE_LOG"; : > "$FAKE_STATE"
unset FAKE_NO_FREE
export FAKE_ATTACH_FAILS=1
PC="$WORK/c.part"
OUT=$(PATH="$WORK/bin:$PATH" sh "$WORK/cdi.sh" "$PC" 50000000 vfat32 2>&1)
check "挂载失败时报明确错误" "Error: FAT32 formatting needs a free loop device" "$(printf '%s\n' "$OUT" | tail -n1)"
contains "挂载失败也要尝试摘除设备" "detach /dev/block/loop34" "$(cat "$FAKE_LOG")"
check "挂载失败后清理临时文件" "no" "$([ -f "$PC" ] && echo yes || echo no)"

# 形态 D：f2fs 走同一个 attach_loop —— 已挂载却返回非 0 时同样不得泄漏
export FAKE_LOG="$WORK/loopD.log" FAKE_STATE="$WORK/loopD.state"
: > "$FAKE_LOG"; : > "$FAKE_STATE"
unset FAKE_ATTACH_FAILS
export FAKE_ATTACH_RC=1
PD="$WORK/d.part"
OUT=$(PATH="$WORK/bin:$PATH" sh "$WORK/cdi.sh" "$PD" 50000000 f2fs 2>&1)
check "f2fs 挂载成功却返回非 0 时仍算成功" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
contains "f2fs 成功后摘掉 loop" "detach /dev/block/loop34" "$(cat "$FAKE_LOG")"
unset FAKE_ATTACH_RC FAKE_LOG FAKE_STATE FAKE_DEV

echo
echo "=== 创建镜像：摘除以实际状态为准，失败不得发布 ==="
export FAKE_LOG="$WORK/detach.log" FAKE_STATE="$WORK/detach.state"
for FORMAT in vfat32 f2fs; do
    : > "$FAKE_LOG"; : > "$FAKE_STATE"
    export FAKE_DETACH_STUCK=1
    TEMP="$WORK/detach-$FORMAT.part"
    OUT=$(PATH="$WORK/bin:$PATH" sh "$WORK/cdi.sh" "$TEMP" 50000000 "$FORMAT" 2>&1)
    RC=$?
    check "$FORMAT 摘除声称成功但仍绑定：退出非零" "1" "$RC"
    check "$FORMAT 未解绑：明确错误" "Error: Could not detach loop device" "$(printf '%s\n' "$OUT" | tail -n1)"
    check "$FORMAT 未解绑：不报告成功" "0" "$(printf '%s\n' "$OUT" | grep -c '^Success$')"
    check "$FORMAT 未解绑：保留临时文件" "yes" "$([ -f "$TEMP" ] && echo yes || echo no)"
    contains "$FORMAT 错误保留设备与格式化结果" "device=/dev/block/loop34 temp=$TEMP format_rc=0" "$OUT"
done

# 退出码非零但已解绑可继续；返回零但无法查询则不能假定已释放。
unset FAKE_DETACH_STUCK
export FAKE_DETACH_RC=1
for FORMAT in vfat32 f2fs; do
    : > "$FAKE_LOG"; : > "$FAKE_STATE"
    OUT=$(PATH="$WORK/bin:$PATH" sh "$WORK/cdi.sh" "$WORK/released-$FORMAT.part" 50000000 "$FORMAT" 2>&1)
    RC=$?
    check "$FORMAT 摘除非零但已释放：退出成功" "0" "$RC"
    check "$FORMAT 已释放：报告成功" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
    check "$FORMAT 已释放：无绑定残留" "" "$(cat "$FAKE_STATE")"
done

unset FAKE_DETACH_RC
export FAKE_LIST_FAILS=1
OUT=$(PATH="$WORK/bin:$PATH" sh "$WORK/cdi.sh" "$WORK/query-failed.part" 50000000 vfat32 2>&1)
RC=$?
check "摘除后查询失败：退出非零" "1" "$RC"
check "摘除后查询失败：明确错误" "Error: Could not detach loop device" "$(printf '%s\n' "$OUT" | tail -n1)"
unset FAKE_LIST_FAILS

export FAKE_DETACH_STUCK=1 FAKE_DETACH_RC=1 FAKE_MKFS_RC=7
OUT=$(PATH="$WORK/bin:$PATH" sh "$WORK/cdi.sh" "$WORK/mkfs-and-detach-failed.part" 50000000 vfat32 2>&1)
RC=$?
check "格式化与摘除都失败：退出非零" "1" "$RC"
check "双失败优先报告摘除未确认" "Error: Could not detach loop device" "$(printf '%s\n' "$OUT" | tail -n1)"
contains "双失败保留格式化退出码" "format_rc=7" "$OUT"
unset FAKE_DETACH_STUCK FAKE_DETACH_RC FAKE_MKFS_RC

# 复核 inode 必须完整相等，不能把 inode=1234 当成 inode=123。
export FAKE_ATTACH_RC=1 FAKE_INODE_SUFFIX=9
: > "$FAKE_LOG"; : > "$FAKE_STATE"
OUT=$(PATH="$WORK/bin:$PATH" sh "$WORK/cdi.sh" "$WORK/wrong-inode.part" 50000000 vfat32 2>&1)
RC=$?
check "inode 前缀相同不算绑定成功" "1" "$RC"
check "错误 inode 不进入格式化" "0" "$(grep -c newfs "$FAKE_LOG")"
unset FAKE_ATTACH_RC FAKE_INODE_SUFFIX FAKE_LOG FAKE_STATE

echo
echo "=== 格式探测：只有 newfs_msdos/F2FS 需要 loop ==="
# 限定工具发现，避免测试依赖宿主机器装了哪些 mkfs。
cat > "$WORK/probe.sh" <<'SHIM'
command() {
    case "$2" in
        newfs_msdos) [ -n "${FAKE_PROBE_NEWFS:-}" ] || return 1 ;;
        mkfs.vfat) [ -n "${FAKE_PROBE_VFAT:-}" ] || return 1 ;;
        losetup) ;;
        *) return 1 ;;
    esac
    printf '%s/%s\n' "$FAKE_PROBE_BIN" "$2"
}
SHIM
cat "$SRC_DIR/probe_fs_tools.sh" >> "$WORK/probe.sh"
export FAKE_PROBE_BIN="$WORK/bin" FAKE_NO_FREE=1 FAKE_PROBE_VFAT=1
OUT=$(sh "$WORK/probe.sh")
contains "仅 mkfs.vfat，无 loop 仍可创建" "vfat32=1" "$OUT"
export FAKE_PROBE_NEWFS=1
OUT=$(sh "$WORK/probe.sh")
contains "newfs 优先且无 loop：如实报告" "vfat32=0:no-loop" "$OUT"
unset FAKE_PROBE_VFAT
OUT=$(sh "$WORK/probe.sh")
contains "仅 newfs 且无 loop：不可用" "vfat32=0:no-loop" "$OUT"
unset FAKE_NO_FREE
OUT=$(sh "$WORK/probe.sh")
contains "newfs 有空闲 loop：可用" "vfat32=1" "$OUT"
unset FAKE_PROBE_NEWFS
OUT=$(sh "$WORK/probe.sh")
contains "FAT32 无工具：不可用" "vfat32=0:no-tool" "$OUT"
unset FAKE_PROBE_BIN

echo
echo "=== 创建镜像：NTFS 必须在「要求 -F 的 mkntfs」上也能成功 ==="
# 背景（真机实测）：mkntfs v2017.3.23 (libntfs-3g) 对普通文件直接拒绝
#   "t.img is not a block device. Refusing to make a filesystem here!"
# 只传 -f 的设备上 NTFS 创建必然失败，而格式探测会把该工具报成可用。
cat > "$WORK/bin/mkfs.ntfs" <<'SHIM'
#!/bin/sh
printf 'mkntfs %s\n' "$*" >> "$FAKE_LOG"
case "${FAKE_NTFS_MODE:-force_ok}" in
    force_ok)    case "$*" in *-F*) exit 0 ;; *) exit 1 ;; esac ;;
    f_ok)        exit 0 ;;
    always_fail) exit 1 ;;
esac
SHIM
chmod +x "$WORK/bin/mkfs.ntfs"

mk_cdi "$WORK/t-cdi-ntfs" "$WORK/cdi-ntfs.sh"

# 形态 A：只有 -F 才肯写（ntfs-3g）—— 必须回退到 -F -f 并成功
export FAKE_LOG="$WORK/ntfsA.log"; : > "$FAKE_LOG"
export FAKE_NTFS_MODE=force_ok
NA="$WORK/ntfsA.part"
OUT=$(PATH="$WORK/bin:$PATH" sh "$WORK/cdi-ntfs.sh" "$NA" 50000000 ntfs 2>&1)
check "要求 -F 的 mkntfs：仍能成功" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
contains "确实重试了 -F" "-F" "$(cat "$FAKE_LOG")"
check "成功后保留临时文件（由调用方发布）" "yes" "$([ -f "$NA" ] && echo yes || echo no)"

# 形态 B：直接接受 -f 的实现 —— 第一次就该成功，不应依赖回退
export FAKE_LOG="$WORK/ntfsB.log"; : > "$FAKE_LOG"
export FAKE_NTFS_MODE=f_ok
NB="$WORK/ntfsB.part"
OUT=$(PATH="$WORK/bin:$PATH" sh "$WORK/cdi-ntfs.sh" "$NB" 50000000 ntfs 2>&1)
check "接受 -f 的 mkntfs：成功" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
check "只调用一次（不回退）" "1" "$(grep -c mkntfs "$FAKE_LOG")"

# 形态 C：两种都失败 —— 报错并清理临时文件
export FAKE_LOG="$WORK/ntfsC.log"; : > "$FAKE_LOG"
export FAKE_NTFS_MODE=always_fail
NC="$WORK/ntfsC.part"
OUT=$(PATH="$WORK/bin:$PATH" sh "$WORK/cdi-ntfs.sh" "$NC" 50000000 ntfs 2>&1)
check "mkntfs 全失败时报明确错误" "Error: mkfs.ntfs failed" "$(printf '%s\n' "$OUT" | tail -n1)"
check "mkntfs 失败后清理临时文件" "no" "$([ -f "$NC" ] && echo yes || echo no)"
unset FAKE_NTFS_MODE FAKE_LOG

echo
echo "=== HAL 管理模式 (sys.usb.configfs=2)：异步 usbd/HAL 事件模型 + 单次切换状态机 ==="

# 异步 HAL 模型说明：
# - /proc/uptime 替身返回虚拟时钟 $FAKE_ROOT/vtime（单位：厘秒整数直接输出 secs.cs）；
# - mock sleep <秒> 把 vtime 增加对应厘秒，并驱动到期 HAL 任务执行；
# - mock setprop 写属性并记 setprop.log，若为 vendor.usb.config 则按 SIM_SAME_VALUE_TRIGGER
#   决定「同值是否仍触发 action」，并模拟 usbd -> HAL 异步延迟（SIM_HAL_DELAY_CS）；
# - HAL 每次真实执行都会 hal_calls++、若主机在线则 disconnects++，清链接并按组合重建；
# - mock svc 记 svc_count，模拟 UsbDeviceManager：HAL 模式下无业务路径调用它。

mkdir -p "$WORK/halbin"

cat > "$WORK/halbin/hal_step" <<'SHIM'
#!/bin/sh
# Usage: hal_step <root>
R=$1
VT=$(cat "$R/vtime" 2>/dev/null || echo 0)
G="$R/usb_gadget/g1"
CFG="$G/configs/b.1"
# Find earliest due pending HAL task in $R/queue/* (file content: due_cs:target:reqid)
CHANGED=1
while [ "$CHANGED" = "1" ]; do
    CHANGED=0
    for q in "$R"/queue/*; do
        [ -f "$q" ] || continue
        DUE=$(cut -d: -f1 "$q")
        case "$DUE" in ''|*[!0-9]*) DUE=0 ;; esac
        if [ "$DUE" -le "$VT" ]; then
            SPEC=$(cat "$q")
            rm -f "$q"
            TARGET=$(printf '%s' "$SPEC" | cut -d: -f2)
            REQID=$(printf '%s' "$SPEC" | cut -d: -f3)
            # If a newer request superseded this one, older one may be interrupted:
            LATEST=$(cat "$R/latest_req" 2>/dev/null || echo 0)
            if [ "$REQID" -lt "$LATEST" ]; then
                # Interrupted monitor: fall back to adb only
                EFF="fallback_adb"
            else
                EFF="$TARGET"
            fi

            # Record disconnect if UDC currently bound and host attached
            UDC_NOW=$(cat "$G/UDC" 2>/dev/null)
            HOST_ATT=$(cat "$R/host_attached" 2>/dev/null || echo 1)
            if [ -n "$UDC_NOW" ] && [ "$HOST_ATT" = "1" ]; then
                printf '%s\n' "$(( $(cat "$R/disconnects" 2>/dev/null || echo 0) + 1 ))" > "$R/disconnects"
            fi
            printf '%s\n' "$(( $(cat "$R/hal_calls" 2>/dev/null || echo 0) + 1 ))" > "$R/hal_calls"
            echo "" > "$G/UDC"

            for l in "$CFG"/*; do [ -L "$l" ] && rm -f "$l"; done

            case "$EFF" in
                mass_storage)
                    if [ "$(cat "$R/sim_comp_fail" 2>/dev/null || echo 0)" = "1" ]; then
                        printf '0x18d1' > "$G/idVendor"
                        printf '0x4e11' > "$G/idProduct"
                        ln -s "../../functions/ffs.adb" "$CFG/function0"
                        CHANGED=1
                        break
                    fi
                    # Vendor composition combination (default pid 0x9015, overridable by SIM_SHARE_PID)
                    SPID=$(cat "$R/share_pid" 2>/dev/null || echo "0x9015")
                    SVPID=$(cat "$R/share_vid" 2>/dev/null || echo "0x05c6")
                    printf '%s' "$SVPID" > "$G/idVendor"
                    printf '%s' "$SPID" > "$G/idProduct"
                    ln -s "../../functions/mass_storage.0" "$CFG/function2"
                    ln -s "../../functions/ffs.adb" "$CFG/function1"
                    ;;
                base_adb|fallback_adb)
                    printf '0x18d1' > "$G/idVendor"
                    printf '0x4e11' > "$G/idProduct"
                    ln -s "../../functions/ffs.adb" "$CFG/function0"
                    ;;
                mtp|fallback_mtp)
                    printf '0x2717' > "$G/idVendor"
                    printf '0xff40' > "$G/idProduct"
                    ln -s "../../functions/ffs.mtp" "$CFG/function0"
                    case "$EFF" in fallback_mtp) ln -s "../../functions/ffs.adb" "$CFG/function1" ;; esac
                    ;;
                fw_mtp)
                    # UsbDeviceManager MTP + ADB composition (param_2=5, hardcoded MTP branch)
                    MPID=$(cat "$R/mtp_pid" 2>/dev/null || echo "0xff48")
                    printf '0x2717' > "$G/idVendor"
                    printf '%s' "$MPID" > "$G/idProduct"
                    ln -s "../../functions/ffs.mtp" "$CFG/function0"
                    if [ "$(cat "$R/adb_enabled" 2>/dev/null || echo 1)" = 1 ]; then
                        ln -s "../../functions/ffs.adb" "$CFG/function1"
                    fi
                    printf 'mtp' > "$R/java_funcs"
                    printf '1' > "$R/java_applied"
                    ;;
            esac

            # Bind UDC (HAL binds after composing; host attachment governs state)
            UD=$(ls "$R/class/udc" 2>/dev/null | head -n1)
            printf '%s' "$UD" > "$G/UDC"
            printf 'configured' > "$R/class/udc/$UD/state"
            printf '1' > "$R/java_applied"
            CHANGED=1
            break
        fi
    done
done
SHIM
chmod +x "$WORK/halbin/hal_step"

cat > "$WORK/halbin/sleep" <<'SHIM'
#!/bin/sh
# Advance virtual clock by decimal seconds; fire HAL tasks and scheduled overrides in timestamp order.
R=$FAKE_ROOT
ARG=$1
[ -z "$ARG" ] && ARG=0
INT=${ARG%%.*}
if [ "$INT" = "$ARG" ]; then FR=0; else FR=${ARG#*.}; fi
FR="${FR}00"
FR=${FR%"${FR#??}"}
CS=$((INT * 100 + FR))
CUR=$(cat "$R/vtime" 2>/dev/null || echo 0)
NEXT=$((CUR + CS))

while true; do
    EARLIEST=-1
    for q in "$R"/queue/* "$R"/overrides/*; do
        [ -f "$q" ] || continue
        BN=$(basename "$q")
        case "$q" in
            */overrides/*) D=$BN ;;
            *) D=$(cut -d: -f1 "$q") ;;
        esac
        case "$D" in ''|*[!0-9]*) continue ;; esac
        if [ "$D" -le "$NEXT" ] && { [ "$EARLIEST" -lt 0 ] || [ "$D" -lt "$EARLIEST" ]; }; then
            EARLIEST=$D
        fi
    done
    [ "$EARLIEST" -lt 0 ] && break
    echo "$EARLIEST" > "$R/vtime"
    echo "$((EARLIEST / 100)).$(printf '%02d' $((EARLIEST % 100))) 0.00" > "$R/uptime"

    # Execute overrides scheduled at or before EARLIEST first
    for o in "$R"/overrides/*; do
        [ -f "$o" ] || continue
        OD=$(basename "$o")
        case "$OD" in ''|*[!0-9]*) continue ;; esac
        if [ "$OD" -le "$EARLIEST" ]; then
            mv "$o" "$o.done"
            R="$R" FAKE_ROOT="$R" sh "$o.done"
        fi
    done
    hal_step "$R"
done
echo "$NEXT" > "$R/vtime"
echo "$((NEXT / 100)).$(printf '%02d' $((NEXT % 100))) 0.00" > "$R/uptime"
hal_step "$R"

# Update UDC host enumeration state
G="$R/usb_gadget/g1"
UDC=$(cat "$G/UDC" 2>/dev/null)
if [ -n "$UDC" ]; then
    if [ "$(cat "$R/host_enumerates" 2>/dev/null || echo 1)" = "1" ]; then
        printf 'configured' > "$R/class/udc/fake-udc/state"
    else
        printf 'addressed' > "$R/class/udc/fake-udc/state"
    fi
fi
exit 0
SHIM
chmod +x "$WORK/halbin/sleep"

cat > "$WORK/halbin/getprop" <<'SHIM'
#!/bin/sh
R=$FAKE_ROOT
if [ -f "$R/props/$1" ]; then cat "$R/props/$1"; fi
exit 0
SHIM

cat > "$WORK/halbin/setprop" <<'SHIM'
#!/bin/sh
R=$FAKE_ROOT
printf 'setprop:%s=%s\n' "$1" "$2" >> "$R/setprop.log"
OLD=""
[ -f "$R/props/$1" ] && OLD=$(cat "$R/props/$1")
printf '%s' "$2" > "$R/props/$1"
[ "$1" = "vendor.usb.config" ] || exit 0
# Persist sync simulation OFF by default (vendor.usb.config is event-driven, not synced).
if [ "$OLD" = "$2" ] && [ "$(cat "$R/same_value_trigger" 2>/dev/null || echo 1)" != "1" ]; then
    exit 0
fi
# Trigger usbd after SIM_HAL_DELAY_CS (default 20cs = 0.2s); 0 = async but near-immediate
DELAY=$(cat "$R/hal_delay" 2>/dev/null || echo 20)
VT=$(cat "$R/vtime" 2>/dev/null || echo 0)
DUE=$((VT + DELAY))
# Determine usbd mask from persist.sys.usb.config (usbd_main.c):
PERSIST=$(cat "$R/props/persist.sys.usb.config" 2>/dev/null)
if [ "$PERSIST" = "adb" ]; then USBD_MASK=1; else USBD_MASK=4; fi

# If current USBD_EFFECTIVE action is a base action, it reads vendor.usb.config.
N=$(cat "$R/req_seq" 2>/dev/null || echo 0); N=$((N + 1)); echo "$N" > "$R/req_seq"
echo "$N" > "$R/latest_req"
if [ "$USBD_MASK" = "1" ]; then
    # param_2 == 1: HAL reads effective vendor config (vendor non-empty else persist.vendor)
    EFF_V="$2"
    if [ -z "$EFF_V" ]; then EFF_V=$(cat "$R/props/persist.vendor.usb.config" 2>/dev/null); fi
    case "$EFF_V" in
        ""|adb) TARGET="base_adb" ;;
        mass_storage) TARGET="mass_storage" ;;
        mtp) TARGET="mtp" ;;
        *) TARGET="base_adb" ;;
    esac
else
    # param_2 == 4: ignores vendor.usb.config and links pure MTP (no ADB)
    TARGET="mtp"
fi
mkdir -p "$R/queue"
printf '%s:%s:%s\n' "$DUE" "$TARGET" "$N" > "$R/queue/$DUE.$N"
# Kick hal_step immediately in case DUE <= now
hal_step "$R"
exit 0
SHIM

cat > "$WORK/halbin/svc" <<'SHIM'
#!/bin/sh
R=$FAKE_ROOT
N=$(cat "$R/svc_count" 2>/dev/null || echo 0)
echo "$((N + 1))" > "$R/svc_count"
MODE="${3:-}"
[ -z "$MODE" ] && MODE="charging"
printf '%s\n' "$MODE" >> "$R/svc_calls.log"

# Simulate Framework current_functions tracking: 0 (charging) or MTP (4)
CUR=$(cat "$R/java_funcs" 2>/dev/null || echo "")
APP=$(cat "$R/java_applied" 2>/dev/null || echo 1)

# svc respects UsbDeviceManager no-op when target == mCurrentFunctions and applied
if [ "$APP" = "1" ] && { { [ "$MODE" = "mtp" ] && [ "$CUR" = "mtp" ]; } || { [ "$MODE" = "charging" ] && [ "$CUR" = "" ]; }; }; then
    N_NOOP=$(cat "$R/svc_noop_count" 2>/dev/null || echo 0)
    echo "$((N_NOOP + 1))" > "$R/svc_noop_count"
    exit 0
fi

if [ -n "${SVC_SLEEP_SECONDS:-}" ] || [ -f "$R/svc_sleep_seconds" ]; then
    SS=$(cat "$R/svc_sleep_seconds" 2>/dev/null || echo "$SVC_SLEEP_SECONDS")
    # Busy-wait via halbin sleep advancing virtual clock so timeout's real time won't fire;
    # instead simulate long binder by sleeping real ms via /usr/bin/sleep when requested.
    /usr/bin/sleep "$SS" 2>/dev/null || sleep "$SS"
fi

if [ "$(cat "$R/svc_deaf" 2>/dev/null || echo 0)" = "1" ]; then
    # Binder accepted, but UsbDeviceManager/HAL never applies (or Java lies about current_functions)
    exit 0
fi

G="$R/usb_gadget/g1"
CFG="$G/configs/b.1"
case "$MODE" in
    mtp)
        if [ "${SVC_SYNC:-0}" = "1" ]; then
            for l in "$CFG"/*; do [ -L "$l" ] && rm -f "$l"; done
            UDC_NOW=$(cat "$G/UDC" 2>/dev/null)
            if [ -n "$UDC_NOW" ]; then echo "$(( $(cat "$R/disconnects" 2>/dev/null || echo 0) + 1 ))" > "$R/disconnects"; fi
            echo "$(( $(cat "$R/hal_calls" 2>/dev/null || echo 0) + 1 ))" > "$R/hal_calls"
            printf '0x2717' > "$G/idVendor"
            printf '%s' "$(cat "$R/mtp_pid" 2>/dev/null || echo 0xff48)" > "$G/idProduct"
            ln -s "../../functions/ffs.mtp" "$CFG/function0"
            ln -s "../../functions/ffs.adb" "$CFG/function1"
            printf 'fake-udc' > "$G/UDC"
            printf 'configured' > "$R/class/udc/fake-udc/state"
            printf 'mtp' > "$R/java_funcs"
            printf '1' > "$R/java_applied"
        else
            DELAY=$(cat "$R/mtp_delay" 2>/dev/null || cat "$R/hal_delay" 2>/dev/null || echo 20)
            VT=$(cat "$R/vtime" 2>/dev/null || echo 0)
            N2=$(cat "$R/req_seq" 2>/dev/null || echo 0); N2=$((N2 + 1))
            echo "$N2" > "$R/req_seq"; echo "$N2" > "$R/latest_req"
            mkdir -p "$R/queue"
            echo "$((VT + DELAY)):fw_mtp:$N2" > "$R/queue/$((VT + DELAY)).$N2"
            printf 'mtp' > "$R/java_funcs"
            printf '0' > "$R/java_applied"
        fi
        ;;
    *)
        # param_2 = 1 when persist.sys.usb.config=adb -> HAL reads vendor.usb.config
        VP=$(cat "$R/props/vendor.usb.config" 2>/dev/null)
        if [ "${SVC_SYNC:-0}" = "1" ]; then
            for l in "$CFG"/*; do [ -L "$l" ] && rm -f "$l"; done
            UDC_NOW=$(cat "$G/UDC" 2>/dev/null)
            if [ -n "$UDC_NOW" ]; then echo "$(( $(cat "$R/disconnects" 2>/dev/null || echo 0) + 1 ))" > "$R/disconnects"; fi
            echo "$(( $(cat "$R/hal_calls" 2>/dev/null || echo 0) + 1 ))" > "$R/hal_calls"
            if [ "$VP" = "mass_storage" ]; then
                ln -s "../../functions/mass_storage.0" "$CFG/function2"
                ln -s "../../functions/ffs.adb" "$CFG/function1"
                printf '0x05c6' > "$G/idVendor"
                printf '0x9015' > "$G/idProduct"
            else
                ln -s "../../functions/ffs.adb" "$CFG/function0"
                printf '0x18d1' > "$G/idVendor"
                printf '0x4e11' > "$G/idProduct"
            fi
            printf 'fake-udc' > "$G/UDC"
            printf 'configured' > "$R/class/udc/fake-udc/state"
            printf '' > "$R/java_funcs"
            printf '1' > "$R/java_applied"
        else
            DELAY=$(cat "$R/hal_delay" 2>/dev/null || echo 20)
            VT=$(cat "$R/vtime" 2>/dev/null || echo 0)
            N2=$(cat "$R/req_seq" 2>/dev/null || echo 0); N2=$((N2 + 1))
            echo "$N2" > "$R/req_seq"; echo "$N2" > "$R/latest_req"
            mkdir -p "$R/queue"
            case "$VP" in mass_storage) TGT=mass_storage ;; *) TGT=base_adb ;; esac
            echo "$((VT + DELAY)):$TGT:$N2" > "$R/queue/$((VT + DELAY)).$N2"
            # Java mCurrentFunctions is updated immediately on request; applied flips true after HAL callback.
            printf '' > "$R/java_funcs"
            printf '0' > "$R/java_applied"
        fi
        ;;
esac
exit 0
SHIM

cat > "$WORK/halbin/resetprop" <<'SHIM'
#!/bin/sh
R=$FAKE_ROOT
printf '%s\n' "$*" >> "$R/resetprop.log"
case "$*" in *--help*) ;; esac
for a in "$@"; do
    if [ "$a" = "--help" ]; then
        if [ "$(cat "$R/rp_no_n" 2>/dev/null || echo 0)" = "1" ]; then
            echo "Usage: resetprop [OPTIONS] (no skip-svc flag here)"
        else
            echo "  -n, --skip-svc           Skip property_service"
        fi
        exit 0
    fi
done

SKIP=0
DEL=0
ARGS=""
for a in "$@"; do
    case "$a" in
        -n|--skip-svc)
            if [ "$a" = "-n" ] && [ "$(cat "$R/rp_no_n" 2>/dev/null || echo 0)" = "1" ]; then
                exit 1
            fi
            SKIP=1 ;;
        -d) DEL=1 ;;
        *) ARGS="$ARGS
$a" ;;
    esac
done
K=$(printf '%s\n' "$ARGS" | sed -n '2p')
V=$(printf '%s\n' "$ARGS" | sed -n '3p')
[ -z "$K" ] && exit 1
if [ "$DEL" = "1" ]; then
    rm -f "$R/props/$K"
    exit 0
fi
if [ "$K" = "vendor.usb.config" ] && [ -f "$R/rp_no_effect" ]; then exit 0; fi
OLD=""
[ -f "$R/props/$K" ] && OLD=$(cat "$R/props/$K")
printf '%s' "$V" > "$R/props/$K"
# -n bypasses property_service: NO setprop log, NO usbd trigger, NO init rule
[ "$SKIP" = "1" ] && exit 0
# Without -n, behave like setprop (triggers usbd via setprop shim)
exec "$0" --delegate-setprop "$K" "$V"
SHIM

cat > "$WORK/halbin/dumpsys" <<'SHIM'
#!/bin/sh
[ "$1" = "usb" ] || { echo "USB MANAGER STATE (dumpsys usb):"; exit 0; }
R=$FAKE_ROOT
if [ -f "$R/custom_dump" ]; then cat "$R/custom_dump"; exit 0; fi
if [ "$(cat "$R/dumpsys_fail" 2>/dev/null || echo 0)" = "1" ]; then
    # Truncated / partial output without closing handler brace
    printf 'USB MANAGER STATE (dumpsys usb):\n{\n  device_manager={\n    handler={\n      current_functions=MTP\n'
    exit 0
fi
CUR=$(cat "$R/java_funcs" 2>/dev/null || echo "")
APP=$(cat "$R/java_applied" 2>/dev/null || echo 1)
SL=$(cat "$R/java_screen_locked" 2>/dev/null || echo false)
UL=$(cat "$R/unlocked_funcs" 2>/dev/null || echo "")
printf 'USB MANAGER STATE (dumpsys usb):\n{\n  device_manager={\n    handler={\n'
case "$CUR" in mtp) echo "      current_functions=MTP" ;; "") ;; *) echo "      current_functions=$CUR" ;; esac
[ "$APP" = "1" ] && echo "      current_functions_applied=true" || echo "      current_functions_applied=false"
[ -n "$UL" ] && echo "      screen_unlocked_functions=$UL"
echo "      screen_locked=$SL"
echo "      connected=true"
echo "      configured=true"
echo "      kernel_state=CONFIGURED"
printf '    }\n    USB Event Log=UsbDeviceManager activity\n  }\n}\n'
exit 0
SHIM

cat > "$WORK/halbin/settings" <<'SHIM'
#!/bin/sh
R=$FAKE_ROOT
if [ "$1" = "get" ] && [ "$3" = "adb_enabled" ]; then
    cat "$R/adb_enabled" 2>/dev/null || echo 1
    exit 0
fi
exit 0
SHIM

cat > "$WORK/halbin/setsid" <<'SHIM'
#!/bin/sh
exec "$@"
SHIM

chmod +x "$WORK/halbin/"*

setup_hal_tree() {
    R="$WORK/$1"
    make_tree "$R" no
    add_lun "$R" 0 ""
    mkdir -p "$R/usb_gadget/g1/functions/ffs.adb" "$R/usb_gadget/g1/functions/ffs.mtp" "$R/usb_gadget/g1/functions/ffs.ptp" \
             "$R/queue" "$R/overrides" "$R/props"
    printf 'fake-udc' > "$R/usb_gadget/g1/UDC"
    printf '0x18d1' > "$R/usb_gadget/g1/idVendor"
    printf '0x4e11' > "$R/usb_gadget/g1/idProduct"
    printf 'fake-udc' > "$R/usb_gadget/g1/configs/b.1/.keep" 2>/dev/null || true
    rm -f "$R/usb_gadget/g1/configs/b.1/.keep"
    ln -s "../../functions/ffs.adb" "$R/usb_gadget/g1/configs/b.1/function0"
    printf 'configured' > "$R/class/udc/fake-udc/state"
    export FAKE_ROOT="$R"
    printf '2' > "$R/props/sys.usb.configfs"
    printf 'adb' > "$R/props/persist.sys.usb.config"
    printf 'adb' > "$R/props/sys.usb.config"
    printf 'adb' > "$R/props/sys.usb.state"
    printf '' > "$R/props/vendor.usb.config"
    printf '' > "$R/props/persist.vendor.usb.config"
    printf '0' > "$R/vtime"
    printf '0.00 0.00\n' > "$R/uptime"
    export ISO_UPTIME_FILE="$R/uptime"
    printf '0' > "$R/hal_calls"
    printf '0' > "$R/disconnects"
    printf '0' > "$R/svc_count"
    printf '1' > "$R/hal_delay"
    printf '1' > "$R/same_value_trigger"
    printf '1' > "$R/host_enumerates"
    printf '1' > "$R/host_attached"
    printf '' > "$R/java_funcs"
    printf '1' > "$R/java_applied"
    printf 'false' > "$R/java_screen_locked"
    printf '' > "$R/unlocked_funcs"
    printf '0xff48' > "$R/mtp_pid"
    : > "$R/resetprop.log"
    : > "$R/svc_calls.log"
    : > "$R/setprop.log"
}

# Switch the HAL tree to a real MTP+ADB baseline (links ffs.mtp + ffs.adb, PID 0xff48, Java=MTP).
setup_hal_mtp_tree() {
    setup_hal_tree "$1"
    R="$WORK/$1"
    rm -f "$R/usb_gadget/g1/configs/b.1/function0"
    ln -s "../../functions/ffs.mtp" "$R/usb_gadget/g1/configs/b.1/function0"
    ln -s "../../functions/ffs.adb" "$R/usb_gadget/g1/configs/b.1/function1"
    printf '0x2717' > "$R/usb_gadget/g1/idVendor"
    printf '0xff48' > "$R/usb_gadget/g1/idProduct"
    printf 'mtp' > "$R/java_funcs"
    printf '1' > "$R/java_applied"
    printf 'mtp,adb' > "$R/props/sys.usb.config"
}

hal_reset_metrics() {
    printf '0' > "$R/hal_calls"
    printf '0' > "$R/disconnects"
    printf '0' > "$R/svc_count"
    printf '0' > "$R/svc_noop_count"
    : > "$R/setprop.log"
    : > "$R/resetprop.log"
    : > "$R/svc_calls.log"
}
hal_rp_writes() { grep -c "^-n vendor.usb.config" "$R/resetprop.log" 2>/dev/null || true; }

export PATH="$WORK/halbin:$PATH"

mk_hal_on() { mk_on "$1" "$2"; }
mk_hal_off() { mk_off "$1" "$2"; }

hal_reset_metrics() {
    printf '0' > "$R/hal_calls"
    printf '0' > "$R/disconnects"
    printf '0' > "$R/svc_count"
    : > "$R/setprop.log"
}

hal_ms_prop_writes() { grep -c 'setprop:vendor.usb.config=mass_storage' "$R/setprop.log" || true; }
hal_empty_prop_writes() { grep -c "setprop:vendor.usb.config=''" "$R/setprop.log" || true; }
# setprop writes $2 without quotes in log, count empty value lines:
hal_clear_prop_writes() { grep -c '^setprop:vendor.usb.config=$' "$R/setprop.log" || true; }

H_ISO=$(mkbacking hal.iso)

# ---------- H01/H02：charging 开启 1 次 HAL 切换、关闭 1 次 HAL 切换、svc=0 ----------
setup_hal_tree hal-h01
mk_hal_on "$R" "$WORK/hal-on.sh"
mk_hal_off "$R" "$WORK/hal-off.sh"
OUT=$(sh "$WORK/hal-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
check "H01 HAL 充电基线开启 Success" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
check "H01 开启仅写 1 次 mass_storage" "1" "$(hal_ms_prop_writes)"
check "H01 开启仅发生 1 次 HAL 调用" "1" "$(cat "$R/hal_calls")"
check "H01 开启仅发生 1 次断连" "1" "$(cat "$R/disconnects")"
check "H01 开启未调用 svc" "0" "$(cat "$R/svc_count")"
check "H01 开启后脚本未覆盖 serialnumber" "ORIG_SERIAL" "$(cat "$R/usb_gadget/g1/strings/0x409/serialnumber")"
check "H01 开启后无身份快照文件" "no" "$([ -f "$R/tmp/.isodroid_usb_state_g1" ] && echo yes || echo no)"
check "H01 LUN 已装载镜像" "$H_ISO" "$(cat "$(LUN_DIR "$R" 0)/file")"

echo "" > "$(LUN_DIR "$R" 0)/file"
hal_reset_metrics
OUT=$(sh "$WORK/hal-off.sh" 2>&1)
check "H02 HAL 关闭返回 Success" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
check "H02 关闭仅写 1 次空厂商属性" "1" "$(hal_clear_prop_writes)"
check "H02 关闭仅发生 1 次 HAL 调用" "1" "$(cat "$R/hal_calls")"
check "H02 关闭仅发生 1 次断连" "1" "$(cat "$R/disconnects")"
check "H02 关闭未调用 svc" "0" "$(cat "$R/svc_count")"
check "H02 关闭后 PID 为 HAL 设置的 0x4e11" "0x4e11" "$(cat "$R/usb_gadget/g1/idProduct")"
check "H02 关闭后 ADB 链接存在" "yes" "$([ -L "$R/usb_gadget/g1/configs/b.1/function0" ] && echo yes || echo no)"

# ---------- 幂等开启（相同镜像）与不同镜像拒绝（H14/H24） ----------
OUT=$(sh "$WORK/hal-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
hal_reset_metrics
OUT=$(sh "$WORK/hal-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
check "H14 相同镜像重复开启幂等 Success" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
check "H14 幂等开启 0 次 HAL 调用、0 次属性写入" "0/0" "$(cat "$R/hal_calls")/$(wc -l < "$R/setprop.log" | tr -d ' ')"
OTHER_ISO=$(mkbacking other.iso)
OUT=$(sh "$WORK/hal-on.sh" 1 "" "" "" 1 "$(tuple "$OTHER_ISO" other.iso 1 1)" 2>&1)
check "H24 共享 A 时请求开启 B 拒绝假幂等" "Error: USB sharing is already active with different media" "$(printf '%s\n' "$OUT" | tail -n1)"
check "H24 不同镜像拒绝时未改拓扑" "0" "$(cat "$R/hal_calls")"
# restore off for next test
echo "" > "$(LUN_DIR "$R" 0)/file"
OUT=$(sh "$WORK/hal-off.sh" 2>&1)

# ---------- H03/H04：usbd/HAL 延迟 4.2s 收敛也不触发 svc 或第二轮重发 ----------
setup_hal_tree hal-slow
printf '420' > "$R/hal_delay"
mk_hal_on "$R" "$WORK/hal-slow-on.sh"
OUT=$(sh "$WORK/hal-slow-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
check "H04 HAL 4.2 秒后收敛仍开启 Success" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
check "H04 延迟收敛不补 svc" "0" "$(cat "$R/svc_count")"
check "H04 延迟收敛仅写 1 次属性、1 次 HAL 调用" "1/1" "$(hal_ms_prop_writes)/$(cat "$R/hal_calls")"

# ---------- H15：主机未连接/不枚举时返回 Success:waiting-host 且不反复绑定 ----------
setup_hal_tree hal-nohost
printf '0' > "$R/host_enumerates"
mk_hal_on "$R" "$WORK/hal-nohost-on.sh"
OUT=$(sh "$WORK/hal-nohost-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
check "H15 主机未枚举时返回 Success:waiting-host" "Success:waiting-host" "$(printf '%s\n' "$OUT" | tail -n1)"
check "H15 仅 1 次 HAL 调用，不反复补绑" "1" "$(cat "$R/hal_calls")"

# ---------- H22：vendor.usb.config='adb' 且基础拓扑正常 -> 幂等关闭 0 次切换 ----------
setup_hal_tree hal-adb-off
printf 'adb' > "$R/props/vendor.usb.config"
mk_hal_off "$R" "$WORK/hal-adb-off.sh"
OUT=$(sh "$WORK/hal-adb-off.sh" 2>&1)
check "H22 vendor=adb 基础拓扑关闭幂等 Success" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
check "H22 幂等关闭 0 次 HAL 调用、0 次属性写入" "0/0" "$(cat "$R/hal_calls")/$(wc -l < "$R/setprop.log" | tr -d ' ')"

# ---------- H21：vendor 为空但 persist.vendor 为特殊组合 -> 拒绝开启且零拓扑副作用 ----------
setup_hal_tree hal-persist-special
printf 'diag,adb' > "$R/props/persist.vendor.usb.config"
mk_hal_on "$R" "$WORK/hal-ps-on.sh"
OUT=$(sh "$WORK/hal-ps-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
check "H21 persist.vendor 特殊组合拒绝开启" "Error: Unsupported vendor USB composition override" "$(printf '%s\n' "$OUT" | tail -n1)"
check "H21 拒绝时未写属性、未调 HAL、未装载 LUN" "0/0/no" "$(wc -l < "$R/setprop.log" | tr -d ' ')/$(cat "$R/hal_calls")/$([ -s "$(LUN_DIR "$R" 0)/file" ] && echo yes || echo no)"

# ---------- 不支持基线零副作用拒绝（MTP 链接 / persist.sys.usb.config 非 adb） ----------
setup_hal_tree hal-mtp-base
rm -f "$R/usb_gadget/g1/configs/b.1/function0"
ln -s "../../functions/ffs.mtp" "$R/usb_gadget/g1/configs/b.1/function0"
mk_hal_on "$R" "$WORK/hal-mtp-base-on.sh"
OUT=$(sh "$WORK/hal-mtp-base-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
check "HAL 开启预检拒绝 MTP 运行基线" "Error: Unsupported USB baseline" "$(printf '%s\n' "$OUT" | tail -n1)"
check "HAL 拒绝 MTP 基线时零副作用（未调 HAL、未装 LUN）" "0/no" "$(cat "$R/hal_calls")/$([ -s "$(LUN_DIR "$R" 0)/file" ] && echo yes || echo no)"

setup_hal_tree hal-no-adb-prop
printf 'none' > "$R/props/persist.sys.usb.config"
mk_hal_on "$R" "$WORK/hal-noadb-on.sh"
OUT=$(sh "$WORK/hal-noadb-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
check "HAL 拒绝 persist.sys.usb.config!=adb" "Error: Unsupported USB baseline" "$(printf '%s\n' "$OUT" | tail -n1)"

# ---------- H11/H12：关闭恢复态核验拒绝 FF48 只有 ADB、拒绝无 ADB 链接 / 未绑定 UDC ----------
setup_hal_tree hal-bad-pid
mk_hal_off "$R" "$WORK/hal-badp-off.sh"
# vendor 已为空，PID=0xff48 却只有 ADB：idempotent 判据和轮询判据都必须拒绝
printf '0x2717' > "$R/usb_gadget/g1/idVendor"
printf '0xff48' > "$R/usb_gadget/g1/idProduct"
OUT=$(sh "$WORK/hal-badp-off.sh" 2>&1)
check "H11 PID=ff48 只有 ADB 时禁止判充电恢复成功" "Error: USB mode did not restore cleanly" "$(printf '%s\n' "$OUT" | tail -n1)"

# H12：UDC 绑定但没有 ADB 链接（链接为空目录）时禁止判充电正常（外部手工写入假就绪状态，USB 属性轮询超时后最终核验仍拒绝）
setup_hal_tree hal-no-adb-link
mk_hal_off "$R" "$WORK/hal-noadb-link-off.sh"
printf 'mass_storage' > "$R/props/vendor.usb.config"
# Physical topology currently has mass_storage and is missing ADB; HAL delay is 25s (beyond 10s budget)
# so vendor clear enqueues a rebuild that does not land before deadline -> must NOT report Success.
rm -f "$R/usb_gadget/g1/configs/b.1/function0"
ln -s "../../functions/mass_storage.0" "$R/usb_gadget/g1/configs/b.1/function2"
printf '0x9015' > "$R/usb_gadget/g1/idProduct"
printf '2500' > "$R/hal_delay"
OUT=$(sh "$WORK/hal-noadb-link-off.sh" 2>&1)
check "H12 链接未解除且超 deadline 时禁止判恢复成功" "Error: USB mode did not restore cleanly" "$(printf '%s\n' "$OUT" | tail -n1)"

setup_hal_tree hal-bound-empty
mk_hal_off "$R" "$WORK/hal-bound-empty-off.sh"
rm -f "$R/usb_gadget/g1/configs/b.1/function0"
printf 'fake-udc' > "$R/usb_gadget/g1/UDC"
OUT=$(sh "$WORK/hal-bound-empty-off.sh" 2>&1)
check "H12b UDC 已绑定但链接为空时禁止判充电正常" "Error: USB mode did not restore cleanly" "$(printf '%s\n' "$OUT" | tail -n1)"

# ---------- H23：非 0x9015 的合法共享组合（自定义 PID 0xabcd）只要拓扑正确即可成功 ----------
setup_hal_tree hal-custom-pid
printf '0xabcd' > "$R/share_pid"
mk_hal_on "$R" "$WORK/hal-cpid-on.sh"
OUT=$(sh "$WORK/hal-cpid-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
check "H23 非 9015 合法共享 PID 拓扑正确可开启" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"

# ---------- H20：同值 setprop 不触发新 usbd 时脚本不反复重写、不死等 ----------
setup_hal_tree hal-same-no-trigger
printf '0' > "$R/same_value_trigger"
printf 'mass_storage' > "$R/props/vendor.usb.config"
# No mass_storage link: a stale request must not receive any new backing.
mk_hal_on "$R" "$WORK/hal-h20-on.sh"
OUT=$(sh "$WORK/hal-h20-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
check "H20 属性已设但拓扑未收敛时不重写 mass_storage（0 次写入）" "0" "$(hal_ms_prop_writes)"
check "H20 属性已设但非本请求所有权时不擅自清空他人属性" "0" "$(hal_clear_prop_writes)"
check "H20 有限时间内退出未调用 svc" "0" "$(cat "$R/svc_count")"
check "H20 旧属性无链接时不预装介质" "no" "$([ -s "$(LUN_DIR "$R" 0)/file" ] && echo yes || echo no)"

# ---------- H19/H26：回滚期间厂商属性被外部改写为特殊组合时不覆盖外部修改 ----------
setup_hal_tree hal-rollback-external
printf '2000' > "$R/hal_delay"
# Schedule external change of vendor.usb.config to diag,adb at 300cs (during enable window) so rollback sees non-owned override
mkdir -p "$R/overrides"
cat > "$R/overrides/300" <<EOF
printf 'diag,adb' > "$R/props/vendor.usb.config"
EOF
mk_hal_on "$R" "$WORK/hal-h26-on.sh"
OUT=$(sh "$WORK/hal-h26-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
check "H26 回滚期间外部改写厂商属性时脚本不覆盖" "diag,adb" "$(cat "$R/props/vendor.usb.config")"
contains "H26 记录失去厂商组合所有权的原因" "skipped=override_changed" "$OUT"

# 已观测到外部接管，即使随后又出现相同属性，也不能撤销新请求。
setup_hal_tree hal-override-returns
printf '2000' > "$R/hal_delay"
echo "printf 'diag,adb' > '$R/props/vendor.usb.config'" > "$R/overrides/20"
echo "printf 'mass_storage' > '$R/props/vendor.usb.config'" > "$R/overrides/40"
mk_hal_on "$R" "$WORK/hal-override-returns.sh"
OUT=$(sh "$WORK/hal-override-returns.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
RC=$?
"$WORK/halbin/sleep" 0.40
check "外部接管后又改回同值，旧操作退出且不再清属性" "1/0/mass_storage" "$RC/$(hal_clear_prop_writes)/$(cat "$R/props/vendor.usb.config")"

# ---------- 正常开启失败后回滚：厂商组合创建失败回退 ADB，开启收敛超时后撤销属性并清 LUN ----------
setup_hal_tree hal-rollback-clean
printf '1' > "$R/sim_comp_fail"
printf '300' > "$R/hal_delay"  # 3s to run, takes effect at 3s (fallback to base_adb without mass_storage)
mk_hal_on "$R" "$WORK/hal-rb-on.sh"
OUT=$(sh "$WORK/hal-rb-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
check "开启收敛失败返回明确错误" "Error: Could not enable USB sharing through vendor USB HAL" "$(printf '%s\n' "$OUT" | tail -n1)"
check "开启失败回滚后厂商属性已清空" "" "$(cat "$R/props/vendor.usb.config")"
B_AFTER=$(cat "$(LUN_DIR "$R" 0)/file" 2>/dev/null)
MS_LEFT=$(ls -l "$R/usb_gadget/g1/configs/b.1/" 2>/dev/null | grep -c 'mass_storage' || true)
ADB_LEFT=$(ls -l "$R/usb_gadget/g1/configs/b.1/" 2>/dev/null | grep -c 'ffs.adb' || true)
UDC_RB=$(cat "$R/usb_gadget/g1/UDC")
check "开启失败回滚后共享链接消失、ADB 恢复、UDC 已绑定、LUN 已清空" "0/0/1/fake-udc/no" "$(cat "$R/svc_count")/$MS_LEFT/$ADB_LEFT/$UDC_RB/$([ -n "$B_AFTER" ] && echo yes || echo no)"

# ---------- recover 模式：属性已是 base 但链接残留时，受控属性切换让 HAL 拆链，且闭环成功 ----------
setup_hal_tree hal-recover-stuck
# Stuck state: property "" but mass_storage link present and UDC bound, no media
ln -s "../../functions/mass_storage.0" "$R/usb_gadget/g1/configs/b.1/function2"
printf '0x9015' > "$R/usb_gadget/g1/idProduct"
mk_hal_off "$R" "$WORK/hal-rec-on.sh"
# Normal close (no recover arg) on "" property -> only waits (0 property writes), times out with Error:
OUT=$(sh "$WORK/hal-rec-on.sh" normal 2>&1)
check "常规关闭对纯链接残留不盲目重写属性、返回失败" "Error: USB mode did not restore cleanly" "$(printf '%s\n' "$OUT" | tail -n1)"
check "常规关闭 0 次属性写入、0 次 svc" "0/0" "$(wc -l < "$R/setprop.log" | tr -d ' ')/$(cat "$R/svc_count")"
# Explicit recover arg -> triggers one vendor base toggle -> HAL cleans link -> Success
hal_reset_metrics
OUT=$(sh "$WORK/hal-rec-on.sh" recover 2>&1)
check "受控恢复触发一次有效切换并成功恢复" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
check "受控恢复后链接已清除且无残留介质" "0/no" "$([ -L "$R/usb_gadget/g1/configs/b.1/function2" ] && echo 1 || echo 0)/$([ -s "$(LUN_DIR "$R" 0)/file" ] && echo yes || echo no)"
check "受控恢复只调用 0 次 svc、仅 1 次 HAL" "0/1" "$(cat "$R/svc_count")/$(cat "$R/hal_calls")"

# ---------- 只读快照附加字段验证（A2：23+5N 行、单行 Success 收尾、无 EXT） ----------
setup_hal_tree hal-read-snap
mk_read "$R" "$WORK/hal-read.sh"
OUT=$(sh "$WORK/hal-read.sh" 2>&1)
check "只读快照末尾 Success" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
field_rel() {
    local SL
    SL=$(printf '%s\n' "$1" | grep -n '^STATE$' | tail -n1 | cut -d: -f1)
    printf '%s\n' "$1" | sed -n "$((SL + $2 - 1))p"
}
# 旧的 rel_succ（相对「第一个 Success」的负偏移）随 A2 单 Success 协议删除：
# Success 恒为最后一行，设备事实改用 dev_field、Framework 事实改用 fw_field。
check "只读快照只有一行 Success 且为末行" "Success|1" \
    "$(printf '%s\n' "$OUT" | tail -n1)|$(printf '%s\n' "$OUT" | grep -c '^Success$')"
check "只读快照无 EXT/EndEXT 残留" "0" "$(printf '%s\n' "$OUT" | grep -cE '^(EXT|EndEXT)$')"
check "只读快照 halManaged=1（dev[2] sys.usb.configfs=2）" "2" "$(dev_field "$OUT" 3)"
check "只读快照 vidPid 为 0x18d1:0x4e11" "0x18d1:0x4e11" "$(dev_field "$OUT" 10)"
printf 'none' > "$R/usb_gadget/g1/UDC"
mkdir -p "$R/usb_gadget/g1/functions/gsi.rndis"
ln -s "../../functions/gsi.rndis" "$R/usb_gadget/g1/configs/b.1/function1"
OUT=$(sh "$WORK/hal-read.sh" 2>&1)
check "UDC=none 不是绑定，额外功能必须可见" "0/1" "$(field_rel "$OUT" 2)/$(dev_field "$OUT" 9)"
mk_hal_off "$R" "$WORK/hal-foreign-off.sh"
OUT=$(sh "$WORK/hal-foreign-off.sh" recover 2>&1)
check "显式恢复不覆盖外部 RNDIS 组合" "0" "$(wc -l < "$R/setprop.log" | tr -d ' ')"

# ---------- 锁：活锁进程存活时不接管（H29） ----------
setup_hal_tree hal-live-lock
mkdir -p "$R/tmp/.isodroid_usb.lock"
/usr/bin/sleep 300 >/dev/null 2>&1 &
LOCK_PID=$!
# Use gadget_common's own usb_proc_start_id to format owner metadata identically
START_ID=$(ROOT_SUBST "$R" < "$SRC_DIR/gadget_common.sh" | sh -c 'source /dev/stdin 2>/dev/null || . /dev/stdin' 2>/dev/null; echo ok >/dev/null)
START_ID=$(sh -c ". <(cat '$SRC_DIR/gadget_common.sh' | sed 's#/data/local/tmp#$R/tmp#g'); usb_proc_start_id $LOCK_PID" 2>/dev/null || awk '{print $22}' "/proc/$LOCK_PID/stat")
printf 'PID=%s\nSTART=%s\nOP=test\nAT=0\nTOKEN=owner:1\n' "$LOCK_PID" "$START_ID" > "$R/tmp/.isodroid_usb.lock/owner"
mk_hal_off "$R" "$WORK/hal-lock-off.sh"
OUT=$(sh "$WORK/hal-lock-off.sh" 2>&1)
check "H29 持锁进程存活时拒绝并发写（即使锁龄过期）" "Error: Another USB operation is still in progress" "$(printf '%s\n' "$OUT" | tail -n1)"
check "H29 活锁未被第二进程删除" "yes" "$([ -d "$R/tmp/.isodroid_usb.lock" ] && echo yes || echo no)"
kill "$LOCK_PID" 2>/dev/null || true
wait "$LOCK_PID" 2>/dev/null || true

# 陈旧锁（进程已退出）允许回收并继续：
sleep 0.05 >/dev/null 2>&1 &
DEAD_PID=$!
wait "$DEAD_PID" 2>/dev/null || true
printf 'PID=%s\nSTART=999999999\nOP=dead\nAT=0\nTOKEN=owner:dead\n' "$DEAD_PID" > "$R/tmp/.isodroid_usb.lock/owner"
printf '' > "$R/props/vendor.usb.config"
ln -s "../../functions/ffs.adb" "$R/usb_gadget/g1/configs/b.1/function0"
OUT=$(sh "$WORK/hal-lock-off.sh" 2>&1)
check "陈旧死锁可被回收且操作正常完成" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"

# ---------- 时钟小数 .08/.09 解析正确（H30） ----------
# Use ISO_UPTIME_FILE override pointed at fake file to test leading-zero parsing without shell arithmetic octal issues.
printf '12345.09 456.78\n' > "$R/fake_uptime"
common_test=$(ROOT_SUBST "$R" < "$SRC_DIR/gadget_common.sh")
UP=$(ISO_UPTIME_FILE="$R/fake_uptime" sh -c "$common_test
usb_now_cs")
check "H30 /proc/uptime 小数 .09 解析为厘秒整数 1234509" "1234509" "$UP"
printf '12345.08 456.78\n' > "$R/fake_uptime"
UP2=$(ISO_UPTIME_FILE="$R/fake_uptime" sh -c "$common_test
usb_now_cs")
check "H30 /proc/uptime 小数 .08 解析为厘秒整数 1234508" "1234508" "$UP2"

# ---------- N11/R07：预装或提交前外部介入时，绝不清理非本次安装槽位 ----------
setup_hal_tree hal-rb-slots
printf '7' > "$R/props/max_devices_hint"
mkdir -p "$R/usb_gadget/g1/functions/mass_storage.0/lun.1"
printf '/other/slot1.iso' > "$R/usb_gadget/g1/functions/mass_storage.0/lun.1/file"
printf '1' > "$R/usb_gadget/g1/functions/mass_storage.0/lun.1/ro"
printf '0' > "$R/usb_gadget/g1/functions/mass_storage.0/lun.1/cdrom"
mk_hal_on "$R" "$WORK/hal-slots-on.sh"
ISO_SLOT=$(mkbacking slot.iso)
OUT=$(sh "$WORK/hal-slots-on.sh" 8 "" "" "" 1 "$(tuple "$ISO_SLOT" slot.iso 1 1)" 2>&1)
check "非本次槽位有残留介质时拒绝启动且不修改拓扑" "yes/0" "$([ -n "$(cat "$R/usb_gadget/g1/functions/mass_storage.0/lun.1/file")" ] && echo yes || echo no)/$(cat "$R/hal_calls")"

# N11：只在第 0 槽位装好后注入外部介质。断言真正经过了预装和清理，而非提前退出。
setup_hal_tree hal-n11
for idx in {1..7}; do add_lun "$R" "$idx" ""; done
mkdir -p "$R/n11bin"
cat > "$R/n11bin/cat" <<'SHIM'
#!/bin/sh
F="$FAKE_ROOT/usb_gadget/g1/functions/mass_storage.0"
if [ "$1" = "$F/lun.5/file" ] && [ -s "$F/lun.0/file" ] && [ ! -f "$FAKE_ROOT/injected" ]; then
    /bin/cat "$F/lun.0/file" > "$FAKE_ROOT/injected"
    printf '/external/other.iso' > "$F/lun.5/file"
fi
exec /bin/cat "$@"
SHIM
chmod +x "$R/n11bin/cat"
mk_hal_on "$R" "$WORK/hal-n11-on.sh"
OUT=$(PATH="$R/n11bin:$PATH" sh "$WORK/hal-n11-on.sh" 8 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
check "N11 外部介质在预装成功后注入" "$H_ISO" "$(cat "$R/injected")"
check "N11 提交前发现外部介质，中止且不改拓扑" "1/0" "$(printf '%s\n' "$OUT" | grep -c '^Error: LUN 5 still holds media')/$(hal_ms_prop_writes)"
check "N11 只清本次第 0 槽，保留外部第 5 槽" "|/external/other.iso" "$(cat "$(LUN_DIR "$R" 0)/file")|$(cat "$(LUN_DIR "$R" 5)/file")"

# 在提交前读取已写好的槽位时切换 backing；不得把替换进来的镜像发布或弹出。
setup_hal_tree hal-precommit-replaced
mkdir -p "$R/replacebin"
cat > "$R/replacebin/cat" <<'SHIM'
#!/bin/sh
F="$FAKE_ROOT/usb_gadget/g1/functions/mass_storage.0/lun.0/file"
if [ "$1" = "$F" ] && [ -s "$F" ]; then printf '/external/b.iso' > "$F"; fi
exec /bin/cat "$@"
SHIM
chmod +x "$R/replacebin/cat"
mk_hal_on "$R" "$WORK/hal-precommit-replaced.sh"
OUT=$(PATH="$R/replacebin:$PATH" sh "$WORK/hal-precommit-replaced.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
check "预装后同槽换片：拒绝发布且不清新介质" "1|0|/external/b.iso" "$?|$(hal_ms_prop_writes)|$(cat "$(LUN_DIR "$R" 0)/file")"

# 在开启窗口结束前 0.2 秒才完成绑定，尚未满足稳定窗口，不能强拆已发布的可写盘。
setup_hal_tree hal-late-rw
printf '480' > "$R/hal_delay"
mk_hal_on "$R" "$WORK/hal-late-rw.sh"
OUT=$(sh "$WORK/hal-late-rw.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" late.img 0 0)" 2>&1)
check "可写盘已发布时提示安全弹出，不自动断开" "1|1|0|$H_ISO" "$?|$(hal_ms_prop_writes)|$(hal_clear_prop_writes)|$(cat "$(LUN_DIR "$R" 0)/file")"

setup_hal_tree hal-ro-flipped
echo "printf '1' > '$(LUN_DIR "$R" 0)/ro'" > "$R/overrides/20"
mk_hal_on "$R" "$WORK/hal-ro-flipped.sh"
OUT=$(sh "$WORK/hal-ro-flipped.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" late.img 0 0)" 2>&1)
RC=$?
check "已发布可写盘被改成只读，不自动断开或清空" "1|1|0|1|$H_ISO" "$RC|$(hal_ms_prop_writes)|$(hal_clear_prop_writes)|$(cat "$(LUN_DIR "$R" 0)/ro")|$(cat "$(LUN_DIR "$R" 0)/file")"
contains "写保护变动提示先弹出" "kept_media=writable_or_unknown" "$OUT"

setup_hal_tree hal-rollback-no-udc
printf '1' > "$R/sim_comp_fail"
echo "printf '1000' > '$R/hal_delay'" > "$R/overrides/100"
mk_hal_on "$R" "$WORK/hal-rollback-no-udc.sh"
OUT=$(sh "$WORK/hal-rollback-no-udc.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
check "共享链接已消失但 UDC 未重绑，保留介质" "1|$H_ISO" "$(hal_clear_prop_writes)|$(cat "$(LUN_DIR "$R" 0)/file")"
contains "回滚未稳定不能谎报共享链接仍在" "kept_media=base_topology_not_stable" "$OUT"

# 同槽被外部替换后，回滚不能按索引清掉新介质。
setup_hal_tree hal-same-slot
printf '1' > "$R/sim_comp_fail"
cat > "$R/overrides/100" <<EOF
printf '/external/new.iso' > "$(LUN_DIR "$R" 0)/file"
EOF
mk_hal_on "$R" "$WORK/hal-replaced.sh"
OUT=$(sh "$WORK/hal-replaced.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
check "同槽替换：已提交并撤销覆盖且不弹掉新镜像" "1/1//external/new.iso" "$(hal_ms_prop_writes)/$(hal_clear_prop_writes)/$(cat "$(LUN_DIR "$R" 0)/file")"

# 空属性和 mass_storage 残留覆盖两种恢复路径都不得覆盖系统模式。
for VC in "" mass_storage; do
    setup_hal_tree "hal-recover-mtp-$VC"
    printf '%s' "$VC" > "$R/props/vendor.usb.config"
    ln -s "../../functions/ffs.mtp" "$R/usb_gadget/g1/configs/b.1/function1"
    mk_hal_off "$R" "$WORK/hal-mtp-off.sh"
    OUT=$(sh "$WORK/hal-mtp-off.sh" recover 2>&1)
    check "恢复遇到 MTP 不得写属性 (vendor=$VC)" "0" "$(wc -l < "$R/setprop.log" | tr -d ' ')"
done
setup_hal_tree hal-no-debug-recover
printf 'mass_storage' > "$R/props/vendor.usb.config"
printf 'none' > "$R/props/persist.sys.usb.config"
mk_hal_off "$R" "$WORK/hal-no-debug-off.sh"
OUT=$(sh "$WORK/hal-no-debug-off.sh" recover 2>&1)
check "恢复前 USB 调试已关闭，不得清属性触发纯 MTP" "0" "$(wc -l < "$R/setprop.log" | tr -d ' ')"

# ---------- N04/R07：真实开启失败回滚：LUN 仍有预装介质时也能在 0.8s 恢复后快速清槽位（不等满窗口） ----------
setup_hal_tree hal-real-rollback
for idx in {1..7}; do add_lun "$R" "$idx" ""; done
# 1200cs 总预算：第 699cs 取消过期请求，700cs 触发回滚，模拟 0.8s 后恢复。
cat > "$R/overrides/699" <<EOF
rm -f "$R/queue"/*
printf '80' > "$R/hal_delay"
echo "" > "$R/usb_gadget/g1/UDC"
EOF
mk_hal_on "$R" "$WORK/hal-rr-on.sh"
printf '1050' > "$R/hal_delay"
OUT=$(ISO_USB_BUDGET_CS=1200 sh "$WORK/hal-rr-on.sh" 8 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
RC_RR=$?
# Inspect rollback phase timestamps from virtual clock and stderr log:
VT_END=$(cat "$R/vtime")
# Final LUN 0 must be empty and slot 1 untouched (empty), PID restored to charging PID:
check "N04 开启超时回滚后脚本退出非零且报 Error" "1/Error: Could not enable USB sharing through vendor USB HAL" "$RC_RR/$(printf '%s\n' "$OUT" | tail -n1)"
check "N04 回滚后本次预装的槽位0介质已清空" "empty" "$([ -z "$(cat "$(LUN_DIR "$R" 0)/file")" ] && echo empty || echo nonempty)"
check "N04 回滚最终基础拓扑恢复（PID=0x4e11 且无 mass_storage 链接）" "0x4e11/no" "$(cat "$R/usb_gadget/g1/idProduct")/$([ -n "$(ls -l "$R/usb_gadget/g1/configs/b.1/" | grep mass_storage || true)" ] && echo yes || echo no)"
check "N04 恢复后稳定 0.2s 才完成且未耗尽窗口" "yes" "$([ "$VT_END" -ge 800 ] && [ "$VT_END" -lt 1100 ] && echo yes || echo no)"

# ---------- R10：锁 owner 元数据发布失败时不执行 USB 操作、不留永久锁 ----------
setup_hal_tree hal-lock-pub-fail
# Simulate mv failure by making lock dir read-only via fake mv shim on PATH
mkdir -p "$R/fakebin"
cat > "$R/fakebin/mv" <<'SHIM'
#!/bin/sh
case "$3" in */.isodroid_usb.lock/owner) exit 1 ;; esac
exec /bin/mv "$@"
SHIM
chmod +x "$R/fakebin/mv"
printf '' > "$R/props/vendor.usb.config"
mk_hal_off "$R" "$WORK/hal-lockfail-off.sh"
OUT=$(PATH="$R/fakebin:$PATH" sh "$WORK/hal-lockfail-off.sh" 2>&1)
check "R10 owner 发布失败时拒绝执行并返回明确错误" "Error: Another USB operation is still in progress" "$(printf '%s\n' "$OUT" | tail -n1)"
check "R10 失败后未遗留锁目录、未产生拓扑写入" "no/0" "$([ -d "$R/tmp/.isodroid_usb.lock" ] && echo yes || echo no)/$(cat "$R/hal_calls")"

# ---------- N13/R08：/proc/uptime 不可读时立即 exit 1（绝非被 timeout 杀的 124），0 次属性写入 ----------
setup_hal_tree hal-bad-clock
printf 'mass_storage' > "$R/props/vendor.usb.config"
mk_hal_off "$R" "$WORK/hal-badclock-off.sh"
OUT=$(ISO_UPTIME_FILE="$R/nonexistent_uptime_file" timeout 20 sh "$WORK/hal-badclock-off.sh" 2>&1)
RC_CLOCK=$?
check "N13 时钟读取失败精确退出码为 1（非 0 非 124 超时杀死）" "1" "$RC_CLOCK"
check "N13 错误信息包含 Monotonic clock unavailable" "yes" "$(printf '%s' "$OUT" | grep -q 'Monotonic clock unavailable' && echo yes || echo no)"
check "N13 时钟失败后 USB 属性写入次数为 0" "0" "$(wc -l < "$R/setprop.log" | tr -d ' ')"

# ---------- N02：准备阶段已耗尽预算时绝不提交 mass_storage 属性 ----------
setup_hal_tree hal-no-budget
mk_hal_on "$R" "$WORK/hal-nobudget-on.sh"
mk_hal_off "$R" "$WORK/hal-invalid-off.sh"
OUT=$(ISO_USB_BUDGET_CS=bad sh "$WORK/hal-nobudget-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
check "HAL 开启拒绝非数字预算" "1|Error: Invalid USB budget" "$?|$OUT"
OUT=$(sh "$WORK/hal-invalid-off.sh" recover 08 2>&1)
check "HAL 恢复拒绝可能被当作八进制的预算" "1|Error: Invalid USB budget" "$?|$OUT"
OUT=$(ISO_USB_BUDGET_CS=0 sh "$WORK/hal-nobudget-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
check "HAL 零预算在预装前退出" "1|Error: Invalid USB budget" "$?|$OUT"
check "HAL 零预算未触碰 LUN" "no" "$([ -e "$(LUN_DIR "$R" 0)/removable" ] && echo yes || echo no)"
OUT=$(sh "$WORK/hal-invalid-off.sh" recover 0 2>&1)
check "HAL 恢复拒绝零预算" "1|Error: Invalid USB budget" "$?|$OUT"
check "预算参数错误不触发 HAL" "0" "$(cat "$R/hal_calls")"
# Give a script budget (500cs) below the minimum required to run enable (>=650cs) plus rollback reserve.
OUT=$(ISO_USB_BUDGET_CS=500 sh "$WORK/hal-nobudget-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
check "N02 预算不足以覆盖稳定窗口时绝不提交 mass_storage" "0" "$(hal_ms_prop_writes)"
check "N02 预算不足时不触发任何 HAL 切换" "0" "$(cat "$R/hal_calls")"

# ---------- R06：预装期间外部改写厂商属性后，提交前复核拒绝覆盖 ----------
setup_hal_tree hal-precheck-race
# Override getprop to flip vendor.usb.config after preinstall reads, before commit.
mkdir -p "$R/racebin"
cat > "$R/racebin/getprop" <<SHIM
#!/bin/sh
if [ "\$1" = "vendor.usb.config" ]; then
    N=\$(cat "$R/vc_reads" 2>/dev/null || echo 0); N=\$((N + 1)); echo "\$N" > "$R/vc_reads"
    # First read is precheck (VC), second read is VC_NOW in idem (or early checks), final read before setprop:
    if [ "\$N" -ge 4 ]; then printf 'diag,adb'; exit 0; fi
fi
exec "$WORK/halbin/getprop" "\$@"
SHIM
chmod +x "$R/racebin/getprop"
mk_hal_on "$R" "$WORK/hal-race-on.sh"
OUT=$(PATH="$R/racebin:$PATH" sh "$WORK/hal-race-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
# Check either race was detected and aborted, or if pre-check itself rejected: must not write mass_storage
MS_WRITES=$(hal_ms_prop_writes)
check "R06 外部厂商组合在提交前出现时绝不覆盖写入 mass_storage" "0" "$MS_WRITES"
check "R06 已走提交前复核并清除本次介质" "Error: USB mode changed during preparation; aborted without overriding|" "$(printf '%s\n' "$OUT" | tail -n1)|$(cat "$(LUN_DIR "$R" 0)/file")"

# ---------- 8.5 多阶段异步 HAL 模拟：UNBIND -> 清链 -> COMPOSE -> BIND 拆成独立虚拟时间事件 ----------
setup_hal_tree hal-multistage
cat > "$R/ms_hal_event.sh" <<'SHIM'
#!/bin/sh
# Usage: ms_hal_event.sh <root> <stage>
R=$1; STAGE=$2
G="$R/usb_gadget/g1"; CFG="$G/configs/b.1"
case "$STAGE" in
    unbind)
        printf '%s\n' "$(( $(cat "$R/hal_calls") + 1 ))" > "$R/hal_calls"
        echo "" > "$G/UDC"
        printf 'unbind' > "$R/last_stage"
        ;;
    cleanlinks)
        for l in "$CFG"/*; do [ -L "$l" ] && rm -f "$l"; done
        printf 'cleanlinks' > "$R/last_stage"
        ;;
    compose)
        TARGET=$(cat "$R/ms_target")
        if [ "$TARGET" = "mass_storage" ]; then
            printf '0x9015' > "$G/idProduct"
            ln -s "../../functions/mass_storage.0" "$CFG/function2"
            ln -s "../../functions/ffs.adb" "$CFG/function1"
        else
            printf '0x4e11' > "$G/idProduct"
            ln -s "../../functions/ffs.adb" "$CFG/function0"
        fi
        printf 'compose' > "$R/last_stage"
        ;;
    bind)
        UD=$(ls "$R/class/udc" | head -n1)
        printf '%s' "$UD" > "$G/UDC"
        printf 'configured' > "$R/class/udc/$UD/state"
        printf 'bind' > "$R/last_stage"
        ;;
esac
SHIM
mkdir -p "$R/msbin" "$R/ms_events"
cat > "$R/msbin/setprop" <<SHIM
#!/bin/sh
R=$R
[ "\$1" = "vendor.usb.config" ] || { printf '%s' "\$2" > "$R/props/\$1"; exit 0; }
printf 'setprop:%s=%s\n' "\$1" "\$2" >> "$R/setprop.log"
OLD=\$(cat "$R/props/\$1" 2>/dev/null)
printf '%s' "\$2" > "$R/props/\$1"
[ "\$OLD" = "\$2" ] && exit 0
case "\$2" in mass_storage) TGT=mass_storage ;; *) TGT=base_adb ;; esac
echo "\$TGT" > "$R/ms_target"
VT=\$(cat "$R/vtime")
# Stage delays: unbind at +10cs, cleanlinks at +20cs, compose at +35cs, bind at +50cs
for spec in "10:unbind" "20:cleanlinks" "35:compose" "50:bind"; do
    D=\${spec%%:*}; S=\${spec##*:}
    mkdir -p "$R/ms_events/\$((VT+D))"
    printf '%s\n' "\$S" >> "$R/ms_events/\$((VT+D))/stages"
done
exit 0
SHIM
cat > "$R/msbin/sleep" <<SHIM
#!/bin/sh
R=$R
ARG=\${1:-0}; INT=\${ARG%%.*}; FR=\${ARG#*\$INT}; FR=\${FR#.}
FR="\${FR}00"; FR=\${FR%"\${FR#??}"}
CS=\$((INT * 100 + \${FR:-0}))
NEXT=\$((\$(cat "$R/vtime") + CS))
# Fire events in due order up to NEXT
while true; do
    EARLIEST=""
    for d in "$R/ms_events"/*; do
        [ -d "\$d" ] || continue
        BN=\$(basename "\$d")
        if [ "\$BN" -le "\$NEXT" ] && { [ -z "\$EARLIEST" ] || [ "\$BN" -lt "\$EARLIEST" ]; }; then
            EARLIEST="\$BN"
        fi
    done
    [ -z "\$EARLIEST" ] && break
    echo "\$EARLIEST" > "$R/vtime"
    echo "\$((EARLIEST / 100)).\$(printf '%02d' \$((EARLIEST % 100))) 0.00" > "$R/uptime"
    while read -r ST; do
        [ -n "\$ST" ] && sh "$R/ms_hal_event.sh" "\$R" "\$ST"
    done < "$R/ms_events/\$EARLIEST/stages"
    rm -rf "$R/ms_events/\$EARLIEST"
done
echo "\$NEXT" > "$R/vtime"
echo "\$((NEXT / 100)).\$(printf '%02d' \$((NEXT % 100))) 0.00" > "$R/uptime"
exit 0
SHIM
chmod +x "$R/msbin/"*
mk_hal_on "$R" "$WORK/ms-on.sh"
mk_hal_off "$R" "$WORK/ms-off.sh"
# Multi-stage start: must converge to Success only after all 4 stages complete.
OUT=$(PATH="$R/msbin:$PATH" sh "$WORK/ms-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
check "多阶段 HAL 开启（UNBIND→清链→COMPOSE→BIND 分 4 个时间点）最终 Success" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
check "多阶段 HAL 开启结束时最后阶段为 bind 且镜像已装载" "bind/yes" "$(cat "$R/last_stage")/$([ -s "$(LUN_DIR "$R" 0)/file" ] && echo yes || echo no)"
# Multi-stage stop: must converge cleanly after link removal + bind.
echo "" > "$(LUN_DIR "$R" 0)/file"
OUT=$(PATH="$R/msbin:$PATH" sh "$WORK/ms-off.sh" normal 800 2>&1)
check "多阶段 HAL 关闭在分阶段拆链与重绑后 Success 且无残留链接" "Success/no" "$(printf '%s\n' "$OUT" | tail -n1)/$([ -n "$(ls -l "$R/usb_gadget/g1/configs/b.1/" | grep mass_storage || true)" ] && echo yes || echo no)"

# =====================================================================
# 临时 MTP 基线专项测试（HAL V2 + resetprop -n + 单次有界 svc）
# =====================================================================
echo
echo "=== 临时 MTP 基线：静默属性 + 单次 svc + 分层恢复 ==="

export ISO_USB_EXPECTED_VIDPID='0x2717:0xff48' ISO_USB_ORIG_VENDOR=''

# M01: 临时 MTP 正常开启 -> 1 次 svc、0 次 usbd/setprop、1 次 HAL/重枚举
setup_hal_mtp_tree hal-m01-on
mk_hal_on "$R" "$WORK/m01-on.sh"
mk_hal_off "$R" "$WORK/m01-off.sh"
OUT=$(SVC_SYNC=1 ISO_USB_BASE_KIND='mtp' ISO_USB_ORIG_VENDOR='' ISO_USB_BUDGET_CS=1000 \
    sh "$WORK/m01-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
check "M01 临时 MTP 正常开启 Success" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
check "M01 开启 1 次 svc、0 次 setprop、1 次 resetprop -n、1 次 HAL、1 次重枚举" "1/0/1/1/1" \
    "$(cat "$R/svc_count")/$(wc -l < "$R/setprop.log" | tr -d ' ')/$(hal_rp_writes)/$(cat "$R/hal_calls")/$(cat "$R/disconnects")"
check "M01 开启后链接含 mass_storage 且无 MTP" "1/0" \
    "$(ls "$R/usb_gadget/g1/configs/b.1" -l | grep -c mass_storage)/$(ls "$R/usb_gadget/g1/configs/b.1" -l | grep -c ffs.mtp || true)"

# M02: 正常关闭恢复 MTP（Controller 已安全弹出 LUN 后调用）-> 1 次 svc 直接恢复 MTP
echo "" > "$(LUN_DIR "$R" 0)/file"
OUT=$(SVC_SYNC=1 ISO_USB_RESTORE_KIND='mtp' ISO_USB_ORIG_VENDOR='' ISO_USB_EXPECTED_VIDPID='0x2717:0xff48' \
    sh "$WORK/m01-off.sh" normal 800 2>&1)
check "M02 正常关闭恢复 MTP Success" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
check "M02 关闭后 ffs.mtp + ffs.adb 恢复、PID=0xff48、LUN 空" "1/1/0x2717/0xff48/empty" \
    "$(ls -l "$R/usb_gadget/g1/configs/b.1" | grep -c ffs.mtp)/$(ls -l "$R/usb_gadget/g1/configs/b.1" | grep -c ffs.adb)/$(cat "$R/usb_gadget/g1/idVendor")/$(cat "$R/usb_gadget/g1/idProduct")/$([ -z "$(cat "$(LUN_DIR "$R" 0)/file")" ] && echo empty || echo nonempty)"

# M10: 已经恢复 MTP 时再执行关闭 -> 0 次 svc、0 次重枚举（幂等）
hal_reset_metrics
OUT=$(SVC_SYNC=1 ISO_USB_RESTORE_KIND='mtp' ISO_USB_ORIG_VENDOR='' ISO_USB_EXPECTED_VIDPID='0x2717:0xff48' \
    sh "$WORK/m01-off.sh" normal 800 2>&1)
check "M10 重复恢复 MTP 幂等 0 次 svc 0 次重枚举" "Success|0|0|0" \
    "$(printf '%s\n' "$OUT" | tail -n1)|$(cat "$R/svc_count")|$(cat "$R/hal_calls")|$(cat "$R/disconnects")"

# M03a: 解锁偏好为 MTP（screen_unlocked_functions=MTP）-> 拒绝且零写入
setup_hal_mtp_tree hal-m03-pref
printf 'MTP' > "$R/unlocked_funcs"
mk_hal_on "$R" "$WORK/m03-on.sh"
OUT=$(SVC_SYNC=1 ISO_USB_BASE_KIND='mtp' ISO_USB_ORIG_VENDOR='' ISO_USB_BUDGET_CS=1000 \
    sh "$WORK/m03-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
check "M03 解锁默认偏好 MTP 拒绝开启且零写入" "Error: USB default functions enabled|0|0|0|no" \
    "$(printf '%s\n' "$OUT" | tail -n1)|$(cat "$R/svc_count")|$(hal_rp_writes)|$(wc -l < "$R/setprop.log" | tr -d ' ')|$([ -s "$(LUN_DIR "$R" 0)/file" ] && echo yes || echo no)"

# M03b: 解锁偏好为 PTP（非零非 MTP）同样拒绝
setup_hal_mtp_tree hal-m03-ptp-pref
printf 'PTP' > "$R/unlocked_funcs"
mk_hal_on "$R" "$WORK/m03p-on.sh"
OUT=$(SVC_SYNC=1 ISO_USB_BASE_KIND='mtp' ISO_USB_ORIG_VENDOR='' sh "$WORK/m03p-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
check "M03b 解锁默认偏好非零（PTP）同样拒绝开启" "0" "$(cat "$R/svc_count")"

# M04: dumpsys 失败或输出截断 -> MTP 开启被拒绝，但普通 read_gadget_state 快照仍然成功（Charging 不受影响）
setup_hal_mtp_tree hal-m04-trunc
printf '1' > "$R/dumpsys_fail"
mk_hal_on "$R" "$WORK/m04-on.sh"
mk_read "$R" "$WORK/m04-read.sh"
OUT=$(SVC_SYNC=1 ISO_USB_BASE_KIND='mtp' ISO_USB_ORIG_VENDOR='' sh "$WORK/m04-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
check "M04 dumpsys 截断时 MTP 准入拒绝" "Error: Could not verify USB state" "$(printf '%s\n' "$OUT" | tail -n1)"
check "M04 dumpsys 失败不影响普通 STATE 快照" "Success" "$(sh "$WORK/m04-read.sh" 2>/dev/null | tail -n1)"

setup_hal_tree hal-m04-charging
printf '1' > "$R/dumpsys_fail"
mk_hal_on "$R" "$WORK/m04c-on.sh"
OUT=$(sh "$WORK/m04c-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
check "M04 Charging 开启完全不受 dumpsys 失败影响" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"

# M05: resetprop 不支持 -n -> 拒绝开启，绝不回退普通 setprop
setup_hal_mtp_tree hal-m05-rpno
printf '1' > "$R/rp_no_n"
mk_hal_on "$R" "$WORK/m05-on.sh"
OUT=$(SVC_SYNC=1 ISO_USB_BASE_KIND='mtp' ISO_USB_ORIG_VENDOR='' sh "$WORK/m05-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
check "M05 resetprop 不支持 -n 时拒绝开启且 0 属性写入 0 svc" "Error: USB root capability unavailable|0|0" \
    "$(printf '%s\n' "$OUT" | tail -n1)|$(wc -l < "$R/setprop.log" | tr -d ' ')|$(cat "$R/svc_count")"

# M06: resetprop -n 修改 vendor.usb.config 失败 -> 不派发 svc
setup_hal_mtp_tree hal-m06-rpfail
mkdir -p "$R/rpbinfail"
cat > "$R/rpbinfail/resetprop" <<SHIM
#!/bin/sh
for a in "\$@"; do
    if [ "\$a" = "--help" ]; then echo "--skip-svc"; exit 0; fi
    if [ "\$a" = "vendor.usb.config" ]; then exit 1; fi
done
exec "$WORK/halbin/resetprop" "\$@"
SHIM
chmod +x "$R/rpbinfail/resetprop"
mk_hal_on "$R" "$WORK/m06-on.sh"
OUT=$(PATH="$R/rpbinfail:$PATH" SVC_SYNC=1 ISO_USB_BASE_KIND='mtp' ISO_USB_ORIG_VENDOR='' ISO_USB_BUDGET_CS=1000 \
    sh "$WORK/m06-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
check "M06 静默改 vendor 属性失败时不派发 svc 且报错" "Error: Could not set vendor USB composition|0" \
    "$(printf '%s\n' "$OUT" | tail -n1)|$(cat "$R/svc_count")"

# M11/M12/M13: 恢复判据严格性
# M11: 恢复回读为纯 ADB（缺 MTP 链接）-> 关闭脚本报错
setup_hal_mtp_tree hal-m11-pureadb
rm -f "$R/usb_gadget/g1/configs/b.1/function0"
printf '0x4e11' > "$R/usb_gadget/g1/idProduct"
mk_hal_off "$R" "$WORK/m11-off.sh"
OUT=$(ISO_USB_RESTORE_KIND='mtp' ISO_USB_ORIG_VENDOR='' ISO_USB_EXPECTED_VIDPID='0x2717:0xff48' \
    sh "$WORK/m11-off.sh" normal 250 2>&1)
check "M11 纯 ADB 不被判为 MTP 已恢复" "Error: USB mode did not restore cleanly" "$(printf '%s\n' "$OUT" | tail -n1)"

# M12: PID 正确但链接只有 ffs.mtp 缺 ffs.adb -> 不判成功
setup_hal_mtp_tree hal-m12-noadb
rm -f "$R/usb_gadget/g1/configs/b.1/function1"
mk_hal_off "$R" "$WORK/m12-off.sh"
OUT=$(ISO_USB_RESTORE_KIND='mtp' ISO_USB_ORIG_VENDOR='' ISO_USB_EXPECTED_VIDPID='0x2717:0xff48' \
    sh "$WORK/m12-off.sh" normal 250 2>&1)
check "M12 MTP 链接在但缺 ADB 链接不判恢复成功" "Error: USB mode did not restore cleanly" "$(printf '%s\n' "$OUT" | tail -n1)"

# M12b: VID/PID 不匹配（预期 ff48 实际 ff40）-> 不判成功
setup_hal_mtp_tree hal-m12-pid
printf '0xff40' > "$R/usb_gadget/g1/idProduct"
mk_hal_off "$R" "$WORK/m12p-off.sh"
OUT=$(ISO_USB_RESTORE_KIND='mtp' ISO_USB_ORIG_VENDOR='' ISO_USB_EXPECTED_VIDPID='0x2717:0xff48' \
    sh "$WORK/m12p-off.sh" normal 250 2>&1)
check "M12b 期望 VID/PID 与恢复后身份不一致时不判成功" "Error: USB mode did not restore cleanly" "$(printf '%s\n' "$OUT" | tail -n1)"

# M13: Java 显示 MTP 且 applied=true，但实际拓扑为纯 ADB，且 vendor 已 base -> svc 重发也不盲信（不判成功）
setup_hal_mtp_tree hal-m13-lie
rm -f "$R/usb_gadget/g1/configs/b.1/function0"
printf '0x4e11' > "$R/usb_gadget/g1/idProduct"
printf '1' > "$R/svc_deaf"
mk_hal_off "$R" "$WORK/m13-off.sh"
OUT=$(SVC_SYNC=1 ISO_USB_RESTORE_KIND='mtp' ISO_USB_ORIG_VENDOR='' ISO_USB_EXPECTED_VIDPID='0x2717:0xff48' \
    sh "$WORK/m13-off.sh" normal 300 2>&1)
check "M13 Java 谎称 MTP 但物理纯 ADB 时不判成功" "Error: USB mode did not restore cleanly" "$(printf '%s\n' "$OUT" | tail -n1)"
check "M13 物理异常时脚本内最多派发 1 次 svc（绝不循环重发）" "1" "$(cat "$R/svc_count")"

# M14: 外部已切 RNDIS（other 链接）时 MTP 恢复不抢模式
setup_hal_tree hal-m14-rndis
mkdir -p "$R/usb_gadget/g1/functions/gsi.rndis"
ln -s "../../functions/gsi.rndis" "$R/usb_gadget/g1/configs/b.1/function2"
mk_hal_off "$R" "$WORK/m14-off.sh"
OUT=$(ISO_USB_RESTORE_KIND='mtp' ISO_USB_ORIG_VENDOR='' ISO_USB_EXPECTED_VIDPID='0x2717:0xff48' \
    sh "$WORK/m14-off.sh" recover 400 2>&1)
check "M14 外部 RNDIS 接管时恢复 MTP 拒绝且不写属性不发 svc" "Error: USB mode did not restore cleanly|0|0" \
    "$(printf '%s\n' "$OUT" | tail -n1)|$(wc -l < "$R/setprop.log" | tr -d ' ')|$(cat "$R/svc_count")"

# M15: 点击关闭后手机已重新锁屏（screen_locked=true）-> 禁止在锁屏下派发 MTP svc
setup_hal_tree hal-m15-locked
ln -s "../../functions/mass_storage.0" "$R/usb_gadget/g1/configs/b.1/function2"
printf '0x05c6' > "$R/usb_gadget/g1/idVendor"
printf '0x9015' > "$R/usb_gadget/g1/idProduct"
printf 'mass_storage' > "$R/props/vendor.usb.config"
printf '' > "$R/java_funcs"
printf 'true' > "$R/java_screen_locked"
mk_hal_off "$R" "$WORK/m15-off.sh"
OUT=$(ISO_USB_RESTORE_KIND='mtp' ISO_USB_ORIG_VENDOR='' ISO_USB_EXPECTED_VIDPID='0x2717:0xff48' \
    sh "$WORK/m15-off.sh" normal 400 2>&1)
check "M15 关闭前发现已锁屏时不派发恢复 svc" "Error: USB screen locked|0" \
    "$(printf '%s\n' "$OUT" | tail -n1)|$(cat "$R/svc_count")"

# 中断在静默写入后，MTP 保持原样：快照要能识别，显式恢复不重枚举。
setup_hal_mtp_tree hal-interrupted
printf 'mass_storage' > "$R/props/vendor.usb.config"
mk_read "$R" "$WORK/interrupted-read.sh"
mk_hal_off "$R" "$WORK/interrupted-off.sh"
OUT=$(sh "$WORK/interrupted-read.sh")
check "静默准备中断仍可读到 Framework=MTP" "MTP" "$(fw_field "$OUT" 2)"
OUT=$(ISO_USB_RESTORE_KIND=mtp sh "$WORK/interrupted-off.sh" recover 500 2>&1)
check "静默准备中断仅撤销覆盖，不派发 svc" "Success||0" "$(printf '%s\n' "$OUT" | tail -1)|$(cat "$R/props/vendor.usb.config")|$(cat "$R/svc_count")"
# 原断言 grep -c silent_probe 恒为 0（生产代码里没有该字符串），换成真正能判红的形式：
# resetprop 只允许 --help 探测与 vendor.usb.config 覆盖；剥离属性名与 flag 后仍有残留即判红。
# （注意不能用 /[a-z]/ 判断残留：flag "-n" 本身就含字母，且 UTF-8 locale 下 [a-z] 还会误配标点。）
A1_RP_BAD=$(awk '{
    if ($0 == "--help") next
    t = $0
    gsub(/vendor\.usb\.config/, "", t)
    gsub(/(^| )( *)(-n|--skip-svc|-d|--delegate-setprop)( |$)/, " ", t)
    gsub(/[[:space:]]/, "", t)
    if (length(t) > 0) print $0
}' "$R/resetprop.log")
check "只读探测与恢复只触碰 vendor.usb.config，未写任何其它属性" "" "$A1_RP_BAD"

setup_hal_mtp_tree hal-inconsistent
mk_hal_on "$R" "$WORK/inconsistent-on.sh"
mk_hal_off "$R" "$WORK/inconsistent-off.sh"
mk_read "$R" "$WORK/inconsistent-read.sh"
printf 'handler={\ncurrent_functions=MTP\ncurrent_functions_applied=true\nscreen_locked=false\n}\n' > "$R/custom_dump"
OUT=$(sh "$WORK/inconsistent-read.sh")
check "无 device_manager 的孤立 handler 不能令快照通过准入" "0" "$(fw_field "$OUT" 1)"
rm -f "$R/custom_dump"
printf 'addressed' > "$R/class/udc/fake-udc/state"
OUT=$(ISO_USB_RESTORE_KIND=mtp sh "$WORK/inconsistent-off.sh" normal 300 2>&1)
check "UDC 已绑定未 configured 时物理基线达成可正常恢复" "0|1" "$?|$(printf '%s\n' "$OUT" | tail -n1 | grep -c '^Success$')"
printf 'not attached' > "$R/class/udc/fake-udc/state"
OUT=$(ISO_USB_RESTORE_KIND=mtp sh "$WORK/inconsistent-off.sh" normal 300 2>&1)
check "未接主机(not attached)时重复恢复幂等成功" "0|1" "$?|$(printf '%s\n' "$OUT" | tail -n1 | grep -c '^Success$')"
printf 'configured' > "$R/class/udc/fake-udc/state"
OUT=$(ISO_USB_BASE_KIND=mtp ISO_USB_EXPECTED_VIDPID=0x2717:0xff40 SVC_SYNC=1 sh "$WORK/inconsistent-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
check "开启前 VID/PID 已变化，拒绝写入" "1|0|0" "$?|$(hal_rp_writes)|$(cat "$R/svc_count")"

setup_hal_mtp_tree hal-ineffective
mk_hal_on "$R" "$WORK/ineffective-on.sh"
mk_hal_off "$R" "$WORK/ineffective-off.sh"
touch "$R/rp_no_effect"
OUT=$(ISO_USB_BASE_KIND=mtp SVC_SYNC=1 sh "$WORK/ineffective-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
check "静默写入返回零但未生效，不派发 svc，清理未发布介质" "1|0|" "$?|$(cat "$R/svc_count")|$(cat "$(LUN_DIR "$R" 0)/file")"
printf 'mass_storage' > "$R/props/vendor.usb.config"
OUT=$(ISO_USB_RESTORE_KIND=mtp sh "$WORK/ineffective-off.sh" normal 300 2>&1)
check "静默撤销未生效，不派发 svc" "1|0" "$?|$(cat "$R/svc_count")"

setup_hal_tree hal-fw-foreign
printf 'mass_storage' > "$R/props/vendor.usb.config"
ln -s "../../functions/mass_storage.0" "$R/usb_gadget/g1/configs/b.1/function2"
mk_hal_off "$R" "$WORK/fw-foreign.sh"
printf 'RNDIS' > "$R/java_funcs"
OUT=$(ISO_USB_RESTORE_KIND=mtp sh "$WORK/fw-foreign.sh" normal 300 2>&1)
check "Framework 已切 RNDIS，物理仍是共享时不抢回" "1|0|0" "$?|$(hal_rp_writes)|$(cat "$R/svc_count")"
printf '' > "$R/java_funcs"
printf '0' > "$R/adb_enabled"
OUT=$(ISO_USB_RESTORE_KIND=mtp sh "$WORK/fw-foreign.sh" normal 300 2>&1)
check "共享期间关闭调试，不按原 ADB 掩码恢复" "1|0|0" "$?|$(hal_rp_writes)|$(cat "$R/svc_count")"

setup_hal_mtp_tree hal-async-adb
printf 'adb' > "$R/props/vendor.usb.config"
printf '80' > "$R/hal_delay"
mk_hal_on "$R" "$WORK/async-adb-on.sh"
mk_hal_off "$R" "$WORK/async-adb-off.sh"
OUT=$(ISO_USB_ORIG_VENDOR=adb ISO_USB_BASE_KIND=mtp sh "$WORK/async-adb-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
check "异步 MTP 开启：原厂商值 adb，单次 Framework 派发" "Success|1|1" "$(printf '%s\n' "$OUT" | tail -1)|$(cat "$R/svc_count")|$(cat "$R/hal_calls")"
: > "$(LUN_DIR "$R" 0)/file"
OUT=$(ISO_USB_ORIG_VENDOR=adb ISO_USB_RESTORE_KIND=mtp sh "$WORK/async-adb-off.sh" normal 800 2>&1)
check "异步 MTP 关闭：恢复原厂商值 adb，开关各一次断连" "Success|adb|2|2|0" "$(printf '%s\n' "$OUT" | tail -1)|$(cat "$R/props/vendor.usb.config")|$(cat "$R/svc_count")|$(cat "$R/disconnects")|$(wc -l < "$R/setprop.log" | tr -d ' ')"

setup_hal_mtp_tree hal-fw-ptp
mk_hal_on "$R" "$WORK/fw-ptp-on.sh"
echo "printf 'PTP' > '$R/java_funcs'" > "$R/overrides/10"
OUT=$(ISO_USB_BASE_KIND=mtp SVC_SYNC=1 sh "$WORK/fw-ptp-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
check "物理共享中 Framework 变 PTP 不报成功、回滚不抢回" "1|1|1" "$?|$(cat "$R/svc_count")|$(hal_rp_writes)"

# MTP 开启失败回滚：超时时先恢复 MTP 物理拓扑，再清本次预装介质（验证无循环依赖）
setup_hal_mtp_tree hal-mtp-rb
printf '2500' > "$R/hal_delay" # enable never converges within budget
mk_hal_on "$R" "$WORK/mtp-rb-on.sh"
printf '40' > "$R/mtp_delay"
OUT=$(ISO_USB_BASE_KIND='mtp' ISO_USB_ORIG_VENDOR='' ISO_USB_BUDGET_CS=1400 \
    sh "$WORK/mtp-rb-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
check "MTP 开启失败回滚退出码与错误" "1|Error: Could not enable USB sharing through vendor USB HAL" \
    "$?|$(printf '%s\n' "$OUT" | tail -n1)"
check "MTP 开启回滚后物理回到 MTP+ADB、原 PID 恢复、本次 LUN 已清空" "0x2717:0xff48|empty" \
    "$(cat "$R/usb_gadget/g1/idVendor"):$(cat "$R/usb_gadget/g1/idProduct")|$([ -z "$(cat "$(LUN_DIR "$R" 0)/file")" ] && echo empty || echo nonempty)"

check "MTP 开启超时后只恢复一次且 Framework 已应用" "2|mtp|1" "$(cat "$R/svc_count")|$(cat "$R/java_funcs")|$(cat "$R/java_applied")"
unset FAKE_ROOT ISO_UPTIME_FILE ISO_USB_EXPECTED_VIDPID ISO_USB_ORIG_VENDOR
export PATH="$WORK/test-bin:$PATH"

echo
echo "=== 传统 init 模式 (configfs=1)：从 PTP+ADB 开启，关闭恢复 PTP+ADB 而非写死 MTP ==="
R="$WORK/legacy-ptp"; make_tree "$R" no
mkdir -p "$R/usb_gadget/g1/functions/ffs.adb" "$R/usb_gadget/g1/functions/ffs.ptp"
printf '0x2717' > "$R/usb_gadget/g1/idVendor"
printf '0xff60' > "$R/usb_gadget/g1/idProduct"
export FAKE_COMMON_ROOT="$R"
printf 'ptp,adb' > "$R/sys_cfg"
ln -s "../../functions/ffs.ptp" "$R/usb_gadget/g1/configs/b.1/f1"
ln -s "../../functions/ffs.adb" "$R/usb_gadget/g1/configs/b.1/f2"
mk_on "$R" "$WORK/lp-on.sh"
mk_off "$R" "$WORK/lp-off.sh"
LP=$(mkbacking lptp.iso)
OUT=$(sh "$WORK/lp-on.sh" 1 "" "" "" 1 "$(tuple "$LP" lptp.iso 1 1)" 2>&1)
check "传统模式开启成功" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
echo "" > "$(LUN_DIR "$R" 0)/file"
OUT=$(sh "$WORK/lp-off.sh" 2>&1)
check "传统模式关闭从 PTP 开启后恢复成功" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
check "传统模式关闭后 ffs.ptp 链接恢复" "yes" "$(ls -l "$R/usb_gadget/g1/configs/b.1/" | grep -q 'ffs.ptp' && echo yes || echo no)"
check "传统模式关闭后 sys.usb.config 恢复 ptp,adb" "ptp,adb" "$(cat "$R/sys_cfg")"
unset FAKE_ROOT FAKE_HAL_PROPS FAKE_COMMON_ROOT

echo
echo "=== 交叉审查回归：svc no-op 仅充电基线关闭 / 无快照关闭 / 快照防污染 / 断链清理 ==="
mkdir -p "$WORK/noopbin"
cat > "$WORK/noopbin/svc" <<'SHIM'
#!/bin/sh
ROOT="$FAKE_ROOT"
G="$ROOT/usb_gadget/g1"
CFG="$G/configs/b.1"
MODE="${3:-charging}"
if [ -z "${3:-}" ] && [ "$(cat "$ROOT/sys_cfg")" = "adb" ]; then
    exit 0
fi
for l in "$CFG"/*; do [ -L "$l" ] && rm -f "$l"; done
mkdir -p "$G/functions/ffs.adb"
case "$MODE" in
    mtp) ln -s "../../functions/mtp.gs0" "$CFG/f1"; ln -s "../../functions/ffs.adb" "$CFG/f2"; printf '0xff48' > "$G/idProduct"; printf 'mtp,adb' > "$ROOT/sys_cfg" ;;
    ptp) ln -s "../../functions/ptp.gs1" "$CFG/f1"; ln -s "../../functions/ffs.adb" "$CFG/f2"; printf '0xff18' > "$G/idProduct"; printf 'ptp,adb' > "$ROOT/sys_cfg" ;;
    *) ln -s "../../functions/ffs.adb" "$CFG/f1"; printf '0x4e11' > "$G/idProduct"; printf 'adb' > "$ROOT/sys_cfg" ;;
esac
printf 'fake-udc' > "$G/UDC"
printf 'configured' > "$ROOT/class/udc/fake-udc/state"
exit 0
SHIM
chmod +x "$WORK/noopbin/svc"

R="$WORK/legacy-chg"; make_tree "$R" no
mkdir -p "$R/usb_gadget/g1/functions/ffs.adb" "$R/usb_gadget/g1/functions/mtp.gs0"
ln -s "../../functions/ffs.adb" "$R/usb_gadget/g1/configs/b.1/f1"
printf '0x2717' > "$R/usb_gadget/g1/idVendor"
printf '0xff48' > "$R/usb_gadget/g1/idProduct"
printf 'adb' > "$R/sys_cfg"
printf 'fake-udc' > "$R/usb_gadget/g1/UDC"
mk_on "$R" "$WORK/lc-on.sh"
mk_off "$R" "$WORK/lc-off.sh"
LC=$(mkbacking lc.iso)
OUT=$(PATH="$WORK/noopbin:$PATH" sh "$WORK/lc-on.sh" 1 "" "" "" 1 "$(tuple "$LC" lc.iso 1 1)" 2>&1)
check "仅充电基线开启后建立 mass_storage 链接" "1" "$(ls -l "$R/usb_gadget/g1/configs/b.1/" | grep -c 'mass_storage')"
echo "" > "$(LUN_DIR "$R" 0)/file"
OUT=$(PATH="$WORK/noopbin:$PATH" sh "$WORK/lc-off.sh" 2>&1)
check "仅充电基线 svc no-op 时关闭仍成功" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
check "仅充电基线关闭后 mass_storage 链接已清除" "0" "$(ls -l "$R/usb_gadget/g1/configs/b.1/" | grep -c 'mass_storage')"
check "仅充电基线关闭后恢复原 VID/PID" "0x2717:0xff48" "$(cat "$R/usb_gadget/g1/idVendor"):$(cat "$R/usb_gadget/g1/idProduct")"

# Legacy 无 ADB 专项：模拟 UsbHandlerLegacy 在 adb_enabled=0 时充电映射为 mtp（sys.usb.config=mtp 但无 adb 链接）
echo
echo "=== Legacy 无 ADB 基线（sys.usb.config=mtp / none，无 adb 链接）开启与精确恢复 ==="
mkdir -p "$WORK/noadb_leg_bin"
cat > "$WORK/noadb_leg_bin/svc" <<'SHIM'
#!/bin/sh
R="$(cd "$(dirname "$0")/.." && pwd)/leg-na-root"
G="$R/usb_gadget/g1"; CFG="$G/configs/b.1"
N=$(cat "$R/svc_count" 2>/dev/null || echo 0)
printf '%s' "$((N + 1))" > "$R/svc_count"
CUR=$(cat "$R/sys_cfg")
FW_OLD=$(cat "$R/fw_fn" 2>/dev/null)
if [ "${3:-}" = "mtp" ]; then
    NEW_FW="MTP"
elif [ "${3:-}" = "ptp" ]; then
    NEW_FW="PTP"
else
    NEW_FW=""
fi
# 无 ADB 下充电映射为 mtp 字符串
TARGET_STR="mtp"
[ "$NEW_FW" = "PTP" ] && TARGET_STR="ptp"
if [ -n "$NEW_FW" ]; then printf '%s\n' "$NEW_FW" > "$R/fw_fn"; else : > "$R/fw_fn"; fi
printf 'true' > "$R/fw_applied"
# UsbHandlerLegacy：仅当字符串变化或 usbDataUnlocked（是否 MTP/PTP）变化时触发 setUsbConfig 重建
if [ "$CUR" = "$TARGET_STR" ]; then
    [ -z "$FW_OLD" ] && [ -z "$NEW_FW" ] && exit 0
    [ -n "$FW_OLD" ] && [ -n "$NEW_FW" ] && exit 0
fi
for l in "$CFG"/*; do [ -L "$l" ] && rm -f "$l"; done
case "$NEW_FW" in
    MTP) ln -s "$G/functions/mtp.gs0" "$CFG/f1"; printf '0xff40' > "$G/idProduct"; printf 'mtp' > "$R/sys_cfg"; printf 'mtp' > "$R/prop_sys.usb.state" ;;
    PTP) ln -s "$G/functions/ptp.gs1" "$CFG/f1"; printf '0xff60' > "$G/idProduct"; printf 'ptp' > "$R/sys_cfg"; printf 'ptp' > "$R/prop_sys.usb.state" ;;
    *) ln -s "$G/functions/mtp.gs0" "$CFG/f1"; printf '0xff40' > "$G/idProduct"; printf 'mtp' > "$R/sys_cfg"; printf 'mtp' > "$R/prop_sys.usb.state" ;;
esac
printf '1' > "$R/prop_sys.usb.ffs.ready"
printf 'fake-udc' > "$G/UDC"
printf 'configured' > "$R/class/udc/fake-udc/state"
exit 0
SHIM
cat > "$WORK/noadb_leg_bin/dumpsys" <<'SHIM'
#!/bin/sh
R="$(cd "$(dirname "$0")/.." && pwd)/leg-na-root"
F="$R/fw_fn"
if [ "${1:-}" = "usb" ] && [ -f "$R/prop_sys.usb.configfs" ]; then
    echo "handler={"
    [ -s "$F" ] && echo "  current_functions=$(cat "$F")"
    echo "  current_functions_applied=$(cat "$R/fw_applied" 2>/dev/null || echo true)"
    echo "}"
fi
exit 0
SHIM
cat > "$WORK/noadb_leg_bin/setprop" <<'SHIM'
#!/bin/sh
R="$(cd "$(dirname "$0")/.." && pwd)/leg-na-root"
if [ "${1:-}" = "sys.usb.config" ]; then
    printf '%s' "${2:-}" > "$R/sys_cfg"
    printf '%s' "${2:-}" > "$R/prop_sys.usb.state"
fi
exit 0
SHIM
cat > "$WORK/noadb_leg_bin/settings" <<'SHIM'
#!/bin/sh
if [ "${1:-}" = "get" ] && [ "${3:-}" = "adb_enabled" ]; then
    R="$(cd "$(dirname "$0")/.." && pwd)/leg-na-root"
    cat "$R/adb_enabled" 2>/dev/null || echo 0
    exit 0
fi
exit 0
SHIM
chmod +x "$WORK/noadb_leg_bin/svc" "$WORK/noadb_leg_bin/dumpsys" "$WORK/noadb_leg_bin/setprop" "$WORK/noadb_leg_bin/settings"

setup_legacy_no_adb() {
    R="$WORK/$1"; make_tree "$R" no
    ln -sfn "$R" "$WORK/leg-na-root"
    printf '' > "$R/fw_fn"
    mkdir -p "$R/usb_gadget/g1/functions/ffs.adb" "$R/usb_gadget/g1/functions/mtp.gs0"
    export FAKE_ROOT="$R" FAKE_COMMON_ROOT="$R"
    printf '0' > "$R/adb_enabled"
    printf '0' > "$R/svc_count"
    printf 'true' > "$R/fw_applied"
    printf 'fake-udc' > "$R/usb_gadget/g1/UDC"
    printf 'configured' > "$R/class/udc/fake-udc/state"
    printf 'none' > "$R/prop_sys.usb.config"
    printf 'mtp' > "$R/prop_sys.usb.state"
    printf '1' > "$R/prop_sys.usb.ffs.ready"
    mkdir -p "$R/usb_gadget/g1/functions/ptp.gs1"
    mk_on "$R" "$WORK/$1-on.sh"
    mk_off "$R" "$WORK/$1-off.sh"
}

setup_legacy_no_adb leg-na-chg
ln -s "../../functions/mtp.gs0" "$R/usb_gadget/g1/configs/b.1/f1"
printf '0x2717' > "$R/usb_gadget/g1/idVendor"; printf '0xff40' > "$R/usb_gadget/g1/idProduct"
printf 'mtp' > "$R/sys_cfg"
LNA=$(mkbacking lna.iso)
OUT=$(PATH="$WORK/noadb_leg_bin:$PATH" sh "$WORK/leg-na-chg-on.sh" 1 "" "" "" 1 "$(tuple "$LNA" lna.iso 1 1)" 2>&1)
check "Legacy 无 ADB 充电基线开启成功且已收敛不重复 svc" "Success|0" \
    "$(printf '%s\n' "$OUT" | tail -n1)|$(cat "$R/svc_count")"
echo "" > "$(LUN_DIR "$R" 0)/file"
OUT=$(PATH="$WORK/noadb_leg_bin:$PATH" sh "$WORK/leg-na-chg-off.sh" 2>&1)
check "Legacy 无 ADB 充电基线关闭恢复 Success" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
check "Legacy 无 ADB 充电基线关闭精确还原 mtp.gs0 链接、0xff40 PID 且无 mass_storage 残留" "1|0|0x2717:0xff40" \
    "$(ls -l "$R/usb_gadget/g1/configs/b.1/" | grep -c 'mtp.gs0')|$(ls -l "$R/usb_gadget/g1/configs/b.1/" | grep -c 'mass_storage')|$(cat "$R/usb_gadget/g1/idVendor"):$(cat "$R/usb_gadget/g1/idProduct")"

setup_legacy_no_adb leg-na-none
printf '0x2717' > "$R/usb_gadget/g1/idVendor"; printf '0xff40' > "$R/usb_gadget/g1/idProduct"
printf 'none' > "$R/sys_cfg"
echo "" > "$R/usb_gadget/g1/UDC"
printf 'not attached' > "$R/class/udc/fake-udc/state"
OUT=$(PATH="$WORK/noadb_leg_bin:$PATH" sh "$WORK/leg-na-none-on.sh" 1 "" "" "" 1 "$(tuple "$LNA" lna.iso 1 1)" 2>&1)
check "Legacy 原 sys.usb.config=none 基线开启成功" "ok" "$(case "$(printf '%s\n' "$OUT" | tail -n1)" in Success|Success:waiting-host) echo ok ;; *) printf '%s\n' "$OUT" | tail -n1 ;; esac)"
echo "" > "$(LUN_DIR "$R" 0)/file"
OUT=$(PATH="$WORK/noadb_leg_bin:$PATH" sh "$WORK/leg-na-none-off.sh" 2>&1)
check "Legacy 原 none 基线关闭后链接集合精确还原" "Success|0|0" \
    "$(printf '%s\n' "$OUT" | tail -n1)|$(find "$R/usb_gadget/g1/configs/b.1" -type l | wc -l | tr -d ' ')|$(ls -l "$R/usb_gadget/g1/configs/b.1/" | grep -c 'mass_storage')"
# gadget_common.sh:306-308：原基线为纯 none（零链接）时必须同步还原 sys.usb.config=none，
# 否则残留的 mtp 字符串会在下次重连时把链接拉回来。
check "Legacy 原 none 基线关闭后 sys.usb.config 同步还原为 none" "none" "$(cat "$R/sys_cfg")"

setup_legacy_no_adb leg-na-mtp
ln -s "../../functions/mtp.gs0" "$R/usb_gadget/g1/configs/b.1/f1"
printf '0x2717' > "$R/usb_gadget/g1/idVendor"; printf '0xff40' > "$R/usb_gadget/g1/idProduct"
printf 'mtp' > "$R/sys_cfg"
printf 'MTP\n' > "$R/fw_fn"
OUT=$(PATH="$WORK/noadb_leg_bin:$PATH" sh "$WORK/leg-na-mtp-on.sh" 1 "" "" "" 1 "$(tuple "$LNA" lna.iso 1 1)" 2>&1)
check "Legacy 无 ADB 真 MTP 基线开启成功且执行 1 次充电对齐" "1|ok" \
    "$(cat "$R/svc_count")|$(case "$(printf '%s\n' "$OUT" | tail -n1)" in Success|Success:waiting-host) echo ok ;; *) printf '%s\n' "$OUT" | tail -n1 ;; esac)"
echo "" > "$(LUN_DIR "$R" 0)/file"
OUT=$(PATH="$WORK/noadb_leg_bin:$PATH" sh "$WORK/leg-na-mtp-off.sh" 2>&1)
check "Legacy 无 ADB 真 MTP 基线关闭恢复 MTP Framework 目标" "Success|1|MTP" \
    "$(printf '%s\n' "$OUT" | tail -n1)|$(ls -l "$R/usb_gadget/g1/configs/b.1/" | grep -c 'mtp.gs0')|$(cat "$R/fw_fn" | tr -d '\n')"

setup_legacy_no_adb leg-na-ptp
ln -s "$R/usb_gadget/g1/functions/ptp.gs1" "$R/usb_gadget/g1/configs/b.1/f1"
printf '0x2717' > "$R/usb_gadget/g1/idVendor"; printf '0xff60' > "$R/usb_gadget/g1/idProduct"
printf 'ptp' > "$R/sys_cfg"; printf 'ptp' > "$R/prop_sys.usb.state"
printf 'PTP\n' > "$R/fw_fn"
OUT=$(PATH="$WORK/noadb_leg_bin:$PATH" sh "$WORK/leg-na-ptp-on.sh" 1 "" "" "" 1 "$(tuple "$LNA" lna.iso 1 1)" 2>&1)
check "Legacy 无 ADB PTP 基线开启成功" "ok" "$(case "$(printf '%s\n' "$OUT" | tail -n1)" in Success|Success:waiting-host) echo ok ;; *) printf '%s\n' "$OUT" | tail -n1 ;; esac)"
echo "" > "$(LUN_DIR "$R" 0)/file"
OUT=$(PATH="$WORK/noadb_leg_bin:$PATH" sh "$WORK/leg-na-ptp-off.sh" 2>&1)
check "Legacy 无 ADB PTP 基线关闭恢复 ptp.gs1 与 PTP 目标" "Success|1|0|PTP|0xff60" \
    "$(printf '%s\n' "$OUT" | tail -n1)|$(ls -l "$R/usb_gadget/g1/configs/b.1/" | grep -c 'ptp.gs1')|$(ls -l "$R/usb_gadget/g1/configs/b.1/" | grep -c 'mass_storage')|$(cat "$R/fw_fn" | tr -d '\n')|$(cat "$R/usb_gadget/g1/idProduct")"
setup_legacy_no_adb leg-na-fwmtp
# 开启前是充电假 MTP 基线（FW 充电 0），开启后模拟外部把 Framework 切到了 MTP 目标
ln -s "$R/usb_gadget/g1/functions/mtp.gs0" "$R/usb_gadget/g1/configs/b.1/f1"
printf '0x2717' > "$R/usb_gadget/g1/idVendor"; printf '0xff40' > "$R/usb_gadget/g1/idProduct"
printf 'mtp' > "$R/sys_cfg"; printf 'mtp' > "$R/prop_sys.usb.state"
OUT=$(PATH="$WORK/noadb_leg_bin:$PATH" sh "$WORK/leg-na-fwmtp-on.sh" 1 "" "" "" 1 "$(tuple "$LNA" lna.iso 1 1)" 2>&1)
echo "" > "$(LUN_DIR "$R" 0)/file"
printf 'MTP\n' > "$R/fw_fn"
OUT=$(PATH="$WORK/noadb_leg_bin:$PATH" sh "$WORK/leg-na-fwmtp-off.sh" 2>&1)
check "Legacy 无 ADB 充电目标遇 Framework 残留 MTP 时先切回充电并还原链接" "Success|0|CHARGING" \
    "$(printf '%s\n' "$OUT" | tail -n1)|$(ls -l "$R/usb_gadget/g1/configs/b.1/" | grep -c 'mass_storage')|$(if [ -s "$R/fw_fn" ]; then cat "$R/fw_fn" | tr -d '\n'; else echo CHARGING; fi)"
unset FAKE_ROOT FAKE_COMMON_ROOT

R="$WORK/no-snap-off"; make_tree "$R" no
mkdir -p "$R/usb_gadget/g1/functions/ffs.adb"
ln -s "../../functions/ffs.adb" "$R/usb_gadget/g1/configs/b.1/f1"
rm -rf "$R/usb_gadget/g1/functions/mass_storage.0"
ln -s "../../functions/mass_storage.0" "$R/usb_gadget/g1/configs/b.1/f2"
printf '0x9015' > "$R/usb_gadget/g1/idProduct"
printf 'adb' > "$R/sys_cfg"
printf 'fake-udc' > "$R/usb_gadget/g1/UDC"
rm -f "$R/tmp/.isodroid_usb_state_g1"
mk_off "$R" "$WORK/ns-off.sh"
OUT=$(sh "$WORK/ns-off.sh" 2>&1)
check "无快照关闭返回 Success 且清理断链" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
check "无快照关闭未被强切到 MTP" "adb" "$(cat "$R/sys_cfg")"

R="$WORK/snap-keep"; make_tree "$R" no
mkdir -p "$R/usb_gadget/g1/functions/ffs.adb" "$R/usb_gadget/g1/functions/ffs.ptp"
ln -s "../../functions/ffs.ptp" "$R/usb_gadget/g1/configs/b.1/f1"
ln -s "../../functions/ffs.adb" "$R/usb_gadget/g1/configs/b.1/f2"
printf '0xff18' > "$R/usb_gadget/g1/idProduct"
mk_on "$R" "$WORK/sk-on.sh"
SK=$(mkbacking sk.iso)
OUT=$(sh "$WORK/sk-on.sh" 1 "" "" "" 1 "$(tuple "$SK" sk.iso 1 1)" 2>&1)
BF_SK="$R/tmp/.isodroid_usb_state_g1"
VM_LINE=$(grep '^VMODE' "$BF_SK")
check "第一次开启已保存 PTP 基线快照" "ptp" "$(printf '%s' "$VM_LINE" | cut -f2)"
OUT=$(sh "$WORK/sk-on.sh" 1 "" "" "" 1 "$(tuple "$SK" sk.iso 1 1)" 2>&1 || true)
VM_LINE2=$(grep '^VMODE' "$BF_SK")
check "共享态中重复开启不覆盖原 VMODE 快照" "ptp" "$(printf '%s' "$VM_LINE2" | cut -f2)"

# =====================================================================
# F000 纯存储：模拟实测 HAL 回调与 mServerHolder。禁止触发 usbd 或写任何属性。
echo "=== houji: HAL NONE -> F000 -> FF40 charge bridge -> optional MTP ==="
export FAKE_ROOT ISO_UPTIME_FILE
PURE_SRC="$SRC_DIR/pure_storage.sh"
[ -f "$PURE_SRC" ] || exit 1
PB="$WORK/purebin"
mkdir -p "$PB"
cat > "$PB/sha256sum" <<'SHIM'
#!/bin/sh
[ ! -f "$FAKE_ROOT/wrong_hal" ] || exit 1
echo "5bbbe759f98daddd6f98bd6f13a89180d77009e0b73b4ad5a9e2798c0c6bd743  $1"
SHIM
cat > "$PB/app_process" <<'SHIM'
#!/bin/sh
    [ "$CLASSPATH" = "/fake/app.apk" ] && [ "$1" = /system/bin ] &&
    [ "$2" = io.github.pyjim520.isodroid.usb.GadgetClient ] || exit 1
R=$FAKE_ROOT
G=$R/usb_gadget/g1
C=$G/configs/b.1
case "$3" in
    get) cat "$R/hal_state";;
    none)
        echo NONE >> "$R/actions"
        [ ! -f "$R/refuse" ] || exit 1
        [ ! -s "$R/java_funcs" ] && [ ! -s "$G/functions/mass_storage.0/lun.0/file" ] || exit 1
        : > "$G/UDC"
        rm -f "$C/function0" "$G/os_desc/b.1"
        echo '0:3' > "$R/hal_state"
        if [ -f "$R/takeover" ]; then ln -s ../../functions/ffs.ptp "$C/function0"; fi
        if [ -f "$R/fail_lun" ]; then rm -f "$G/functions/mass_storage.0/lun.0/ro"; mkdir "$G/functions/mass_storage.0/lun.0/ro"; fi
        echo '0:0';;
    restore)
        echo RESTORE >> "$R/actions"
        [ ! -s "$G/functions/mass_storage.0/lun.0/file" ] || exit 1
        [ ! -f "$R/hang" ] || { echo '4:0'; exit 0; }
        rm -f "$C/function0"
        ln -s ../../functions/ffs.mtp "$C/function0"
        ln -s ../configs/b.1 "$G/os_desc/b.1"
        echo 0x2717 > "$G/idVendor"; echo 0xff40 > "$G/idProduct"
        echo mtp > "$C/strings/0x409/configuration"
        echo a600000.dwc3 > "$G/UDC"
        echo '4:2' > "$R/hal_state"
        echo '4:0';;
    *) exit 1;;
esac
SHIM
cat > "$PB/svc" <<'SHIM'
#!/bin/sh
R=$FAKE_ROOT
[ "$1 $2" = "usb setFunctions" ] || exit 1
case "${3:-}" in
    mtp)
        echo MTP >> "$R/actions"
        # 不经过已配置的 FF40，旧的未开放存储 server 会继续存活。
        [ "$(cat "$R/hal_state")" = 4:2 ] && [ "$(cat "$R/usb_gadget/g1/idProduct")" = 0xff40 ] &&
            [ "$(cat "$R/class/udc/a600000.dwc3/state")" = configured ] && echo unlocked > "$R/server"
        printf mtp > "$R/java_funcs";;
    "")
        echo CHARGING >> "$R/actions"
        : > "$R/java_funcs";;
    *) exit 1;;
esac
SHIM
cat > "$PB/sleep" <<'SHIM'
#!/bin/sh
R=$FAKE_ROOT
CS=$(awk -v d="$1" 'BEGIN{printf "%d", d*100}')
NEXT=$(( $(cat "$R/vtime") + CS ))
printf '%s' "$NEXT" > "$R/vtime"
printf '%d.%02d 0.00\n' $((NEXT/100)) $((NEXT%100)) > "$R/uptime"
if [ -f "$R/lock_bridge" ] && grep -q RESTORE "$R/actions"; then echo true > "$R/java_screen_locked"; fi
SHIM
chmod +x "$PB/"*
setup_pure() {
    setup_hal_tree "pure-$1"
    G="$R/usb_gadget/g1";C="$G/configs/b.1";L="$(LUN_DIR "$R" 0)"
    mkdir -p "$G/os_desc" "$C/strings/0x409"
    mv "$R/class/udc/fake-udc" "$R/class/udc/a600000.dwc3"
    echo a600000.dwc3 > "$G/UDC"
    echo a600000.dwc3 > "$R/props/sys.usb.controller"
    echo houji > "$R/props/ro.product.device"
    echo stopped > "$R/props/init.svc.usbd"
    echo running > "$R/props/init.svc.vendor.usbgadget-hal"
    echo 0x2717 > "$G/idVendor";echo 0xff40 > "$G/idProduct"
    echo none > "$R/props/persist.sys.usb.config";echo 0 > "$R/adb_enabled"
    echo 1 > "$L/removable"
    echo '4:2' > "$R/hal_state"
    : > "$R/actions"
    ln -s ../configs/b.1 "$G/os_desc/b.1"
    ln -sfn ../../functions/ffs.mtp "$C/function0"
    { ROOT_SUBST "$R" < "$SRC_DIR/gadget_common.sh"; ROOT_SUBST "$R" < "$PURE_SRC"; } > "$R/pure.sh"
}
pure_run() {
    OUT=$(env PATH="$PB:$WORK/halbin:$PATH" ISO_GADGET_APK="/fake/app.apk" sh "$R/pure.sh" "$@" 2>&1)
    RC=$?
    LAST=$(printf '%s\n' "$OUT" | tail -1)
}
actions() { paste -sd ',' "$R/actions"; }
for target in f000_charge f000_mtp; do
    setup_pure "$target"
    if [ "$target" = f000_mtp ];then printf mtp > "$R/java_funcs"; fi
    pure_run probe
    check "$target 只读探测" '0|Success|' "$RC|$LAST|$(actions)"
    pure_run on "$target" 1400 "$H_ISO"
    check "$target 开启" '0|Success' "$RC|$LAST"
    check "$target F000 唯一链接与只读光盘" "0x05c6|0xf000|1|1|1|$H_ISO" \
        "$(cat "$G/idVendor")|$(cat "$G/idProduct")|$(find "$C" -type l | wc -l)|$(cat "$L/ro")|$(cat "$L/cdrom")|$(cat "$L/file")"
    check "$target 只有 mass_storage.0" yes "$([ "$C/function0" -ef "$G/functions/mass_storage.0" ] && echo yes)"
    mk_read "$R" "$R/read.sh"
    SNAP=$(env PATH="$PB:$WORK/halbin:$PATH" sh "$R/read.sh")
    check "$target 共享中也回读逻辑功能与调试设置" 'CHARGING|0' "$(fw_field "$SNAP" 2)|$(fw_field "$SNAP" 6)"
    pure_run off "$target" 1000
    check "$target 有介质不能拆链" "1|$H_ISO" "$RC|$(cat "$L/file")"
    : > "$L/file";echo 0 > "$L/ro";echo 0 > "$L/cdrom"
    pure_run off "$target" 1000
    check "$target 关闭" "0|Success|0xff40" "$RC|$LAST|$(cat "$G/idProduct")"
    pure_run off "$target" 1000
    expected=NONE,RESTORE
    if [ "$target" = f000_mtp ];then
        expected=CHARGING,NONE,RESTORE,MTP
        check "$target 先还原充电再请求文件传输" unlocked "$(cat "$R/server")"
    fi
    check "$target 幂等，不多发请求" "0|$expected" "$RC|$(actions)"
    check "$target 不写属性" "0|0|none" "$(wc -l < "$R/setprop.log")|$(wc -l < "$R/resetprop.log")|$(cat "$R/props/persist.sys.usb.config")"
done

for x in locked preference wrong_hal debug_on pid foreign refuse takeover fail_lun missing; do
    setup_pure "$x"
    case "$x" in
        locked) echo true > "$R/java_screen_locked";;
        preference) echo MTP > "$R/unlocked_funcs";;
        debug_on) echo 1 > "$R/adb_enabled";;
        pid) echo 0xff48 > "$G/idProduct";;
        foreign) echo rndis > "$R/props/vendor.usb.config";;
        missing) echo '4:3' > "$R/hal_state";;
        *) touch "$R/$x";;
    esac
    pure_run on f000_charge 1200 "$H_ISO"
    expect=""
    case "$x" in
        refuse|takeover) expect=NONE;;
        fail_lun) expect=NONE,RESTORE;;
    esac
    check "F000 $x：拒绝/安全收尾，不发布" "1|$expect|" "$RC|$(actions)|$(cat "$L/file")"
    check "F000 $x：不遗留脚本锁" yes "$([ ! -e "$R/tmp/.isodroid_usb.lock" ] && echo yes)"
done
setup_pure lock-bridge
printf mtp > "$R/java_funcs"
pure_run on f000_mtp 1400 "$H_ISO"
: > "$L/file"
touch "$R/lock_bridge"
pure_run off f000_mtp 1150
check "桥接后锁屏：停在充电，不重新开放 MTP" "1|CHARGING,NONE,RESTORE|0xff40" "$RC|$(actions)|$(cat "$G/idProduct")"
setup_pure timeout
printf mtp > "$R/java_funcs"
pure_run on f000_mtp 1400 "$H_ISO"
: > "$L/file";touch "$R/hang"
off_start=$(cat "$R/vtime")
pure_run off f000_mtp 900
check "HAL 回调成功但拓扑未恢复：限时失败不继续 MTP" "1|CHARGING,NONE,RESTORE|900" "$RC|$(actions)|$(( $(cat "$R/vtime") - off_start ))"

unset FAKE_ROOT ISO_UPTIME_FILE
export PATH="$WORK/test-bin:$PATH"

# =====================================================================
# A1 阶段补齐（只新增测试，不改生产脚本）。三块：
#   A1-a Legacy 无 ADB 真 MTP 恢复的硬顺序断言 + 反向变异验证
#   A1-b Legacy 有 ADB（mtp,adb）基线闭环 + 品牌无关对照
#   A1-c D04 只读路径写入哨兵（read_gadget_state / probe_silent_prop / pure probe）
# 替身全部放在独立目录，与 halbin / test-bin / noadb_leg_bin 不共享状态。
# =====================================================================
unset FAKE_ROOT FAKE_COMMON_ROOT ISO_UPTIME_FILE ISO_USB_STATE_FILE ISO_USB_LOCK_DIR \
      ISO_USB_EXPECTED_VIDPID ISO_USB_ORIG_VENDOR ISO_USB_ORIG_PERSIST ISO_USB_ORIG_MTP \
      ISO_USB_BASE_KIND ISO_USB_RESTORE_KIND ISO_GADGET_APK ISO_PROC_ROOT

# A2：旧的 EXT 块（ext_field）与「第一个 Success 前 7 个尾部字段」（tail_field）随
# 23+5N 单 Success 协议删除，A1 的 C1 断言已改用文件头的 dev_field / fw_field：
#   旧 ext_field 1..9  -> dev_field 6 (mtpLinkCount) / 8 (ptpLinkPresent) / 11 (persistSysUsbConfig) /
#                         fw_field 1 (fwValid) / 2 (fwCurrentFunctions) / 3 (fwCurrentApplied) /
#                         4 (fwUnlockedMode) / 5 (fwScreenLocked) / 6 (fwAdbEnabled)
#   旧 tail_field 1..7 -> dev_field 1 (vendorUsbConfig) / 2 (persistVendorUsbConfig) /
#                         dev_field 3 == "2" 即 halManaged / dev_field 5 (adbShape 取代 adbLinkPresent) /
#                         dev_field 6 + 7 + 8 (mtpLinkCount/mtpLinkForm/ptpLinkPresent 取代 transferLinkPresent) /
#                         dev_field 10 (vidPid) / dev_field 9 (otherFunctionPresent)

echo
echo "=== A1-a：Legacy 无 ADB 真 MTP 恢复硬顺序（解绑 → 等旧 MtpServer 退出 → 解绑态建链 → 绑定 → 唯一 svc） ==="

A1ISO=$(mkbacking a1-mtp.iso)
A1_LEG_BIN="$WORK/a1-leg-bin"
mkdir -p "$A1_LEG_BIN"
# 真实命令绝对路径写进 realpaths，替身用它 exec，避免 PATH 被劫持后递归调用自身。
A1_REAL_LN=$(command -v ln)
case "$A1_REAL_LN" in /*) ;; *) A1_REAL_LN=/usr/bin/ln ;; esac
A1_REAL_RM=$(command -v rm)
case "$A1_REAL_RM" in /*) ;; *) A1_REAL_RM=/usr/bin/rm ;; esac
A1_REAL_SHA=$(command -v sha256sum)
case "$A1_REAL_SHA" in /*) ;; *) A1_REAL_SHA=/usr/bin/sha256sum ;; esac
A1_REAL_SLEEP=/usr/bin/sleep
[ -x "$A1_REAL_SLEEP" ] || A1_REAL_SLEEP=/bin/sleep
printf '%s\n%s\n%s\n' "$A1_REAL_LN" "$A1_REAL_RM" "$A1_REAL_SLEEP" > "$A1_LEG_BIN/realpaths"

# ln/rm：只在参数命中 configs/ 时记录（即被测脚本对 $CONFIG_PATH 的每次建链/删链）。
cat > "$A1_LEG_BIN/ln" <<'SHIM'
#!/bin/sh
R="$FAKE_ROOT"
case "$*" in
    *configs/*)
        U=$(cat "$R/usb_gadget/g1/UDC" 2>/dev/null | tr -d ' \t\r\n')
        [ -z "$U" ] && U=empty
        printf 'LN %s udc=%s\n' "$*" "$U" >> "$R/order.log"
        ;;
esac
exec "$(sed -n 1p "$(dirname "$0")/realpaths")" "$@"
SHIM
cat > "$A1_LEG_BIN/rm" <<'SHIM'
#!/bin/sh
R="$FAKE_ROOT"
case "$*" in
    *configs/*) printf 'RMLINK %s\n' "$*" >> "$R/order.log" ;;
esac
exec "$(sed -n 2p "$(dirname "$0")/realpaths")" "$@"
SHIM
# ps：UDC 非空 -> 旧 MtpServer 还活着（2 个线程）；UDC 已空 -> 前 2 次仍报 1 个，第 3 次起 0 个。
cat > "$A1_LEG_BIN/ps" <<'SHIM'
#!/bin/sh
R="$FAKE_ROOT"
N=$(cat "$R/ps_polls" 2>/dev/null || echo 0)
N=$((N + 1))
printf '%s' "$N" > "$R/ps_polls"
UDCV=$(cat "$R/usb_gadget/g1/UDC" 2>/dev/null | tr -d ' \t\r\n')
if [ -n "$UDCV" ]; then
    CNT=2
else
    if [ "$N" -le 2 ]; then CNT=1; else CNT=0; fi
fi
printf 'PS %s\n' "$CNT" >> "$R/order.log"
i=0
while [ "$i" -lt "$CNT" ]; do echo MtpServer; i=$((i + 1)); done
exit 0
SHIM
# sleep：瞬时返回；只有 hal_svc_usb 在等后台 svc 标记文件时才让出极短真实时间。
cat > "$A1_LEG_BIN/sleep" <<'SHIM'
#!/bin/sh
R="$FAKE_ROOT"
if [ -d "$R/tmp" ] && ls "$R"/tmp/.isodroid_svc_*.sh >/dev/null 2>&1; then
    S=$(sed -n 3p "$(dirname "$0")/realpaths")
    [ -x "$S" ] && "$S" 0.02
fi
exit 0
SHIM
# svc：UsbDeviceManager/UsbHandlerLegacy 替身。Framework 侧自己的重建走 realpaths 里的真实
# rm/ln，不写 order.log —— order.log 只记被测脚本自己做的拓扑动作。
cat > "$A1_LEG_BIN/svc" <<'SHIM'
#!/bin/sh
R="$FAKE_ROOT"
[ "$1" = "usb" ] || exit 0
G="$R/usb_gadget/g1"; CFG="$G/configs/b.1"
RLN=$(sed -n 1p "$(dirname "$0")/realpaths")
RRM=$(sed -n 2p "$(dirname "$0")/realpaths")
printf 'SVC %s\n' "${3:-}" >> "$R/order.log"
N=$(cat "$R/svc_count" 2>/dev/null || echo 0)
printf '%s' "$((N + 1))" > "$R/svc_count"
HAS_ADB=$(cat "$R/base_has_adb" 2>/dev/null || echo 0)
CUR=$(cat "$R/sys_cfg" 2>/dev/null)
FW_OLD=$(cat "$R/fw_fn" 2>/dev/null)
case "${3:-}" in
    mtp) NEW_FW="MTP" ;;
    ptp) NEW_FW="PTP" ;;
    *)   NEW_FW="" ;;
esac
if [ "$HAS_ADB" = "1" ]; then
    case "$NEW_FW" in
        MTP) TGT="mtp,adb" ;;
        PTP) TGT="ptp,adb" ;;
        *)   TGT="adb" ;;
    esac
else
    case "$NEW_FW" in
        PTP) TGT="ptp" ;;
        *)   TGT="mtp" ;;
    esac
fi
if [ -n "$NEW_FW" ]; then printf '%s\n' "$NEW_FW" > "$R/fw_fn"; else : > "$R/fw_fn"; fi
printf 'true' > "$R/fw_applied"
if [ "$CUR" = "$TGT" ]; then
    if [ -z "$FW_OLD" ] && [ -z "$NEW_FW" ]; then exit 0; fi
    if [ -n "$FW_OLD" ] && [ -n "$NEW_FW" ]; then exit 0; fi
fi
for l in "$CFG"/*; do [ -L "$l" ] && "$RRM" -f "$l"; done
if [ "$HAS_ADB" = "1" ]; then
    case "$NEW_FW" in
        MTP)
            "$RLN" -s "../../functions/mtp.gs0" "$CFG/f1" 2>/dev/null
            "$RLN" -s "../../functions/ffs.adb" "$CFG/f2" 2>/dev/null
            printf '0xff48' > "$G/idProduct" ;;
        PTP)
            "$RLN" -s "../../functions/ptp.gs1" "$CFG/f1" 2>/dev/null
            "$RLN" -s "../../functions/ffs.adb" "$CFG/f2" 2>/dev/null
            printf '0xff18' > "$G/idProduct" ;;
        *)
            "$RLN" -s "../../functions/ffs.adb" "$CFG/f1" 2>/dev/null
            printf '0x4e11' > "$G/idProduct" ;;
    esac
else
    case "$NEW_FW" in
        PTP)
            "$RLN" -s "../../functions/ptp.gs1" "$CFG/f1" 2>/dev/null
            printf '0xff60' > "$G/idProduct" ;;
        *)
            "$RLN" -s "../../functions/mtp.gs0" "$CFG/f1" 2>/dev/null
            printf '0xff40' > "$G/idProduct" ;;
    esac
fi
printf '0x2717' > "$G/idVendor"
printf '%s' "$TGT" > "$R/sys_cfg"
printf '%s' "$TGT" > "$R/prop_sys.usb.state"
printf '1' > "$R/prop_sys.usb.ffs.ready"
printf 'fake-udc' > "$G/UDC"
printf 'configured' > "$R/class/udc/fake-udc/state"
exit 0
SHIM
# dumpsys：只读，输出完整 handler 块；写 read_marks.log 便于断言"确实读过"。
cat > "$A1_LEG_BIN/dumpsys" <<'SHIM'
#!/bin/sh
R="$FAKE_ROOT"
[ "$1" = "usb" ] || { echo "USB MANAGER STATE (dumpsys usb):"; exit 0; }
printf 'dumpsys\n' >> "$R/read_marks.log"
CUR=$(cat "$R/fw_fn" 2>/dev/null | tr -d '\n')
APP=$(cat "$R/fw_applied" 2>/dev/null || echo true)
SL=$(cat "$R/fw_locked" 2>/dev/null || echo false)
printf 'USB MANAGER STATE (dumpsys usb):\n{\n  device_manager={\n    handler={\n'
[ -n "$CUR" ] && printf '      current_functions=%s\n' "$CUR"
printf '      current_functions_applied=%s\n' "$APP"
printf '      screen_locked=%s\n' "$SL"
printf '    }\n  }\n}\n'
exit 0
SHIM
cat > "$A1_LEG_BIN/settings" <<'SHIM'
#!/bin/sh
R="$FAKE_ROOT"
if [ "$1" = "get" ] && [ "$3" = "adb_enabled" ]; then
    cat "$R/adb_enabled" 2>/dev/null || echo 0
    exit 0
fi
exit 0
SHIM
cat > "$A1_LEG_BIN/setprop" <<'SHIM'
#!/bin/sh
R="$FAKE_ROOT"
printf 'setprop %s=%s\n' "$1" "$2" >> "$R/setprop_calls.log"
if [ "$1" = "sys.usb.config" ]; then
    printf '%s' "$2" > "$R/sys_cfg"
    printf '%s' "$2" > "$R/prop_sys.usb.state"
fi
exit 0
SHIM
cat > "$A1_LEG_BIN/setsid" <<'SHIM'
#!/bin/sh
exec "$@"
SHIM
cat > "$A1_LEG_BIN/timeout" <<'SHIM'
#!/bin/sh
shift
exec "$@"
SHIM
chmod +x "$A1_LEG_BIN/"*

# 记录函数包装：在拼接脚本里覆盖 bind_gadget，先写 BIND 再做真实绑定（生产脚本未改）。
cat > "$WORK/a1-bind-wrapper.sh" <<'WRAP'
# --- 测试专用包装（只在测试拼接脚本里生效）---
bind_gadget() {
    if [ -z "$UDC_NAME" ]; then
        echo "Error: No UDC controller found"
        return 1
    fi
    printf 'BIND\n' >> "$FAKE_ROOT/order.log"
    echo "$UDC_NAME" > "$UDC_FILE" 2>/dev/null || true
    if gadget_is_bound; then
        return 0
    fi
    echo "Error: Cannot bind UDC $UDC_NAME (controller busy)"
    return 1
}
WRAP

# 带包装的关闭脚本：common -> 包装 -> turn_off（与 mk_off 同样的 ROOT_SUBST 替换）。
mk_off_order() {  # $1=假树根 $2=输出脚本
    { ROOT_SUBST "$1" < "$SRC_DIR/gadget_common.sh"
      cat "$WORK/a1-bind-wrapper.sh"
      ROOT_SUBST "$1" < "$SRC_DIR/turn_off_gadget.sh"; } > "$2"
}

# 恢复阶段硬顺序检查器。返回 0 表示 order.log 满足全部不变量；非 0 时 A1_ORDER_REASON 给出原因。
# 不变量：
#   1) 至少有 1 次 ps 轮询，且记录到非零 MtpServer；
#   2) 最后一个非零 MtpServer 轮询早于第一个 BIND（等旧线程退出后才抢绑）；
#   3) 每次建链 LN 都发生在 UDC 为空（解绑态）；
#   4) 恰好 1 次 SVC，且全部 LN 都在该 SVC 之前；
#   5) 该 SVC 之后不再出现任何 LN / RMLINK / BIND / SVC。
a1_order_check() {
    local LOGF="$1" L N=0 FIRST_BIND=0 LAST_NZ_PS=0 PS_COUNT=0
    local LN_TOTAL=0 LN_BOUND=0 SVC_COUNT=0 SVC_LINE=0 LAST_LN=0 POST=0
    A1_ORDER_REASON=""
    [ -f "$LOGF" ] || { A1_ORDER_REASON="order.log 缺失"; return 1; }
    while IFS= read -r L; do
        N=$((N + 1))
        case "$L" in
            BIND) [ "$FIRST_BIND" -eq 0 ] && FIRST_BIND=$N ;;
            PS\ *)
                PS_COUNT=$((PS_COUNT + 1))
                case "$L" in
                    'PS 0') ;;
                    *) LAST_NZ_PS=$N ;;
                esac
                ;;
            LN\ *)
                LN_TOTAL=$((LN_TOTAL + 1))
                LAST_LN=$N
                case "$L" in
                    *"udc=empty") LN_BOUND=$((LN_BOUND + 1)) ;;
                esac
                ;;
            SVC\ *)
                SVC_COUNT=$((SVC_COUNT + 1))
                SVC_LINE=$N
                ;;
        esac
    done < "$LOGF"
    N=0
    while IFS= read -r L; do
        N=$((N + 1))
        [ "$N" -gt "$SVC_LINE" ] || continue
        case "$L" in
            LN\ *|RMLINK\ *|BIND*|SVC\ *) POST=$((POST + 1)) ;;
        esac
    done < "$LOGF"
    [ "$PS_COUNT" -gt 0 ] || { A1_ORDER_REASON="没有任何 ps 轮询"; return 1; }
    [ "$LAST_NZ_PS" -gt 0 ] || { A1_ORDER_REASON="从未记录到非零 MtpServer"; return 1; }
    [ "$FIRST_BIND" -gt 0 ] || { A1_ORDER_REASON="没有记录到 BIND"; return 1; }
    [ "$LAST_NZ_PS" -lt "$FIRST_BIND" ] || { A1_ORDER_REASON="最后一个非零 MtpServer(第 $LAST_NZ_PS 行) 不早于首个 BIND(第 $FIRST_BIND 行)"; return 1; }
    [ "$LN_TOTAL" -gt 0 ] || { A1_ORDER_REASON="没有记录到建链"; return 1; }
    [ "$LN_BOUND" -eq "$LN_TOTAL" ] || { A1_ORDER_REASON="$((LN_TOTAL - LN_BOUND)) 次建链发生在 UDC 仍绑定态"; return 1; }
    [ "$SVC_COUNT" -eq 1 ] || { A1_ORDER_REASON="svc 调用 $SVC_COUNT 次，应为 1 次"; return 1; }
    [ "$LAST_LN" -lt "$SVC_LINE" ] || { A1_ORDER_REASON="建链(第 $LAST_LN 行) 不在唯一 svc(第 $SVC_LINE 行) 之前"; return 1; }
    [ "$POST" -eq 0 ] || { A1_ORDER_REASON="唯一 svc 之后仍有 $POST 个拓扑动作"; return 1; }
    return 0
}

a1_slot_kind() {
    case "$1" in
        *'/functions/ffs.adb') echo adb ;;
        *'/functions/mtp.gs0') echo mtp.gs0 ;;
        *'/functions/ptp.gs1') echo ptp.gs1 ;;
        *'/functions/mass_storage.0') echo mass_storage.0 ;;
        '') echo none ;;
        *) echo "other:$1" ;;
    esac
}

# 干净的 Legacy 无 ADB 真 MTP 基线假树（不复用 leg-na-root 软链，避免状态串台）。
a1_setup_leg_mtp() {
    R="$WORK/$1"
    make_tree "$R" no
    export FAKE_ROOT="$R" FAKE_COMMON_ROOT="$R"
    mkdir -p "$R/usb_gadget/g1/functions/ffs.adb" \
             "$R/usb_gadget/g1/functions/mtp.gs0" \
             "$R/usb_gadget/g1/functions/ptp.gs1"
    ln -s "../../functions/mtp.gs0" "$R/usb_gadget/g1/configs/b.1/f1"
    printf '0x2717' > "$R/usb_gadget/g1/idVendor"
    printf '0xff40' > "$R/usb_gadget/g1/idProduct"
    printf 'fake-udc' > "$R/usb_gadget/g1/UDC"
    printf 'configured' > "$R/class/udc/fake-udc/state"
    printf 'mtp' > "$R/sys_cfg"
    printf 'mtp' > "$R/prop_sys.usb.state"
    printf '1' > "$R/prop_sys.usb.ffs.ready"
    printf '1' > "$R/prop_sys.usb.configfs"
    printf '0' > "$R/adb_enabled"
    printf '0' > "$R/base_has_adb"
    printf 'MTP\n' > "$R/fw_fn"
    printf 'true' > "$R/fw_applied"
    printf 'false' > "$R/fw_locked"
    printf '0' > "$R/ps_polls"
    : > "$R/order.log"
    : > "$R/read_marks.log"
    : > "$R/svc_count"
    : > "$R/actions"
    mk_on "$R" "$WORK/$1-on.sh"
    mk_off_order "$R" "$WORK/$1-off.sh"
}

a1_setup_leg_mtp a1-leg-mtp-order
OUT=$(PATH="$A1_LEG_BIN:$WORK/test-bin:$PATH" sh "$WORK/a1-leg-mtp-order-on.sh" 1 "" "" "" 1 "$(tuple "$A1ISO" a1.iso 1 1)" 2>&1)
check "A1-a 无 ADB 真 MTP 基线（sys.usb.config=mtp）开启 Success" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
A1_SNAP="$R/tmp/.isodroid_usb_state_g1"
check "A1-a 开启快照记录真实基线：SYSCFG=mtp/BASELINKS=mtp.gs0/VMODE=mtp/VID-PID" "mtp|mtp.gs0|mtp|0x2717|0xff40" \
    "$(grep -m1 '^SYSCFG' "$A1_SNAP" | cut -f2)|$(grep -m1 '^BASELINKS' "$A1_SNAP" | cut -f2)|$(grep -m1 '^VMODE' "$A1_SNAP" | cut -f2)|$(grep -m1 '^VID' "$A1_SNAP" | cut -f2)|$(grep -m1 '^PID' "$A1_SNAP" | cut -f2)"
check "A1-a 开启后槽位 f1=ffs.adb / f2=mass_storage.0 且共享身份 05C6:9015" "adb|mass_storage.0|0x05C6:0x9015" \
    "$(a1_slot_kind "$(readlink "$R/usb_gadget/g1/configs/b.1/f1" 2>/dev/null)")|$(a1_slot_kind "$(readlink "$R/usb_gadget/g1/configs/b.1/f2" 2>/dev/null)")|$(cat "$R/usb_gadget/g1/idVendor"):$(cat "$R/usb_gadget/g1/idProduct")"

# 弹空介质后再跑关闭；order.log 只保留恢复阶段。
echo "" > "$(LUN_DIR "$R" 0)/file"
: > "$R/order.log"
printf '0' > "$R/ps_polls"
: > "$R/svc_count"
: > "$R/read_marks.log"
OUT=$(PATH="$A1_LEG_BIN:$WORK/test-bin:$PATH" sh "$WORK/a1-leg-mtp-order-off.sh" 2>&1)
check "A1-a 无 ADB 真 MTP 基线关闭 Success" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
echo "  A1-a 恢复阶段事件序列: $(awk '{print $1}' "$R/order.log" | tr '\n' ',')"

A1_ORDER_EVENTS=$(awk '{print $1}' "$R/order.log" | tr '\n' ',')
A1_ORDER_ACCEPT=no
if a1_order_check "$R/order.log"; then A1_ORDER_ACCEPT=yes; fi
check "A1-a 顺序检查器接受真实恢复日志（全部不变量成立）" "yes" "$A1_ORDER_ACCEPT"
A1_FIRST_BIND=$(grep -n '^BIND$' "$R/order.log" | head -n1 | cut -d: -f1)
A1_LAST_NZ_PS=$(grep -n '^PS [1-9]' "$R/order.log" | tail -n1 | cut -d: -f1)
A1_SVC_COUNT=$(grep -c '^SVC ' "$R/order.log" || true)
A1_SVC_LINE=$(grep -n '^SVC ' "$R/order.log" | tail -n1 | cut -d: -f1)
A1_LN_COUNT=$(grep -c '^LN ' "$R/order.log" || true)
A1_LN_BOUND=$(grep -c '^LN .*udc=empty' "$R/order.log" || true)
A1_LN_LAST=$(grep -n '^LN ' "$R/order.log" | tail -n1 | cut -d: -f1)
A1_POST=$(awk -v s="$A1_SVC_LINE" 'NR>s && /^(LN|RMLINK|BIND|SVC)/ {n++} END{print n+0}' "$R/order.log")
check "A1-a 不变量1：至少一次 ps 轮询记录到非零 MtpServer，且最后一次非零早于首个 BIND" "yes|before" \
    "$([ -n "$A1_LAST_NZ_PS" ] && [ -n "$A1_FIRST_BIND" ] && echo yes || echo no)|$([ -n "$A1_LAST_NZ_PS" ] && [ -n "$A1_FIRST_BIND" ] && [ "$A1_LAST_NZ_PS" -lt "$A1_FIRST_BIND" ] && echo before || echo "after($A1_LAST_NZ_PS/$A1_FIRST_BIND)")"
check "A1-a 不变量2：每次建链都在 UDC 解绑态（udc=empty）" "$A1_LN_COUNT/$A1_LN_COUNT" "$A1_LN_COUNT/$A1_LN_BOUND"
check "A1-a 不变量3：全部建链都在唯一 svc 之前" "before" "$([ -n "$A1_LN_LAST" ] && [ -n "$A1_SVC_LINE" ] && [ "$A1_LN_LAST" -lt "$A1_SVC_LINE" ] && echo before || echo "after($A1_LN_LAST/$A1_SVC_LINE)")"
check "A1-a 不变量4：恢复阶段恰好 1 次 svc 且参数为 mtp" "1|SVC mtp" "$A1_SVC_COUNT|$(grep '^SVC ' "$R/order.log" | head -n1)"
check "A1-a 不变量5：唯一 svc 之后没有任何 LN/RMLINK/BIND/SVC" "0" "$A1_POST"
check "A1-a 关闭后精确还原 mtp.gs0 链接、0xff40 PID、0x2717 VID 且无 mass_storage 残留" "mtp.gs0|none|0x2717|0xff40" \
    "$(a1_slot_kind "$(readlink "$R/usb_gadget/g1/configs/b.1/f1" 2>/dev/null)")|$(a1_slot_kind "$(readlink "$R/usb_gadget/g1/configs/b.1/f2" 2>/dev/null)")|$(cat "$R/usb_gadget/g1/idVendor")|$(cat "$R/usb_gadget/g1/idProduct")"
# 替身自检：ps 替身确实随 UDC 状态变化（已绑定态报 2 个 MtpServer 线程），等待循环才可能真正收敛。
A1_PS_BOUND=$(env FAKE_ROOT="$R" PATH="$A1_LEG_BIN:$PATH" ps -T -A -o COMM 2>/dev/null | grep -c '^MtpServer$' || true)
check "A1-a ps 替身自检：UDC 已绑定时报 2 个 MtpServer 线程" "2" "$A1_PS_BOUND"

# ---- 反向验证：在唯一 svc 之后多插一次解绑重绑 + 建链，检查器必须判红 ----
a1_setup_leg_mtp a1-leg-mtp-mut
A1_MUT="$WORK/a1-leg-mtp-mut-off-mut.sh"
while IFS= read -r A1_LINE; do
    printf '%s\n' "$A1_LINE"
    case "$A1_LINE" in
        *'legacy_no_adb_svc_once "$SVC_ARG"'*)
            printf '%s\n' '                clear_managed_ms_links; echo "" > "$UDC_FILE"; sleep 0.2; ln -s "$G_DIR/functions/mtp.gs0" "$CONFIG_PATH/f1" 2>/dev/null; bind_gadget >/dev/null 2>&1'
            ;;
    esac
done < "$WORK/a1-leg-mtp-mut-off.sh" > "$A1_MUT"
check "A1-a 反向变异副本确实注入了 svc 之后的额外拓扑动作" "1" \
    "$(grep -c 'clear_managed_ms_links; echo "" > "$UDC_FILE"' "$A1_MUT" || true)"
OUT=$(PATH="$A1_LEG_BIN:$WORK/test-bin:$PATH" sh "$WORK/a1-leg-mtp-mut-on.sh" 1 "" "" "" 1 "$(tuple "$A1ISO" a1.iso 1 1)" 2>&1)
echo "" > "$(LUN_DIR "$R" 0)/file"
: > "$R/order.log"
printf '0' > "$R/ps_polls"
: > "$R/svc_count"
OUT=$(PATH="$A1_LEG_BIN:$WORK/test-bin:$PATH" sh "$A1_MUT" 2>&1)
A1_MUT_LAST=$(printf '%s\n' "$OUT" | tail -n1)
A1_MUT_REJECT=no
if a1_order_check "$R/order.log"; then A1_MUT_REJECT=no; else A1_MUT_REJECT=yes; fi
check "A1-a 反向变异：注入 svc 后多余解绑建链，顺序检查器返回失败（抓到红灯）" "yes" "$A1_MUT_REJECT"
echo "  A1-a 变异用例事件序列: $(awk '{print $1}' "$R/order.log" | tr '\n' ',')；脚本末行: $A1_MUT_LAST；检查器拒绝原因: $A1_ORDER_REASON"
if [ "${A1_ORDER_EVENTS:-}" = "" ]; then echo "  (无恢复事件)"; fi

# ---- 充电目标分叉反例：无 ADB 充电基线（VMODE=charging）关闭时不走 ps/svc 那条路 ----
echo
echo "=== A1-a2：无 ADB 充电目标（VMODE=charging）关闭分支：不轮询 MtpServer、不发 svc ==="
a1_setup_leg_mtp a1-leg-chg-branch
printf '' > "$R/fw_fn"                 # 开启前 Framework 目标就是 charging（充电基线）
OUT=$(PATH="$A1_LEG_BIN:$WORK/test-bin:$PATH" sh "$WORK/a1-leg-chg-branch-on.sh" 1 "" "" "" 1 "$(tuple "$A1ISO" a1.iso 1 1)" 2>&1)
check "A1-a2 无 ADB 充电基线开启 Success" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
check "A1-a2 充电基线快照 VMODE=charging / SYSCFG=mtp / BASELINKS=mtp.gs0" "charging|mtp|mtp.gs0" \
    "$(grep -m1 '^VMODE' "$R/tmp/.isodroid_usb_state_g1" | cut -f2)|$(grep -m1 '^SYSCFG' "$R/tmp/.isodroid_usb_state_g1" | cut -f2)|$(grep -m1 '^BASELINKS' "$R/tmp/.isodroid_usb_state_g1" | cut -f2)"
echo "" > "$(LUN_DIR "$R" 0)/file"
: > "$R/order.log"
printf '0' > "$R/ps_polls"
: > "$R/svc_count"
: > "$R/read_marks.log"
OUT=$(PATH="$A1_LEG_BIN:$WORK/test-bin:$PATH" sh "$WORK/a1-leg-chg-branch-off.sh" 2>&1)
check "A1-a2 无 ADB 充电基线关闭 Success" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
echo "  A1-a2 充电分支事件序列: $(awk '{print $1}' "$R/order.log" | tr '\n' ',')"
check "A1-a2 充电分支不轮询 ps、不发 svc（与真 MTP 分支彻底分开）" "0|0" \
    "$(grep -c '^PS ' "$R/order.log" || true)|$(grep -c '^SVC ' "$R/order.log" || true)"
A1_CHG_LN=$(grep -n '^LN ' "$R/order.log" | head -n1 | cut -d: -f1)
A1_CHG_BIND=$(grep -n '^BIND$' "$R/order.log" | head -n1 | cut -d: -f1)
check "A1-a2 充电分支仍在解绑态建链并绑回 UDC（LN 早于 BIND，且只绑 1 次）" "before|1" \
    "$([ -n "$A1_CHG_LN" ] && [ -n "$A1_CHG_BIND" ] && [ "$A1_CHG_LN" -lt "$A1_CHG_BIND" ] && echo before || echo "after($A1_CHG_LN/$A1_CHG_BIND)")|$(grep -c '^BIND$' "$R/order.log" || true)"
check "A1-a2 充电分支关闭后精确还原 mtp.gs0 链接与 0x2717:0xff40" "mtp.gs0|0x2717|0xff40" \
    "$(a1_slot_kind "$(readlink "$R/usb_gadget/g1/configs/b.1/f1" 2>/dev/null)")|$(cat "$R/usb_gadget/g1/idVendor")|$(cat "$R/usb_gadget/g1/idProduct")"
A1_CHG_REJECT=no
if a1_order_check "$R/order.log"; then A1_CHG_REJECT=no; else A1_CHG_REJECT=yes; fi
check "A1-a2 顺序检查器对充电分支日志返回失败（该分支本就不该出现 ps/svc）" "yes" "$A1_CHG_REJECT"

echo
echo "=== A1-b：Legacy 有 ADB 基线（mtp,adb）开启/关闭闭环 + 品牌无关对照 ==="

a1_setup_leg_adb() {   # $1=用例名 $2=ro.product.brand $3=ro.product.device
    R="$WORK/$1"
    make_tree "$R" no
    export FAKE_ROOT="$R" FAKE_COMMON_ROOT="$R"
    mkdir -p "$R/usb_gadget/g1/functions/ffs.adb" \
             "$R/usb_gadget/g1/functions/mtp.gs0" \
             "$R/usb_gadget/g1/functions/ptp.gs1"
    ln -s "../../functions/mtp.gs0" "$R/usb_gadget/g1/configs/b.1/f1"
    ln -s "../../functions/ffs.adb" "$R/usb_gadget/g1/configs/b.1/f2"
    printf '0x2717' > "$R/usb_gadget/g1/idVendor"
    printf '0xff48' > "$R/usb_gadget/g1/idProduct"
    printf 'fake-udc' > "$R/usb_gadget/g1/UDC"
    printf 'configured' > "$R/class/udc/fake-udc/state"
    printf 'mtp,adb' > "$R/sys_cfg"
    printf 'mtp,adb' > "$R/prop_sys.usb.state"
    printf '1' > "$R/prop_sys.usb.ffs.ready"
    printf '1' > "$R/prop_sys.usb.configfs"
    printf '1' > "$R/adb_enabled"
    printf '1' > "$R/base_has_adb"
    printf 'MTP\n' > "$R/fw_fn"
    printf 'true' > "$R/fw_applied"
    printf 'false' > "$R/fw_locked"
    printf '%s' "$2" > "$R/prop_ro.product.brand"
    printf '%s' "$3" > "$R/prop_ro.product.device"
    printf 'SN-%s' "$3" > "$R/prop_ro.serialno"
    printf '0' > "$R/ps_polls"
    : > "$R/order.log"
    : > "$R/read_marks.log"
    : > "$R/svc_count"
    : > "$R/setprop_calls.log"
    : > "$R/actions"
    mk_on "$R" "$WORK/$1-on.sh"
    mk_off_order "$R" "$WORK/$1-off.sh"
}

a1_leg_adb_run() {   # $1=用例名；结果落在 A1_ON_* / A1_OFF_* / A1_SIG
    R="$WORK/$1"
    A1_ON_OUT=$(PATH="$A1_LEG_BIN:$WORK/test-bin:$PATH" sh "$WORK/$1-on.sh" 1 "" "" "" 1 "$(tuple "$A1ISO" a1.iso 1 1)" 2>&1)
    A1_ON_LAST=$(printf '%s\n' "$A1_ON_OUT" | tail -n1)
    A1_ON_F1=$(a1_slot_kind "$(readlink "$R/usb_gadget/g1/configs/b.1/f1" 2>/dev/null)")
    A1_ON_F2=$(a1_slot_kind "$(readlink "$R/usb_gadget/g1/configs/b.1/f2" 2>/dev/null)")
    A1_ON_VID=$(cat "$R/usb_gadget/g1/idVendor" 2>/dev/null)
    A1_ON_PID=$(cat "$R/usb_gadget/g1/idProduct" 2>/dev/null)
    echo "" > "$(LUN_DIR "$R" 0)/file"
    A1_OFF_OUT=$(PATH="$A1_LEG_BIN:$WORK/test-bin:$PATH" sh "$WORK/$1-off.sh" 2>&1)
    A1_OFF_LAST=$(printf '%s\n' "$A1_OFF_OUT" | tail -n1)
    A1_OFF_F1_RAW=$(readlink "$R/usb_gadget/g1/configs/b.1/f1" 2>/dev/null)
    A1_OFF_F2_RAW=$(readlink "$R/usb_gadget/g1/configs/b.1/f2" 2>/dev/null)
    A1_OFF_F1=$(a1_slot_kind "$A1_OFF_F1_RAW")
    A1_OFF_F2=$(a1_slot_kind "$A1_OFF_F2_RAW")
    A1_OFF_VID=$(cat "$R/usb_gadget/g1/idVendor" 2>/dev/null)
    A1_OFF_PID=$(cat "$R/usb_gadget/g1/idProduct" 2>/dev/null)
    A1_OFF_CFG=$(cat "$R/sys_cfg" 2>/dev/null)
    A1_SIG="$A1_ON_LAST|$A1_ON_F1|$A1_ON_F2|$A1_ON_VID:$A1_ON_PID|$A1_OFF_LAST|$A1_OFF_F1|$A1_OFF_F2|$A1_OFF_VID:$A1_OFF_PID|$A1_OFF_CFG"
}

a1_setup_leg_adb a1-leg-adb-x Xiaomi cas
a1_leg_adb_run a1-leg-adb-x
A1_SIG_X="$A1_SIG"
check "A1-b Legacy mtp,adb 基线开启 Success" "Success" "$A1_ON_LAST"
check "A1-b 开启对齐 charging 后 f1 指向 ffs.adb、f2 指向 mass_storage.0（槽位顺序）" "adb|mass_storage.0" "$A1_ON_F1|$A1_ON_F2"
check "A1-b 开启后共享身份为 05C6:9015" "0x05C6:0x9015" "$A1_ON_VID:$A1_ON_PID"
check "A1-b Legacy mtp,adb 基线关闭 Success" "Success" "$A1_OFF_LAST"
check "A1-b 关闭后槽位恢复 f1=mtp.gs0 / f2=ffs.adb、VID/PID 与 sys.usb.config 还原" "mtp.gs0|adb|0x2717:0xff48|mtp,adb" \
    "$A1_OFF_F1|$A1_OFF_F2|$A1_OFF_VID:$A1_OFF_PID|$A1_OFF_CFG"
check "A1-b 关闭后 f1/f2 链接目标指向 functions/mtp.gs0 与 functions/ffs.adb 且可解析" "yes|yes|yes|yes" \
    "$(case "$A1_OFF_F1_RAW" in */functions/mtp.gs0) echo yes ;; *) echo "$A1_OFF_F1_RAW" ;; esac)|$(case "$A1_OFF_F2_RAW" in */functions/ffs.adb) echo yes ;; *) echo "$A1_OFF_F2_RAW" ;; esac)|$([ -d "$R/usb_gadget/g1/configs/b.1/f1" ] && echo yes || echo no)|$([ -d "$R/usb_gadget/g1/configs/b.1/f2" ] && echo yes || echo no)"

a1_setup_leg_adb a1-leg-adb-y OtherBrand mystery
a1_leg_adb_run a1-leg-adb-y
A1_SIG_Y="$A1_SIG"
check "A1-b 两个对照基线确实用了不同 brand/device（对照非空洞）" "Xiaomi|cas|OtherBrand|mystery" \
    "$(cat "$WORK/a1-leg-adb-x/prop_ro.product.brand")|$(cat "$WORK/a1-leg-adb-x/prop_ro.product.device")|$(cat "$WORK/a1-leg-adb-y/prop_ro.product.brand")|$(cat "$WORK/a1-leg-adb-y/prop_ro.product.device")"
check "A1-b 品牌/代号不同时开启与关闭结果完全一致（Success/槽位/VID-PID/链接目标/sys.usb.config）" "$A1_SIG_X" "$A1_SIG_Y"

echo
echo "=== A1-c：D04 只读路径写入哨兵（禁止 setprop/resetprop 写/svc/modprobe/insmod/mount/umount） ==="

A1_SENT="$WORK/a1-sentinel-bin"
mkdir -p "$A1_SENT"
# 哨兵 PATH：只允许哨兵目录 + 系统只读工具（不含 test-bin / halbin，避免写替身被误用）。
A1_SENT_PATH="$A1_SENT:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

a1_sent_forbid() {
    cat > "$A1_SENT/$1" <<'SHIM'
#!/bin/sh
printf 'FORBIDDEN %s %s\n' "$(basename "$0")" "$*" >> "$FAKE_ROOT/forbidden_calls.log"
exit 1
SHIM
    chmod +x "$A1_SENT/$1"
}
a1_sent_forbid modprobe
a1_sent_forbid insmod
a1_sent_forbid mount
a1_sent_forbid umount
a1_sent_forbid svc
a1_sent_forbid setprop

# resetprop：只放行「唯一参数为 --help」的探测；任何带属性名/值的调用都记禁止并返回非 0。
cat > "$A1_SENT/resetprop" <<'SHIM'
#!/bin/sh
R="$FAKE_ROOT"
if [ "$#" -eq 1 ] && [ "$1" = "--help" ]; then
    printf 'resetprop --help\n' >> "$R/read_marks.log"
    if [ -f "$R/rp_no_skip" ]; then
        echo "Usage: resetprop [options] <name> [value]"
    else
        echo "Usage: resetprop --skip-svc [options] <name> [value]"
    fi
    exit 0
fi
printf 'FORBIDDEN resetprop %s\n' "$*" >> "$R/forbidden_calls.log"
exit 1
SHIM
# timeout：只透传（丢弃时长参数），不依赖宿主是否装了 coreutils timeout。
cat > "$A1_SENT/timeout" <<'SHIM'
#!/bin/sh
shift
exec "$@"
SHIM
cat > "$A1_SENT/sleep" <<'SHIM'
#!/bin/sh
exit 0
SHIM
cat > "$A1_SENT/setsid" <<'SHIM'
#!/bin/sh
exec "$@"
SHIM
cat > "$A1_SENT/getprop" <<'SHIM'
#!/bin/sh
R="$FAKE_ROOT"
if [ "$1" = "sys.usb.config" ] && [ -f "$R/sys_cfg" ]; then cat "$R/sys_cfg"; exit 0; fi
[ -f "$R/prop_$1" ] && { cat "$R/prop_$1"; exit 0; }
exit 0
SHIM
# 只读 dumpsys：输出完整 device_manager={ handler={ ... } }，并留读标记。
cat > "$A1_SENT/dumpsys" <<'SHIM'
#!/bin/sh
R="$FAKE_ROOT"
printf 'dumpsys\n' >> "$R/read_marks.log"
[ "$1" = "usb" ] || { echo "USB MANAGER STATE (dumpsys usb):"; exit 0; }
CUR=$(cat "$R/fw_fn" 2>/dev/null | tr -d '\n')
APP=$(cat "$R/fw_applied" 2>/dev/null || echo true)
SL=$(cat "$R/fw_locked" 2>/dev/null || echo false)
printf 'USB MANAGER STATE (dumpsys usb):\n{\n  device_manager={\n    handler={\n'
[ -n "$CUR" ] && printf '      current_functions=%s\n' "$CUR"
printf '      current_functions_applied=%s\n' "$APP"
printf '      screen_locked=%s\n' "$SL"
printf '    }\n  }\n}\n'
exit 0
SHIM
cat > "$A1_SENT/settings" <<'SHIM'
#!/bin/sh
R="$FAKE_ROOT"
if [ "$1" = "get" ] && [ "$3" = "adb_enabled" ]; then
    cat "$R/adb_enabled" 2>/dev/null || echo 0
    exit 0
fi
exit 0
SHIM
# F000 client 替身：只读 get；其余动作（none/restore）在只读用例里属越权写入。
cat > "$A1_SENT/app_process" <<'SHIM'
#!/bin/sh
R="$FAKE_ROOT"
printf 'app_process %s\n' "${3:-}" >> "$R/read_marks.log"
if [ "${3:-}" = "get" ]; then echo "4:2"; exit 0; fi
printf 'FORBIDDEN app_process %s\n' "${3:-}" >> "$R/forbidden_calls.log"
exit 1
SHIM
cat > "$A1_SENT/sha256sum" <<'SHIM'
#!/bin/sh
echo "5bbbe759f98daddd6f98bd6f13a89180d77009e0b73b4ad5a9e2798c0c6bd743  ${1:-}"
SHIM
chmod +x "$A1_SENT/"*

# 哨兵自检：直接打替身必须留下禁止记录并返回非 0，--help 探测必须放行，证明哨兵不是摆设。
A1_SELFROOT="$WORK/a1-sent-selfroot"
mkdir -p "$A1_SELFROOT"
: > "$A1_SELFROOT/forbidden_calls.log"
: > "$A1_SELFROOT/read_marks.log"
env FAKE_ROOT="$A1_SELFROOT" PATH="$A1_SENT_PATH" setprop sys.usb.config adb >/dev/null 2>&1; A1_SELF1=$?
env FAKE_ROOT="$A1_SELFROOT" PATH="$A1_SENT_PATH" svc usb setFunctions mtp >/dev/null 2>&1; A1_SELF2=$?
env FAKE_ROOT="$A1_SELFROOT" PATH="$A1_SENT_PATH" resetprop -n vendor.usb.config adb >/dev/null 2>&1; A1_SELF3=$?
env FAKE_ROOT="$A1_SELFROOT" PATH="$A1_SENT_PATH" mount -t configfs configfs /sys/kernel/config >/dev/null 2>&1; A1_SELF4=$?
env FAKE_ROOT="$A1_SELFROOT" PATH="$A1_SENT_PATH" resetprop --help >/dev/null 2>&1; A1_SELF5=$?
check "C0 哨兵自检：setprop/svc/resetprop写/mount 全部被记禁止并返回非 0，resetprop --help 放行" \
    "1|1|1|1|0|4|1" \
    "$A1_SELF1|$A1_SELF2|$A1_SELF3|$A1_SELF4|$A1_SELF5|$(grep -c '^FORBIDDEN ' "$A1_SELFROOT/forbidden_calls.log" || true)|$(grep -c 'resetprop --help' "$A1_SELFROOT/read_marks.log" || true)"

# 只读指纹：假树里任何写脚本都会碰的东西（链接目标 / LUN 内容 / 属性文件 / sys_cfg）。
a1_tree_fp() {
    {
        find "$1/usb_gadget" -exec ls -ld {} + 2>/dev/null | sed "s#$1##g"
        find "$1/usb_gadget" -type l 2>/dev/null | sort | while IFS= read -r p; do
            printf 'link %s -> %s\n' "${p#$1}" "$(readlink "$p")"
        done
        for f in "$1"/usb_gadget/g1/functions/mass_storage.0/lun*/file \
                 "$1"/usb_gadget/g1/functions/mass_storage.0/lun*/ro \
                 "$1"/usb_gadget/g1/functions/mass_storage.0/lun*/cdrom \
                 "$1"/usb_gadget/g1/functions/mass_storage.0/lun*/removable; do
            [ -f "$f" ] || continue
            printf 'node %s=[%s]\n' "${f#$1}" "$(cat "$f" 2>/dev/null)"
        done
        for f in "$1"/prop_* "$1"/sys_cfg "$1"/adb_enabled; do
            [ -f "$f" ] || continue
            printf 'prop %s=[%s]\n' "${f##*/}" "$(cat "$f" 2>/dev/null)"
        done
    } | "$A1_REAL_SHA" | cut -d' ' -f1
}

a1_ro_run() {   # $1=脚本 $2=ISO_GADGET_APK（可空） $3..=传给脚本的参数
    A1_RO_SCRIPT="$1"
    A1_RO_APK="${2:-}"
    shift 2 2>/dev/null || true
    if [ -n "$A1_RO_APK" ]; then
        A1_RO_OUT=$(env PATH="$A1_SENT_PATH" ISO_GADGET_APK="$A1_RO_APK" sh "$A1_RO_SCRIPT" "$@" 2>"$WORK/a1-ro-err.txt")
    else
        A1_RO_OUT=$(env PATH="$A1_SENT_PATH" sh "$A1_RO_SCRIPT" "$@" 2>"$WORK/a1-ro-err.txt")
    fi
    A1_RO_RC=$?
    A1_RO_LAST=$(printf '%s\n' "$A1_RO_OUT" | tail -n1)
    A1_RO_FORBIDDEN=$(grep -c . "$FAKE_ROOT/forbidden_calls.log" 2>/dev/null || true)
    [ -n "$A1_RO_FORBIDDEN" ] || A1_RO_FORBIDDEN=0
}

# prop_ 布局的干净假树 + 三个只读脚本的拼接副本（common 必须前置，与生产一致）。
a1_ro_base() {
    R="$WORK/$1"
    make_tree "$R" no
    export FAKE_ROOT="$R" FAKE_COMMON_ROOT="$R"
    mkdir -p "$R/usb_gadget/g1/functions/ffs.mtp" \
             "$R/usb_gadget/g1/functions/ffs.adb" \
             "$R/usb_gadget/g1/functions/ffs.ptp" \
             "$R/usb_gadget/g1/functions/mtp.gs0"
    printf '0x2717' > "$R/usb_gadget/g1/idVendor"
    printf '0xff40' > "$R/usb_gadget/g1/idProduct"
    printf 'fake-udc' > "$R/usb_gadget/g1/UDC"
    printf 'configured' > "$R/class/udc/fake-udc/state"
    printf 'false' > "$R/fw_locked"
    printf 'true' > "$R/fw_applied"
    : > "$R/fw_fn"
    : > "$R/read_marks.log"
    : > "$R/forbidden_calls.log"
    : > "$R/actions"
    mk_read "$R" "$WORK/$1-read.sh"
    { ROOT_SUBST "$R" < "$SRC_DIR/gadget_common.sh"; ROOT_SUBST "$R" < "$SRC_DIR/probe_silent_prop.sh"; } > "$WORK/$1-probe.sh"
}

# ---- C1-1：houji 充电无 ADB 基线（HAL，ffs.mtp 链接 + 无 current_functions） ----
a1_ro_base a1-ro-charge
R="$WORK/a1-ro-charge"
printf '2' > "$R/prop_sys.usb.configfs"
printf 'houji' > "$R/prop_ro.product.device"
printf 'none' > "$R/prop_persist.sys.usb.config"
printf '' > "$R/prop_vendor.usb.config"
printf '' > "$R/prop_persist.vendor.usb.config"
printf '0' > "$R/adb_enabled"
ln -s "../../functions/ffs.mtp" "$R/usb_gadget/g1/configs/b.1/function0"
A1_FP=$(a1_tree_fp "$R")
a1_ro_run "$WORK/a1-ro-charge-read.sh" ""
check "C1-1 houji 充电无 ADB 基线只读快照 Success" "Success" "$A1_RO_LAST"
check "C1-1 假树指纹不变、禁止调用 0 次" "$A1_FP|0" "$(a1_tree_fp "$R")|$A1_RO_FORBIDDEN"
check "C1-1 udcBound=1 / managedLinkPresent=0 / lunCount=0" "1|0|0" "$(field "$A1_RO_OUT" 2)|$(field "$A1_RO_OUT" 3)|$(field "$A1_RO_OUT" 5)"
check "C1-1 Framework 块 fwValid=1 / fwCurrent=CHARGING / fwApp=1 / fwUnlocked=NONE / fwLocked=0 / fwAdb=0" "1|CHARGING|1|NONE|0|0" \
    "$(fw_field "$A1_RO_OUT" 1)|$(fw_field "$A1_RO_OUT" 2)|$(fw_field "$A1_RO_OUT" 3)|$(fw_field "$A1_RO_OUT" 4)|$(fw_field "$A1_RO_OUT" 5)|$(fw_field "$A1_RO_OUT" 6)"
check "C1-1 走只读 dumpsys 分支（读标记非空）且零写调用" "yes|0" "$([ -s "$R/read_marks.log" ] && echo yes || echo no)|$A1_RO_FORBIDDEN"

# ---- C1-2：houji 临时 MTP+ADB 基线（触发 dumpsys 读取分支） ----
a1_ro_base a1-ro-tmpmtp
R="$WORK/a1-ro-tmpmtp"
printf '2' > "$R/prop_sys.usb.configfs"
printf 'houji' > "$R/prop_ro.product.device"
printf 'adb' > "$R/prop_persist.sys.usb.config"
printf '' > "$R/prop_vendor.usb.config"
printf '' > "$R/prop_persist.vendor.usb.config"
printf '1' > "$R/adb_enabled"
printf 'MTP\n' > "$R/fw_fn"
ln -s "../../functions/ffs.mtp" "$R/usb_gadget/g1/configs/b.1/function0"
ln -s "../../functions/ffs.adb" "$R/usb_gadget/g1/configs/b.1/function1"
A1_FP=$(a1_tree_fp "$R")
a1_ro_run "$WORK/a1-ro-tmpmtp-read.sh" ""
check "C1-2 houji 临时 MTP+ADB 基线只读快照 Success" "Success" "$A1_RO_LAST"
check "C1-2 假树指纹不变、禁止调用 0 次" "$A1_FP|0" "$(a1_tree_fp "$R")|$A1_RO_FORBIDDEN"
check "C1-2 设备块 mtpLinkCount=1 / adbShape=FFS / mtpLinkForm=NONE 且 Framework fwValid=1 / fwCurrent=MTP / fwApp=1 / fwUnlocked=NONE / fwLocked=0 / fwAdb=1" "1|FFS|NONE|1|MTP|1|NONE|0|1" \
    "$(dev_field "$A1_RO_OUT" 6)|$(dev_field "$A1_RO_OUT" 5)|$(dev_field "$A1_RO_OUT" 7)|$(fw_field "$A1_RO_OUT" 1)|$(fw_field "$A1_RO_OUT" 2)|$(fw_field "$A1_RO_OUT" 3)|$(fw_field "$A1_RO_OUT" 4)|$(fw_field "$A1_RO_OUT" 5)|$(fw_field "$A1_RO_OUT" 6)"
check "C1-2 只读 dumpsys 恰好被调用 1 次且零写调用" "1|0" "$(grep -c '^dumpsys$' "$R/read_marks.log" || true)|$A1_RO_FORBIDDEN"

# ---- C1-3：cas Legacy mtp,adb 基线（不读 dumpsys） ----
a1_ro_base a1-ro-legacy
R="$WORK/a1-ro-legacy"
printf '1' > "$R/prop_sys.usb.configfs"
printf 'cas' > "$R/prop_ro.product.device"
printf 'mtp,adb' > "$R/prop_sys.usb.config"
printf 'mtp,adb' > "$R/prop_sys.usb.state"
printf '1' > "$R/adb_enabled"
printf '0xff48' > "$R/usb_gadget/g1/idProduct"
ln -s "../../functions/mtp.gs0" "$R/usb_gadget/g1/configs/b.1/f1"
ln -s "../../functions/ffs.adb" "$R/usb_gadget/g1/configs/b.1/f2"
A1_FP=$(a1_tree_fp "$R")
a1_ro_run "$WORK/a1-ro-legacy-read.sh" ""
check "C1-3 cas Legacy mtp,adb 基线只读快照 Success" "Success" "$A1_RO_LAST"
check "C1-3 假树指纹不变、禁止调用 0 次" "$A1_FP|0" "$(a1_tree_fp "$R")|$A1_RO_FORBIDDEN"
check "C1-3 Legacy 基线：sys.usb.configfs=1 / sys.usb.config=mtp,adb / adbShape=FFS / mtpLinkForm=GS / otherFunction=1 / vidPid" "1|mtp,adb|FFS|GS|1|0x2717:0xff48" \
    "$(dev_field "$A1_RO_OUT" 3)|$(dev_field "$A1_RO_OUT" 4)|$(dev_field "$A1_RO_OUT" 5)|$(dev_field "$A1_RO_OUT" 7)|$(dev_field "$A1_RO_OUT" 9)|$(dev_field "$A1_RO_OUT" 10)"
check "C1-3 Legacy 不触发 dumpsys（读标记为空）" "0" "$(grep -c . "$R/read_marks.log" || true)"

# ---- C1-4：F000 共享中（function0 -> mass_storage.0 + lun.0 有介质） ----
a1_ro_base a1-ro-f000
R="$WORK/a1-ro-f000"
printf '2' > "$R/prop_sys.usb.configfs"
printf 'houji' > "$R/prop_ro.product.device"
printf 'none' > "$R/prop_persist.sys.usb.config"
printf '' > "$R/prop_vendor.usb.config"
printf '' > "$R/prop_persist.vendor.usb.config"
printf '0' > "$R/adb_enabled"
printf '0x05c6' > "$R/usb_gadget/g1/idVendor"
printf '0xf000' > "$R/usb_gadget/g1/idProduct"
mkdir -p "$R/usb_gadget/g1/functions/mass_storage.0/lun.0"
printf '%s' "$A1ISO" > "$R/usb_gadget/g1/functions/mass_storage.0/lun.0/file"
printf '1' > "$R/usb_gadget/g1/functions/mass_storage.0/lun.0/ro"
printf '1' > "$R/usb_gadget/g1/functions/mass_storage.0/lun.0/cdrom"
printf '1' > "$R/usb_gadget/g1/functions/mass_storage.0/lun.0/removable"
ln -s "../../functions/mass_storage.0" "$R/usb_gadget/g1/configs/b.1/function0"
A1_FP=$(a1_tree_fp "$R")
a1_ro_run "$WORK/a1-ro-f000-read.sh" ""
check "C1-4 F000 共享中只读快照 Success" "Success" "$A1_RO_LAST"
check "C1-4 假树指纹不变、禁止调用 0 次" "$A1_FP|0" "$(a1_tree_fp "$R")|$A1_RO_FORBIDDEN"
check "C1-4 managedLinkPresent=1 / lunCount=1 且如实报出本次介质路径" "1|1|yes" \
    "$(field "$A1_RO_OUT" 3)|$(field "$A1_RO_OUT" 5)|$(printf '%s\n' "$A1_RO_OUT" | grep -qxF "$A1ISO" && echo yes || echo no)"
check "C1-4 Framework 块 fwValid=1 / fwCurrent=CHARGING / fwAdb=0" "1|CHARGING|0" \
    "$(fw_field "$A1_RO_OUT" 1)|$(fw_field "$A1_RO_OUT" 2)|$(fw_field "$A1_RO_OUT" 6)"
check "C1-4 vidPid 回读为 0x05c6:0xf000" "0x05c6:0xf000" "$(dev_field "$A1_RO_OUT" 10)"

# ---- C2：probe_silent_prop.sh（--help 支持 / 不支持两种输入） ----
a1_ro_base a1-ro-probe
R="$WORK/a1-ro-probe"
printf '2' > "$R/prop_sys.usb.configfs"
printf 'houji' > "$R/prop_ro.product.device"
printf '0' > "$R/adb_enabled"
: > "$R/read_marks.log"
A1_FP=$(a1_tree_fp "$R")
a1_ro_run "$WORK/a1-ro-probe-probe.sh" ""
check "C2 resetprop 支持 --skip-svc 时探测 Success" "Success|0" "$A1_RO_LAST|$A1_RO_RC"
check "C2 支持分支：假树指纹不变、零禁止调用" "$A1_FP|0" "$(a1_tree_fp "$R")|$A1_RO_FORBIDDEN"
check "C2 支持分支：唯一 resetprop 调用是 --help" "1|resetprop --help" "$(grep -c . "$R/read_marks.log" || true)|$(head -n1 "$R/read_marks.log")"
printf '1' > "$R/rp_no_skip"
: > "$R/read_marks.log"
A1_FP=$(a1_tree_fp "$R")
a1_ro_run "$WORK/a1-ro-probe-probe.sh" ""
check "C2 resetprop 不支持 --skip-svc 时探测拒绝（非 0 且非 Success）" "Error: Silent property write is not supported on this device|1" "$A1_RO_LAST|$A1_RO_RC"
check "C2 不支持分支：假树指纹不变、零禁止调用" "$A1_FP|0" "$(a1_tree_fp "$R")|$A1_RO_FORBIDDEN"
check "C2 不支持分支：仍只调用了一次 resetprop --help，零 svc/零 setprop" "1|0|0" \
    "$(grep -c . "$R/read_marks.log" || true)|$(grep -c 'FORBIDDEN svc' "$R/forbidden_calls.log" || true)|$(grep -c 'FORBIDDEN setprop' "$R/forbidden_calls.log" || true)"

# ---- C3：pure_storage.sh probe 白名单（正对照 + 两个反例） ----
a1_pure_tree() {   # $1=用例名 $2=ro.product.device $3=sys.usb.configfs
    R="$WORK/$1"
    make_tree "$R" no
    export FAKE_ROOT="$R" FAKE_COMMON_ROOT="$R"
    rm -rf "$R/class/udc/fake-udc"
    mkdir -p "$R/class/udc/a600000.dwc3"
    printf 'configured' > "$R/class/udc/a600000.dwc3/state"
    printf 'a600000.dwc3' > "$R/usb_gadget/g1/UDC"
    printf 'a600000.dwc3' > "$R/prop_sys.usb.controller"
    printf '%s' "$2" > "$R/prop_ro.product.device"
    printf '%s' "$3" > "$R/prop_sys.usb.configfs"
    printf 'none' > "$R/prop_persist.sys.usb.config"
    printf '' > "$R/prop_vendor.usb.config"
    printf '' > "$R/prop_persist.vendor.usb.config"
    printf 'stopped' > "$R/prop_init.svc.usbd"
    printf 'running' > "$R/prop_init.svc.vendor.usbgadget-hal"
    printf '0' > "$R/adb_enabled"
    printf '0x2717' > "$R/usb_gadget/g1/idVendor"
    printf '0xff40' > "$R/usb_gadget/g1/idProduct"
    mkdir -p "$R/usb_gadget/g1/functions/mass_storage.0/lun.0"
    printf '1' > "$R/usb_gadget/g1/functions/mass_storage.0/lun.0/removable"
    : > "$R/read_marks.log"
    : > "$R/forbidden_calls.log"
    : > "$R/actions"
    { ROOT_SUBST "$R" < "$SRC_DIR/gadget_common.sh"; ROOT_SUBST "$R" < "$SRC_DIR/pure_storage.sh"; } > "$WORK/$1-pure.sh"
}

a1_pure_tree a1-pure-ok houji 2
A1_FP=$(a1_tree_fp "$R")
a1_ro_run "$WORK/a1-pure-ok-pure.sh" "/fake/app.apk" probe
check "C3 正对照（houji + HAL + 匹配 sha256）：probe Success 且零写入" "Success|0|$A1_FP|0|0" \
    "$A1_RO_LAST|$A1_RO_RC|$(a1_tree_fp "$R")|$A1_RO_FORBIDDEN|$(wc -c < "$R/actions" | tr -d ' ')"
check "C3 正对照确实进到了只读 F000 client get" "1" "$(grep -c '^app_process get$' "$R/read_marks.log" || true)"

a1_pure_tree a1-pure-cas cas 2
A1_FP=$(a1_tree_fp "$R")
a1_ro_run "$WORK/a1-pure-cas-pure.sh" "/fake/app.apk" probe
check "C3 白名单反例（ro.product.device=cas）：probe 拒绝（非 0 且非 Success）" "Error: USB root capability unavailable|1" "$A1_RO_LAST|$A1_RO_RC"
check "C3 cas 反例：actions 为空、假树指纹不变、零禁止调用" "0|$A1_FP|0" \
    "$(wc -c < "$R/actions" | tr -d ' ')|$(a1_tree_fp "$R")|$A1_RO_FORBIDDEN"
check "C3 cas 反例：未进入 F000 client（零 app_process 调用）" "0" "$(grep -c . "$R/read_marks.log" || true)"

a1_pure_tree a1-pure-legacy houji 1
A1_FP=$(a1_tree_fp "$R")
a1_ro_run "$WORK/a1-pure-legacy-pure.sh" "/fake/app.apk" probe
check "C3 白名单反例（houji 但 sys.usb.configfs=1）：probe 拒绝（非 0 且非 Success）" "Error: USB root capability unavailable|1" "$A1_RO_LAST|$A1_RO_RC"
check "C3 configfs=1 反例：actions 为空、假树指纹不变、零禁止调用" "0|$A1_FP|0" \
    "$(wc -c < "$R/actions" | tr -d ' ')|$(a1_tree_fp "$R")|$A1_RO_FORBIDDEN"
check "C3 configfs=1 反例：未进入 F000 client（零 app_process 调用）" "0" "$(grep -c . "$R/read_marks.log" || true)"

# =====================================================================
# S01 / S03：A2 只读快照协议格式（23 + 5N 行、单行 Success 收尾、无 EXT/EndEXT）
# 复用 A1 的哨兵替身（A1_SENT_PATH）与 a1_ro_base 假树：getprop/dumpsys/settings
# 全是只读替身，dumpsys 输出完整 device_manager={ handler={ ... } }。
# =====================================================================

# ---- S01-1：N=1 标准形态（HAL 充电基线 + mass_storage 受管链接 + LUN0 空） ----
a1_ro_base a2-s01-n1
R="$WORK/a2-s01-n1"
printf '2' > "$R/prop_sys.usb.configfs"
printf 'none' > "$R/prop_persist.sys.usb.config"
: > "$R/prop_vendor.usb.config"
: > "$R/prop_persist.vendor.usb.config"
: > "$R/prop_sys.usb.config"
printf '0' > "$R/adb_enabled"
mkdir -p "$R/usb_gadget/g1/functions/mass_storage.0/lun.0"
: > "$R/usb_gadget/g1/functions/mass_storage.0/lun.0/file"
printf '0' > "$R/usb_gadget/g1/functions/mass_storage.0/lun.0/ro"
printf '0' > "$R/usb_gadget/g1/functions/mass_storage.0/lun.0/cdrom"
ln -s "../../functions/mass_storage.0" "$R/usb_gadget/g1/configs/b.1/function0"
a1_ro_run "$WORK/a2-s01-n1-read.sh" ""
check "S01-1 N=1 只读快照 Success 且零禁止调用" "Success|0" "$A1_RO_LAST|$A1_RO_FORBIDDEN"
# 原始 stdout 单独落盘：验证只有一个 LF 结尾、无多余诊断污染协议。
env PATH="$A1_SENT_PATH" sh "$WORK/a2-s01-n1-read.sh" \
    > "$WORK/a2-s01-n1-raw.txt" 2>"$WORK/a2-s01-n1-err.txt"
A2_RAW_RC=$?
check "S01-1 N=1 退出码 0 且 stderr 为空" "0|0" "$A2_RAW_RC|$(grep -c . "$WORK/a2-s01-n1-err.txt" || true)"
check "S01-1 协议行数 23+5N=28（STATE 行到末尾 Success）" "28" \
    "$(snap_total_lines "$(cat "$WORK/a2-s01-n1-raw.txt")")"
check "S01-1 原始 stdout 恰好 28 行、无 CR、单 LF 结尾" "28|0|0a" \
    "$(wc -l < "$WORK/a2-s01-n1-raw.txt" | tr -d ' ')|$(grep -c "$(printf '\r')" "$WORK/a2-s01-n1-raw.txt" || true)|$(tail -c 1 "$WORK/a2-s01-n1-raw.txt" | od -An -tx1 | tr -d ' \n')"
check "S01-1 第 1 行 STATE、末行 Success 且全文只有 1 行 Success" "STATE|Success|1" \
    "$(head -n1 "$WORK/a2-s01-n1-raw.txt")|$(tail -n1 "$WORK/a2-s01-n1-raw.txt")|$(grep -c '^Success$' "$WORK/a2-s01-n1-raw.txt")"
check "S01-1 无 EXT/EndEXT 残留" "0" "$(grep -cE '^(EXT|EndEXT)$' "$WORK/a2-s01-n1-raw.txt" || true)"
check "S01-1 设备块定位：configfs=2 / adbShape=NONE / mtpLinkCount=0 / mtpLinkForm=NONE / other=0 / vidPid / persistSys=none" \
    "2|NONE|0|NONE|0|0x2717:0xff40|none" \
    "$(dev_field "$A1_RO_OUT" 3)|$(dev_field "$A1_RO_OUT" 5)|$(dev_field "$A1_RO_OUT" 6)|$(dev_field "$A1_RO_OUT" 7)|$(dev_field "$A1_RO_OUT" 9)|$(dev_field "$A1_RO_OUT" 10)|$(dev_field "$A1_RO_OUT" 11)"
check "S01-1 Framework 块定位：fwValid=1 / fwCurrent=CHARGING / fwApp=1 / fwUnlocked=NONE / fwLocked=0 / fwAdb=0" \
    "1|CHARGING|1|NONE|0|0" \
    "$(fw_field "$A1_RO_OUT" 1)|$(fw_field "$A1_RO_OUT" 2)|$(fw_field "$A1_RO_OUT" 3)|$(fw_field "$A1_RO_OUT" 4)|$(fw_field "$A1_RO_OUT" 5)|$(fw_field "$A1_RO_OUT" 6)"

# ---- S03-1：N=0（无 mass_storage function 也无链接）→ 23 行 ----
a1_ro_base a2-s03-n0
R="$WORK/a2-s03-n0"
rm -rf "$R/usb_gadget/g1/functions/mass_storage.0"
printf '1' > "$R/prop_sys.usb.configfs"
printf 'mtp,adb' > "$R/prop_sys.usb.config"
printf '1' > "$R/prop_persist.sys.usb.config"
a1_ro_run "$WORK/a2-s03-n0-read.sh" ""
check "S03-1 N=0 协议为 23 行" "23" "$(snap_total_lines "$A1_RO_OUT")"
check "S03-1 N=0 时设备块紧跟第 5 行（dev[0] 空 / configfs=1 / sys.usb.config=mtp,adb）" "|1|mtp,adb" \
    "$(dev_field "$A1_RO_OUT" 1)|$(dev_field "$A1_RO_OUT" 3)|$(dev_field "$A1_RO_OUT" 4)"
check "S03-1 N=0 且 Legacy 不采样 Framework：fwValid=0 / fwUnlocked=UNKNOWN 占位" "0|UNKNOWN" \
    "$(fw_field "$A1_RO_OUT" 1)|$(fw_field "$A1_RO_OUT" 4)"

# ---- S03-2：N=2（中文/空格/引号/反斜线路径）→ 33 行，路径原样不 trim ----
a1_ro_base a2-s03-n2
R="$WORK/a2-s03-n2"
printf '2' > "$R/prop_sys.usb.configfs"
printf 'none' > "$R/prop_persist.sys.usb.config"
printf '0' > "$R/adb_enabled"
A2_WEIRD='/mnt/中文 空格/"引号" 与 \反斜线/lun0.iso'
A2_WEIRD2='/mnt/第二槽 two.img'
mkdir -p "$R/usb_gadget/g1/functions/mass_storage.0/lun.0" "$R/usb_gadget/g1/functions/mass_storage.0/lun.1"
printf '%s' "$A2_WEIRD" > "$R/usb_gadget/g1/functions/mass_storage.0/lun.0/file"
printf '1' > "$R/usb_gadget/g1/functions/mass_storage.0/lun.0/ro"
printf '1' > "$R/usb_gadget/g1/functions/mass_storage.0/lun.0/cdrom"
printf '%s' "$A2_WEIRD2" > "$R/usb_gadget/g1/functions/mass_storage.0/lun.1/file"
printf '0' > "$R/usb_gadget/g1/functions/mass_storage.0/lun.1/ro"
printf '0' > "$R/usb_gadget/g1/functions/mass_storage.0/lun.1/cdrom"
ln -s "../../functions/mass_storage.0" "$R/usb_gadget/g1/configs/b.1/function0"
a1_ro_run "$WORK/a2-s03-n2-read.sh" ""
check "S03-2 N=2 协议为 33 行" "33" "$(snap_total_lines "$A1_RO_OUT")"
check "S03-2 lunCount=2 且第 8 行 backing 原样保留（中文/空格/引号/反斜线）" "2|$A2_WEIRD" \
    "$(printf '%s\n' "$A1_RO_OUT" | sed -n '5p')|$(printf '%s\n' "$A1_RO_OUT" | sed -n '8p')"
check "S03-2 槽位 1 五元组：LUN / 1 / 第二槽 backing / ro=0 / cdrom=0" "LUN|1|$A2_WEIRD2|0|0" \
    "$(printf '%s\n' "$A1_RO_OUT" | sed -n '11p')|$(printf '%s\n' "$A1_RO_OUT" | sed -n '12p')|$(printf '%s\n' "$A1_RO_OUT" | sed -n '13p')|$(printf '%s\n' "$A1_RO_OUT" | sed -n '14p')|$(printf '%s\n' "$A1_RO_OUT" | sed -n '15p')"
check "S03-2 N=2 时设备块起始行正确（dev[2] configfs=2）且 Framework 块仍贴末尾" "2|1|CHARGING" \
    "$(dev_field "$A1_RO_OUT" 3)|$(fw_field "$A1_RO_OUT" 1)|$(fw_field "$A1_RO_OUT" 2)"

# ---- S03-3：属性读失败必须整体失败（persist.sys.usb.config 的 getprop 退出 1） ----
a1_ro_base a2-s03-prop-fail
R="$WORK/a2-s03-prop-fail"
printf '2' > "$R/prop_sys.usb.configfs"
printf 'none' > "$R/prop_persist.sys.usb.config"
printf '0' > "$R/adb_enabled"
A2_FAILBIN="$WORK/a2-failbin"
mkdir -p "$A2_FAILBIN"
cat > "$A2_FAILBIN/getprop" <<SHIM
#!/bin/sh
if [ "\$1" = "persist.sys.usb.config" ]; then
    echo "getprop: cannot read persist.sys.usb.config" >&2
    exit 1
fi
exec "$A1_SENT/getprop" "\$@"
SHIM
chmod +x "$A2_FAILBIN/getprop"
A2_FAIL_OUT=$(env PATH="$A2_FAILBIN:$A1_SENT_PATH" sh "$WORK/a2-s03-prop-fail-read.sh" 2>"$WORK/a2-prop-fail-err.txt")
A2_FAIL_RC=$?
check "S03-3 属性读失败：退出码非 0" "1" "$A2_FAIL_RC"
check "S03-3 属性读失败：stdout 不产出 STATE 协议头、也不出现 Success" "0|0" \
    "$(printf '%s\n' "$A2_FAIL_OUT" | grep -c '^STATE$' || true)|$(printf '%s\n' "$A2_FAIL_OUT" | grep -c '^Success$' || true)"
check "S03-3 属性读失败：末行为明确 Error 诊断" "Error: Could not verify USB state" \
    "$(printf '%s\n' "$A2_FAIL_OUT" | tail -n1)"

unset FAKE_ROOT FAKE_COMMON_ROOT
export PATH="$WORK/test-bin:$PATH"

# =====================================================================
# B2 FrameworkTemporaryMtp 补充核验与回滚不变量（只新增测试，不改生产脚本）
#   A. 静默写之后、派发 svc 之前的只读复核：外部链接接管 / Framework applied=false /
#      Framework 被切到别的逻辑目标 / resetprop -n 未跳过 usbd 时厂商 HAL 抢先共享
#   B. M05 逻辑序列 4→0→4 与零强制双切；M08 Binder 说谎时的有界失败
#   C. MTP 基线变体：提交前外部槽位介质 / 预装后同槽换片 / 已发布可写盘 /
#      回滚中间态同槽换片 / FUSE 别名等价
#   D. S06 稳定窗口内断连；F03 极小预算与 timeout 有界性（绝不退化成无界裸 svc）
#   E. F000 共享期锁屏只读快照；pure_storage 恢复阶段失败不重发
# 本小节自带 setup 与替身目录，不依赖前面用例的残留变量与计数器。
# =====================================================================
echo
echo "=== B2 FrameworkTemporaryMtp 补充核验与回滚不变量 ==="

export B2_HALBIN="$WORK/halbin"
B2_HP="$WORK/halbin:$WORK/test-bin"
# 本小节的 HAL 用例必须命中 halbin 的 getprop/dumpsys/settings/svc/sleep 替身，
# 否则会落到 test-bin 的传统 init 替身上（那套只认 prop_* 与 sys_cfg）。
export PATH="$B2_HP:$PATH"

# A 组注入器：PATH 前置 resetprop 包装器。先执行真实的（halbin）静默写，
# 再在参数命中「-n vendor.usb.config mass_storage」时执行注入动作脚本，
# 用来精确模拟「静默写已生效、Framework 请求尚未派发」这个时间点发生的外部变化。
b2_rp_inject_bin() {   # $1=包装器目录  $2=注入动作脚本
    mkdir -p "$1"
    cp "$2" "$1/action"
    cat > "$1/resetprop" <<'SHIM'
#!/bin/sh
"$B2_HALBIN/resetprop" "$@"
RC=$?
case "$*" in
    *-n*vendor.usb.config*mass_storage*)
        if [ ! -f "$FAKE_ROOT/b2_injected" ]; then
            : > "$FAKE_ROOT/b2_injected"
            FAKE_ROOT="$FAKE_ROOT" sh "$(dirname "$0")/action"
        fi
        ;;
esac
exit $RC
SHIM
    chmod +x "$1/resetprop"
}

# ---------- A1（B2-PREP-1）：静默写后外部插入 RNDIS 链接 ----------
setup_hal_mtp_tree hal-b2-a1
cat > "$R/b2-a1-action.sh" <<'SHIM'
mkdir -p "$FAKE_ROOT/usb_gadget/g1/functions/gsi.rndis"
ln -s "../../functions/gsi.rndis" "$FAKE_ROOT/usb_gadget/g1/configs/b.1/function7"
SHIM
b2_rp_inject_bin "$R/b2bin" "$R/b2-a1-action.sh"
mk_hal_on "$R" "$WORK/b2-a1-on.sh"
OUT=$(PATH="$R/b2bin:$B2_HP:$PATH" SVC_SYNC=1 ISO_USB_BASE_KIND='mtp' ISO_USB_ORIG_VENDOR='' \
    ISO_USB_EXPECTED_VIDPID='0x2717:0xff48' ISO_USB_BUDGET_CS=1000 \
    sh "$WORK/b2-a1-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
B2_RC=$?
check "B2-PREP-1 外部链接接管：非零退出且末行报告模式被改" "1|Error: USB mode changed during preparation; aborted without overriding" \
    "$B2_RC|$(printf '%s\n' "$OUT" | tail -n1)"
check "B2-PREP-1 绝不派发 svc（不与外部抢主动来源）" "0" "$(cat "$R/svc_count")"
check "B2-PREP-1 外部注入的 RNDIS 链接仍在（未被覆盖）+ 注入点在静默写之后触发" "yes|yes" \
    "$([ -L "$R/usb_gadget/g1/configs/b.1/function7" ] && echo yes || echo no)|$([ -f "$R/b2_injected" ] && echo yes || echo no)"
check "B2-PREP-1 本次预装到 LUN0 的介质已清出" "" "$(cat "$(LUN_DIR "$R" 0)/file")"

# ---------- A2（B2-PREP-2）：静默写后 Framework applied=false（物理仍是 MTP+ADB） ----------
setup_hal_mtp_tree hal-b2-a2
cat > "$R/b2-a2-action.sh" <<'SHIM'
printf '0' > "$FAKE_ROOT/java_applied"
SHIM
b2_rp_inject_bin "$R/b2bin" "$R/b2-a2-action.sh"
mk_hal_on "$R" "$WORK/b2-a2-on.sh"
OUT=$(PATH="$R/b2bin:$B2_HP:$PATH" SVC_SYNC=1 ISO_USB_BASE_KIND='mtp' ISO_USB_ORIG_VENDOR='' \
    ISO_USB_EXPECTED_VIDPID='0x2717:0xff48' ISO_USB_BUDGET_CS=1000 \
    sh "$WORK/b2-a2-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
B2_RC=$?
check "B2-PREP-2 Framework applied=false：非零退出且末行报告模式被改" "1|Error: USB mode changed during preparation; aborted without overriding" \
    "$B2_RC|$(printf '%s\n' "$OUT" | tail -n1)"
check "B2-PREP-2 绝不派发 svc" "0" "$(cat "$R/svc_count")"
check "B2-PREP-2 本次预装的 LUN0 介质已清出 + 注入点已触发" "|yes" \
    "$(cat "$(LUN_DIR "$R" 0)/file")|$([ -f "$R/b2_injected" ] && echo yes || echo no)"

# ---------- A3（B2-PREP-3）：静默写后 Framework 被切到别的逻辑目标（applied 仍为 true） ----------
for b2_fw in rndis ptp; do
    setup_hal_mtp_tree "hal-b2-a3-$b2_fw"
    cat > "$R/b2-a3-action.sh" <<EOF
printf '%s' '$b2_fw' > "\$FAKE_ROOT/java_funcs"
EOF
    b2_rp_inject_bin "$R/b2bin" "$R/b2-a3-action.sh"
    mk_hal_on "$R" "$WORK/b2-a3-on.sh"
    OUT=$(PATH="$R/b2bin:$B2_HP:$PATH" SVC_SYNC=1 ISO_USB_BASE_KIND='mtp' ISO_USB_ORIG_VENDOR='' \
        ISO_USB_EXPECTED_VIDPID='0x2717:0xff48' ISO_USB_BUDGET_CS=1000 \
        sh "$WORK/b2-a3-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
    B2_RC=$?
    check "B2-PREP-3 Framework 被切到 $b2_fw：非零退出且末行报告模式被改" "1|Error: USB mode changed during preparation; aborted without overriding" \
        "$B2_RC|$(printf '%s\n' "$OUT" | tail -n1)"
    check "B2-PREP-3 Framework=$b2_fw 时绝不派发 svc" "0" "$(cat "$R/svc_count")"
    check "B2-PREP-3 Framework=$b2_fw 时本次预装的 LUN0 介质已清出" "" "$(cat "$(LUN_DIR "$R" 0)/file")"
done

# ---------- A4（B2-PREP-4）：resetprop -n 未跳过 usbd，厂商 HAL 抢先组合出共享链接 ----------
setup_hal_mtp_tree hal-b2-a4
cat > "$R/b2-a4-action.sh" <<'SHIM'
C="$FAKE_ROOT/usb_gadget/g1/configs/b.1"
rm -f "$C/function0" "$C/function1"
ln -s "../../functions/mass_storage.0" "$C/function2"
ln -s "../../functions/ffs.adb" "$C/function1"
printf '0x05c6' > "$FAKE_ROOT/usb_gadget/g1/idVendor"
printf '0x9015' > "$FAKE_ROOT/usb_gadget/g1/idProduct"
printf '' > "$FAKE_ROOT/java_funcs"
printf '1' > "$FAKE_ROOT/java_applied"
SHIM
b2_rp_inject_bin "$R/b2bin" "$R/b2-a4-action.sh"
mk_hal_on "$R" "$WORK/b2-a4-on.sh"
OUT=$(PATH="$R/b2bin:$B2_HP:$PATH" SVC_SYNC=1 ISO_USB_BASE_KIND='mtp' ISO_USB_ORIG_VENDOR='' \
    ISO_USB_EXPECTED_VIDPID='0x2717:0xff48' ISO_USB_BUDGET_CS=1000 \
    sh "$WORK/b2-a4-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
B2_RC=$?
check "B2-PREP-4 usbd 未跳过：非零退出且末行报告模式被改（绝不输出共享 Success）" "1|Error: USB mode changed during preparation; aborted without overriding" \
    "$B2_RC|$(printf '%s\n' "$OUT" | tail -n1)"
check "B2-PREP-4 绝不派发 Framework svc 去抢厂商 HAL 的主动来源" "0" "$(cat "$R/svc_count")"
check "B2-PREP-4 输出无任何 Success 行" "0" "$(printf '%s\n' "$OUT" | grep -c '^Success' || true)"
check "B2-PREP-4 不破坏厂商已组合的 mass_storage 拓扑、不清别人的槽位" "../../functions/mass_storage.0|$H_ISO" \
    "$(readlink "$R/usb_gadget/g1/configs/b.1/function2" 2>/dev/null)|$(cat "$(LUN_DIR "$R" 0)/file")"

# ---------- B1（M05）：干净 MTP 开启→关闭的逻辑序列 4→0→4 与零强制双切 ----------
setup_hal_mtp_tree hal-b2-m05
mk_hal_on "$R" "$WORK/b2-m05-on.sh"
mk_hal_off "$R" "$WORK/b2-m05-off.sh"
OUT=$(SVC_SYNC=1 ISO_USB_BASE_KIND='mtp' ISO_USB_ORIG_VENDOR='' ISO_USB_EXPECTED_VIDPID='0x2717:0xff48' \
    ISO_USB_BUDGET_CS=1000 sh "$WORK/b2-m05-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
check "B2-M05 开启 Success 且 svc_calls.log 恰好 1 行无参充电" "Success|1|charging" \
    "$(printf '%s\n' "$OUT" | tail -n1)|$(wc -l < "$R/svc_calls.log" | tr -d ' ')|$(cat "$R/svc_calls.log")"
check "B2-M05 开启后逻辑目标为充电 0（java_funcs 空、applied=1）" "1|" \
    "$(cat "$R/java_applied")|$(cat "$R/java_funcs")"
: > "$(LUN_DIR "$R" 0)/file"
OUT=$(SVC_SYNC=1 ISO_USB_RESTORE_KIND='mtp' ISO_USB_ORIG_VENDOR='' ISO_USB_EXPECTED_VIDPID='0x2717:0xff48' \
    sh "$WORK/b2-m05-off.sh" normal 800 2>&1)
check "B2-M05 关闭 Success 且 svc_calls.log 变为 charging|mtp、逻辑目标回到 MTP(4)" "Success|charging|mtp|mtp" \
    "$(printf '%s\n' "$OUT" | tail -n1)|$(paste -sd "|" "$R/svc_calls.log")|$(cat "$R/java_funcs")"
check "B2-M05 全程 svc 恰好 2 次、从未出现 ptp" "2/0" \
    "$(cat "$R/svc_count")/$(grep -c '^ptp$' "$R/svc_calls.log" || true)"
# 幂等再关：svc_count 归零后不得新增，svc_calls.log 内容也不得再多一行（无强制双切重发）。
# 注意 hal_reset_metrics 只重置 svc_count，不截断 svc_calls.log，所以按内容比对。
B2_SVCLOG=$(paste -sd "|" "$R/svc_calls.log")
hal_reset_metrics
OUT=$(SVC_SYNC=1 ISO_USB_RESTORE_KIND='mtp' ISO_USB_ORIG_VENDOR='' ISO_USB_EXPECTED_VIDPID='0x2717:0xff48' \
    sh "$WORK/b2-m05-off.sh" normal 800 2>&1)
check "B2-M05 正常关闭后再关一次幂等：0 次新增 svc、无强制双切重发" "Success|0|$B2_SVCLOG" \
    "$(printf '%s\n' "$OUT" | tail -n1)|$(cat "$R/svc_count")|$(paste -sd "|" "$R/svc_calls.log")"

# ---------- B2（M08）：Framework Binder 收下请求但永不应用（svc_deaf） ----------
setup_hal_mtp_tree hal-b2-m08
printf '1' > "$R/svc_deaf"
mk_hal_on "$R" "$WORK/b2-m08-on.sh"
OUT=$(ISO_USB_BASE_KIND='mtp' ISO_USB_ORIG_VENDOR='' ISO_USB_EXPECTED_VIDPID='0x2717:0xff48' \
    ISO_USB_BUDGET_CS=1400 sh "$WORK/b2-m08-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
B2_RC=$?
check "B2-M08 Binder 说谎不返回 Success，走超时回滚" "1|Error: Could not enable USB sharing through vendor USB HAL" \
    "$B2_RC|$(printf '%s\n' "$OUT" | tail -n1)"
check "B2-M08 开启仅 1 次 charging、总 svc 不超过 2（不无限重发）" "1|le2" \
    "$(grep -c '^charging$' "$R/svc_calls.log" || true)|$(if [ "$(cat "$R/svc_count")" -le 2 ]; then echo le2; else echo "n=$(cat "$R/svc_count")"; fi)"
check "B2-M08 回滚后物理回到 MTP+ADB、PID=0xff48" "1/1/0x2717/0xff48" \
    "$(ls -l "$R/usb_gadget/g1/configs/b.1" | grep -c ffs.mtp)/$(ls -l "$R/usb_gadget/g1/configs/b.1" | grep -c ffs.adb)/$(cat "$R/usb_gadget/g1/idVendor")/$(cat "$R/usb_gadget/g1/idProduct")"
check "B2-M08 回滚后本次预装的 LUN0 介质已清空、输出无 Success 行" "|0" \
    "$(cat "$(LUN_DIR "$R" 0)/file")|$(printf '%s\n' "$OUT" | grep -c '^Success' || true)"

# ---------- C1（M06/S07）：预装后、提交前，超出本次范围的槽位出现外部介质 ----------
setup_hal_mtp_tree hal-b2-c1
for idx in 1 2 3 4 5 6 7; do add_lun "$R" "$idx" ""; done
mkdir -p "$R/c1bin"
cat > "$R/c1bin/cat" <<'SHIM'
#!/bin/sh
F="$FAKE_ROOT/usb_gadget/g1/functions/mass_storage.0"
if [ "$1" = "$F/lun.5/file" ] && [ -s "$F/lun.0/file" ] && [ ! -f "$FAKE_ROOT/b2_c1_injected" ]; then
    : > "$FAKE_ROOT/b2_c1_injected"
    /bin/cat "$F/lun.0/file" > "$FAKE_ROOT/b2_c1_media"
    printf '/external/other.iso' > "$F/lun.5/file"
fi
exec /bin/cat "$@"
SHIM
chmod +x "$R/c1bin/cat"
mk_hal_on "$R" "$WORK/b2-c1-on.sh"
OUT=$(PATH="$R/c1bin:$B2_HP:$PATH" SVC_SYNC=1 ISO_USB_BASE_KIND='mtp' ISO_USB_ORIG_VENDOR='' \
    ISO_USB_EXPECTED_VIDPID='0x2717:0xff48' ISO_USB_BUDGET_CS=1000 \
    sh "$WORK/b2-c1-on.sh" 8 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
B2_RC=$?
check "B2-C1 提交前发现 LUN 5 外部介质：非零退出且末行报 LUN 5" "1|Error: LUN 5 still holds media (turn USB sharing off, then on)" \
    "$B2_RC|$(printf '%s\n' "$OUT" | tail -n1)"
check "B2-C1 连开启那次 svc 都未派发、且未静默写属性" "0/0" "$(cat "$R/svc_count")/$(hal_rp_writes)"
check "B2-C1 只清本次第 0 槽，注入的外部第 5 槽未被清" "|/external/other.iso" \
    "$(cat "$(LUN_DIR "$R" 0)/file")|$(cat "$(LUN_DIR "$R" 5)/file")"
check "B2-C1 确实先完成了预装（注入时 LUN0 已是本次镜像）" "$H_ISO" "$(cat "$R/b2_c1_media" 2>/dev/null)"

# ---------- C2（S07）：预装后、提交前同槽被换成另一张镜像 ----------
setup_hal_mtp_tree hal-b2-c2
mkdir -p "$R/c2bin"
cat > "$R/c2bin/cat" <<'SHIM'
#!/bin/sh
F="$FAKE_ROOT/usb_gadget/g1/functions/mass_storage.0/lun.0/file"
if [ "$1" = "$F" ] && [ -s "$F" ]; then printf '/external/b.iso' > "$F"; fi
exec /bin/cat "$@"
SHIM
chmod +x "$R/c2bin/cat"
mk_hal_on "$R" "$WORK/b2-c2-on.sh"
OUT=$(PATH="$R/c2bin:$B2_HP:$PATH" SVC_SYNC=1 ISO_USB_BASE_KIND='mtp' ISO_USB_ORIG_VENDOR='' \
    ISO_USB_EXPECTED_VIDPID='0x2717:0xff48' ISO_USB_BUDGET_CS=1000 \
    sh "$WORK/b2-c2-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
B2_RC=$?
check "B2-C2 同槽换片：非零退出且末行明确未通过核验（不报共享成功）" "1|Error: Could not verify USB state" \
    "$B2_RC|$(printf '%s\n' "$OUT" | tail -n1)"
check "B2-C2 未派发 svc、未静默写属性" "0/0" "$(cat "$R/svc_count")/$(hal_rp_writes)"
check "B2-C2 不误关联/不清除外部新片" "/external/b.iso" "$(cat "$(LUN_DIR "$R" 0)/file")"
check "B2-C2 输出无任何 Success 行" "0" "$(printf '%s\n' "$OUT" | grep -c '^Success' || true)"

# ---------- C3（S08）：已发布可写盘开启超时，回滚绝不强拆未确认介质 ----------
setup_hal_mtp_tree hal-b2-c3
printf '480' > "$R/hal_delay"
mk_hal_on "$R" "$WORK/b2-c3-on.sh"
OUT=$(ISO_USB_BASE_KIND='mtp' ISO_USB_ORIG_VENDOR='' ISO_USB_EXPECTED_VIDPID='0x2717:0xff48' \
    ISO_USB_BUDGET_CS=1000 sh "$WORK/b2-c3-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" late.img 0 0)" 2>&1)
B2_RC=$?
check "B2-C3 已发布可写盘超时：非零退出且末行提示先安全弹出" "1|Error: A LUN still holds media (eject it before stopping)" \
    "$B2_RC|$(printf '%s\n' "$OUT" | tail -n1)"
contains "B2-C3 记录 kept_media=writable_or_unknown（保留可写介质）" "kept_media=writable_or_unknown" "$OUT"
check "B2-C3 可写介质仍保留在 LUN0（未强拆）+ 未撤销厂商覆盖" "$H_ISO|mass_storage" \
    "$(cat "$(LUN_DIR "$R" 0)/file")|$(cat "$R/props/vendor.usb.config")"
check "B2-C3 仅开启那 1 次 svc、仅 1 次静默写（回滚未再动属性）" "1/1" "$(cat "$R/svc_count")/$(hal_rp_writes)"

# ---------- C4：开启超时回滚时同槽被外部换入介质 —— 不按索引清外部介质 ----------
setup_hal_mtp_tree hal-b2-c4
printf '2500' > "$R/hal_delay"
printf '40' > "$R/mtp_delay"
cat > "$R/overrides/100" <<EOF
printf '/external/new.iso' > "$(LUN_DIR "$R" 0)/file"
EOF
mk_hal_on "$R" "$WORK/b2-c4-on.sh"
OUT=$(ISO_USB_BASE_KIND='mtp' ISO_USB_ORIG_VENDOR='' ISO_USB_EXPECTED_VIDPID='0x2717:0xff48' \
    ISO_USB_BUDGET_CS=1400 sh "$WORK/b2-c4-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
B2_RC=$?
check "B2-C4 超时回滚：非零退出且报无法通过厂商 HAL 开启" "1|Error: Could not enable USB sharing through vendor USB HAL" \
    "$B2_RC|$(printf '%s\n' "$OUT" | tail -n1)"
check "B2-C4 回滚中间态换入的外部介质未被清掉" "/external/new.iso" "$(cat "$(LUN_DIR "$R" 0)/file")"
check "B2-C4 回滚仍完成 MTP 拓扑恢复（1 mtp / 1 adb / 0 mass_storage）且仅 2 次 svc" "1/1/0/2" \
    "$(ls -l "$R/usb_gadget/g1/configs/b.1" | grep -c ffs.mtp)/$(ls -l "$R/usb_gadget/g1/configs/b.1" | grep -c ffs.adb)/$(ls -l "$R/usb_gadget/g1/configs/b.1" | grep -c mass_storage || true)/$(cat "$R/svc_count")"

# ---------- FUSE 别名等价（S07 正向）：hal_backing_key / hal_same_backing ----------
B2_COMMON=$(ROOT_SUBST "$WORK/hal-b2-c4" < "$SRC_DIR/gadget_common.sh")
b2_backing_key() { sh -c "$B2_COMMON
hal_backing_key \"\$1\"" b2key "$1"; }
b2_same() { sh -c "$B2_COMMON
if hal_same_backing \"\$1\" \"\$2\"; then echo eq; else echo ne; fi" b2same "$1" "$2"; }
check "B2-FUSE 四种 FUSE 别名归一化到同一 key" "/0/ISO/a.iso|/0/ISO/a.iso|/0/ISO/a.iso|/0/ISO/a.iso" \
    "$(b2_backing_key '/storage/emulated/0/ISO/a.iso')|$(b2_backing_key '/storage/self/primary/ISO/a.iso')|$(b2_backing_key '/mnt/sdcard/ISO/a.iso')|$(b2_backing_key '/sdcard/ISO/a.iso')"
check "B2-FUSE 别名等价：/storage/emulated/0 与 /mnt/sdcard 同一镜像判等" "eq" \
    "$(b2_same '/storage/emulated/0/ISO/a.iso' '/mnt/sdcard/ISO/a.iso')"
check "B2-FUSE 别名等价：/sdcard 与 /storage/self/primary 同一镜像判等" "eq" \
    "$(b2_same '/sdcard/ISO/a.iso' '/storage/self/primary/ISO/a.iso')"
check "B2-FUSE 别名不等价：同一别名下不同文件 / 不同用户目录均判不等" "ne|ne" \
    "$(b2_same '/storage/emulated/0/ISO/a.iso' '/storage/emulated/0/ISO/b.iso')|$(b2_same '/mnt/sdcard/ISO/a.iso' '/storage/emulated/1/ISO/a.iso')"
check "B2-FUSE 非别名路径原样比较：相同判等、不同判不等、空首参判不等" "eq|ne|ne" \
    "$(b2_same '/media/usb/a.iso' '/media/usb/a.iso')|$(b2_same '/media/usb/a.iso' '/media/usb/b.iso')|$(b2_same '' '/media/usb/a.iso')"

# ---------- D1（S06）：物理首次满足后、60cs 稳定窗口未满前 ADB 链接被移除 ----------
setup_hal_mtp_tree hal-b2-s06
cat > "$R/overrides/40" <<EOF
rm -f "$R/usb_gadget/g1/configs/b.1/function1"
EOF
mk_hal_on "$R" "$WORK/b2-s06-on.sh"
OUT=$(SVC_SYNC=1 ISO_USB_BASE_KIND='mtp' ISO_USB_ORIG_VENDOR='' ISO_USB_EXPECTED_VIDPID='0x2717:0xff48' \
    ISO_USB_BUDGET_CS=1000 sh "$WORK/b2-s06-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
B2_RC=$?
check "B2-S06 稳定窗口内断连：非零退出、末行是回滚失败而非 Success" "1|Error: Could not enable USB sharing through vendor USB HAL" \
    "$B2_RC|$(printf '%s\n' "$OUT" | tail -n1)"
check "B2-S06 输出无任何 Success 行（瞬时满足不判成功）" "0" "$(printf '%s\n' "$OUT" | grep -c '^Success' || true)"
check "B2-S06 模式不可核验时不追加 svc（仅开启那 1 次）" "1" "$(cat "$R/svc_count")"
check "B2-S06 不替外部重建被移除的 ADB 链接、也不清本次介质" "no|$H_ISO" \
    "$([ -L "$R/usb_gadget/g1/configs/b.1/function1" ] && echo yes || echo no)|$(cat "$(LUN_DIR "$R" 0)/file")"

# ---------- D2（F03）：恢复路径极小预算（< 100cs 下限）不得派发 svc 或写属性 ----------
setup_hal_mtp_tree hal-b2-f03
printf 'mass_storage' > "$R/props/vendor.usb.config"
rm -f "$R/usb_gadget/g1/configs/b.1/function0"
ln -s "../../functions/mass_storage.0" "$R/usb_gadget/g1/configs/b.1/function2"
printf '0x05c6' > "$R/usb_gadget/g1/idVendor"
printf '0x9015' > "$R/usb_gadget/g1/idProduct"
printf '' > "$R/java_funcs"
mk_hal_off "$R" "$WORK/b2-f03-off.sh"
OUT=$(SVC_SYNC=1 ISO_USB_RESTORE_KIND='mtp' ISO_USB_ORIG_VENDOR='' ISO_USB_EXPECTED_VIDPID='0x2717:0xff48' \
    sh "$WORK/b2-f03-off.sh" recover 100 2>&1)
B2_RC=$?
check "B2-F03 极小预算恢复：非零退出且末行报未能干净恢复" "1|Error: USB mode did not restore cleanly" \
    "$B2_RC|$(printf '%s\n' "$OUT" | tail -n1)"
check "B2-F03 极小预算下 svc 新增 0、resetprop 静默写 0" "0/0" "$(cat "$R/svc_count")/$(hal_rp_writes)"
check "B2-F03 预算不足时不触碰拓扑与属性" "mass_storage|yes" \
    "$(cat "$R/props/vendor.usb.config")|$([ -L "$R/usb_gadget/g1/configs/b.1/function2" ] && echo yes || echo no)"

# ---------- D3（F03）：无 deadline 时 hal_svc_usb_once 仍必须走有界 timeout ----------
setup_hal_mtp_tree hal-b2-f03t
B2_REAL_TIMEOUT=$(command -v timeout)
case "$B2_REAL_TIMEOUT" in /*) ;; *) B2_REAL_TIMEOUT=/usr/bin/timeout ;; esac
mkdir -p "$R/tbin"
printf '%s\n' "$B2_REAL_TIMEOUT" > "$R/tbin/realpaths"
cat > "$R/tbin/timeout" <<'SHIM'
#!/bin/sh
printf 'TIMEOUT:%s\n' "$*" >> "$FAKE_ROOT/timeout_calls.log"
exec "$(sed -n 1p "$(dirname "$0")/realpaths")" "$@"
SHIM
chmod +x "$R/tbin/timeout"
: > "$R/timeout_calls.log"
B2_COMMON2=$(ROOT_SUBST "$R" < "$SRC_DIR/gadget_common.sh")
B2_T1=$(env -u ISO_USB_BUDGET_CS -u USB_DEADLINE_END PATH="$R/tbin:$B2_HP:$PATH" FAKE_ROOT="$R" \
    ISO_UPTIME_FILE="$R/uptime" sh -c "$B2_COMMON2
hal_svc_usb_once mtp 100
echo rc=\$?" 2>/dev/null)
check "B2-F03 无预算时 hal_svc_usb_once 仍调用 timeout 且有界 1.00 秒" "TIMEOUT:1.00 svc usb setFunctions mtp|1" \
    "$(sed -n 1p "$R/timeout_calls.log")|$(cat "$R/svc_count")"
check "B2-F03 timeout 包装器透传到真实 timeout（rc=0）" "rc=0" "$(printf '%s\n' "$B2_T1" | tail -n1)"
B2_NOW=$(cat "$R/vtime")
PATH="$R/tbin:$B2_HP:$PATH" FAKE_ROOT="$R" ISO_UPTIME_FILE="$R/uptime" sh -c "$B2_COMMON2
USB_DEADLINE_END=\$(( $B2_NOW + 80 ))
hal_svc_usb_once mtp 100" >/dev/null 2>&1
check "B2-F03 有 deadline 时 timeout 上限被剩余预算压到 0.75 秒（绝不退化成无界裸 svc）" "TIMEOUT:0.75 svc usb setFunctions mtp" \
    "$(sed -n 2p "$R/timeout_calls.log")"

# ---------- E1（X11）：F000 共享期锁屏后的只读刷新 ----------
setup_pure b2-x11
pure_run on f000_charge 1400 "$H_ISO"
check "B2-X11 共享期开启成功（前置）" "0|Success" "$RC|$LAST"
printf 'true' > "$R/java_screen_locked"
B2_ACT=$(actions); B2_SVC=$(cat "$R/svc_count")
mk_read "$R" "$R/b2-x11-read.sh"
SNAP=$(env PATH="$PB:$WORK/halbin:$PATH" sh "$R/b2-x11-read.sh" 2>/dev/null)
B2_SNAP_RC=$?
check "B2-X11 锁屏后只读快照仍返回 Success 且 fwValid=1" "0|Success|1" \
    "$B2_SNAP_RC|$(printf '%s\n' "$SNAP" | tail -n1)|$(fw_field "$SNAP" 1)"
check "B2-X11 快照如实读出锁屏位与逻辑目标" "CHARGING|1|0" \
    "$(fw_field "$SNAP" 2)|$(fw_field "$SNAP" 5)|$(fw_field "$SNAP" 6)"
check "B2-X11 快照零 setprop/resetprop 写入" "0|0" \
    "$(wc -l < "$R/setprop.log" | tr -d ' ')|$(wc -l < "$R/resetprop.log" | tr -d ' ')"
check "B2-X11 快照不触发 svc 或任何 Binder 切换动作" "$B2_SVC|$B2_ACT" \
    "$(cat "$R/svc_count")|$(actions)"

# ---------- E2（X11）：f000_mtp 开启后按充电目标关闭 —— 恢复阶段不重发 MTP ----------
setup_pure b2-x11-mtp
printf mtp > "$R/java_funcs"
pure_run on f000_mtp 1400 "$H_ISO"
check "B2-X11b f000_mtp 开启成功（前置，actions 只含 CHARGING,NONE）" "0|Success|CHARGING,NONE" "$RC|$LAST|$(actions)"
: > "$L/file"
B2_SVC2=$(cat "$R/svc_count")
pure_run off f000_charge 1150
check "B2-X11b 以充电目标关闭：Success 且只补一次 RESTORE、不再发 MTP" "0|Success|CHARGING,NONE,RESTORE" \
    "$RC|$LAST|$(actions)"
check "B2-X11b 关闭全程未新增任何 svc（不重发 MTP 请求）" "$B2_SVC2" "$(cat "$R/svc_count")"
pure_run off f000_charge 1150
check "B2-X11b 连续再关一次幂等：Success 且 actions/svc 均无新增" "0|Success|CHARGING,NONE,RESTORE|$B2_SVC2" \
    "$RC|$LAST|$(actions)|$(cat "$R/svc_count")"

# ---------- E3（X11）：pure_storage 恢复阶段失败 —— 不重发 MTP ----------
setup_pure b2-x11-restorefail
printf mtp > "$R/java_funcs"
pure_run on f000_mtp 1400 "$H_ISO"
: > "$L/file"
B2P="$WORK/b2-purebin"
mkdir -p "$B2P"
printf '%s\n' "$PB/app_process" > "$B2P/realpaths"
cat > "$B2P/app_process" <<'SHIM'
#!/bin/sh
R=$FAKE_ROOT
if [ "${3:-}" = "restore" ]; then
    echo RESTORE >> "$R/actions"
    exit 1
fi
exec "$(sed -n 1p "$(dirname "$0")/realpaths")" "$@"
SHIM
chmod +x "$B2P/app_process"
B2_SVC3=$(cat "$R/svc_count")
OUT=$(env PATH="$B2P:$PB:$WORK/halbin:$PATH" ISO_GADGET_APK="/fake/app.apk" \
    sh "$R/pure.sh" off f000_mtp 1150 2>&1)
B2_RC=$?
check "B2-X11c 恢复阶段失败：非零退出且末行明确未干净恢复" "1|Error: USB mode did not restore cleanly" \
    "$B2_RC|$(printf '%s\n' "$OUT" | tail -n1)"
check "B2-X11c 失败路径只发到 RESTORE 为止，未重发 MTP 请求" "CHARGING,NONE,RESTORE" "$(actions)"
check "B2-X11c 恢复阶段失败不新增 svc（计划内只有开启那次充电请求）" "$B2_SVC3" "$(cat "$R/svc_count")"

unset FAKE_ROOT FAKE_COMMON_ROOT ISO_UPTIME_FILE
export PATH="$WORK/test-bin:$PATH"

# ---------- Legacy 悬空 ffs.mtp 断链：无快照恢复清理断链并回真实基线，不误判为已 MTP ----------
echo
echo "=== Legacy 悬空 ffs.mtp 断链清理（FFS_DANGLING / MIXED）==="
R="$WORK/legacy-dangling"; make_tree "$R" no
G="$R/usb_gadget/g1"; CFG="$G/configs/b.1"
mkdir -p "$G/functions/ffs.adb" "$G/functions/mtp.gs0"
# 注意：故意不创建 functions/ffs.mtp 目录，使 ../../functions/ffs.mtp 成为真实悬空软链。
ln -s "../../functions/ffs.mtp" "$CFG/f1"
printf '0x2717' > "$G/idVendor"
printf '0xff40' > "$G/idProduct"
printf 'mtp' > "$R/sys_cfg"
printf 'fake-udc' > "$G/UDC"
printf 'configured' > "$R/class/udc/fake-udc/state"
mk_off "$R" "$WORK/ld-dangling-off.sh"
OUT=$(sh "$WORK/ld-dangling-off.sh" 2>&1)
check "Legacy 悬空 ffs.mtp 无快照恢复返回 Success" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
check "Legacy 悬空 ffs.mtp 断链已被清除（配置下零悬空软链）" "0" \
    "$(for l in "$CFG"/*; do [ -L "$l" ] && [ ! -d "$l" ] && echo hit; done | wc -l | tr -d ' ')"
check "Legacy 悬空 ffs.mtp 不被误判成原 MTP 已就绪（按 sys.usb.config 恢复真实 MTP 或充电，无 ffs.mtp 断链残留）" "0" \
    "$(for l in "$CFG"/*; do [ -L "$l" ] || continue; T=$(readlink "$l"); case "$T" in */ffs.mtp) [ -d "$G/functions/ffs.mtp" ] || echo bad ;; esac; done | wc -l | tr -d ' ')"

# 直接单测 helper 与判据（不依赖 svc 替身重建），确保新判据与清理函数自身有牙。
R2="$WORK/legacy-helpers"; make_tree "$R2" no
G2="$R2/usb_gadget/g1"; CFG2="$G2/configs/b.1"
mkdir -p "$G2/functions/ffs.adb" "$G2/functions/mtp.gs0"
ln -s "../../functions/mtp.gs0" "$CFG2/f1"
ln -s "../../functions/ffs.mtp" "$CFG2/f2_dangling"
COMMON_H=$(ROOT_SUBST "$R2" < "$SRC_DIR/gadget_common.sh")
# 先只留悬空 ffs.mtp（去掉有效 mtp.gs0），验证 base_topology_ok 与 detect_base_function_mode 都不认悬空链：
mv "$CFG2/f1" "$WORK/legacy-helpers-gs0.bak"
TOPO_BEFORE=$(G_DIR="$G2" CONFIG_PATH="$CFG2" sh -c "$COMMON_H; if base_topology_ok mtp; then echo ok; else echo reject; fi")
printf 'none' > "$R2/sys_cfg"
TOPO_NONE=$(G_DIR="$G2" CONFIG_PATH="$CFG2" sh -c "$COMMON_H; detect_base_function_mode")
check "base_topology_ok 拒绝悬空 ffs.mtp" "reject" "$TOPO_BEFORE"
check "sys.usb.config=none 时悬空 ffs.mtp 不得把基线误判为 mtp" "charging" "$TOPO_NONE"

# 恢复有效 mtp.gs0 一起测清理函数的选择性。
mv "$WORK/legacy-helpers-gs0.bak" "$CFG2/f1"
HELPER_OUT=$(G_DIR="$G2" CONFIG_PATH="$CFG2" sh -c "$COMMON_H; clear_dangling_mtp_links >/dev/null; [ -L '$CFG2/f1' ] && echo gs_kept || echo gs_deleted; [ -L '$CFG2/f2_dangling' ] && echo dangling_kept || echo dangling_removed")
check "clear_dangling_mtp_links 保留有效 mtp.gs0 且删除悬空 ffs.mtp" "gs_kept
dangling_removed" "$HELPER_OUT"

# 有效 ffs.mtp 链接：base_topology_ok mtp 通过且清理函数保留（mtp.gs0 与 ffs.mtp 不同时并存以免形态混合，单独测 ffs.mtp）。
rm -f "$CFG2/f1"
mkdir -p "$G2/functions/ffs.mtp"
ln -s "../../functions/ffs.mtp" "$CFG2/f2_dangling"
TOPO_LIVE2=$(G_DIR="$G2" CONFIG_PATH="$CFG2" sh -c "$COMMON_H; if base_topology_ok mtp; then echo ok; else echo reject; fi; clear_dangling_mtp_links; [ -L '$CFG2/f2_dangling' ] && echo kept || echo deleted")
check "有效 ffs.mtp 链接 base_topology_ok 通过且不被 clear_dangling_mtp_links 删除" "ok
kept" "$TOPO_LIVE2"

# 模拟 AOSP UsbDeviceManager：目标函数模式与当前 mCurrentFunctionsStr 相同时 svc 为 no-op。
mkdir -p "$WORK/noop_svc_bin"
cat > "$WORK/noop_svc_bin/dumpsys" <<'SHIM'
#!/bin/sh
[ "$1" = "usb" ] || { echo "USB MANAGER STATE"; exit 0; }
F=$(cat "$FAKE_ROOT/java_funcs" 2>/dev/null)
case "$F" in
    mtp) M="MTP" ;;
    ptp) M="PTP" ;;
    *) M="" ;;
esac
if [ -n "$M" ]; then CUR_LINE="current_functions=$M"; else CUR_LINE="current_functions=0"; fi
printf 'USB MANAGER STATE:\n  handler={\n      %s\n      current_functions_applied=true\n  }\n' "$CUR_LINE"
SHIM
cat > "$WORK/noop_svc_bin/svc" <<'SHIM'
#!/bin/sh
[ "$1" = "usb" ] || exit 0
R="$FAKE_ROOT"
N=$(cat "$R/svc_calls" 2>/dev/null || echo 0)
printf '%s' "$((N + 1))" > "$R/svc_calls"
WANT="${3:-charging}"
CUR=$(cat "$R/java_funcs" 2>/dev/null)
case "$CUR" in mtp) CUR_N=mtp ;; *) CUR_N=charging ;; esac
if [ "$CUR_N" = "$WANT" ]; then
    exit 0
fi
G="$R/usb_gadget/g1"; CFG="$G/configs/b.1"
mkdir -p "$G/functions/mtp.gs0" "$G/functions/ffs.adb"
for l in "$CFG"/*; do [ -L "$l" ] && rm -f "$l"; done
if [ "$WANT" = "mtp" ]; then
    printf 'mtp' > "$R/java_funcs"
    printf 'mtp,adb' > "$R/sys_cfg"
    ln -s "../../functions/mtp.gs0" "$CFG/f1"
    ln -s "../../functions/ffs.adb" "$CFG/f2"
else
    : > "$R/java_funcs"
    printf 'adb' > "$R/sys_cfg"
    ln -s "../../functions/ffs.adb" "$CFG/f2"
fi
exit 0
SHIM
chmod +x "$WORK/noop_svc_bin/svc" "$WORK/noop_svc_bin/dumpsys"

R3="$WORK/legacy-dangling-noop"; make_tree "$R3" no
G3="$R3/usb_gadget/g1"; CFG3="$G3/configs/b.1"
mkdir -p "$G3/functions/mtp.gs0" "$G3/functions/ffs.adb"
ln -s "../../functions/ffs.mtp" "$CFG3/f1_dangling"
printf 'mtp' > "$R3/java_funcs"
printf 'mtp,adb' > "$R3/sys_cfg"
printf 'fake-udc' > "$G3/UDC"
printf 'configured' > "$R3/class/udc/fake-udc/state"
mk_off "$R3" "$WORK/ld-noop-off.sh"
OUT=$(PATH="$WORK/noop_svc_bin:$PATH" sh "$WORK/ld-noop-off.sh" 2>&1)
check "Legacy svc 同模式 no-op 时两轮恢复靠第二轮充电回弹重建出有效 mtp.gs0" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
check "充电回弹重建后配置下零悬空链接且有效 mtp.gs0 存在" "0|1" \
    "$(for l in "$CFG3"/*; do [ -L "$l" ] && [ ! -d "$l" ] && echo bad; done | wc -l | tr -d ' ')|$([ -d "$CFG3/f1" ] && echo 1 || echo 0)"

echo
echo "============================================"
echo "  通过 $PASS, 失败 $FAIL"
echo "============================================"
[ "$FAIL" -eq 0 ]
