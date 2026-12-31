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
    /** 形如 0x18d1:4e11（或空串表示未读取到）。 */
    val vidPid: String = "",
    val otherFunctionPresent: Boolean = false
) {
    /**
     * 本应用是否正在共享。
     *
     * 只看 UDC 非空是不够的：关闭本应用后 Android 的 MTP/ADB 仍可能绑定 UDC，
     * 因此必须同时确认本应用自己的 mass_storage 链接存在。
     */
    val isSharing: Boolean get() = udcBound && managedLinkPresent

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
}

/**
 * 解析只读快照脚本 `read_gadget_state.sh` 的定长多行协议。
 *
 * ```text
 * STATE
 * <udcBound: 0|1>
 * <managedLinkPresent: 0|1>
 * <udcState，允许空行>
 * <lunCount>
 * LUN
 * <lunId>
 * <backingPath，空行表示无介质>
 * <ro: 0|1>
 * <cdrom: 0|1>
 * ...其余 LUN...
 * <vendorUsbConfig，允许空行>
 * <persistVendorUsbConfig，允许空行>
 * <halManaged: 0|1>
 * <adbLinkPresent: 0|1>
 * <transferLinkPresent: 0|1>
 * <vidPid>
 * <otherFunctionPresent: 0|1>
 * Success
 * ```
 *
 * 设计取舍：字段数固定，路径字段不 trim（合法路径可含空格、引号、反斜杠、中文）。
 * 任一属性读取失败都让整个快照失败（脚本输出 `Error: ...`），而不是伪造空值 ——
 * 「读取失败」与「没有介质」必须可区分，否则会把无法核验的状态当成空闲槽位。
 * 因此路径内不能出现 CR/LF；含控制字符的文件名在更早的入口就被拒绝。
 */
object GadgetStateParser {

    private const val HEADER = "STATE"
    private const val LUN_TAG = "LUN"
    private const val TRAILER = "Success"

    /** 每个 LUN 块的行数：lunId、backingPath、ro、cdrom。 */
    private const val LUN_BLOCK_LINES = 4

    /** 头部行数：udcBound、managedLinkPresent、udcState、lunCount。 */
    private const val HEADER_LINES = 4

    /**
     * 解析完整 stdout。
     *
     * 返回失败时携带可展示的原因：结构不符、布尔值非法、数量不匹配，或脚本自己
     * 报出的 `Error: ...`。
     */
    fun parse(raw: String): Result<UsbGadgetSnapshot> {
        // 保留空行：路径与 udcState 都可能是空行，过滤空行会破坏定长结构。
        val lines = raw.split('\n').map { it.trimEnd('\r') }

        val start = lines.indexOfFirst { it.trim() == HEADER }
        if (start < 0) return Result.failure(IllegalArgumentException("Error: Snapshot header missing"))

        // 脚本可能在头部之前打印诊断；只取头部之后的内容，并为结尾状态留出余量。
        val body = lines.drop(start + 1)

        val udcBound = body.getOrNull(0)?.trim()
        val linkPresent = body.getOrNull(1)?.trim()
        val udcState = body.getOrNull(2) ?: ""
        val lunCountRaw = body.getOrNull(3)?.trim()

        val udcBoundOk = udcBound.toFlag()
            ?: return Result.failure(IllegalArgumentException("Error: Invalid udcBound='$udcBound'"))
        val linkPresentOk = linkPresent.toFlag()
            ?: return Result.failure(IllegalArgumentException("Error: Invalid managedLink='$linkPresent'"))
        val lunCount = lunCountRaw?.toIntOrNull()?.takeIf { it >= 0 }
            ?: return Result.failure(IllegalArgumentException("Error: Invalid lunCount='$lunCountRaw'"))

        var cursor = HEADER_LINES
        val luns = ArrayList<LunFact>(lunCount)
        repeat(lunCount) { index ->
            val tag = body.getOrNull(cursor)?.trim()
            if (tag != LUN_TAG) {
                return Result.failure(IllegalArgumentException("Error: LUN tag missing at index $index"))
            }
            cursor += 1
            val block = body.drop(cursor).take(LUN_BLOCK_LINES)
            if (block.size < LUN_BLOCK_LINES) {
                return Result.failure(IllegalArgumentException("Error: LUN block truncated at index $index"))
            }
            val lunId = block[0].trim()
            if (lunId.isEmpty()) {
                return Result.failure(IllegalArgumentException("Error: Empty lunId at index $index"))
            }
            // 路径原样保留，只去掉行尾 CR，避免破坏含空格的合法路径。
            val backing = block[1]
            val ro = block[2].trim().toFlag()
                ?: return Result.failure(IllegalArgumentException("Error: Invalid ro='${block[2]}'"))
            val cdrom = block[3].trim().toFlag()
                ?: return Result.failure(IllegalArgumentException("Error: Invalid cdrom='${block[3]}'"))
            luns += LunFact(lunId, backing, readOnly = ro, cdrom = cdrom)
            cursor += LUN_BLOCK_LINES
        }

        // 协议尾部按版本追加字段，0/5/6 行的旧数据仍可读取。
        val end = cursor
        val extraLines = listOf(7, 6, 5, 0).firstOrNull { body.getOrNull(end + it)?.trim() == TRAILER }
            ?: return Result.failure(IllegalArgumentException(
                body.drop(end).map { it.trim() }.firstOrNull { it.startsWith("Error") }
                    ?: "Error: Snapshot trailer missing"
            ))
        var vendorCfg = ""
        var persistVendorCfg = ""
        var halManaged = false
        var adbLink = false
        var transferLink = false
        var vidPid = ""
        var otherLink = false
        if (extraLines >= 5) {
            val pVend = body[end + 1].trim()
            val pHal = body[end + 2].trim().toFlag()
            val pAdb = body[end + 3].trim().toFlag()
            val pTransfer = body[end + 4].trim().toFlag()
            if (pHal == null || pAdb == null || pTransfer == null) {
                return Result.failure(IllegalArgumentException("Error: Invalid USB topology flags"))
            }
            vendorCfg = body[end]
            persistVendorCfg = pVend
            halManaged = pHal
            adbLink = pAdb
            transferLink = pTransfer
            if (extraLines >= 6) vidPid = body[end + 5]
            if (extraLines == 7) {
                otherLink = body[end + 6].trim().toFlag()
                    ?: return Result.failure(IllegalArgumentException("Error: Invalid USB topology flags"))
            }
        }

        return Result.success(
            UsbGadgetSnapshot(
                udcBound = udcBoundOk,
                managedLinkPresent = linkPresentOk,
                udcState = udcState.trim(),
                luns = luns,
                vendorUsbConfig = vendorCfg,
                persistVendorUsbConfig = persistVendorCfg,
                halManaged = halManaged,
                adbLinkPresent = adbLink,
                transferLinkPresent = transferLink,
                vidPid = vidPid,
                otherFunctionPresent = otherLink
            )
        )
    }

    private fun String?.toFlag(): Boolean? = when (this) {
        "0" -> false
        "1" -> true
        else -> null
    }
}
