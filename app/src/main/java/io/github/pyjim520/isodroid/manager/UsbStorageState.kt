package io.github.pyjim520.isodroid.manager

import io.github.pyjim520.isodroid.BuildConfig
import io.github.pyjim520.isodroid.models.DiskItem
import io.github.pyjim520.isodroid.models.LunFact
import io.github.pyjim520.isodroid.models.MountAssociation
import io.github.pyjim520.isodroid.models.MountAssociationSet
import io.github.pyjim520.isodroid.models.UnlockedUsbMode
import io.github.pyjim520.isodroid.models.UsbGadgetSnapshot
import kotlinx.serialization.InternalSerializationApi
import java.util.UUID

/**
 * 控制器需要的最小存储接口。
 *
 * 抽出来是为了让控制器可以在 JVM 单测里跑：DataStore 需要 Android Context，
 * 而校验、顺序、选择写入这些规则不该依赖真实设备才能验证。
 */
@OptIn(InternalSerializationApi::class)
interface DiskItemStore {
    /** 当前全部记录。 */
    suspend fun items(): List<DiskItem>

    /** 删除单条记录。 */
    suspend fun remove(itemId: UUID)

    /**
     * 在原子更新区内变换整份列表。
     *
     * 返回 null 表示无需改动。实现必须保证「基于当时记录」完成变换，
     * 不能先读一份列表、稍后整体覆盖。
     */
    suspend fun mutate(transform: (List<DiskItem>) -> List<DiskItem>?): List<DiskItem>
}

/**
 * 挂载关联记录的存储。
 *
 * 与 DiskItem 分开：关联是运行时事实，选择是用户配置。
 */
interface MountAssociationStore {
    /** 当前整份关联（含 bootId）。 */
    suspend fun current(): MountAssociationSet

    /** 记录一次经回读确认的关联。 */
    suspend fun record(association: MountAssociation)

    /** 清除某个 LUN 的关联。 */
    suspend fun clearLun(lunId: String)

    /** 清除某个镜像的全部关联。 */
    suspend fun clearItem(itemId: UUID)

    /** 清除全部关联（设备启动标识变化时使用）。 */
    suspend fun clearAll()
}

/**
 * 文件操作边界。
 *
 * 删除必须经过控制器，这样「重新核验占用」与「实际删除」处于同一个串行区内；
 * 从界面直接调文件删除会在弹窗打开期间被设备状态变化绕过。
 */
interface FileOps {
    /** 删除底层镜像文件；返回 "Success" 或 "Error: ..."。 */
    suspend fun deleteFile(path: String): String
}

/**
 * 控制器依赖的最小后端：只覆盖真实 I/O 边界，便于单测注入 fake。
 *
 * 刻意不做成通用任务框架或事件总线 —— 这里只需要「执行一次真实操作」。
 */
@OptIn(InternalSerializationApi::class)
interface UsbBackend {
    /** 读取只读快照；失败必须返回 failure，不能伪造空状态。 */
    suspend fun readSnapshot(timeoutMs: Long? = null): Result<UsbGadgetSnapshot>

    /**
     * 开启 gadget 并在**绑定前**预装这些镜像。
     *
     * 一次绑定让主机首次枚举就看到完整设备；逐个挂载会让主机先看到空驱动器，
     * 随后介质逐个出现，导致盘符跳动。
     *
     * @return "Success" / "Success:waiting-host" / "Error: ..."
     */
    suspend fun turnOnGadget(
        selected: List<DiskItem>,
        timeoutMs: Long? = null,
        budgetCs: Long? = null,
        mtpBase: MtpBaseSpec? = null
    ): String

    /** 关闭 gadget；recover=true 表示用户显式请求受控恢复（而非普通关闭）。 */
    suspend fun turnOffGadget(
        recover: Boolean = false,
        timeoutMs: Long? = null,
        budgetCs: Long? = null,
        mtpRestore: MtpRestoreSpec? = null
    ): String

    /** 探测设备是否支持 `resetprop -n` 静默写属性（结果由后端缓存）。 */
    suspend fun supportsSilentProp(): Boolean = false

    /** 把镜像装载到一个空闲 LUN；返回 "Success:<lunId>" 或 "Error: ..."。 */
    suspend fun mountItem(item: DiskItem, timeoutMs: Long? = null): String

    /** 弹出指定 LUN。 */
    suspend fun ejectItem(lunId: String, timeoutMs: Long? = null): String

    /** 强制弹出指定 LUN（主机锁定时的兜底）。 */
    suspend fun forceEjectItem(lunId: String, timeoutMs: Long? = null): String
}

/**
 * 控制器对外暴露的状态快照，只读。
 *
 * 「选择」来自持久配置，「实际装载」来自内核 + 回读确认的关联，
 * 两者绝不互相覆盖。
 */
data class UsbStorageState(
    /** 最近一次快照是否读取成功。false 表示核验失败，界面不得显示成「未占用」。 */
    val snapshotOk: Boolean = false,
    /** 快照失败原因（snapshotOk=false 时有效）。 */
    val snapshotError: String? = null,
    /** 最近一次成功的快照。 */
    val snapshot: UsbGadgetSnapshot? = null,
    /** 有 USB 操作正在进行；界面据此禁用交互。 */
    val busy: Boolean = false,
    /** 最近一次操作的失败原因。 */
    val lastError: String? = null,
    /** 本次进程启动后是否至少完成过一次核验。 */
    val verified: Boolean = false,
    /**
     * 内核里被占用、但无法唯一关联到任何非隐藏记录的 LUN。
     *
     * 通常是外部工具写过 LUN，或记录被改名/移动过。必须显示给用户：
     * 否则界面说「未选中」，设备却正占着一个（可能是坏的）文件。
     */
    val unassociatedLuns: List<LunFact> = emptyList(),
    /** 本次核对通过、可用于判定装载状态的关联。 */
    val validAssociations: List<MountAssociation> = emptyList(),
    /** 仅记录本次进程中未完成的恢复；当前快照的残留由 recoveryRequired 判断。 */
    val recoveryPending: Boolean = false,
    /** 只读检查 resetprop 是否声明支持 -n；实际写入由脚本在用户操作中核验。 */
    val mtpSilentPropSupported: Boolean = false,
    val pureStorageSession: Boolean = false,
    /** 存在尚未核验完成的会话恢复目标。 */
    val mtpSessionPending: Boolean = false,
    /** 经同一 boot 的会话与原始身份核实，静默准备后尚未发布共享。 */
    val interruptedMtpPreparation: Boolean = false
) {
    /** 本应用正在共享：UDC 已绑定且受管链接存在。 */
    val isSharing: Boolean
        get() = snapshot?.isSharing == true

    val usbModeConflict: Boolean
        get() {
            val s = snapshot ?: return false
            if (!snapshotOk) return false
            // 纯存储会话只处理本会话记录的 F000 链路；其他来源的 F000 或替换链接视为模式冲突。
            if (s.halManaged && s.managedLinkPresent && (s.idProduct == "f000" || pureStorageSession)) {
                return !pureStorageSession || !s.hasPureStorageLink ||
                    s.fwAdbEnabled != false || s.fwCurrentFunctions != "CHARGING" || s.fwCurrentApplied != true ||
                    s.luns.size != 1 || s.luns.any { it.hasMedia && (!it.readOnly || !it.cdrom) }
            }
            return s.usbModeConflict && !interruptedMtpPreparation
        }

    /** 已绑定但主机尚未枚举（等待电脑）。 */
    val waitingForHost: Boolean
        get() = isSharing && snapshot?.udcState != "configured"

    /** 任一 LUN 是否真的有介质。 */
    val anyLunHasMedia: Boolean
        get() = snapshot?.luns?.any { it.hasMedia } == true

    /** 恢复只处理无介质异常；有介质时必须保留安全弹出或正常关闭入口。 */
    val recoveryRequired: Boolean
        get() {
            val s = snapshot ?: return false
            if (!snapshotOk || anyLunHasMedia) return false
            if (mtpSessionPending && !s.isSharing) return recoveryPending
            if (pureStorageSession && s.isPureStorage) return false
            if (s.systemModeActive) return false
            if (recoveryPending) return true
            if (s.managedLinkPresent) {
                return !s.udcBound || (s.halManaged && s.vendorUsbConfig != "mass_storage")
            }
            return s.halManaged && s.vendorUsbConfig == "mass_storage"
        }

    /** 非共享态下是否存在未弹出的残留介质（无论是否有已关联记录）。 */
    val hasResidualMediaNotSharing: Boolean
        get() = snapshotOk && !isSharing && anyLunHasMedia

    /**
     * HAL V2 下当前是不是本轮支持并验证过的「仅充电 + USB 调试」基线。
     * 非 HAL（Legacy）恒为 true，不施加 HAL 的限制。
     */
    val isHalSupportedBaseline: Boolean
        get() {
            val s = snapshot ?: return false
            if (!s.halManaged) return true
            return s.halBaseTopologyOk && s.persistSysUsbConfig == "adb"
        }

    /**
     * HAL V2 下当前是不是已核验支持的「临时 MTP + ADB」基线。
     * 要求持久偏好为仅充电 ADB、解锁默认偏好已确认非 MTP、静默属性能力可用且物理拓扑精确匹配。
     */
    val isHalTemporaryMtpBaseline: Boolean
        get() {
            val s = snapshot ?: return false
            return snapshotOk && s.isHalTemporaryMtpBaseline && mtpSilentPropSupported
        }

    /**
     * HAL V2 下未开启 USB 调试的充电或临时 MTP 基线。
     * HAL 能力与设备白名单在实际开启前由脚本自检。
     */
    val isHalNoAdbBaseline: Boolean
        get() {
            val s = snapshot ?: return false
            return snapshotOk && s.isHalNoAdbBaseline
        }

    /** 点击开启时的准入原因码；界面常驻摘要不展示此字段，失败原因通过 Snackbar 一次性反馈。 */
    val startBlockReason: String?
        get() {
            val s = snapshot ?: return null
            if (!snapshotOk || !s.halManaged || isSharing || recoveryRequired) return null
            if (!mtpSessionPending && (isHalSupportedBaseline || isHalTemporaryMtpBaseline || isHalNoAdbBaseline)) return null
            val foreignMode = s.ptpLinkPresent || s.otherFunctionPresent ||
                s.effectiveVendorConfig !in setOf("", "adb", "mass_storage") ||
                (s.persistSysUsbConfig.isNotEmpty() && s.persistSysUsbConfig !in setOf("adb", "none"))
            return when {
                foreignMode && (s.ptpLinkPresent || s.otherFunctionPresent) -> "Error: Unsupported USB baseline"
                s.fwScreenLocked == true -> "Error: USB screen locked"
                s.unlockedMode == UnlockedUsbMode.NON_ZERO -> "Error: USB default functions enabled"
                s.fwCurrentApplied != true || s.unlockedMode == UnlockedUsbMode.UNKNOWN ->
                    "Error: Could not verify USB state"
                s.isHalTemporaryMtpBaseline && !mtpSilentPropSupported ->
                    "Error: USB root capability unavailable"
                mtpSessionPending -> "Error: Recover USB mode before enabling sharing"
                foreignMode -> "Error: Unsupported USB baseline"
                s.fwCurrentFunctions == "MTP" && s.fwCurrentApplied == true &&
                    s.mtpLinkCount == 1 && s.transferLinkPresent -> "Error: Unsupported USB baseline"
                else -> "Error: Could not verify USB state"
            }
        }

    val unsupportedHalBaseline: Boolean get() = startBlockReason != null
}

/**
 * USB 串行区**内部**可用的占用事实。
 *
 * 刻意**不含** `busy`：调用方已经持有串行区，此刻的 `busy` 只代表本次调用自己。
 * 把它当成「有别的操作在跑」会把调用方自己挡死 —— 目录提交路径就踩过这个坑
 * （见 `LibraryGate.usbDirectoryBlock` 的注释）。用类型而不是注释来保证这一点。
 */
data class UsbSerialOccupancy(
    /** 串行区内重新读取的快照是否可信；false 表示状态未知，不是「已确认空闲」。 */
    val snapshotOk: Boolean,
    /** 是否正在共享（需先停止共享才能改目录）。 */
    val isSharing: Boolean,
    /** 是否存在残留介质（需先弹出才能改目录）。 */
    val anyLunHasMedia: Boolean
)
