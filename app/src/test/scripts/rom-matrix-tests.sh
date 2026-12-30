#!/usr/bin/env bash
# 多 ROM / 内核 USB 模型模拟测试台（无需真机、无需模拟器）。
#
# 思路：ISOdroid 与设备之间的全部耦合都发生在三处边界：
#   1. configfs 文件/符号链接读写（/config/usb_gadget/...）
#   2. Android 系统属性命令（getprop / setprop / resetprop）
#   3. init 服务控制命令（stop / start）与 sleep 时序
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

    cat > "$WORK/bin/stop" <<'SHIM'
#!/usr/bin/env bash
echo "stop:$1" >> "$FAKE_ROOT/hal_ops.log"
if [ "$1" = "adbd" ]; then
    echo 0 > "$FAKE_ROOT/adbd_running"
    exit 0
fi
# Stop vendor USB HAL -> mark not running.
case "$1" in
    *usb-hal*|*usb@*) echo 0 > "$FAKE_ROOT/hal_running" ;;
esac
exit 0
SHIM

    cat > "$WORK/bin/start" <<'SHIM'
#!/usr/bin/env bash
echo "start:$1" >> "$FAKE_ROOT/hal_ops.log"
if [ "$1" = "adbd" ]; then
    echo 1 > "$FAKE_ROOT/adbd_running"
    exit 0
fi
case "$1" in
    *usb-hal*|*usb@*)
        echo 1 > "$FAKE_ROOT/hal_running"
        # On HAL start, HAL binds UDC for the current sys.usb.config (via init rules).
        "$FAKE_ROOT/sim_hal_bind.sh"
        ;;
esac
exit 0
SHIM

    cat > "$WORK/bin/setprop" <<'SHIM'
#!/usr/bin/env bash
printf 'setprop:%s=%s\n' "$1" "$2" >> "$FAKE_ROOT/setprop.log"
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

    chmod +x "$WORK/bin/"*
}

# Simulate configfs "cannot symlink while bound" via wrapper around ln.
setup_ln_shim() {
    REAL_LN=$(command -v ln)
    cat > "$WORK/bin/ln" <<SHIM
#!/usr/bin/env bash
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
# $2 model name: mi10u_legacy | aosp_modern | bare_lun_kernel | no_hal_service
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
    printf 'adb' > "$root/prop_sys.usb.config"
    printf 'adb' > "$root/prop_sys.usb.state"
    printf '1' > "$root/adbd_running"
    : > "$root/setprop.log"
    : > "$root/hal_ops.log"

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

    cat > "$root/sim_hal_bind.sh" <<'SIM'
#!/usr/bin/env bash
G="$FAKE_ROOT/usb_gadget/g1"
if [ -z "$(cat "$G/UDC" 2>/dev/null | tr -d '[:space:]')" ]; then
    CFG=$(cat "$FAKE_ROOT/prop_sys.usb.config" 2>/dev/null)
    # Only re-add mtp if no mass_storage link exists (HAL sees custom gadget already bound or not).
    HAS_MS=0
    for l in "$G/configs/b.1"/*; do
        [ -L "$l" ] && case "$(readlink -f "$l")" in *mass_storage*) HAS_MS=1 ;; esac
    done
    if [ "$HAS_MS" = "0" ]; then
        ln -s "$G/functions/mtp.gs0" "$G/configs/b.1/f1" 2>/dev/null || true
        ln -s "$G/functions/ffs.adb" "$G/configs/b.1/f2" 2>/dev/null || true
        echo "a600000.dwc3" > "$G/UDC"
    fi
fi
exit 0
SIM

    chmod +x "$root/sim_config_links.sh" "$root/sim_hal_tick.sh" "$root/sim_hal_bind.sh"

    case "$model" in
        mi10u_legacy)
            # Mi 10U: ro.boot.ramdump=enable, vendor.usb-hal-1-2 running, mtp,adb has ramdump LUN0.
            echo "1" > "$root/hal_running"
            printf 'enable' > "$root/prop_ro.boot.ramdump"
            printf 'mtp,adb' > "$root/prop_sys.usb.config"
            printf '[init.svc.vendor.usb-hal-1-2]: [running]\n' > "$root/props"
            sh "$root/sim_config_links.sh" mtp,adb
            ;;
        aosp_modern)
            # Mi 14 / AOSP style: ramdump disabled, HAL does not aggressively fight links.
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
            # ROM without a controllable vendor.usb-hal service (stop is a no-op / unlisted).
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
    esac

    setup_shims
    setup_ln_shim
    mkdir -p "$root/media"
    : > "$root/media/a.iso"
    : > "$root/media/b.img"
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

echo "=== 机型 1：Mi 10U（HyperOS 旧内核，ro.boot.ramdump=enable，HAL 60ms 抢占） ==="
run_cycle mi10u_legacy

echo
echo "=== 机型 2：Mi 14 / AOSP 现代配置（ramdump 关闭，HAL 不抢链接） ==="
run_cycle aosp_modern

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
echo "============================================"
echo "  ROM 矩阵模型：通过 $PASS, 失败 $FAIL"
echo "============================================"
[ "$FAIL" -eq 0 ]
