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

# 组装可执行的 read_gadget_state.sh（本身自包含，无需 common）
mk_read() { ROOT_SUBST "$1" < "$SRC_DIR/read_gadget_state.sh" > "$2"; }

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

# 协议字段（1-based）：1=STATE 2=udcBound 3=managedLinkPresent 4=udcState 5=lunCount
field() { printf '%s' "$1" | sed -n "${2}p"; }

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
echo "=== HAL 管理模式 (sys.usb.configfs=2)：开启走官方通道，不手动建链、不改 VID/PID ==="
mkdir -p "$WORK/halbin"
cat > "$WORK/halbin/getprop" <<'SHIM'
#!/bin/sh
if [ "$1" = "sys.usb.configfs" ]; then echo 2; exit 0; fi
if [ -f "$FAKE_HAL_PROPS/$1" ]; then cat "$FAKE_HAL_PROPS/$1"; exit 0; fi
exit 0
SHIM
cat > "$WORK/halbin/setprop" <<'SHIM'
#!/bin/sh
printf '%s' "$2" > "$FAKE_HAL_PROPS/$1"
SHIM
# svc stub for HAL tests is provided by $WORK/test-bin/svc above; keep PATH with halbin first for getprop/setprop.
chmod +x "$WORK/halbin/"*

setup_hal_tree() {
    R="$WORK/$1"
    make_tree "$R" no
    mkdir -p "$R/usb_gadget/g1/functions/ffs.adb" "$R/usb_gadget/g1/functions/ffs.mtp" "$R/usb_gadget/g1/functions/ffs.ptp"
    printf 'fake-udc' > "$R/usb_gadget/g1/UDC"
    printf '0x2717' > "$R/usb_gadget/g1/idVendor"
    export FAKE_ROOT="$R" FAKE_HAL_PROPS="$R/props"
    mkdir -p "$FAKE_HAL_PROPS"
    : > "$R/hal_marker"
    printf '2' > "$R/prop_sys.usb.configfs"
    printf '%s' "$2" > "$FAKE_HAL_PROPS/vendor.usb.config"
}

# Case H1: user baseline is MTP before enabling -> enable loads ISO via HAL, disable restores MTP
setup_hal_tree hal-mtp "mtp"
ln -s "../../functions/ffs.mtp" "$R/usb_gadget/g1/configs/b.1/function0"
ln -s "../../functions/ffs.adb" "$R/usb_gadget/g1/configs/b.1/function1"
mk_on "$R" "$WORK/hal-on.sh"
mk_off "$R" "$WORK/hal-off.sh"
H_ISO=$(mkbacking hal.iso)
OUT=$(PATH="$WORK/halbin:$PATH" sh "$WORK/hal-on.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
check "HAL 开启共享返回 Success" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
check "HAL 开启后 PID 由系统置为 0x9015" "0x9015" "$(cat "$R/usb_gadget/g1/idProduct")"
check "HAL 使用 function0/function2 官方命名而非 f1/f2" "no" "$([ -L "$R/usb_gadget/g1/configs/b.1/f2" ] && echo yes || echo no)"
check "HAL 开启期间 serialnumber 未被脚本覆写" "ORIG_SERIAL" "$([ -f "$R/usb_gadget/g1/strings/0x409/serialnumber" ] && cat "$R/usb_gadget/g1/strings/0x409/serialnumber" || true)"
check "HAL 开启期间 ISO 已写入 LUN" "$H_ISO" "$(cat "$(LUN_DIR "$R" 0)/file")"
echo "" > "$(LUN_DIR "$R" 0)/file"
OUT=$(PATH="$WORK/halbin:$PATH" sh "$WORK/hal-off.sh" 2>&1)
check "HAL 关闭恢复用户开启前的 MTP 模式" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
check "HAL 关闭后 PID 恢复为 MTP 的 0xff48" "0xff48" "$(cat "$R/usb_gadget/g1/idProduct")"
check "HAL 关闭后 ffs.mtp 链接存在" "yes" "$(ls -l "$R/usb_gadget/g1/configs/b.1/" | grep -c 'ffs.mtp' | sed 's/1$/yes/;s/0$/no/')"
check "HAL 关闭后 mass_storage 链接已移除" "no" "$(ls -l "$R/usb_gadget/g1/configs/b.1/" | grep -q 'mass_storage' && echo yes || echo no)"

# Case H2: charging (ADB-only) baseline -> restored to charging, NOT MTP
setup_hal_tree hal-chg ""
ln -s "../../functions/ffs.adb" "$R/usb_gadget/g1/configs/b.1/function0"
printf '0x4e11' > "$R/usb_gadget/g1/idProduct"
mk_on "$R" "$WORK/hal-on2.sh"
mk_off "$R" "$WORK/hal-off2.sh"
OUT=$(PATH="$WORK/halbin:$PATH" sh "$WORK/hal-on2.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
check "仅充电态开启共享成功" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
echo "" > "$(LUN_DIR "$R" 0)/file"
export FAKE_SVC_COUNT_FILE="$R/svc_count"
printf '0' > "$FAKE_SVC_COUNT_FILE"
OUT=$(PATH="$WORK/halbin:$PATH" sh "$WORK/hal-off2.sh" 2>&1)
unset FAKE_SVC_COUNT_FILE
check "仅充电态关闭恢复成功" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
check "关闭后不擅自进入 MTP，保持仅充电 PID 0x4e11" "0x4e11" "$(cat "$R/usb_gadget/g1/idProduct")"
check "关闭后不添加 mtp 链接" "0" "$(ls -l "$R/usb_gadget/g1/configs/b.1/" | grep -c 'ffs.mtp')"
check "HAL 仅充电基线恢复未额外调用 svc（避免二次重枚举）" "0" "$(cat "$R/svc_count")"

# Case H3: PTP baseline -> restored to PTP
setup_hal_tree hal-ptp ""
ln -s "../../functions/ffs.ptp" "$R/usb_gadget/g1/configs/b.1/function0"
ln -s "../../functions/ffs.adb" "$R/usb_gadget/g1/configs/b.1/function1"
printf '0xff18' > "$R/usb_gadget/g1/idProduct"
mk_on "$R" "$WORK/hal-on3.sh"
mk_off "$R" "$WORK/hal-off3.sh"
OUT=$(PATH="$WORK/halbin:$PATH" sh "$WORK/hal-on3.sh" 1 "" "" "" 1 "$(tuple "$H_ISO" hal.iso 1 1)" 2>&1)
echo "" > "$(LUN_DIR "$R" 0)/file"
OUT=$(PATH="$WORK/halbin:$PATH" sh "$WORK/hal-off3.sh" 2>&1)
check "PTP 模式关闭恢复成功" "Success" "$(printf '%s\n' "$OUT" | tail -n1)"
check "关闭后恢复为 PTP PID 0xff18" "0xff18" "$(cat "$R/usb_gadget/g1/idProduct")"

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

echo
echo "============================================"
echo "  通过 $PASS, 失败 $FAIL"
echo "============================================"
[ "$FAIL" -eq 0 ]
