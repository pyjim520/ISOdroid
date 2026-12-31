#!/system/bin/sh
# 严格只读的 USB 共享快照。
#
# 约束（计划 §5.2）：
# - 不 modprobe、不 mount、不创建/删除 function、不触发 LUN 上限探测。
# - 不调用 gadget_common.sh 的 gadget_locate：那条路径会加载模块并尝试挂载。
# - 受管链接必须真实解析到 mass_storage function，不能凭名字或 f100 猜测。
# - 存在无法区分的多个候选时明确报错，不修改任何候选。
#
# 输出协议（定长多行，路径字段不 trim）：
#   STATE
#   <udcBound 0|1>
#   <managedLinkPresent 0|1>
#   <udcState，允许空行>
#   <lunCount>
#   LUN
#   <lunId>
#   <backingPath，空行表示无介质>
#   <ro 0|1>
#   <cdrom 0|1>
#   ...
#   <vendorUsbConfig，允许空行>
#   <persistVendorUsbConfig，允许空行>
#   <halManaged 0|1>
#   <adbLinkPresent 0|1>
#   <transferLinkPresent 0|1>
#   <vidPid，如 0x18d1:0x4e11，允许空行>
#   <otherFunctionPresent 0|1>
#   Success
#
# 可选 EXT 事实块追加在第一个 Success 之后（共 12 行），最后再以一行 Success 收尾：
# 既保持 STATE 行号与原 7 行尾部紧邻第一个 Success 的位置不变，
# 又让 tail -n1 和 status() 读到的最后一行仍是 Success；新解析器从第一个 Success 之后读 EXT。
#   EXT
#   <mtpLinkCount>
#   <ptpLinkPresent 0|1>
#   <persistSysUsbConfig，允许空行>
#   <fwValid 0|1>
#   <fwCurrentFunctions，允许空行>
#   <fwCurrentApplied 1|0，允许空行>
#   <fwUnlockedMode NONE|NON_ZERO|UNKNOWN>
#   <fwScreenLocked true|false，允许空行>
#   <fwAdbEnabled 1|0，允许空行>
#   EndEXT
# 物理上像临时 MTP 基线时才执行一次限时 dumpsys；dumpsys 失败只令 fwValid=0，
# 绝不影响普通 STATE 快照（充电 / Legacy / 残留清理完全不受 dumpsys 影响）。

# 只在已挂载的位置查找，绝不尝试挂载。
iso_snapshot_root() {
    if [ -d /sys/kernel/config/usb_gadget ]; then
        printf '%s\n' /sys/kernel/config
    elif [ -d /config/usb_gadget ]; then
        printf '%s\n' /config
    else
        printf '%s\n' ""
    fi
}

# 解析链接触发的真实 function 目录；失败时输出空串。
iso_snapshot_link_target() {
    TARGET=$(readlink "$1" 2>/dev/null)
    [ -z "$TARGET" ] && return 1
    case "$TARGET" in
        /*) printf '%s\n' "$TARGET" ;;
        *)  printf '%s\n' "$(dirname "$1")/$TARGET" ;;
    esac
}

ROOT=$(iso_snapshot_root)
if [ -z "$ROOT" ]; then
    echo "Error: ConfigFS usb_gadget not mounted"
    exit 1
fi

# 选择 gadget：优先 g1（Android 的 USB HAL 把 ADB 锚在这里）。
if [ -d "$ROOT/usb_gadget/g1" ]; then
    G_DIR="$ROOT/usb_gadget/g1"
else
    G_DIR=""
    for cand in "$ROOT"/usb_gadget/*; do
        [ -d "$cand" ] || continue
        if [ -n "$G_DIR" ]; then
            echo "Error: Multiple gadgets found and no g1"
            exit 1
        fi
        G_DIR="$cand"
    done
    if [ -z "$G_DIR" ]; then
        echo "Error: No USB gadget found"
        exit 1
    fi
fi

# 在 configs/* 中寻找真实解析到 mass_storage function 的链接。
# 同时存在多个这样的链接属于歧义，直接报错而不是任选一个。
LINK_PATH=""
LINK_FUNC=""
AMBIGUOUS=0
ADB_LINK=0
TRANSFER_LINK=0
OTHER_LINK=0
MTP_LINK_COUNT=0
PTP_LINK=0
for cfg_dir in "$G_DIR"/configs/*; do
    [ -d "$cfg_dir" ] || continue
    for entry in "$cfg_dir"/*; do
        # -L 覆盖悬空链接；-e 会漏掉它们。
        [ -L "$entry" ] || continue
        RESOLVED=$(iso_snapshot_link_target "$entry") || { echo "Error: Could not verify USB state"; exit 1; }
        case "$RESOLVED" in
            */functions/mass_storage*) ;;
            */functions/ffs.adb|*/functions/adb)
                if [ -d "$RESOLVED" ] && [ "$ADB_LINK" -eq 0 ]; then ADB_LINK=1; else OTHER_LINK=1; fi
                continue ;;
            */functions/mtp.gs*|*/functions/ffs.mtp)
                TRANSFER_LINK=1
                if [ -d "$RESOLVED" ]; then MTP_LINK_COUNT=$((MTP_LINK_COUNT + 1)); else OTHER_LINK=1; fi
                continue ;;
            */functions/ptp.gs*|*/functions/ffs.ptp)
                TRANSFER_LINK=1; PTP_LINK=1; continue ;;
            *) OTHER_LINK=1; continue ;;
        esac
        if [ ! -d "$RESOLVED" ]; then
            echo "Error: Managed link points to a missing function"
            exit 1
        fi
        if [ -n "$LINK_PATH" ]; then
            AMBIGUOUS=1
            continue
        fi
        LINK_PATH="$entry"
        LINK_FUNC="$RESOLVED"
    done
done

if [ "$AMBIGUOUS" -eq 1 ]; then
    echo "Error: Ambiguous mass_storage link"
    exit 1
fi

# UDC 绑定与状态。
UDC_FILE="$G_DIR/UDC"
UDC_NAME=$(cat "$UDC_FILE" 2>/dev/null) || { echo "Error: Could not verify USB state"; exit 1; }
# UDC 名不含空格；这里只去行尾 CR/LF，避免误删合法字符。
UDC_NAME=$(printf '%s' "$UDC_NAME" | tr -d '\r\n')
case "$UDC_NAME" in none|"(none)") UDC_NAME="" ;; esac
if [ -n "$UDC_NAME" ]; then
    UDC_BOUND=1
    UDC_STATE=$(cat "/sys/class/udc/$UDC_NAME/state" 2>/dev/null)
    UDC_STATE=$(printf '%s' "$UDC_STATE" | tr -d '\r\n')
else
    UDC_BOUND=0
    UDC_STATE=""
fi

if [ -n "$LINK_PATH" ]; then
    LINK_PRESENT=1
else
    LINK_PRESENT=0
fi

# 独立确定要枚举的 function 目录。
#
# 只靠受管链接会漏报：启动失败或清理不完整时，链接可能不在（configs 下没有指向
# mass_storage 的链接），但 function 仍然持有 backing。此时若报告「无介质」，
# 上层就会放行删除/覆盖一个仍被内核打开的文件。
#
# 因此链接缺失时**仍然**去 functions 下找候选；候选不唯一时明确报错，
# 绝不在无法确定的情况下返回「空闲」。
SCAN_FUNC="$LINK_FUNC"
if [ -z "$SCAN_FUNC" ]; then
    CANDIDATES=""
    for cand in "$G_DIR"/functions/mass_storage.*; do
        [ -d "$cand" ] || continue
        if [ -n "$CANDIDATES" ]; then
            echo "Error: Multiple mass_storage functions found and no managed link"
            exit 1
        fi
        CANDIDATES="$cand"
    done
    SCAN_FUNC="$CANDIDATES"
fi

# 枚举实际存在的 LUN 目录，按编号排序。
# 内核变体里 0 号槽位可能是 "lun" 或 "lun.0"，两者都覆盖。
# 条件用 SCAN_FUNC 而不是 LINK_PRESENT：链接缺失也可能存在占用中的 LUN。
ISO_LUN_DIRS=""
ISO_LUN_IDS=""
if [ -n "$SCAN_FUNC" ]; then
    # 用单独的换行分隔列表，避免空格文件名被拆开。
    NUM=0
    MAX_SCAN=64
    while [ "$NUM" -lt "$MAX_SCAN" ]; do
        if [ "$NUM" -eq 0 ] && [ -d "$SCAN_FUNC/lun" ]; then
            ISO_LUN_DIRS="$ISO_LUN_DIRS$SCAN_FUNC/lun
"
            ISO_LUN_IDS="$ISO_LUN_IDS$NUM
"
        elif [ -d "$SCAN_FUNC/lun.$NUM" ]; then
            ISO_LUN_DIRS="$ISO_LUN_DIRS$SCAN_FUNC/lun.$NUM
"
            ISO_LUN_IDS="$ISO_LUN_IDS$NUM
"
        fi
        NUM=$((NUM + 1))
    done
fi

# 计算实际 LUN 数量（非空行数）。
LUN_COUNT=0
if [ -n "$ISO_LUN_DIRS" ]; then
    LUN_COUNT=$(printf '%s' "$ISO_LUN_DIRS" | grep -c .)
fi

# 只读附加属性：HAL 模式下才读取 vendor / persist 属性。
USB_CFGFS=$(getprop sys.usb.configfs 2>/dev/null) || { echo "Error: Could not verify USB state"; exit 1; }
HAL_MANAGED=0
VENDOR_USB_CFG=""
PERSIST_VENDOR_USB_CFG=""
PERSIST_SYS_USB_CFG=""
if [ "$USB_CFGFS" = "2" ]; then
    HAL_MANAGED=1
    VENDOR_USB_CFG=$(getprop vendor.usb.config 2>/dev/null) || { echo "Error: Could not verify USB state"; exit 1; }
    PERSIST_VENDOR_USB_CFG=$(getprop persist.vendor.usb.config 2>/dev/null) || { echo "Error: Could not verify USB state"; exit 1; }
    PERSIST_SYS_USB_CFG=$(getprop persist.sys.usb.config 2>/dev/null || true)
    PERSIST_SYS_USB_CFG=$(printf '%s' "$PERSIST_SYS_USB_CFG" | tr -d '\r\n')
fi

# 限时 Framework 状态读取：只在物理上像临时 MTP 基线时执行。
FW_VALID=0
FW_CUR=""
FW_APP=""
FW_UNLOCKED="UNKNOWN"
FW_LOCKED=""
FW_ADB=""
if [ "$HAL_MANAGED" = "1" ] && [ "$LINK_PRESENT" = "0" ] && \
   [ "$MTP_LINK_COUNT" -ge 1 ] && [ "$PTP_LINK" = "0" ] && [ "$OTHER_LINK" = "0" ] && \
   [ "$VENDOR_USB_CFG" != "mass_storage" ]; then
    if command -v dumpsys >/dev/null 2>&1; then
        if command -v timeout >/dev/null 2>&1; then
            DUMPSYS_OUT=$(timeout 2 dumpsys usb 2>/dev/null || true)
        else
            DUMPSYS_OUT=$(dumpsys usb 2>/dev/null || true)
        fi
        if [ -n "$DUMPSYS_OUT" ]; then
            PARSED=$(printf '%s\n' "$DUMPSYS_OUT" | awk '
                /^[[:space:]]*handler=\{/ { if (in_h) bad=1; in_h=1; found=1; next }
                in_h && /^[[:space:]]*\}[[:space:]]*$/ { in_h=0; closed=1; next }
                in_h {
                    line=$0
                    sub(/^[[:space:]]*/, "", line)
                    eq=index(line, "=")
                    if (eq == 0) next
                    k=substr(line, 1, eq-1)
                    v=substr(line, eq+1)
                    if (k == "current_functions") { ncf++; cf=v }
                    else if (k == "current_functions_applied") { nap++; app=v }
                    else if (k == "screen_unlocked_functions") { nul++ }
                    else if (k == "screen_locked") { nsl++; sl=v }
                }
                END {
                    if (found && closed && !bad && ncf <= 1 && nap == 1 && nsl == 1 && nul <= 1 &&
                        (app == "true" || app == "false") && (sl == "true" || sl == "false")) {
                        printf "OK\n%s\n%s\n%d\n%s\n", (ncf == 0 ? "CHARGING" : cf), app, (nul == 0 ? 0 : 1), sl
                    } else {
                        printf "BAD\n"
                    }
                }
            ')
            if [ "$(printf '%s\n' "$PARSED" | sed -n '1p')" = "OK" ]; then
                FW_CUR=$(printf '%s\n' "$PARSED" | sed -n '2p')
                APP_RAW=$(printf '%s\n' "$PARSED" | sed -n '3p')
                [ "$APP_RAW" = "true" ] && FW_APP=1 || FW_APP=0
                UL_RAW=$(printf '%s\n' "$PARSED" | sed -n '4p')
                [ "$UL_RAW" = "0" ] && FW_UNLOCKED="NONE" || FW_UNLOCKED="NON_ZERO"
                FW_LOCKED=$(printf '%s\n' "$PARSED" | sed -n '5p')
                if command -v settings >/dev/null 2>&1; then
                    if command -v timeout >/dev/null 2>&1; then
                        FW_ADB=$(timeout 2 settings get global adb_enabled 2>/dev/null | tr -d '\r\n' || true)
                    else
                        FW_ADB=$(settings get global adb_enabled 2>/dev/null | tr -d '\r\n' || true)
                    fi
                fi
                if [ "$FW_ADB" = "0" ] || [ "$FW_ADB" = "1" ]; then
                    FW_VALID=1
                else
                    FW_ADB=""
                fi
            fi
        fi
    fi
fi

echo "STATE"
echo "$UDC_BOUND"
echo "$LINK_PRESENT"
echo "$UDC_STATE"
echo "$LUN_COUNT"

IDX=0
while [ "$IDX" -lt "$LUN_COUNT" ]; do
    LUN_DIR=$(printf '%s' "$ISO_LUN_DIRS" | sed -n "$((IDX + 1))p")
    LUN_ID=$(printf '%s' "$ISO_LUN_IDS" | sed -n "$((IDX + 1))p")

    # 任一属性读取失败都让整个快照失败：无法核验时不能伪造空值，
    # 否则会把「读不到」当成「没有介质」。
    # 必须用 if ! VAR=$(...) 捕获 cat 自身的退出码 —— 仅判断文件存在不够，
    # cat 失败时变量会变成空串，恰好与「LUN 无介质」的合法空值无法区分。
    if [ ! -f "$LUN_DIR/file" ]; then
        echo "Error: Cannot read LUN $LUN_ID file node"
        exit 1
    fi
    if ! BACKING=$(cat "$LUN_DIR/file" 2>/dev/null); then
        echo "Error: Cannot read LUN $LUN_ID file node"
        exit 1
    fi
    BACKING=$(printf '%s' "$BACKING" | tr -d '\r\n')

    if ! RO_RAW=$(cat "$LUN_DIR/ro" 2>/dev/null); then
        echo "Error: Cannot read LUN $LUN_ID ro node"
        exit 1
    fi
    if [ -z "$RO_RAW" ]; then
        echo "Error: Cannot read LUN $LUN_ID ro node"
        exit 1
    fi
    RO_RAW=$(printf '%s' "$RO_RAW" | tr -d '\r\n')
    [ "$RO_RAW" = "0" ] || RO_RAW=1

    if ! CDROM_RAW=$(cat "$LUN_DIR/cdrom" 2>/dev/null); then
        echo "Error: Cannot read LUN $LUN_ID cdrom node"
        exit 1
    fi
    if [ -z "$CDROM_RAW" ]; then
        echo "Error: Cannot read LUN $LUN_ID cdrom node"
        exit 1
    fi
    CDROM_RAW=$(printf '%s' "$CDROM_RAW" | tr -d '\r\n')
    [ "$CDROM_RAW" = "0" ] || CDROM_RAW=1

    echo "LUN"
    echo "$LUN_ID"
    echo "$BACKING"
    echo "$RO_RAW"
    echo "$CDROM_RAW"

    IDX=$((IDX + 1))
done

# 只读附加事实：供界面区分「不支持的系统 USB 模式」与「ISOdroid 留下的恢复异常」。
# 不做任何属性写入、链接修改或拓扑切换。
VID=$(cat "$G_DIR/idVendor" 2>/dev/null)
PID=$(cat "$G_DIR/idProduct" 2>/dev/null)
if [ "$HAL_MANAGED" = 1 ] && [ -z "$PID" ]; then
    echo "Error: Could not verify USB state"
    exit 1
fi

echo "$VENDOR_USB_CFG"
echo "$PERSIST_VENDOR_USB_CFG"
echo "$HAL_MANAGED"
echo "$ADB_LINK"
echo "$TRANSFER_LINK"
echo "$VID:$PID"
echo "$OTHER_LINK"
echo "Success"
echo "EXT"
echo "$MTP_LINK_COUNT"
echo "$PTP_LINK"
echo "$PERSIST_SYS_USB_CFG"
echo "$FW_VALID"
echo "$FW_CUR"
echo "$FW_APP"
echo "$FW_UNLOCKED"
echo "$FW_LOCKED"
echo "$FW_ADB"
echo "EndEXT"
echo "Success"
