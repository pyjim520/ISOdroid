#!/system/bin/sh
# 严格只读的 USB 共享快照。
#
# 约束（计划 §5.2）：
# - 不 modprobe、不 mount、不创建/删除 function、不触发 LUN 上限探测。
# - 不调用 gadget_common.sh 的 gadget_locate：那条路径会加载模块并尝试挂载。
# - 受管链接必须真实解析到 mass_storage function，不能凭名字或 f100 猜测。
# - 存在无法区分的多个候选时明确报错，不修改任何候选。
#
# 输出协议（每行一个字段、UTF-8、路径字段不 trim；无 EXT / EndEXT 块）：
# 成功路径 stdout 只有协议本身，从第 1 行 STATE 到末行 Success 恰好 23 + 5N 行（N = lunCount），
# 末尾一个 LF，Success 恒为最后一行。读取失败时以非 0 退出，诊断行不参与协议计数。
#   STATE
#   <udcBound 0|1>
#   <managedLinkPresent 0|1>
#   <udcState，允许空行>
#   <lunCount N，非负十进制>
#   随后每个槽位 5 行，共 N 组：
#     LUN
#     <lunId>
#     <backingPath，允许空行表示无介质，原样不 trim>
#     <ro 0|1>
#     <cdrom 0|1>
#   随后设备块 11 行（dev[0..10]）：
#     dev[0]  <vendorUsbConfig，当前 vendor.usb.config 原值，允许空行>
#     dev[1]  <persistVendorUsbConfig，persist.vendor.usb.config 原值，允许空行>
#     dev[2]  <sysUsbConfigfs，sys.usb.configfs 原值，如 "1" / "2" / 空>
#     dev[3]  <sysUsbConfig，sys.usb.config 原值，允许空行>
#     dev[4]  <adbShape NONE|FFS|ADB|MULTIPLE>
#     dev[5]  <mtpLinkCount，有效（目录存在）ffs.mtp 链接计数>
#     dev[6]  <mtpLinkForm NONE|GS|FFS_DANGLING|MIXED>
#     dev[7]  <ptpLinkPresent 0|1>
#     dev[8]  <otherFunctionPresent 0|1>
#     dev[9]  <vidPid，如 0x2717:0xff40，允许空行>
#     dev[10] <persistSysUsbConfig，persist.sys.usb.config 原值，允许空行>
#   随后 Framework 块 6 行（fw[0..5]）：
#     fw[0] <fwValid 0|1>
#     fw[1] <fwCurrentFunctions CHARGING|MTP|OTHER；fwValid=0 时空行>
#     fw[2] <fwCurrentApplied 0|1；fwValid=0 时空行>
#     fw[3] <fwUnlockedMode NONE|NON_ZERO|UNKNOWN；fwValid=0 时固定 UNKNOWN>
#     fw[4] <fwScreenLocked 0|1；fwValid=0 时空行>
#     fw[5] <fwAdbEnabled 0|1；fwValid=0 时空行>
#   Success
# 只在 HAL 模式且物理上像临时 MTP 基线时执行一次限时 dumpsys；dumpsys 失败、或解析结果不在
# 上述合法取值内，整组降级为固定的 fwValid=0 六行占位，绝不影响其余协议行。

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
# A2 新增形态统计（不改变既有 OTHER_LINK / TRANSFER_LINK 行为）。
VALID_ADB_CNT=0
FIRST_ADB_FUNC=""
HAS_GS_MTP=0
HAS_DANGLING_FFS_MTP=0
for cfg_dir in "$G_DIR"/configs/*; do
    [ -d "$cfg_dir" ] || continue
    for entry in "$cfg_dir"/*; do
        # -L 覆盖悬空链接；-e 会漏掉它们。
        [ -L "$entry" ] || continue
        RESOLVED=$(iso_snapshot_link_target "$entry") || { echo "Error: Could not verify USB state"; exit 1; }
        case "$RESOLVED" in
            */functions/mass_storage*) ;;
            */functions/ffs.adb|*/functions/adb)
                # 有效 ADB 链接 = 目标目录存在；悬空链接仍按原规则进 OTHER_LINK。
                if [ -d "$RESOLVED" ]; then
                    VALID_ADB_CNT=$((VALID_ADB_CNT + 1))
                    if [ -z "$FIRST_ADB_FUNC" ]; then
                        case "$RESOLVED" in
                            */functions/ffs.adb) FIRST_ADB_FUNC=ffs.adb ;;
                            *)                   FIRST_ADB_FUNC=adb ;;
                        esac
                    fi
                fi
                if [ -d "$RESOLVED" ] && [ "$ADB_LINK" -eq 0 ]; then ADB_LINK=1; else OTHER_LINK=1; fi
                continue ;;
            */functions/mtp.gs*) TRANSFER_LINK=1; OTHER_LINK=1; HAS_GS_MTP=1; continue ;;
            */functions/ffs.mtp)
                TRANSFER_LINK=1
                if [ -d "$RESOLVED" ]; then
                    MTP_LINK_COUNT=$((MTP_LINK_COUNT + 1))
                else
                    OTHER_LINK=1
                    HAS_DANGLING_FFS_MTP=1
                fi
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

# 形态字段：只由上面的统计推导，不做额外探测。
if [ "$VALID_ADB_CNT" -eq 0 ]; then
    ADB_SHAPE=NONE
elif [ "$VALID_ADB_CNT" -ge 2 ]; then
    ADB_SHAPE=MULTIPLE
else
    case "$FIRST_ADB_FUNC" in
        ffs.adb) ADB_SHAPE=FFS ;;
        adb)     ADB_SHAPE=ADB ;;
        *)       ADB_SHAPE=NONE ;;
    esac
fi
if [ "$HAS_GS_MTP" = 1 ] && [ "$HAS_DANGLING_FFS_MTP" = 1 ]; then
    MTP_LINK_FORM=MIXED
elif [ "$HAS_GS_MTP" = 1 ]; then
    MTP_LINK_FORM=GS
elif [ "$HAS_DANGLING_FFS_MTP" = 1 ]; then
    MTP_LINK_FORM=FFS_DANGLING
else
    MTP_LINK_FORM=NONE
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

# 只读附加属性：四个属性在所有模式下都读取，任一 getprop 失败即整体失败。
# 空串是合法取值（属性未设置），但「读不到」不能伪装成空串，所以不用 || true。
USB_CFGFS=$(getprop sys.usb.configfs 2>/dev/null) || { printf '%s\n' "Error: Could not read sys.usb.configfs" >&2; echo "Error: Could not verify USB state"; exit 1; }
USB_CFGFS=$(printf '%s' "$USB_CFGFS" | tr -d '\r\n')
HAL_MANAGED=0
if [ "$USB_CFGFS" = "2" ]; then
    HAL_MANAGED=1
fi
VENDOR_USB_CFG=$(getprop vendor.usb.config 2>/dev/null) || { printf '%s\n' "Error: Could not read vendor.usb.config" >&2; echo "Error: Could not verify USB state"; exit 1; }
VENDOR_USB_CFG=$(printf '%s' "$VENDOR_USB_CFG" | tr -d '\r\n')
PERSIST_VENDOR_USB_CFG=$(getprop persist.vendor.usb.config 2>/dev/null) || { printf '%s\n' "Error: Could not read persist.vendor.usb.config" >&2; echo "Error: Could not verify USB state"; exit 1; }
PERSIST_VENDOR_USB_CFG=$(printf '%s' "$PERSIST_VENDOR_USB_CFG" | tr -d '\r\n')
PERSIST_SYS_USB_CFG=$(getprop persist.sys.usb.config 2>/dev/null) || { printf '%s\n' "Error: Could not read persist.sys.usb.config" >&2; echo "Error: Could not verify USB state"; exit 1; }
PERSIST_SYS_USB_CFG=$(printf '%s' "$PERSIST_SYS_USB_CFG" | tr -d '\r\n')
SYS_USB_CFG=$(getprop sys.usb.config 2>/dev/null) || { printf '%s\n' "Error: Could not read sys.usb.config" >&2; echo "Error: Could not verify USB state"; exit 1; }
SYS_USB_CFG=$(printf '%s' "$SYS_USB_CFG" | tr -d '\r\n')

# 限时 Framework 状态读取：只在物理上像临时 MTP 基线时执行。
# 输出变量一律带 _OUT 后缀，与 hal_read_framework / hal_read_adb 写入的 FW_* 原始值分开，
# 保证「要么严格合法的 fwValid=1 六行，要么固定 fwValid=0 占位六行」。
FW_VALID=0
FW_CUR_OUT=""
FW_APP_OUT=""
FW_UNLOCKED_OUT="UNKNOWN"
FW_LOCKED_OUT=""
FW_ADB_OUT=""
# 静默写完、svc 前中断时 vendor 已是 mass_storage 物理仍是 MTP；
# 无 ADB 充电基线（含厂商默认的 ff40 组合）也读取一次 Framework 状态供精确准入与恢复比对。
if [ "$HAL_MANAGED" = 1 ] && [ "$PTP_LINK" = 0 ] && [ "$OTHER_LINK" = 0 ] &&
   { { [ "$LINK_PRESENT" = 0 ] && [ "$MTP_LINK_COUNT" = 1 ]; } ||
     { [ "$LINK_PRESENT" = 1 ] && [ "$PERSIST_SYS_USB_CFG" = none ] && [ "$ADB_LINK" = 0 ]; }; }; then
    if hal_read_framework && hal_read_adb; then
        # 逐项校验取值域；任何一项越界就把整组降级成 fwValid=0，绝不输出半截非法块。
        FW_CUR_UP=$(printf '%s' "${FW_CUR:-}" | tr 'a-z' 'A-Z')
        case "$FW_CUR_UP" in
            CHARGING) FW_CUR_OUT=CHARGING ;;
            MTP)      FW_CUR_OUT=MTP ;;
            *)        FW_CUR_OUT=OTHER ;;
        esac
        FW_OK=1
        case "${FW_APP:-}" in
            1) FW_APP_OUT=1 ;;
            0) FW_APP_OUT=0 ;;
            *) FW_OK=0 ;;
        esac
        case "${FW_UNLOCKED:-}" in
            NONE|NON_ZERO|UNKNOWN) FW_UNLOCKED_OUT=$FW_UNLOCKED ;;
            *) FW_OK=0 ;;
        esac
        case "${FW_LOCKED:-}" in
            true)  FW_LOCKED_OUT=1 ;;
            false) FW_LOCKED_OUT=0 ;;
            *) FW_OK=0 ;;
        esac
        case "${FW_ADB:-}" in
            0|1) FW_ADB_OUT=$FW_ADB ;;
            *) FW_OK=0 ;;
        esac
        if [ "$FW_OK" = 1 ]; then
            FW_VALID=1
        else
            FW_CUR_OUT=""
            FW_APP_OUT=""
            FW_UNLOCKED_OUT="UNKNOWN"
            FW_LOCKED_OUT=""
            FW_ADB_OUT=""
        fi
    fi
fi

# 协议输出一律用 printf '%s\n'：路径/属性原值可能含反斜线，echo 在部分 sh 实现
# （如 dash）会解释转义，破坏「原样不 trim」的契约。
printf '%s\n' STATE
printf '%s\n' "$UDC_BOUND"
printf '%s\n' "$LINK_PRESENT"
printf '%s\n' "$UDC_STATE"
printf '%s\n' "$LUN_COUNT"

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

    printf '%s\n' LUN
    printf '%s\n' "$LUN_ID"
    printf '%s\n' "$BACKING"
    printf '%s\n' "$RO_RAW"
    printf '%s\n' "$CDROM_RAW"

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

# 设备块 11 行（dev[0..10]）。
printf '%s\n' "$VENDOR_USB_CFG"
printf '%s\n' "$PERSIST_VENDOR_USB_CFG"
printf '%s\n' "$USB_CFGFS"
printf '%s\n' "$SYS_USB_CFG"
printf '%s\n' "$ADB_SHAPE"
printf '%s\n' "$MTP_LINK_COUNT"
printf '%s\n' "$MTP_LINK_FORM"
printf '%s\n' "$PTP_LINK"
printf '%s\n' "$OTHER_LINK"
printf '%s\n' "$VID:$PID"
printf '%s\n' "$PERSIST_SYS_USB_CFG"
# Framework 块 6 行（fw[0..5]）；非法解析已在采样处整组降级成 fwValid=0 占位。
printf '%s\n' "$FW_VALID"
printf '%s\n' "$FW_CUR_OUT"
printf '%s\n' "$FW_APP_OUT"
printf '%s\n' "$FW_UNLOCKED_OUT"
printf '%s\n' "$FW_LOCKED_OUT"
printf '%s\n' "$FW_ADB_OUT"
printf '%s\n' Success
