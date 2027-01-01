package io.github.pyjim520.isodroid.models

/**
 * 单个 LUN 的运行时事实。
 *
 * 这些值来自内核当前状态，不是镜像的永久身份 —— LUN 编号每次挂载都可能变化，
 * 不能写回持久配置。
 */
data class LunFact(
    val lunId: String,
    /** 内核当前 backing；空串表示该槽位没有介质。路径不做 trim。 */
    val backingPath: String,
    val readOnly: Boolean,
    val cdrom: Boolean
) {
    /** 非空 backing 表示文件仍被内核占用，此时禁止改写或删除该文件。 */
    val hasMedia: Boolean get() = backingPath.isNotEmpty()
}

/** 解锁默认 USB 功能偏好的三态：确认 0、确认非 0（MTP/PTP 等）、未知（读取失败或未检查）。 */
enum class UnlockedUsbMode {
    NONE,
    NON_ZERO,
    UNKNOWN
}

/**
 * USB 共享的只读运行时快照。
 *
 * 与持久配置分离：这里的每个字段都是「核验到的事实」，读取失败和「没有共享」
 * 是两种不同结果，调用者必须分别处理，不能把读取失败当成未开启。
 */
data class UsbGadgetSnapshot(
    val udcBound: Boolean,
    val managedLinkPresent: Boolean,
    val udcState: String,
    val luns: List<LunFact>,
    /** 厂商组合覆盖属性原文（HAL V2 下非空且非 "adb" 表示存在厂商组合覆盖）。 */
    val vendorUsbConfig: String = "",
    val persistVendorUsbConfig: String = "",
    /** sys.usb.configfs == 2，由 USB Gadget HAL 管理链接和身份描述符。 */
    val halManaged: Boolean = false,
    val adbLinkPresent: Boolean = false,
    val transferLinkPresent: Boolean = false,
    /** 形如 0x18d1:4e11（或空串表示未读取到）。解析器保存为小写，比较时忽略大小写。 */
    val vidPid: String = "",
    val otherFunctionPresent: Boolean = false,
    /** 有效 ffs.mtp 链接数量（仅 HAL 物理候选基线统计）。 */
    val mtpLinkCount: Int = 0,
    val ptpLinkPresent: Boolean = false,
    val persistSysUsbConfig: String = "",
    /** 已确认解锁默认偏好为 0（NONE）才能用于临时 MTP 基线准入；未知一律 UNKNOWN。 */
    val unlockedMode: UnlockedUsbMode = UnlockedUsbMode.UNKNOWN,
    /** 限时 dumpsys 已完整解析时非空：Framework 当前功能字符串（如 MTP）。 */
    val fwCurrentFunctions: String? = null,
    val fwCurrentApplied: Boolean? = null,
    val fwScreenLocked: Boolean? = null,
    val fwAdbEnabled: Boolean? = null,
    /** `sys.usb.configfs` 原文；"2" 表示 USB Gadget HAL 接管链接与身份描述符。 */
    val sysUsbConfigfs: String = if (halManaged) "2" else "1",
    /** `sys.usb.config` 原文；仅作对照，不参与拓扑判定。 */
    val sysUsbConfig: String = "",
    /** ffs.mtp 链路形态：NONE / GS / FFS_DANGLING / MIXED。 */
    val mtpLinkForm: String = "NONE"
) {
    /**
     * 本应用是否正在共享。
     *
     * 只看 UDC 非空是不够的：关闭本应用后 Android 的 MTP/ADB 仍可能绑定 UDC，
     * 因此必须同时确认本应用自己的 mass_storage 链接存在。
     */
    val isSharing: Boolean
        get() = udcBound && managedLinkPresent && mtpLinkCount == 0 &&
            !transferLinkPresent && !ptpLinkPresent && !otherFunctionPresent

    /**
     * 当前 HAL 有效厂商组合：vendor.usb.config 非空优先，为空时回退到持久厂商属性。
     * 基础充电组合对应 "" 或 "adb"。
     */
    val effectiveVendorConfig: String
        get() = vendorUsbConfig.ifEmpty { persistVendorUsbConfig }

    val systemModeActive: Boolean
        get() = if (halManaged) {
            transferLinkPresent || otherFunctionPresent || effectiveVendorConfig !in setOf("", "adb", "mass_storage")
        } else {
            !managedLinkPresent && transferLinkPresent
        }

    /** HAL 切换中同时出现系统功能与共享痕迹，不能拿这帧快照决定弹盘或重组。 */
    val usbModeConflict: Boolean
        get() = halManaged && systemModeActive && (managedLinkPresent || vendorUsbConfig == "mass_storage")

    /** 与 Shell 的 hal_base_topology_ok 一致；介质占用由调用方另行核验。 */
    val halBaseTopologyOk: Boolean
        get() = udcBound && !managedLinkPresent && adbLinkPresent && !transferLinkPresent &&
            !otherFunctionPresent && idProduct != null &&
            (effectiveVendorConfig.isEmpty() || effectiveVendorConfig == "adb") &&
            idProduct !in setOf("ff40", "ff48", "ff10", "ff18")

    /** 小写 PID（不含 0x 前缀），解析不到时为空串。 */
    val idProduct: String?
        get() = vidPid.substringAfter(':', "").removePrefix("0x").lowercase().ifEmpty { null }

    val idVendor: String?
        get() = vidPid.substringBefore(':', "").removePrefix("0x").lowercase().takeIf { it.isNotEmpty() && vidPid.contains(':') }

    /**
     * 物理与属性上属于「临时 MTP + ADB」基线（尚未包含解锁默认偏好与锁屏判定）。
     * 用于快照读取后对这类候选做额外 Framework 只读复核，或在开启前刷新其扩展字段。
     */
    // 支持先开启共享、后接入电脑：判据只要求 UDC 已绑定，未插主机时 udcState 尚未到 configured。
    private val mtpTopologyOk: Boolean
        get() = halManaged && udcBound && !managedLinkPresent &&
            persistSysUsbConfig == "adb" && persistVendorUsbConfig in setOf("", "adb") &&
            mtpLinkCount == 1 && transferLinkPresent && !ptpLinkPresent &&
            adbLinkPresent && !otherFunctionPresent &&
            idVendor != null && idProduct != null && idProduct !in SHARING_PIDS

    val isHalTemporaryMtpPhysicalCandidate: Boolean
        get() = mtpTopologyOk && vendorUsbConfig in setOf("", "adb") && luns.none { it.hasMedia }

    val isHalTemporaryMtpBaseline: Boolean
        get() = isHalTemporaryMtpPhysicalCandidate && unlockedMode == UnlockedUsbMode.NONE &&
            fwCurrentFunctions == "MTP" && fwCurrentApplied == true && fwScreenLocked == false && fwAdbEnabled == true

    /** 静默设置组合后、Framework 切换前中断：物理上仍是原来的 MTP，预装介质尚未发布。 */
    fun interruptedMtpPreparation(expectedVidPid: String): Boolean =
        mtpTopologyOk && vendorUsbConfig == "mass_storage" && vidPid.equals(expectedVidPid, ignoreCase = true) &&
            fwCurrentFunctions == "MTP" && fwCurrentApplied == true

    fun halMtpBaselineRestored(expectedVidPid: String): Boolean =
        isHalTemporaryMtpBaseline && vidPid.equals(expectedVidPid, ignoreCase = true)

    // houji 的充电和真 MTP 物理形态相同，必须保留 Framework 的原始目标。
    private val singleMtpTopology: Boolean
        get() = halManaged && udcBound && !managedLinkPresent &&
            transferLinkPresent && mtpLinkCount == 1 && !adbLinkPresent && !ptpLinkPresent &&
            !otherFunctionPresent && vidPid.equals("0x2717:0xff40", ignoreCase = true) &&
            persistVendorUsbConfig in setOf("", "adb")

    val isHalNoAdbPhysicalCandidate: Boolean
        get() = singleMtpTopology && persistSysUsbConfig == "none" &&
            vendorUsbConfig.isEmpty() && persistVendorUsbConfig.isEmpty() && luns.none { it.hasMedia }

    val isHalNoAdbBaseline: Boolean
        get() = isHalNoAdbPhysicalCandidate && unlockedMode == UnlockedUsbMode.NONE &&
            fwCurrentFunctions in setOf("CHARGING", "MTP") && fwCurrentApplied == true &&
            fwScreenLocked == false && fwAdbEnabled == false

    val hasPureStorageLink: Boolean
        get() = halManaged && managedLinkPresent && vidPid.equals("0x05c6:0xf000", ignoreCase = true) && !adbLinkPresent &&
            !transferLinkPresent && !otherFunctionPresent && !ptpLinkPresent && mtpLinkCount == 0 &&
            vendorUsbConfig.isEmpty() && persistVendorUsbConfig.isEmpty() && persistSysUsbConfig == "none"

    /**
     * 存在真实 legacy gadget 的 mass_storage 链接（`mtp.gs0`）或它与 MTP 共存的多功能形态。
     *
     * 供 A3 Legacy 准入区分 cas 的 `mtp.gs0` 与悬空 `ffs.mtp`：后者是共享残留断链，
     * 不能按真实 MTP 拓扑处理。
     */
    val hasLegacyGsMtp: Boolean get() = mtpLinkForm == "GS" || mtpLinkForm == "MIXED"

    val isPureStorage: Boolean get() = udcBound && hasPureStorageLink

    fun halNoAdbBaselineRestored(
        expectedVidPid: String,
        origVendorConfig: String,
        origPersistSys: String,
        expectedFunction: String
    ): Boolean = isHalNoAdbBaseline && vidPid.equals(expectedVidPid, ignoreCase = true) &&
        vendorUsbConfig == origVendorConfig && persistSysUsbConfig == origPersistSys &&
        fwCurrentFunctions == expectedFunction

    companion object {
        val SHARING_PIDS: Set<String> = setOf("9015")
    }
}

/**
 * 解析只读快照脚本 `read_gadget_state.sh` 的定长多行协议（单一格式，总行数恒为 23 + 5N）。
 *
 * ```text
 * 行 0      STATE                    必须精确等于 STATE，之前不允许任何诊断前缀
 * 行 1      udcBound                 严格 "0" 或 "1"
 * 行 2      managedLinkPresent       严格 "0" 或 "1"
 * 行 3      udcState                 原文，允许空行（只去行尾 \r，不 trim）
 * 行 4      lunCount                 仅 0-9 组成的非负十进制整数
 * 随后 N 个 LUN 块，每块 5 行（共 5N 行）：
 *   LUN                              精确标签
 *   lunId                            非空、仅 0-9，整份协议内数值不重复
 *   backingPath                      原文，空行表示无介质
 *   ro                               严格 "0" 或 "1"
 *   cdrom                            严格 "0" 或 "1"
 * 随后设备块 11 行（d0..d10）：
 *   vendorUsbConfig                  原文，允许空行
 *   persistVendorUsbConfig           原文，允许空行
 *   sysUsbConfigfs                   原文（"2" 表示 HAL 接管，"1" 或空为 Legacy）
 *   sysUsbConfig                     原文，允许空行
 *   adbShape                         NONE | FFS | ADB | MULTIPLE
 *   mtpLinkCount                     仅 0-9 组成的非负十进制整数
 *   mtpLinkForm                      NONE | GS | FFS_DANGLING | MIXED
 *   ptpLinkPresent                   严格 "0" 或 "1"
 *   otherFunctionPresent             严格 "0" 或 "1"
 *   vidPid                           允许空行；非空时保存为小写（不做格式拒绝）
 *   persistSysUsbConfig              原文，允许空行
 * 随后 Framework 块 6 行（f0..f5）：
 *   fwValid                          严格 "0" 或 "1"
 *   fwValid=0：后 5 行必须是 "", "", "UNKNOWN", "", "" 的固定占位，否则整份拒绝
 *   fwValid=1：cur ∈ {CHARGING, MTP, OTHER}，app/locked/adb 严格 "0"/"1"，
 *              unlocked ∈ {NONE, NON_ZERO, UNKNOWN}，任一非法整份拒绝（绝不降级部分字段）
 * 最后一行  Success                  必须精确等于 Success
 * ```
 *
 * 设计取舍：
 * - 第 0 行就是 STATE，不再跳过前缀垃圾；旧版的 5/6/7 行短尾、`EXT`/`EndEXT` 双 Success
 *   格式以及任何截断、追加输出，都会因总行数不等于 23 + 5N 或末行不是 Success 而整份失败。
 * - 标志位、计数、枚举不做 trim：`" 1"`、`"true"`、`"yes"` 之类脏值直接拒绝。
 * - 路径与属性原文不 trim（合法路径可含空格、引号、反斜杠、中文），只去掉行尾 `\r`。
 * - 任一字段非法都整份失败：脚本读取失败（`Error: ...`）必须与「没有介质」可区分，
 *   否则会把无法核验的状态当成空闲槽位。
 * - 拓扑标志由形态推导：halManaged = sysUsbConfigfs == "2"、adbLinkPresent = adbShape != NONE、
 *   transferLinkPresent = mtpLinkCount > 0 || mtpLinkForm != NONE || ptpLinkPresent。
 */
object GadgetStateParser {

    private const val HEADER = "STATE"
    private const val LUN_TAG = "LUN"
    private const val TRAILER = "Success"

    private const val HEADER_LINES = 4
    private const val LUN_BLOCK_LINES = 5
    private const val DEVICE_LINES = 11
    private const val FRAMEWORK_LINES = 6

    /** 固定行数：STATE(1) + 头部(4) + 设备块(11) + Framework 块(6) + Success(1)。 */
    private const val FIXED_LINES = 1 + HEADER_LINES + DEVICE_LINES + FRAMEWORK_LINES + 1

    private val ADB_SHAPES = setOf("NONE", "FFS", "ADB", "MULTIPLE")
    private val MTP_LINK_FORMS = setOf("NONE", "GS", "FFS_DANGLING", "MIXED")
    private val FW_CURRENT_FUNCTIONS = setOf("CHARGING", "MTP", "OTHER")

    fun parse(raw: String): Result<UsbGadgetSnapshot> {
        // 只剥掉一个行尾 LF（分隔符产物）："Success\n\n" 会留下一个空行，因总行数多 1 被拒绝。
        val body = if (raw.endsWith("\n")) raw.dropLast(1) else raw
        // 保留空行：路径与 udcState 都可能是空行，过滤空行会破坏定长结构。
        val lines = body.split('\n').map { it.trimEnd('\r') }

        // 脚本读取失败时 stdout 可能只有 Error 行，或 STATE 头后紧跟 Error 行；原因原样回传。
        lines.firstOrNull { it.startsWith("Error:") }?.let { reason ->
            return fail(reason)
        }
        if (lines[0] != HEADER) return fail("Error: Snapshot header missing")
        if (lines.size < 1 + HEADER_LINES) return fail("Error: Snapshot header truncated")

        val udcBound = lines[1].toFlag()
            ?: return fail("Error: Invalid udcBound='${lines[1]}'")
        val managedLinkPresent = lines[2].toFlag()
            ?: return fail("Error: Invalid managedLink='${lines[2]}'")
        val udcState = lines[3]
        val lunCount = lines[4].toNonNegativeDecimal()
            ?: return fail("Error: Invalid lunCount='${lines[4]}'")

        val expectedLines = FIXED_LINES.toLong() + LUN_BLOCK_LINES.toLong() * lunCount
        if (lines.size.toLong() != expectedLines) {
            return fail("Error: Unexpected snapshot line count: expected $expectedLines but was ${lines.size}")
        }
        if (lines.last() != TRAILER) return fail("Error: Snapshot trailer missing")

        var cursor = 1 + HEADER_LINES
        val luns = ArrayList<LunFact>(lunCount)
        val seenLunIds = HashSet<String>()
        repeat(lunCount) { index ->
            if (lines[cursor] != LUN_TAG) return fail("Error: LUN tag missing at index $index")
            val lunId = lines[cursor + 1]
            if (lunId.isEmpty() || lunId.any { it !in '0'..'9' }) {
                return fail("Error: Invalid lunId='$lunId' at index $index")
            }
            // 按数值去重："0" 与 "00" 是同一个 LUN。
            if (!seenLunIds.add(lunId.trimStart('0').ifEmpty { "0" })) {
                return fail("Error: Duplicate lunId='$lunId' at index $index")
            }
            val backingPath = lines[cursor + 2]
            val readOnly = lines[cursor + 3].toFlag()
                ?: return fail("Error: Invalid ro='${lines[cursor + 3]}' at index $index")
            val cdrom = lines[cursor + 4].toFlag()
                ?: return fail("Error: Invalid cdrom='${lines[cursor + 4]}' at index $index")
            luns += LunFact(lunId, backingPath, readOnly = readOnly, cdrom = cdrom)
            cursor += LUN_BLOCK_LINES
        }

        // 设备块：11 行，索引 d0..d10。
        val dBase = cursor
        val vendorUsbConfig = lines[dBase]
        val persistVendorUsbConfig = lines[dBase + 1]
        val sysUsbConfigfs = lines[dBase + 2]
        val sysUsbConfig = lines[dBase + 3]
        val adbShape = lines[dBase + 4]
        if (adbShape !in ADB_SHAPES) return fail("Error: Invalid adbShape='$adbShape'")
        val mtpLinkCount = lines[dBase + 5].toNonNegativeDecimal()
            ?: return fail("Error: Invalid mtpLinkCount='${lines[dBase + 5]}'")
        val mtpLinkForm = lines[dBase + 6]
        if (mtpLinkForm !in MTP_LINK_FORMS) return fail("Error: Invalid mtpLinkForm='$mtpLinkForm'")
        val ptpLinkPresent = lines[dBase + 7].toFlag()
            ?: return fail("Error: Invalid ptpLinkPresent='${lines[dBase + 7]}'")
        val otherFunctionPresent = lines[dBase + 8].toFlag()
            ?: return fail("Error: Invalid otherFunctionPresent='${lines[dBase + 8]}'")
        val vidPidRaw = lines[dBase + 9]
        val persistSysUsbConfig = lines[dBase + 10]
        // vidPid 不做格式拒绝：非 HAL 残留场景下脚本可能输出 "0x2717:" 或 ":"。
        val vidPid = if (vidPidRaw.isBlank()) "" else vidPidRaw.trim().lowercase()

        // Framework 块：6 行，索引 f0..f5。fwValid=0 必须整块是固定占位，绝不降级部分字段。
        val fBase = dBase + DEVICE_LINES
        val fwValid = lines[fBase]
        val unlockedMode: UnlockedUsbMode
        val fwCurrentFunctions: String?
        val fwCurrentApplied: Boolean?
        val fwScreenLocked: Boolean?
        val fwAdbEnabled: Boolean?
        when (fwValid) {
            "0" -> {
                val placeholderOk = lines[fBase + 1].isEmpty() && lines[fBase + 2].isEmpty() &&
                    lines[fBase + 3] == "UNKNOWN" && lines[fBase + 4].isEmpty() && lines[fBase + 5].isEmpty()
                if (!placeholderOk) return fail("Error: Invalid Framework placeholder block for fwValid=0")
                unlockedMode = UnlockedUsbMode.UNKNOWN
                fwCurrentFunctions = null
                fwCurrentApplied = null
                fwScreenLocked = null
                fwAdbEnabled = null
            }
            "1" -> {
                val cur = lines[fBase + 1]
                if (cur !in FW_CURRENT_FUNCTIONS) return fail("Error: Invalid fwCurrentFunctions='$cur'")
                val applied = lines[fBase + 2].toFlag()
                    ?: return fail("Error: Invalid fwCurrentApplied='${lines[fBase + 2]}'")
                unlockedMode = when (lines[fBase + 3]) {
                    "NONE" -> UnlockedUsbMode.NONE
                    "NON_ZERO" -> UnlockedUsbMode.NON_ZERO
                    "UNKNOWN" -> UnlockedUsbMode.UNKNOWN
                    else -> return fail("Error: Invalid unlockedMode='${lines[fBase + 3]}'")
                }
                val locked = lines[fBase + 4].toFlag()
                    ?: return fail("Error: Invalid fwScreenLocked='${lines[fBase + 4]}'")
                val adb = lines[fBase + 5].toFlag()
                    ?: return fail("Error: Invalid fwAdbEnabled='${lines[fBase + 5]}'")
                fwCurrentFunctions = cur
                fwCurrentApplied = applied
                fwScreenLocked = locked
                fwAdbEnabled = adb
            }
            else -> return fail("Error: Invalid fwValid='$fwValid'")
        }

        // 派生关系与 Shell 的等价判据一致：拓扑由形态推导，不再重复读取原始 0/1。
        val halManaged = sysUsbConfigfs == "2"
        val adbLinkPresent = adbShape != "NONE"
        val transferLinkPresent = mtpLinkCount > 0 || mtpLinkForm != "NONE" || ptpLinkPresent

        return Result.success(
            UsbGadgetSnapshot(
                udcBound = udcBound,
                managedLinkPresent = managedLinkPresent,
                udcState = udcState,
                luns = luns,
                vendorUsbConfig = vendorUsbConfig,
                persistVendorUsbConfig = persistVendorUsbConfig,
                halManaged = halManaged,
                adbLinkPresent = adbLinkPresent,
                transferLinkPresent = transferLinkPresent,
                vidPid = vidPid,
                otherFunctionPresent = otherFunctionPresent,
                mtpLinkCount = mtpLinkCount,
                ptpLinkPresent = ptpLinkPresent,
                persistSysUsbConfig = persistSysUsbConfig,
                unlockedMode = unlockedMode,
                fwCurrentFunctions = fwCurrentFunctions,
                fwCurrentApplied = fwCurrentApplied,
                fwScreenLocked = fwScreenLocked,
                fwAdbEnabled = fwAdbEnabled,
                sysUsbConfigfs = sysUsbConfigfs,
                sysUsbConfig = sysUsbConfig,
                mtpLinkForm = mtpLinkForm
            )
        )
    }

    private fun fail(message: String): Result<UsbGadgetSnapshot> =
        Result.failure(IllegalArgumentException(message))

    private fun String?.toFlag(): Boolean? = when (this) {
        "0" -> false
        "1" -> true
        else -> null
    }

    /** 仅接受 0-9 组成的非负十进制原文；拒绝符号、空格、小数与溢出。 */
    private fun String?.toNonNegativeDecimal(): Int? {
        if (this == null || isEmpty() || any { it !in '0'..'9' }) return null
        return toIntOrNull()
    }
}
