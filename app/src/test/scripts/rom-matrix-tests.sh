#!/usr/bin/env bash
# 多 ROM / 内核 USB 模型模拟测试台（无需真机、无需模拟器）。
#
# 思路：ISOdroid 与设备之间的全部耦合都发生在三处边界：
#   1. configfs 文件/符号链接读写（/config/usb_gadget/...）
#   2. Android 系统属性命令（getprop / setprop / resetprop）
#   3. sleep 时序与 HAL 状态推进
#
# 本测试台在临时目录里造出可编程的 configfs 假树，并用 PATH 替身拦截上述命令。
# 每个“ROM 模型”定义自己的内核 LUN 目录形态、init 属性触发规则（ramdump / adbd）、
# USB HAL 抢占行为（解绑后自动重建 mtp/adb 链接并重绑 UDC），从而在没有实体机的情况下
# 精确复现不同厂商机型上的并发/状态机交互。
#
# 用法：bash app/src/test/scripts/rom-matrix-tests.sh
set -u

SRC_DIR="$(cd "$(dirname "$0")/../../main/assets/scripts" && pwd)"
WORK="$(mktemp -d)"
PASS=0
FAIL=0

cleanup() { rm -rf "$WORK"; rm -f "$PWD/UDC"; }
trap cleanup EXIT

ROOT_SUBST() {
    sed -e "s#/sys/class/udc#$FAKE_ROOT/class/udc#g" \
        -e "s#/data/local/tmp#$FAKE_ROOT/tmp#g" \
        -e "s#/sys/kernel/config#$FAKE_ROOT#g" \
        -e "s#/config/#$FAKE_ROOT/#g" \
        -e "s#/config\$#$FAKE_ROOT#g"
}

mk_script() {
    local name="$1" out="$2"
    { ROOT_SUBST < "$SRC_DIR/gadget_common.sh"; ROOT_SUBST < "$SRC_DIR/$name"; } > "$out"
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

# 模拟内核 configfs 链接创建规则：已 bound 时拒绝建链接 (EINVAL)。
setup_shims() {
    mkdir -p "$WORK/bin"
    cat > "$WORK/bin/getprop" <<'SHIM'
#!/usr/bin/env bash
if [ -z "${1:-}" ]; then
    if [ -f "$FAKE_ROOT/props" ]; then cat "$FAKE_ROOT/props"; fi
    exit 0
fi
K="$1"
if [ -f "$FAKE_ROOT/prop_$K" ]; then cat "$FAKE_ROOT/prop_$K"; fi
SHIM

    cat > "$WORK/bin/resetprop" <<'SHIM'
#!/usr/bin/env bash
printf '%s' "$2" > "$FAKE_ROOT/prop_$1"
SHIM

    cat > "$WORK/bin/setprop" <<'SHIM'
#!/usr/bin/env bash
printf 'setprop:%s=%s\n' "$1" "$2" >> "$FAKE_ROOT/setprop.log"
# HAL V2 模型（sys.usb.configfs=2）：vendor 组合由厂商 USB HAL 消费并重建物理拓扑，
# 写属性本身不碰 configfs（与 Legacy 的 init.usb.configfs.rc 规则相反）。
if [ "$1" = "vendor.usb.config" ] &&
   [ "$(cat "$FAKE_ROOT/prop_sys.usb.configfs" 2>/dev/null | tr -d '\r\n')" = "2" ]; then
    printf '%s' "$2" > "$FAKE_ROOT/prop_vendor.usb.config"
    "$FAKE_ROOT/sim_hal_compose.sh" "$2"
    exit 0
fi
if [ "$1" != "sys.usb.config" ]; then exit 0; fi
printf '%s' "$2" > "$FAKE_ROOT/prop_sys.usb.config"
# init.usb.configfs.rc triggers:
case "$2" in
    none)
        echo "0" > "$FAKE_ROOT/adbd_running"
        echo "" > "$FAKE_ROOT/usb_gadget/g1/UDC"
        ;;
    adb|mtp|mtp,adb)
        if [ "$2" = "adb" ] || [ -f "$FAKE_ROOT/prop_sys.usb.ffs.ready" ]; then
            [ "$2" != "adb" ] || touch "$FAKE_ROOT/prop_sys.usb.ffs.ready" 2>/dev/null || true
        fi
        # System property change starts adbd for configs containing adb.
        case "$2" in *adb*) echo 1 > "$FAKE_ROOT/adbd_running" ;; esac
        # HAL / init recomposes links for this sys.usb.config:
        "$FAKE_ROOT/sim_config_links.sh" "$2"
        ;;
esac
exit 0
SHIM

# sleep shim: advances simulated HAL timer (60ms HAL reaction per elapsed time unit)
# and models UDC state transitions for fake trees.
    cat > "$WORK/bin/sleep" <<'SHIM'
#!/usr/bin/env bash
"$FAKE_ROOT/sim_hal_tick.sh"
G="$FAKE_ROOT/usb_gadget/g1"
UDC=$(cat "$G/UDC" 2>/dev/null | tr -d '[:space:]')
HAS_MS=0
for l in "$G/configs/b.1"/*; do
    [ -L "$l" ] && case "$(basename "$(readlink "$l")")" in *mass_storage*) HAS_MS=1 ;; esac
done
if [ -n "$UDC" ] && [ "$HAS_MS" = "1" ]; then
    printf 'configured' > "$FAKE_ROOT/class/udc/a600000.dwc3/state"
else
    printf 'not attached' > "$FAKE_ROOT/class/udc/a600000.dwc3/state"
fi
exit 0
SHIM

    cat > "$WORK/bin/setsid" <<'SHIM'
#!/usr/bin/env bash
exec "$@"
SHIM

    cat > "$WORK/bin/svc" <<'SHIM'
#!/usr/bin/env bash
# Simulate official UsbDeviceManager.setEnabledFunctions for legacy (configfs=1) models:
# it tears down current symlinks and composes links for the requested mode, then binds UDC.
[ "$1" = "usb" ] || exit 0
G="$FAKE_ROOT/usb_gadget/g1"
CFG="$G/configs/b.1"
# HAL V2（sys.usb.configfs=2）设备上 init 规则不拥有拓扑：Framework 请求只是转给厂商
# USB HAL，链接/VID-PID/UDC 由 sim_hal_compose.sh 按 vendor.usb.config 重建。
# 本矩阵的 HAL 对照模型走 vendor.usb.config 主动请求路径，不依赖这条分支。
if [ "$(cat "$FAKE_ROOT/prop_sys.usb.configfs" 2>/dev/null | tr -d '\r\n')" = "2" ]; then
    printf 'svc:usb:setFunctions:%s\n' "${3:-}" >> "$FAKE_ROOT/svc.log"
    exit 0
fi
# Official HAL tears down UDC binding before recomposing symlinks (ln shim rejects symlink while UDC non-empty).
: > "$G/UDC"
for l in "$CFG"/*; do [ -L "$l" ] && rm -f "$l"; done
MODE="${3:-charging}"
case "$MODE" in
    mtp)
        printf 'mtp,adb' > "$FAKE_ROOT/prop_sys.usb.config"
        printf 'mtp,adb' > "$FAKE_ROOT/prop_sys.usb.state"
        printf '1' > "$FAKE_ROOT/prop_sys.usb.ffs.ready"
        printf '1' > "$FAKE_ROOT/adbd_running"
        printf '0x2717' > "$G/idVendor"
        printf '0xff48' > "$G/idProduct"
        ;;
    ptp)
        printf 'ptp,adb' > "$FAKE_ROOT/prop_sys.usb.config"
        printf 'ptp,adb' > "$FAKE_ROOT/prop_sys.usb.state"
        printf '1' > "$FAKE_ROOT/adbd_running"
        printf '0x2717' > "$G/idVendor"
        printf '0xff18' > "$G/idProduct"
        ;;
    *)
        printf 'adb' > "$FAKE_ROOT/prop_sys.usb.config"
        printf 'adb' > "$FAKE_ROOT/prop_sys.usb.state"
        ;;
esac
"$FAKE_ROOT/sim_config_links.sh" "$(cat "$FAKE_ROOT/prop_sys.usb.config")"
printf 'configured' > "$FAKE_ROOT/class/udc/a600000.dwc3/state"
exit 0
SHIM

    chmod +x "$WORK/bin/"*
}

# Simulate configfs "cannot symlink while bound" via wrapper around ln.
setup_ln_shim() {
    REAL_LN=$(command -v ln)
    printf '%s' "$REAL_LN" > "$WORK/real_ln"
    # 只有 HAL V2 模型需要「HAL 直接调用真 ln」的绝对路径；Legacy 模型保持原样不落文件。
    if [ "$(cat "$FAKE_ROOT/prop_sys.usb.configfs" 2>/dev/null | tr -d '\r\n')" = "2" ]; then
        printf '%s' "$REAL_LN" > "$FAKE_ROOT/real_ln"
    fi
    cat > "$WORK/bin/ln" <<SHIM
#!/usr/bin/env bash
# HAL V2 模型才记录脚本自身的 ln 调用（用于证明脚本没有手工重链）；Legacy 模型行为不变。
if [ "\$(cat "\$FAKE_ROOT/prop_sys.usb.configfs" 2>/dev/null | tr -d '\\r\\n')" = "2" ]; then
    printf 'ln:%s\n' "\$*" >> "\$FAKE_ROOT/ln.log"
fi
UDC=\$(cat "\$FAKE_ROOT/usb_gadget/g1/UDC" 2>/dev/null | tr -d '[:space:]')
if [ -n "\$UDC" ]; then
    for a in "\$@"; do
        case "\$a" in
            */configs/*)
                echo "ln: Invalid argument" >&2
                exit 1 ;;
        esac
    done
fi
exec "$REAL_LN" "\$@"
SHIM
    chmod +x "$WORK/bin/ln"
}

# Create a fake ROM model:
# $1 root dir
# $2 model name: mi10u_legacy | legacy_aosp_unfought | bare_lun_kernel | no_hal_service
#                | hal_v2_charging
setup_rom_model() {
    local root="$1" model="$2"
    rm -rf "$root"
    mkdir -p "$root/tmp" \
             "$root/usb_gadget/g1/functions/mass_storage.0/lun.0" \
             "$root/usb_gadget/g1/functions/ffs.adb" \
             "$root/usb_gadget/g1/functions/mtp.gs0" \
             "$root/usb_gadget/g1/configs/b.1/strings/0x409" \
             "$root/class/udc/a600000.dwc3"
    printf 'not attached' > "$root/class/udc/a600000.dwc3/state"
    : > "$root/usb_gadget/g1/UDC"
    : > "$root/usb_gadget/g1/functions/mass_storage.0/lun.0/file"
    printf '0' > "$root/usb_gadget/g1/functions/mass_storage.0/lun.0/ro"
    printf '0' > "$root/usb_gadget/g1/functions/mass_storage.0/lun.0/cdrom"
    printf '0x2717' > "$root/usb_gadget/g1/idVendor"
    printf '0xff48' > "$root/usb_gadget/g1/idProduct"
    printf '1' > "$root/prop_sys.usb.ffs.ready"
    # 本矩阵四个模型全部验证 Legacy 机制（sys.usb.configfs=1），不计入 HAL 验收。
    printf '1' > "$root/prop_sys.usb.configfs"
    printf 'adb' > "$root/prop_sys.usb.config"
    printf 'adb' > "$root/prop_sys.usb.state"
    printf '1' > "$root/adbd_running"
    : > "$root/setprop.log"

    export FAKE_ROOT="$root"

    # Shared script: init rules that create links for a given sys.usb.config.
    cat > "$root/sim_config_links.sh" <<'SIM'
#!/usr/bin/env bash
G="$FAKE_ROOT/usb_gadget/g1"
CFG="$G/configs/b.1"
CFG_NAME="$1"
# mass_storage,adb rule removes f1..f9 itself; mtp,adb rule only adds symlinks (does not rm existing ones).
case "$CFG_NAME" in
    mass_storage,adb) for l in "$CFG"/*; do [ -L "$l" ] && rm -f "$l"; done ;;
esac
case "$CFG_NAME" in
    mtp)
        if [ "$(cat "$FAKE_ROOT/prop_ro.boot.ramdump" 2>/dev/null)" = "enable" ]; then
            echo "/dev/block/bootdevice/by-name/ramdump" > "$G/functions/mass_storage.0/lun.0/file"
            ln -s "$G/functions/mtp.gs0" "$CFG/f1" 2>/dev/null
            ln -s "$G/functions/mass_storage.0" "$CFG/f2" 2>/dev/null
        else
            ln -s "$G/functions/mtp.gs0" "$CFG/f1" 2>/dev/null
        fi
        ;;
    mtp,adb)
        if [ "$(cat "$FAKE_ROOT/prop_ro.boot.ramdump" 2>/dev/null)" = "enable" ]; then
            echo "/dev/block/bootdevice/by-name/ramdump" > "$G/functions/mass_storage.0/lun.0/file"
            ln -s "$G/functions/mtp.gs0" "$CFG/f1" 2>/dev/null
            ln -s "$G/functions/mass_storage.0" "$CFG/f2" 2>/dev/null
            ln -s "$G/functions/ffs.adb" "$CFG/f3" 2>/dev/null
        else
            ln -s "$G/functions/mtp.gs0" "$CFG/f1" 2>/dev/null
            ln -s "$G/functions/ffs.adb" "$CFG/f2" 2>/dev/null
        fi
        ;;
    mass_storage,adb)
        printf '0x05C6' > "$G/idVendor"
        printf '0x9015' > "$G/idProduct"
        ln -s "$G/functions/ffs.adb" "$CFG/f1" 2>/dev/null
        ln -s "$G/functions/mass_storage.0" "$CFG/f2" 2>/dev/null
        ;;
    adb)
        ln -s "$G/functions/ffs.adb" "$CFG/f1" 2>/dev/null
        ;;
esac
echo "${UDC_SIM:-a600000.dwc3}" > "$G/UDC"
SIM

    # HAL timer tick: if HAL is running and UDC is empty, HAL rebinds mtp,adb within 60ms.
    cat > "$root/sim_hal_tick.sh" <<'SIM'
#!/usr/bin/env bash
if [ -f "$FAKE_ROOT/hal_running" ] && [ "$(cat "$FAKE_ROOT/hal_running")" = "1" ]; then
    G="$FAKE_ROOT/usb_gadget/g1"
    UDC=$(cat "$G/UDC" 2>/dev/null | tr -d '[:space:]')
    if [ -z "$UDC" ]; then
        "$FAKE_ROOT/sim_config_links.sh" "$(cat "$FAKE_ROOT/prop_sys.usb.config" 2>/dev/null)"
    fi
fi
exit 0
SIM

    chmod +x "$root/sim_config_links.sh" "$root/sim_hal_tick.sh"

    case "$model" in
        mi10u_legacy)
            # Mi 10U: ro.boot.ramdump=enable, vendor.usb-hal-1-2 running, mtp,adb has ramdump LUN0.
            echo "1" > "$root/hal_running"
            printf 'enable' > "$root/prop_ro.boot.ramdump"
            printf 'mtp,adb' > "$root/prop_sys.usb.config"
            printf '[init.svc.vendor.usb-hal-1-2]: [running]\n' > "$root/props"
            sh "$root/sim_config_links.sh" mtp,adb
            ;;
        legacy_aosp_unfought)
            # Legacy 机制下 ramdump 关闭、后台 USB HAL 不主动重建链接（sys.usb.configfs=1，非 HAL V2）。
            echo "1" > "$root/hal_running"
            printf 'disable' > "$root/prop_ro.boot.ramdump"
            printf 'mtp,adb' > "$root/prop_sys.usb.config"
            printf '[init.svc.vendor.usb-hal]: [running]\n' > "$root/props"
            sh "$root/sim_config_links.sh" mtp,adb
            # Disable HAL's aggressive tick on modern model:
            cat > "$root/sim_hal_tick.sh" <<'SIM'
#!/usr/bin/env bash
exit 0
SIM
            ;;
        bare_lun_kernel)
            # Kernel whose LUN 0 directory is named bare `lun` rather than `lun.0`.
            echo "1" > "$root/hal_running"
            printf 'disable' > "$root/prop_ro.boot.ramdump"
            printf '[init.svc.vendor.usb-hal]: [running]\n' > "$root/props"
            rm -rf "$root/usb_gadget/g1/functions/mass_storage.0/lun.0"
            mkdir -p "$root/usb_gadget/g1/functions/mass_storage.0/lun"
            printf '' > "$root/usb_gadget/g1/functions/mass_storage.0/lun/file"
            printf '0' > "$root/usb_gadget/g1/functions/mass_storage.0/lun/ro"
            printf '0' > "$root/usb_gadget/g1/functions/mass_storage.0/lun/cdrom"
            sh "$root/sim_config_links.sh" mtp,adb
            ;;
        no_hal_service)
            # ROM without a running vendor USB HAL background service.
            # 这里刻意不设置 sys.usb.configfs（属性缺失=空串）：usb_hal_mode 对非 "2" 的值
            # 一律回退 Legacy，与显式 configfs=1 的另外三个模型构成两种 Legacy 形态。
            rm -f "$root/prop_sys.usb.configfs"
            echo "0" > "$root/hal_running"
            printf 'disable' > "$root/prop_ro.boot.ramdump"
            printf 'mtp,adb' > "$root/prop_sys.usb.config"
            : > "$root/props"
            sh "$root/sim_config_links.sh" mtp,adb
            cat > "$root/sim_hal_tick.sh" <<'SIM'
#!/usr/bin/env bash
exit 0
SIM
            ;;
        hal_v2_charging)
            # HAL V2 显式对照（sys.usb.configfs=2）：厂商 USB HAL 拥有链接/VID-PID/UDC。
            # 物理基线是「充电 + ADB」：configs/b.1 下只有 f1→functions/ffs.adb，
            # 无 MTP/PTP 链接、无 mass_storage 链接，idProduct 不用 MTP/充电保留值
            # （hal_base_topology_ok 拒绝 ff40/ff48/ff10/ff18 与空值）。
            echo "1" > "$root/hal_running"
            printf 'disable' > "$root/prop_ro.boot.ramdump"
            printf '2' > "$root/prop_sys.usb.configfs"
            printf 'adb' > "$root/prop_sys.usb.config"
            printf 'adb' > "$root/prop_sys.usb.state"
            printf 'adb' > "$root/prop_persist.sys.usb.config"
            : > "$root/prop_vendor.usb.config"
            : > "$root/prop_persist.vendor.usb.config"
            printf '[init.svc.vendor.usb-hal-2-0]: [running]\n' > "$root/props"
            printf '0x2717' > "$root/usb_gadget/g1/idVendor"
            printf '0x4e11' > "$root/usb_gadget/g1/idProduct"
            printf '0x2717' > "$root/hal_orig_idVendor"
            printf '0x4e11' > "$root/hal_orig_idProduct"
            ln -s "$root/usb_gadget/g1/functions/ffs.adb" "$root/usb_gadget/g1/configs/b.1/f1"
            printf 'a600000.dwc3' > "$root/usb_gadget/g1/UDC"
            printf 'configured' > "$root/class/udc/a600000.dwc3/state"
            : > "$root/hal_compose.log"
            : > "$root/ln.log"
            # 厂商 USB HAL 的组合执行：属性请求 → 解绑 UDC → 按 vendor.usb.config 重建
            # 链接与 VID/PID → 重新绑定。整个拓扑切换由 HAL 完成，脚本不碰 configfs。
            cat > "$root/sim_hal_compose.sh" <<'SIM'
#!/usr/bin/env bash
G="$FAKE_ROOT/usb_gadget/g1"
CFG="$G/configs/b.1"
LN=$(cat "$FAKE_ROOT/real_ln" 2>/dev/null)
VC="${1:-$(cat "$FAKE_ROOT/prop_vendor.usb.config" 2>/dev/null | tr -d '\r\n')}"
printf 'hal_compose vendor=%s\n' "$VC" >> "$FAKE_ROOT/hal_compose.log"
: > "$G/UDC"
for l in "$CFG"/*; do [ -L "$l" ] && rm -f "$l"; done
case "$VC" in
    mass_storage)
        printf '0x05C6' > "$G/idVendor"
        printf '0x9015' > "$G/idProduct"
        "$LN" -sf "$G/functions/ffs.adb" "$CFG/f1"
        "$LN" -sf "$G/functions/mass_storage.0" "$CFG/f2"
        ;;
    *)
        # 清空/回到基础值：撤回覆盖，恢复原厂充电基线身份与纯 ADB 拓扑。
        printf '%s' "$(cat "$FAKE_ROOT/hal_orig_idVendor")" > "$G/idVendor"
        printf '%s' "$(cat "$FAKE_ROOT/hal_orig_idProduct")" > "$G/idProduct"
        "$LN" -sf "$G/functions/ffs.adb" "$CFG/f1"
        ;;
esac
printf 'a600000.dwc3' > "$G/UDC"
printf 'configured' > "$FAKE_ROOT/class/udc/a600000.dwc3/state"
SIM
            # HAL tick：只在 UDC 被外部清空时按当前 vendor 组合重新发布（HAL 抢占/重连）。
            cat > "$root/sim_hal_tick.sh" <<'SIM'
#!/usr/bin/env bash
G="$FAKE_ROOT/usb_gadget/g1"
[ "$(cat "$FAKE_ROOT/hal_running" 2>/dev/null)" = "1" ] || exit 0
[ -n "$(cat "$G/UDC" 2>/dev/null | tr -d '[:space:]')" ] && exit 0
"$FAKE_ROOT/sim_hal_compose.sh" "$(cat "$FAKE_ROOT/prop_vendor.usb.config" 2>/dev/null | tr -d '\r\n')"
exit 0
SIM
            chmod +x "$root/sim_hal_compose.sh" "$root/sim_hal_tick.sh"
            ;;
    esac

    setup_shims
    setup_ln_shim
    mkdir -p "$root/media"
    : > "$root/media/a.iso"
    : > "$root/media/b.img"
}

# A2 只读快照协议（23 + 5N 行、单行 Success 收尾、无 EXT/EndEXT）的命名字段 helper。
# 旧 state_field_before_success（按「第一个 Success」往前数尾部 7 行）已废：新协议里 Success
# 就是最后一行，没有主协议尾，halManaged 也不再是一行，而由 dev[2] sys.usb.configfs == "2" 推导。
#
# dev_field <快照> <1..11>：设备块第 k 行（k=1 即 dev[0]）。
#   设备块起始行 = STATE行 + 4 + 5*lunCount + 1，故第 k 个字段 = STATE行 + 4 + 5*lunCount + k。
#   1=vendorUsbConfig 2=persistVendorUsbConfig 3=sysUsbConfigfs 4=sysUsbConfig
#   5=adbShape 6=mtpLinkCount 7=mtpLinkForm 8=ptpLinkPresent
#   9=otherFunctionPresent 10=vidPid 11=persistSysUsbConfig
dev_field() {
    local SLINE LC
    SLINE=$(printf '%s\n' "$1" | grep -n '^STATE$' | tail -n1 | cut -d: -f1)
    [ -z "$SLINE" ] && SLINE=1
    LC=$(printf '%s\n' "$1" | sed -n "$((SLINE + 4))p")
    case "$LC" in ''|*[!0-9]*) LC=0 ;; esac
    printf '%s\n' "$1" | sed -n "$((SLINE + 4 + 5 * LC + $2))p"
}

# fw_field <快照> <1..6>：Framework 块第 k 行（k=1 即 fw[0]）。
# 末尾固定是 fw 6 行 + Success 1 行，末行 Success 行号 ENDL 时 fw[k] = ENDL - 7 + k。
#   1=fwValid 2=fwCurrentFunctions 3=fwCurrentApplied 4=fwUnlockedMode
#   5=fwScreenLocked 6=fwAdbEnabled
fw_field() {
    local ENDL
    ENDL=$(printf '%s\n' "$1" | grep -n '^Success$' | tail -n1 | cut -d: -f1)
    [ -z "$ENDL" ] && { printf '%s\n' "<missing>"; return 0; }
    printf '%s\n' "$1" | sed -n "$((ENDL - 7 + $2))p"
}

# snap_total_lines <快照>：STATE 行到末尾的行数，成功协议应为 23 + 5*lunCount。
snap_total_lines() {
    printf '%s\n' "$1" | awk '/^STATE$/ && !s { s = NR } END { if (s) print NR - s + 1; else print 0 }'
}

# 统计文件里匹配的行数；文件不存在时按 0 计。
count_lines() {
    if [ ! -f "$1" ]; then echo 0; return 0; fi
    grep -c -- "$2" "$1" 2>/dev/null || true
}

TUPLE() { printf '%s\t%s\t%s\t%s' "$1" "$2" "$3" "$4"; }

run_cycle() {
    local model="$1" extra_lun="${2:-}"
    if [ -n "${ONLY_MODEL:-}" ] && [ "$model" != "$ONLY_MODEL" ]; then return 0; fi
    setup_rom_model "$WORK/$model" "$model"
    local R="$WORK/$model"
    export FAKE_ROOT="$R"

    # Initial read snapshot
    mk_script read_gadget_state.sh "$WORK/$model-read.sh"
    local INIT_SNAP
    INIT_SNAP=$(PATH="$WORK/bin:$PATH" sh "$WORK/$model-read.sh")
    check "[$model] 初始状态可读且非共享中" "Success" "$(printf '%s\n' "$INIT_SNAP" | tail -n1)"
    # Legacy 身份坐标：read_gadget_state.sh 只在 sys.usb.configfs=2 时报 halManaged=1；
    # A2 协议里 halManaged 不再单独成行，改由 dev[2] sysUsbConfigfs == "2" 推导，
    # 所以这里直接断言 dev[2] 的原值（显式 configfs=1 或属性缺失的空串）。
    local LEGACY_CFGFS="1"
    if [ "$model" = "no_hal_service" ]; then LEGACY_CFGFS=""; fi
    check "[$model] 初始快照属于 Legacy（dev[2] sys.usb.configfs 非 2）" "$LEGACY_CFGFS" \
        "$(dev_field "$INIT_SNAP" 3)"
    check "[$model] 初始快照协议行数为 23+5N=28" "28" "$(snap_total_lines "$INIT_SNAP")"
    if [ "$model" = "no_hal_service" ]; then
        check "[$model] sys.usb.configfs 未设置（空串同样回退 Legacy）" "" \
            "$(cat "$R/prop_sys.usb.configfs" 2>/dev/null)"
    fi

    # Turn ON (pass arguments via explicit argv so tab separators inside tuples are preserved)
    mk_script turn_on_gadget.sh "$WORK/$model-on.sh"
    local ON_OUT
    if [ -n "$extra_lun" ]; then
        ON_OUT=$(PATH="$WORK/bin:$PATH" sh "$WORK/$model-on.sh" 2 mfr prod ser 2 \
            "$(TUPLE "$R/media/a.iso" a.iso 1 1)" "$(TUPLE "$R/media/b.img" b.img 0 0)")
    else
        ON_OUT=$(PATH="$WORK/bin:$PATH" sh "$WORK/$model-on.sh" 1 mfr prod ser 1 \
            "$(TUPLE "$R/media/a.iso" a.iso 1 1)")
    fi
    if [ -n "${DEBUG_MODEL:-}" ]; then
        printf '%s\n' "$ON_OUT"
    fi
    check "[$model] 开启共享成功" "Success" "$(printf '%s\n' "$ON_OUT" | tail -n1)"

    # Snapshot during sharing: must report our media, ro=1 cdrom=1 on LUN0, managed link present.
    local SNAP
    SNAP=$(PATH="$WORK/bin:$PATH" sh "$WORK/$model-read.sh")
    check "[$model] 共享时受管链接存在" "1" "$(printf '%s\n' "$SNAP" | sed -n '3p')"
    check "[$model] LUN0 装载的是所选镜像而非 ramdump" "$R/media/a.iso" "$(printf '%s\n' "$SNAP" | sed -n '8p')"
    check "[$model] 共享时使用专用 PID 0x9015 避免主机 MTP 缓存" "0x9015" "$(cat "$R/usb_gadget/g1/idProduct")"
    check "[$model] 开启后 adbd 仍在运行" "1" "$(cat "$R/adbd_running")"
    check "[$model] 开启过程未把 sys.usb.config 设为 none" "0" "$(grep -c 'setprop:sys.usb.config=none' "$R/setprop.log" || true)"

    # Eject LUN0 and turn OFF
    mk_script eject_item.sh "$WORK/$model-eject.sh"
    mk_script turn_off_gadget.sh "$WORK/$model-off.sh"
    PATH="$WORK/bin:$PATH" sh "$WORK/$model-eject.sh" 0 >/dev/null
    if [ -n "$extra_lun" ]; then
        PATH="$WORK/bin:$PATH" sh "$WORK/$model-eject.sh" 1 >/dev/null
    fi
    local OFF_OUT
    OFF_OUT=$(PATH="$WORK/bin:$PATH" sh "$WORK/$model-off.sh")
    check "[$model] 关闭共享返回 Success" "Success" "$(printf '%s\n' "$OFF_OUT" | tail -n1)"

    # Final snapshot after off: no media anywhere, no managed link, no ramdump re-injected.
    SNAP=$(PATH="$WORK/bin:$PATH" sh "$WORK/$model-read.sh")
    check "[$model] 关闭后受管链接已消失" "0" "$(printf '%s\n' "$SNAP" | sed -n '3p')"
    check "[$model] 关闭后 LUN0 无残留介质（含 ramdump）" "" "$(printf '%s\n' "$SNAP" | sed -n '8p')"
    check "[$model] 关闭后 adbd 仍在运行" "1" "$(cat "$R/adbd_running")"
    check "[$model] 关闭恢复原厂 idVendor" "0x2717" "$(cat "$R/usb_gadget/g1/idVendor")"
    check "[$model] 关闭恢复原 idProduct" "0xff48" "$(cat "$R/usb_gadget/g1/idProduct")"
}

# HAL V2 对照（sys.usb.configfs=2）单独一条验收：与 Legacy 的 f1=adb/f2=mass_storage
# 手工重链路径不同，这里只有 vendor.usb.config 请求，拓扑/VID-PID/UDC 全部由厂商 HAL 重建。
run_hal_cycle() {
    local model="hal_v2_charging"
    if [ -n "${ONLY_MODEL:-}" ] && [ "$model" != "$ONLY_MODEL" ]; then return 0; fi
    setup_rom_model "$WORK/$model" "$model"
    local R="$WORK/$model"
    export FAKE_ROOT="$R"

    # ---- 初始：HAL 管理的「充电 + ADB」基线 ----
    mk_script read_gadget_state.sh "$WORK/$model-read.sh"
    local INIT_SNAP
    INIT_SNAP=$(PATH="$WORK/bin:$PATH" sh "$WORK/$model-read.sh")
    check "[$model] 初始状态可读且非共享中" "Success" "$(printf '%s\n' "$INIT_SNAP" | tail -n1)"
    check "[$model] 初始快照属于 HAL 管理（dev[2] sys.usb.configfs=2）" "2" \
        "$(dev_field "$INIT_SNAP" 3)"
    check "[$model] 初始拓扑为充电+ADB 基线（adbShape=FFS,mtpLinkCount=0,mtpLinkForm=NONE,ptp=0,other=0）" "FFS:0:NONE:0:0" \
        "$(dev_field "$INIT_SNAP" 5):$(dev_field "$INIT_SNAP" 6):$(dev_field "$INIT_SNAP" 7):$(dev_field "$INIT_SNAP" 8):$(dev_field "$INIT_SNAP" 9)"
    check "[$model] 初始快照协议行数为 23+5N=28" "28" "$(snap_total_lines "$INIT_SNAP")"
    check "[$model] 初始 vendor.usb.config 无覆盖" "" "$(cat "$R/prop_vendor.usb.config")"
    check "[$model] 初始 idProduct 不是 MTP/充电保留值" "0x2717:0x4e11" \
        "$(cat "$R/usb_gadget/g1/idVendor"):$(cat "$R/usb_gadget/g1/idProduct")"

    # ---- 开启：只发 vendor.usb.config=mass_storage 请求，HAL 自行重组 ----
    mk_script turn_on_gadget.sh "$WORK/$model-on.sh"
    local ON_OUT
    ON_OUT=$(PATH="$WORK/bin:$PATH" sh "$WORK/$model-on.sh" 1 mfr prod ser 1 \
        "$(TUPLE "$R/media/a.iso" a.iso 1 1)")
    if [ -n "${DEBUG_MODEL:-}" ]; then printf '%s\n' "$ON_OUT"; fi
    check "[$model] 开启共享成功（HAL V2 主动请求路径）" "Success" "$(printf '%s\n' "$ON_OUT" | tail -n1)"
    check "[$model] 主动请求：setprop vendor.usb.config=mass_storage" "1" \
        "$(count_lines "$R/setprop.log" '^setprop:vendor\.usb\.config=mass_storage$')"
    check "[$model] 未触发 Legacy 的 setprop:sys.usb.config（none/mtp 对齐）" "0" \
        "$(count_lines "$R/setprop.log" '^setprop:sys\.usb\.config=')"
    check "[$model] 脚本自身未重链（configs/* 未经 ln shim）" "0" \
        "$(count_lines "$R/ln.log" '/configs/')"
    check "[$model] 拓扑由厂商 HAL 重建（hal_compose vendor=mass_storage）" "1" \
        "$(count_lines "$R/hal_compose.log" '^hal_compose vendor=mass_storage$')"
    check "[$model] 未走 Legacy svc setFunctions 路径" "0" \
        "$(count_lines "$R/svc.log" '^svc:usb:setFunctions')"

    local SNAP
    SNAP=$(PATH="$WORK/bin:$PATH" sh "$WORK/$model-read.sh")
    check "[$model] 开启后 vendor.usb.config 保持 mass_storage 覆盖" "mass_storage" \
        "$(cat "$R/prop_vendor.usb.config")"
    check "[$model] 共享时受管链接存在" "1" "$(printf '%s\n' "$SNAP" | sed -n '3p')"
    check "[$model] 共享时共享快照仍报 HAL 管理（dev[2] sys.usb.configfs=2）" "2" \
        "$(dev_field "$SNAP" 3)"
    check "[$model] 共享时设备块如实报 adbShape=FFS" "FFS" "$(dev_field "$SNAP" 5)"
    check "[$model] LUN0 装载的是所选镜像" "$R/media/a.iso" "$(printf '%s\n' "$SNAP" | sed -n '8p')"
    check "[$model] 共享时使用 HAL 组合 PID 0x9015" "0x9015" "$(cat "$R/usb_gadget/g1/idProduct")"
    check "[$model] 共享时 idVendor 为共享组合 0x05C6" "0x05C6" "$(cat "$R/usb_gadget/g1/idVendor")"
    check "[$model] 共享时 UDC 由 HAL 绑定" "a600000.dwc3" "$(cat "$R/usb_gadget/g1/UDC")"
    check "[$model] 开启后 adbd 仍在运行" "1" "$(cat "$R/adbd_running")"
    check "[$model] 共享时只有 adb+mass_storage 两种链接（otherFunctionPresent=0）" "0" \
        "$(dev_field "$SNAP" 9)"

    # ---- 弹出 + 关闭：撤回覆盖，HAL 把物理拓扑还原到充电+ADB 基线 ----
    mk_script eject_item.sh "$WORK/$model-eject.sh"
    mk_script turn_off_gadget.sh "$WORK/$model-off.sh"
    PATH="$WORK/bin:$PATH" sh "$WORK/$model-eject.sh" 0 >/dev/null
    local OFF_OUT
    OFF_OUT=$(PATH="$WORK/bin:$PATH" sh "$WORK/$model-off.sh")
    if [ -n "${DEBUG_MODEL:-}" ]; then printf '%s\n' "$OFF_OUT"; fi
    check "[$model] 关闭共享返回 Success" "Success" "$(printf '%s\n' "$OFF_OUT" | tail -n1)"
    check "[$model] 关闭主动请求清空 vendor.usb.config 覆盖" "1" \
        "$(count_lines "$R/setprop.log" '^setprop:vendor\.usb\.config=$')"
    check "[$model] 关闭后 vendor.usb.config 回到空串" "" "$(cat "$R/prop_vendor.usb.config")"

    SNAP=$(PATH="$WORK/bin:$PATH" sh "$WORK/$model-read.sh")
    check "[$model] 关闭后 halManaged 仍为 1（dev[2] sys.usb.configfs=2，设备本体仍在 HAL 管理）" "2" \
        "$(dev_field "$SNAP" 3)"
    check "[$model] 关闭后受管链接已消失" "0" "$(printf '%s\n' "$SNAP" | sed -n '3p')"
    check "[$model] 关闭后无 MTP/PTP 形态（mtpLinkCount=0,mtpLinkForm=NONE,ptp=0）" "0|NONE|0" \
        "$(dev_field "$SNAP" 6)|$(dev_field "$SNAP" 7)|$(dev_field "$SNAP" 8)"
    check "[$model] 关闭后 LUN0 无残留介质（含 ramdump）" "" "$(printf '%s\n' "$SNAP" | sed -n '8p')"
    check "[$model] 关闭恢复充电基线 idProduct 0x4e11" "0x4e11" \
        "$(cat "$R/usb_gadget/g1/idProduct")"
    check "[$model] 关闭恢复原厂 idVendor 0x2717" "0x2717" \
        "$(cat "$R/usb_gadget/g1/idVendor")"
    check "[$model] 关闭后 adb 链接仍在（adbShape=FFS，充电+ADB 基线，不停在 mtp.gs0）" "FFS" \
        "$(dev_field "$SNAP" 5)"
    check "[$model] 关闭后无 MTP/PTP 链接（mtpLinkForm=NONE）" "NONE" \
        "$(dev_field "$SNAP" 7)"
    check "[$model] 关闭后 UDC 由 HAL 重新绑定" "a600000.dwc3" "$(cat "$R/usb_gadget/g1/UDC")"
    check "[$model] 关闭后 adbd 仍在运行" "1" "$(cat "$R/adbd_running")"
}

echo "=== 机型 1：Mi 10U（HyperOS 旧内核，ro.boot.ramdump=enable，HAL 60ms 抢占） ==="
run_cycle mi10u_legacy

echo
echo "=== 机型 2：Legacy 非抢占配置（configfs=1，ramdump 关闭，HAL 不重建链接） ==="
run_cycle legacy_aosp_unfought

echo
echo "=== 机型 3：裸 lun/ 目录内核（LUN0 目录名不是 lun.0） ==="
run_cycle bare_lun_kernel

echo
echo "=== 机型 4：无可识别 vendor USB HAL 服务的 ROM ==="
run_cycle no_hal_service

echo
echo "=== 多 LUN 场景：2 个镜像跨机型装载与关闭 ==="
run_cycle mi10u_legacy multi
run_cycle bare_lun_kernel multi

echo
echo "=== 机型 5：HAL V2 充电基线对照（sys.usb.configfs=2，vendor HAL 组合 mass_storage） ==="
run_hal_cycle

echo
echo "============================================"
echo "  ROM 矩阵模型：通过 $PASS, 失败 $FAIL"
echo "============================================"
[ "$FAIL" -eq 0 ]
