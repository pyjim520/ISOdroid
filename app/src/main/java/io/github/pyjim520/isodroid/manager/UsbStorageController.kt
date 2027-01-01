package io.github.pyjim520.isodroid.manager

import io.github.pyjim520.isodroid.models.BackingPath
import io.github.pyjim520.isodroid.models.DiskItem
import io.github.pyjim520.isodroid.models.DiskItemOrder
import io.github.pyjim520.isodroid.models.MountAssociation
import io.github.pyjim520.isodroid.models.UnlockedUsbMode
import io.github.pyjim520.isodroid.models.UsbGadgetSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.InternalSerializationApi
import java.io.IOException

/** 写入关联元数据时使用的默认 gadget 与 function 名称。 */
private const val GADGET_NAME = "g1"
private const val FUNCTION_NAME = "mass_storage.0"

/** 建立关联时的观测次数与间隔：覆盖「主机打开 LUN 前后」两种渲染形态。 */
private const val OBSERVE_SAMPLES = 3
private const val OBSERVE_INTERVAL_MS = 1200L

/** HAL 操作端到端预算（含开启前快照、开启脚本、回读关联与最终核验）。 */
private const val HAL_OPERATION_BUDGET_NS = 15_000_000_000L

/** Legacy 操作端到端预算（脚本自身 60s 上限，外加前后只读快照余量）。 */
private const val LEGACY_OPERATION_BUDGET_NS = 75_000_000_000L

/** 预留外层 su 退出与结果文件读取余量，Shell 内部预算比进程超时更早结束。 */
private const val SCRIPT_EXIT_MARGIN_MS = 600L

/**
 * 关闭/恢复脚本在 Shell 内部还要用轮询收敛一次，这里为那次轮询留出的额外余量（毫秒）。
 *
 * 预算推导（数值是 A1 基线钉死的行为，只做命名，不改数值）：
 * - 开启：`timeoutMs = min(剩余预算 - SCRIPT_EXIT_MARGIN_MS, 栈上限)`，
 *   `budgetCs = (timeoutMs - SCRIPT_EXIT_MARGIN_MS) / 10`；
 * - 关闭/恢复：`timeoutMs = min(剩余预算 - SCRIPT_EXIT_MARGIN_MS, 栈上限)`，
 *   `budgetCs = (timeoutMs - SHELL_CLOSE_POLL_MARGIN_MS) / 10`。
 *
 * 两处都满足同一条不变量：**Shell 内部 deadline 严格早于外层 su 进程超时**，
 * 于是脚本总有机会自己收尾并打印状态行，而不会被外层直接杀掉。
 * 注意 `timeoutMs` 本身已经比端到端 deadline 提前了 [SCRIPT_EXIT_MARGIN_MS]，
 * 所以关闭路径上 Shell 相对端到端 deadline 的总余量是 600 + 200 = 800ms（开启是 600 + 600 = 1200ms）。
 */
private const val SHELL_CLOSE_POLL_MARGIN_MS = 200L

/** 剩余预算低于该值不再发起新的 USB 写操作（避免续命突破总预算）。 */
private const val MIN_NEW_WRITE_BUDGET_MS = 1_500L

/**
 * `turn_off_gadget.sh` 跑完恢复动作、并自检过当前拓扑之后，报告「没能恢复干净」的固定协议尾缀。
 *
 * HAL 的 `Error: USB mode did not restore cleanly` 与 Legacy 的
 * `Error: USB config did not restore cleanly` 共用这一个尾缀；它是 Shell 协议的稳定部分，
 * 和界面本地化文案（`ScriptMessages` 只翻译展示副本）是两回事。
 */
private const val CLOSE_SELF_CHECK_FAILED_SUFFIX = "did not restore cleanly"

/**
 * 一次关闭派发给后端之后的**执行类别**：只回答「脚本到底跑没跑」，不看具体文案。
 *
 * 之所以需要它：关闭脚本的失败原因分两类，处理方式相反 ——
 * - 脚本真的跑完并自检（[SELF_CHECK_FAILED]）：物理动作已经发生过，可以在快照事实允许时
 *   做一次受控的属性事件补救；
 * - 外层根本没拿到脚本结论（[NOT_DISPATCHED]）：进程被超时杀掉、脚本入口的全局锁被占、
 *   入口守卫拒绝、或没有状态行。这时不能追加任何拓扑写入。
 */
private enum class CloseDispatchOutcome {
    /** 脚本报成功（最终仍以回读的快照事实为准，不以状态行定成败）。 */
    SUCCEEDED,

    /** 脚本跑完恢复动作并自检，报告未能恢复干净。 */
    SELF_CHECK_FAILED,

    /** 外层没拿到脚本结论：没有真正执行关闭。 */
    NOT_DISPATCHED
}

/**
 * 把一次关闭的状态行归到 [CloseDispatchOutcome]。
 *
 * 只有「成功」与「脚本自检失败」两种结果算作关闭动作真的执行过；其余一律按没执行处理。
 */
private fun closeDispatchOutcome(result: String): CloseDispatchOutcome = when {
    result.startsWith("Success") -> CloseDispatchOutcome.SUCCEEDED
    result.trimEnd().endsWith(CLOSE_SELF_CHECK_FAILED_SUFFIX) -> CloseDispatchOutcome.SELF_CHECK_FAILED
    else -> CloseDispatchOutcome.NOT_DISPATCHED
}

/**
 * 某个条目底层文件的占用判定。
 *
 * 三态是刻意的：**「无法确认关联」绝不能退化成「空闲」**。
 * 内核通过 FUSE 视图回报的路径会丢失挂载根（实测 `/storage/emulated/0/...`
 * 被回报成 `/0/...`），所以路径字符串不等**不代表**文件没被占用。
 */
enum class Occupancy {
    /** 已确认没有 LUN 占用介质。 */
    FREE,

    /** 已确认被占用（含本条目自己的装载，以及任何无法排除的占用）。 */
    OCCUPIED,

    /** 无法确认：快照读取失败，或存在占用但无法把任何一条关联到本条目。 */
    UNKNOWN
}

/** 关闭或恢复 USB 模式时的固定恢复目标。 */
enum class UsbRestoreTarget {
    LEGACY,
    CHARGING,
    MTP,
    NO_ADB
}

/**
 * USB 共享的唯一串行入口。
 *
 * 设计要点：
 * - 一个 USB Mutex 保护 ConfigFS 读写、相关选择写入与关联写入；持锁后重新读取最新配置。
 * - 界面只提交动作、观察 StateFlow。
 * - 「选中」只来自持久配置，「实际装载」只来自只读快照，「关联」只来自回读确认的记录。
 *
 * 批量启动在绑定前预装；运行中的单项操作不重新绑定整个 USB。
 */
@OptIn(InternalSerializationApi::class)
class UsbStorageController(
    private val backend: UsbBackend,
    private val store: DiskItemStore,
    private val associations: MountAssociationStore,
    private val fileOps: FileOps,
    private val maxDevices: suspend () -> Int,
    private val bootId: suspend () -> String,
    private val fileOpsMutex: Mutex = Mutex(),
    private val nanoTime: () -> Long = System::nanoTime,
    private val mtpSessionStore: MtpSessionStore = InMemoryMtpSessionStore()
) {
    private val usbMutex = Mutex()
    // 随可信快照更新；写操作在 usbMutex 内捕获一次，不再读文件重选目标。
    private var verifiedMtpSession: StoredMtpSession? = null
    // 关闭脚本和随后的核验都失败时，只在下一次可信快照上判定是否需要手动恢复。
    private var unverifiedStopError: String? = null

    private val _state = MutableStateFlow(UsbStorageState())
    val state: StateFlow<UsbStorageState> = _state.asStateFlow()

    /**
     * 读取真实状态，核对关联，并采纳可确认的选择。
     *
     * 只读取：不 mount、不绑定、不改 ConfigFS。
     */
    suspend fun refresh() = usbMutex.withLock { refreshLocked() }

    /** @return true 表示快照可信；false 表示核验失败（状态已标记为不可信）。 */
    private suspend fun refreshLocked(): Boolean {
        return refreshLockedWithBudget(null)
    }

    private suspend fun refreshLockedWithBudget(timeoutMs: Long?): Boolean {
        // 预算耗尽时不再发起只读子进程：0 超时在运行器里没有明确语义，
        // 也绝不能被 Shell 解释成「不限时」（F03）。只把快照标记为不可信。
        if (timeoutMs != null && timeoutMs <= 0L) {
            invalidateSnapshotLocked()
            return false
        }
        val snapshotResult = backend.readSnapshot(timeoutMs)
        val snapshot = snapshotResult.getOrNull()
        if (snapshot == null) {
            invalidateSnapshotLocked(snapshotResult.exceptionOrNull()?.message)
            return false
        }

        val session = try {
            readMtpSession(snapshot)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 会话记录读取/损坏异常（M01–M04）：USB 物理事实已经核验成功，绝不作废快照，
            // 也不把旧内存会话或损坏会话当作本次恢复目标 —— 只把会话态标成「读取错误」，
            // 由锁内门禁拒绝新开启与拓扑恢复写入；仅做 eject 的 clearResidualMedia 仍可用。
            verifiedMtpSession = null
            val valid = try {
                reconcileAssociations(snapshot)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 连 bootId 都读不到时宁可不采纳任何关联：占用事实按「未关联介质」暴露。
                emptyList()
            }
            adoptSelectionLocked(valid)
            _state.value = _state.value.copy(
                snapshotOk = true,
                snapshotError = null,
                snapshot = snapshot,
                verified = true,
                validAssociations = valid,
                unassociatedLuns = computeUnassociated(snapshot, valid),
                recoveryPending = false,
                pureStorageSession = false,
                mtpSessionPending = true,
                sessionReadError = true,
                interruptedMtpPreparation = false,
                lastError = "Error: Could not clear USB session record"
            )
            return true
        }
        verifiedMtpSession = session
        lastSessionClearError?.let { err ->
            lastSessionClearError = null
            _state.value = _state.value.copy(lastError = err)
        }
        val valid = reconcileAssociations(snapshot)
        adoptSelectionLocked(valid)
        val silentOk = if (snapshot.isHalTemporaryMtpBaseline && session == null) {
            backend.supportsSilentProp()
        } else {
            _state.value.mtpSilentPropSupported
        }
        val pending = needsStopRecovery(snapshot, unverifiedStopError, session)
        unverifiedStopError = null
        _state.value = _state.value.copy(
            snapshotOk = true,
            snapshotError = null,
            snapshot = snapshot,
            verified = true,
            validAssociations = valid,
            unassociatedLuns = computeUnassociated(snapshot, valid),
            recoveryPending = pending,
            mtpSilentPropSupported = silentOk,
            pureStorageSession = session?.usesNoAdbBaseline == true,
            mtpSessionPending = session != null && !snapshot.isSharing,
            interruptedMtpPreparation = session?.baseKind == SessionBaseKind.MTP.wire &&
                snapshot.interruptedMtpPreparation(session.expectedVidPid),
            // 正常读取到会话（含「确实没有会话」）即恢复：下一次刷新自动消除读取错误标记。
            sessionReadError = false
        )
        return true
    }

    private suspend fun readMtpSession(snapshot: UsbGadgetSnapshot): StoredMtpSession? {
        val stored = withContext(Dispatchers.IO) { mtpSessionStore.read() }
        if (stored == null) {
            if (verifiedMtpSession != null) throw IOException("Missing active MTP session")
            return null
        }
        val currentBoot = bootId()
        if (currentBoot.isBlank()) throw IOException("Unknown boot ID")
        if (stored.bootId != currentBoot || mtpBaselineRestored(snapshot, stored)) {
            try {
                withContext(Dispatchers.IO) { mtpSessionStore.clear() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                lastSessionClearError = "Error: Could not clear USB session record"
                return stored
            }
            return null
        }
        if (!snapshot.halManaged) throw IOException("MTP session requires HAL")
        return stored
    }

    private var lastSessionClearError: String? = null

    /** 外部已接管的稳定真 MTP（可无 ADB 或带 ADB）；只用于让出私有 f000_charge 意图，不授权拓扑写入。 */
    private fun isExternalMtpTakeover(s: UsbGadgetSnapshot): Boolean {
        val expectedPid = if (s.fwAdbEnabled == true) "0x2717:0xff48" else "0x2717:0xff40"
        return s.halManaged && s.udcBound && !s.managedLinkPresent &&
            s.vidPid.equals(expectedPid, ignoreCase = true) &&
            s.mtpLinkCount == 1 && s.transferLinkPresent &&
            s.adbLinkPresent == (s.fwAdbEnabled == true) &&
            !s.ptpLinkPresent && !s.otherFunctionPresent &&
            s.vendorUsbConfig != "mass_storage" && s.persistVendorUsbConfig in setOf("", "adb") &&
            s.persistSysUsbConfig in setOf("none", "adb") &&
            s.fwCurrentFunctions == "MTP" && s.fwCurrentApplied == true &&
            !s.isSharing
    }

    /** 仅由显式用户动作调用：外部真 MTP 稳定接管时结束旧 f000_charge 私有记录，绝不写 USB 拓扑。 */
    private suspend fun yieldChargeSessionIfExternalMtp(
        before: UsbGadgetSnapshot,
        after: UsbGadgetSnapshot?,
        fixed: StoredMtpSession?
    ): String? {
        if (fixed == null || fixed.baseKind != SessionBaseKind.NO_ADB.wire || after == null ||
            !before.halManaged || before.isSharing || after.isSharing ||
            before.vidPid != after.vidPid ||
            !isExternalMtpTakeover(before) || !isExternalMtpTakeover(after) || after.luns.any { it.hasMedia }
        ) return null
        val currentBoot = try {
            bootId()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            ""
        }
        if (currentBoot.isBlank() || currentBoot != fixed.bootId) return null
        return try {
            val unchanged = withContext(Dispatchers.IO) { mtpSessionStore.read() } == fixed
            if (!unchanged) return null
            withContext(Dispatchers.IO) { mtpSessionStore.clear() }
            verifiedMtpSession = null
            _state.value = _state.value.copy(
                mtpSessionPending = false,
                pureStorageSession = false,
                recoveryPending = false
            )
            null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            "Error: Could not clear USB session record"
        }
    }

    private suspend fun saveSession(session: StoredMtpSession): Boolean {
        try {
            withContext(Dispatchers.IO) {
                mtpSessionStore.write(session)
                if (mtpSessionStore.read() != session) throw IOException("USB session not persisted")
            }
            verifiedMtpSession = session
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            invalidateSnapshotLocked("Error: Could not verify USB state")
            return false
        }
    }

    /**
     * 把已核验的会话映射成纯函数输入：null → 无会话，非空 → 有效会话。
     *
     * 会话文件的读取异常/损坏在 [refreshLockedWithBudget] 里被降级成 `sessionReadError`：
     * 物理快照照常可信，但 [verifiedMtpSession] 已被置空，于是这里只剩「有/无」两态；
     * 读取异常期间新开启与显式恢复由锁内门禁拒绝，不会被折叠成「无会话 → 充电」。
     */
    private fun sessionInputOf(session: StoredMtpSession?): UsbSessionInput =
        if (session == null) UsbSessionInput(SessionInputStatus.NONE)
        else UsbSessionInput(SessionInputStatus.VALID, session.baseKind)

    /**
     * 开启计划 → 需要落盘的会话基线类型。
     *
     * null 表示该计划不写会话记录：只有 Legacy（没有 HAL 会话）；HAL 的
     * [UsbPlanKind.VENDOR_CHARGING] 也要落盘恢复意图（`vendor_charging`），
     * 这样进程被杀后仍能知道要收回厂商充电基线。
     */
    private fun sessionBaseKindFor(plan: UsbPlanKind): SessionBaseKind? = when (plan) {
        UsbPlanKind.LEGACY_RELINK -> null
        UsbPlanKind.VENDOR_CHARGING -> SessionBaseKind.VENDOR_CHARGING
        UsbPlanKind.FRAMEWORK_TEMPORARY_MTP -> SessionBaseKind.MTP
        UsbPlanKind.PURE_STORAGE_CHARGE -> SessionBaseKind.NO_ADB
        UsbPlanKind.PURE_STORAGE_TEMPORARY_MTP -> SessionBaseKind.MTP_NO_ADB
    }

    /**
     * 固定开启计划 → 本次请求必须携带的 HAL 基线参数。
     *
     * 计划与会话参数**同源派生**，不会出现「计划是 A、参数是 B」：
     * - Legacy（无会话）与 [UsbPlanKind.VENDOR_CHARGING] 一律不带参数：后者虽然落了
     *   `vendor_charging` 会话记录，但**绝不能把 `vendor_charging` 传给 Shell** ——
     *   `mtpBase == null` 时 `RootManager.turnOnApp` 走原有 `turn_on_gadget.sh` 厂商组合路径，
     *   不会进 `pure_storage.sh`；
     * - 其余计划只能带同一计划生成的会话基线，基线类型对不上时宁可不带，也不切换成另一种计划的参数。
     */
    private fun startMtpBase(plan: UsbPlanKind, session: StoredMtpSession?): MtpBaseSpec? {
        if (plan == UsbPlanKind.LEGACY_RELINK || plan == UsbPlanKind.VENDOR_CHARGING) return null
        val expected = sessionBaseKindFor(plan) ?: return null
        if (session == null || session.baseKind != expected.wire) return null
        return MtpBaseSpec(
            session.origVendorConfig, session.expectedVidPid, session.baseKind,
            session.origPersistSys, session.origMtpLink
        )
    }

    /**
     * 构造一次关闭/恢复的不可变请求，保证「恢复目标 ↔ 会话恢复参数」不脱节。
     *
     * - 会话目标（[UsbRestoreTarget.MTP] / [UsbRestoreTarget.NO_ADB]）：参数只来自本次锁内
     *   固定的会话记录；
     * - 非会话目标（[UsbRestoreTarget.CHARGING] / [UsbRestoreTarget.LEGACY]）：本就不该带会话参数
     *   （Legacy 没有 HAL 会话，充电基线不落会话），即使调用方误传也不转发 ——
     *   杜绝「目标写着充电、脚本却按 MTP 恢复」。
     */
    private fun stopRequest(
        target: UsbRestoreTarget,
        recover: Boolean,
        timeoutMs: Long,
        budgetCs: Long?,
        mtpSession: StoredMtpSession?
    ): UsbStopRequest {
        val sessionTarget = target == UsbRestoreTarget.MTP || target == UsbRestoreTarget.NO_ADB
        return UsbStopRequest(
            target = target,
            recover = recover,
            timeoutMs = timeoutMs,
            budgetCs = budgetCs,
            mtpRestore = if (sessionTarget) mtpSession?.toSpec() else null
        )
    }

    /** 关闭或恢复操作的固定恢复目标：一旦选定，本次操作内不再改变（规则统一在 [UsbStrategyResolver]）。 */
    private fun resolveRestoreTarget(snapshot: UsbGadgetSnapshot, session: StoredMtpSession?): UsbRestoreTarget {
        // vendor_charging 会话锁定为充电目标：即使解析器的映射以后变化，也绝不按 MTP / F000 恢复。
        if (session?.isVendorCharging == true) return UsbRestoreTarget.CHARGING
        return UsbStrategyResolver.restoreTarget(snapshot, sessionInputOf(session))
    }

    private fun mtpBaselineRestored(s: UsbGadgetSnapshot, session: StoredMtpSession): Boolean = when {
        // 厂商组合基线：有效厂商属性基础值、无受管链接、LUN 全空、有 ADB 链接、无 MTP/PTP PID 冲突。
        session.isVendorCharging -> halBaselineRestored(s)
        session.usesNoAdbBaseline ->
            s.halNoAdbBaselineRestored(
                session.expectedVidPid, session.origVendorConfig,
                session.origPersistSys, session.expectedFunction
            )
        else -> s.vendorUsbConfig == session.origVendorConfig && s.halMtpBaselineRestored(session.expectedVidPid)
    }

    /**
     * HAL 模式恢复完成判据：有效厂商组合为基础值、无受管链接、无残留介质、
     * 有 ADB 链接、UDC 已绑定且无已知 MTP/PTP PID 冲突。满足则清除旧 pending 标记。
     */
    private fun halBaselineRestored(snapshot: UsbGadgetSnapshot): Boolean =
        snapshot.halBaseTopologyOk && snapshot.luns.none { it.hasMedia }

    /**
     * 把快照标记为不可信。
     *
     * 设备写入之后若发生异常或协程取消，刷新会被跳过，旧快照就与设备实际状态
     * 脱节。此时必须显式失效，让界面显示「无法核验」而不是继续展示过期事实
     * —— 否则用户会基于错误信息做删除/覆盖判断。
     */
    private fun invalidateSnapshotLocked(
        reason: String? = "Error: USB state is unknown after an interrupted operation"
    ) {
        _state.value = _state.value.copy(
            snapshotOk = false,
            snapshotError = reason,
            snapshot = null,
            verified = true,
            unassociatedLuns = emptyList(),
            validAssociations = emptyList()
        )
    }

    /**
     * 每次恢复先读内核，再核对关联（决策 B 规则 3）。
     *
     * 任一条不成立即丢弃该关联：LUN 不存在、LUN 为空、内核回报的路径与
     * `observedBackings` 原文或其规范化别名均不一致、ro/cdrom 变化、或 bootId 不同。
     *
     * 「丢弃」的准确含义（两种「记录」要分清）：
     * - **用户的镜像记录与选择（DiskItem）一律不改写** —— 丢弃关联不等于取消选择，
     *   更不等于删除条目；界面只把它显示成「未装载」。
     * - 关联存储里那条**已失效的运行时事实会被清掉**，免得它继续参与后续判定
     *   （内核在不同挂载命名空间下可能改变路径前缀形态，如主机打开后由
     *   `/storage/emulated/0/...` 变为 `/0/...`）。
     */
    private suspend fun reconcileAssociations(snapshot: UsbGadgetSnapshot): List<MountAssociation> {
        val currentBootId = bootId()
        val stored = associations.current()

        // 设备重启后整份关联失效（规则 2）。
        if (stored.bootId != currentBootId) {
            if (stored.associations.isNotEmpty()) {
                associations.clearAll()
            }
            return emptyList()
        }

        val kept = stored.associations.filter { association ->
            val lun = snapshot.luns.firstOrNull { it.lunId == association.lunId }
            lun != null &&
                lun.hasMedia &&
                backingMatchesObserved(lun.backingPath, association.observedBackings) &&
                lun.readOnly == association.readOnly &&
                lun.cdrom == association.cdrom
        }

        // 清掉已失效的条目，避免它们继续影响后续判定。
        val dropped = stored.associations - kept.toSet()
        dropped.forEach { associations.clearLun(it.lunId) }
        return kept
    }

    /** 内核回报的 backing 与任一已观测形态指向同一目标即视为匹配（仍排除不同文件）。 */
    private fun backingMatchesObserved(current: String, observedBackings: List<String>): Boolean =
        current in observedBackings || observedBackings.any { BackingPath.sameTarget(it, current) }

    /**
     * 把仍被内核占用且关联成立的镜像采纳为「已选中」。
     *
     * 此处按 LUN 槽位与已核验关联记录匹配介质，不依赖 backing 路径字符串相等（挂载命名空间变化时路径可能不同）。
     */
    private suspend fun adoptSelectionLocked(
        valid: List<MountAssociation>
    ) {
        if (valid.isEmpty()) return

        val targetIds: Set<java.util.UUID> = valid.map { it.itemId }.toSet()
        store.mutate { items ->
            var changed = false
            val updated = items.map { item ->
                if (item.isHidden || item.isSelected || item.id !in targetIds) return@map item
                changed = true
                item.copy(isSelected = true)
            }
            if (changed) updated else null
        }
    }

    /** 读取持久选择中未隐藏的条目（调用方负责排序）。 */
    private suspend fun selectedItems(): List<DiskItem> =
        store.items().filter { it.isSelected && !it.isHidden }

    /** 保存单个条目的选择状态。共享运行时由挂载/弹出结果决定。 */
    suspend fun setSelected(item: DiskItem, selected: Boolean): String = usbMutex.withLock {
        // 关闭态点击若排在启动后才获得锁，已是过期操作，不能只改选择却漏掉实际挂载。
        if (_state.value.isSharing) return@withLock "Success"
        val limit = maxDevices()
        var result = "Success"
        // 数量检查与选择写入共用最新列表；重复勾选、取消勾选不占新增名额。
        store.mutate { items ->
            val current = items.firstOrNull { it.id == item.id } ?: return@mutate null
            if (current.isSelected == selected) return@mutate null
            if (selected && !current.isHidden && items.count { it.isSelected && !it.isHidden } >= limit) {
                result = "Error: Selection exceeds LUN limit ($limit)"
                null
            } else {
                items.map { if (it.id == current.id) it.copy(isSelected = selected) else it }
            }
        }
        result
    }

    /** 只改本次字段，不能用弹窗/点击时的整条旧记录覆盖并发保存的配置。 */
    private suspend fun updateItem(item: DiskItem, transform: (DiskItem) -> DiskItem) {
        store.mutate { items -> items.map { if (it.id == item.id) transform(it) else it } }
    }

    /** 配置编辑与 USB 写入互斥，提交时重新核验，弹窗打开时的 enabled 不作安全依据。 */
    suspend fun editItem(item: DiskItem, transform: (DiskItem) -> DiskItem): String = usbMutex.withLock {
        if (!refreshLocked() || occupancyOf(item) != Occupancy.FREE) {
            return@withLock "Error: Cannot confirm the image is not in use"
        }
        updateItem(item, transform)
        "Success"
    }

    /**
     * 启动共享。
     *
     * 镜像在**绑定之前**由脚本一次装好，主机首次枚举就看到完整设备；
     * 前置校验失败时在影响 USB 之前就返回。
     * 一旦发生过设备写操作，**无论成功失败都必须重新核验** —— 否则部分失败后
     * 界面会继续显示旧状态（例如「已关闭」而实际上 A 已挂载）。
     */
    suspend fun startSharing(selected: List<DiskItem>? = null): String = usbMutex.withLock {
        _state.value = _state.value.copy(busy = true, lastError = null)
        var wroteDevice = false
        val startedNs = nanoTime()
        try {
            // 启动顺序与列表一致，同一份列表同时用于预装和建立 LUN 关联。
            val visible = (selected ?: selectedItems()).filter { !it.isHidden }.sortedWith(DiskItemOrder)
            val error = validateSelection(visible)
            if (error != null) return@withLock error

            // 启动前必须在串行区内重新核验。内核状态可能已被外部改变（另一个
            // 工具、上一次异常收尾），而「无法核验」绝不能当成「已停止」——
            // 那会在仍占用的情况下再写一次 USB 配置。
            if (!refreshLockedWithBudget(RootManager.USB_SNAPSHOT_TIMEOUT_MS)) {
                val e = "Error: Could not verify USB state"
                _state.value = _state.value.copy(lastError = e)
                return@withLock e
            }
            // 会话记录读取/损坏异常期间绝不新开启：没有可信的恢复目标就不能再叠一层拓扑写入。
            if (_state.value.sessionReadError) {
                val e = "Error: Could not clear USB session record"
                _state.value = _state.value.copy(lastError = e)
                return@withLock e
            }
            val preSnapshot = _state.value.snapshot!!
            if (preSnapshot.usbModeConflict) return@withLock "Error: USB mode conflict"
            val isHal = preSnapshot.halManaged
            val deadlineNs = startedNs + if (isHal) HAL_OPERATION_BUDGET_NS else LEGACY_OPERATION_BUDGET_NS
            // 仍有介质占用（未关联的残留）时不能启动：脚本会拒绝，这里给出明确原因。
            val stray = preSnapshot.luns.count { it.hasMedia }
            if (stray > 0) {
                val e = "Error: A LUN still holds media (turn USB sharing off first)"
                _state.value = _state.value.copy(lastError = e)
                return@withLock e
            }

            if (isHal && preSnapshot.isSharing) {
                val e = "Error: Recover USB mode before enabling sharing"
                _state.value = _state.value.copy(lastError = e)
                return@withLock e
            }
            // 外部已稳定接管为系统真 MTP 且无残留介质时，开启动作本身结束旧 f000_charge 私有意图。
            yieldChargeSessionIfExternalMtp(preSnapshot, preSnapshot, verifiedMtpSession)?.let { err ->
                _state.value = _state.value.copy(lastError = err)
                return@withLock err
            }
            // 上次会话关闭未完全收敛且无残留介质时，开启前先自动完成恢复目标，无需额外恢复按钮。
            if (_state.value.recoveryRequired) {
                wroteDevice = true
                val fixedSession = verifiedMtpSession
                val target = resolveRestoreTarget(preSnapshot, fixedSession)
                val rec = runExplicitRecoveryOnce(deadlineNs, isHal, target, fixedSession)
                if (!rec.startsWith("Success")) return@withLock rec
                refreshLockedWithBudget(snapshotBudgetMs(deadlineNs))
                if (_state.value.recoveryRequired) return@withLock budgetExhaustedError(deadlineNs)
            }
            var sessionForStart: StoredMtpSession? = null
            // 准入与会话基线类型统一由 UsbStrategyResolver 判定：界面 startBlockReason 与这里锁内准入
            // 共用同一份原因码核心，不再各自维护一套规则。恢复块之后一律用刷新后的最新快照 ——
            // 恢复完成后统一使用刷新后的最新快照判断后续分支，避免引用恢复前捕获的旧快照。
            val admission = _state.value
            val admissionSnapshot = admission.snapshot
                ?: return@withLock "Error: Could not verify USB state"
            val singleOpticalIso = visible.singleOrNull()?.let { it.mode == "ISO" && it.cdrom } == true
            // 本次开启的固定计划：由锁内准入唯一决定，之后的请求对象与 HAL 基线参数都从它派生。
            // 计划、介质列表、超时与 Shell 预算一起构成不可变请求，后端不得再猜或换另一种策略。
            val startPlan: UsbPlanKind = when (val decision = UsbStrategyResolver.resolveStart(
                snapshot = admissionSnapshot,
                snapshotOk = admission.snapshotOk,
                mtpSilentPropSupported = admission.mtpSilentPropSupported,
                session = sessionInputOf(verifiedMtpSession),
                recoveryRequired = admission.recoveryRequired,
                isSharing = admission.isSharing,
                selectedHasValidSingleOpticalIso = singleOpticalIso
            )) {
                is UsbDecision.AllowStart -> {
                    val baseKind = sessionBaseKindFor(decision.plan)
                    if (baseKind != null) {
                        val curBoot = bootId()
                        if (curBoot.isBlank()) return@withLock "Error: Could not verify USB state"
                        sessionForStart = StoredMtpSession(
                            curBoot, admissionSnapshot.vendorUsbConfig, admissionSnapshot.vidPid,
                            baseKind.wire,
                            if (baseKind == SessionBaseKind.MTP) "" else admissionSnapshot.persistSysUsbConfig,
                            // 只有两种 F000 无 ADB 基线才是「原拓扑为假 MTP 链接」；
                            // vendor_charging 基线必须是 origMtpLink=false（原持久偏好 adb），
                            // 否则 MtpBaseSpec 的 init 会直接拒绝。
                            baseKind == SessionBaseKind.NO_ADB || baseKind == SessionBaseKind.MTP_NO_ADB
                        )
                    }
                    decision.plan
                }
                is UsbDecision.Reject -> {
                    val e = decision.reason
                    // 纯存储「需要恰好一个 ISO」由界面状态原因码呈现，此处不重复写入 lastError。
                    if (e != UsbStrategyResolver.ReasonCodes.PURE_STORAGE_REQUIRES_ONE_ISO) {
                        _state.value = _state.value.copy(lastError = e)
                    }
                    return@withLock e
                }
                is UsbDecision.AllowStop -> {
                    // resolveStart 只在 recoveryRequired 时返回 AllowStop（先恢复再重试），
                    // 而上面的自动恢复块已经执行并复核过 recoveryRequired，走到这里说明恢复目标仍未达成。
                    return@withLock "Error: Could not verify USB state"
                }
                // 开启路径不会产生 EjectOnly / NoOpAlreadySatisfied / ReadOnlyVerify，按核验失败兜底。
                else -> return@withLock "Error: Could not verify USB state"
            }

            if (remainingMs(deadlineNs) - SCRIPT_EXIT_MARGIN_MS < MIN_NEW_WRITE_BUDGET_MS) {
                val e = "Error: USB operation timed out before enabling sharing"
                _state.value = _state.value.copy(lastError = e)
                return@withLock e
            }
            if (sessionForStart != null && !saveSession(sessionForStart)) {
                return@withLock "Error: Could not verify USB state"
            }
            val scriptBudget = remainingMs(deadlineNs) - SCRIPT_EXIT_MARGIN_MS
            if (scriptBudget < MIN_NEW_WRITE_BUDGET_MS) return@withLock budgetExhaustedError(deadlineNs)
            wroteDevice = true
            val onTimeoutMs = minOf(scriptBudget, if (isHal) RootManager.USB_HAL_TURN_TIMEOUT_MS else RootManager.USB_LEGACY_TURN_TIMEOUT_MS)
            // Shell 内部预算：比外层进程超时再早 SCRIPT_EXIT_MARGIN_MS 结束（HAL 才有 cs 预算，Legacy 恒为 null）。
            val onBudgetCs = if (isHal) (onTimeoutMs - SCRIPT_EXIT_MARGIN_MS) / 10L else null
            val turnedOn = backend.turnOnGadget(
                UsbPlanRequest(
                    plan = startPlan,
                    selected = visible,
                    timeoutMs = onTimeoutMs,
                    budgetCs = onBudgetCs,
                    mtpBase = startMtpBase(startPlan, sessionForStart)
                )
            )
            if (!turnedOn.startsWith("Success")) {
                refreshLockedWithBudget(snapshotBudgetMs(deadlineNs))
                val s = _state.value.snapshot
                if (sessionForStart == null && s != null && s.halManaged && s.luns.none { it.hasMedia } &&
                    !halBaselineRestored(s) && !s.isSharing && !s.systemModeActive) {
                    _state.value = _state.value.copy(recoveryPending = true)
                }
                _state.value = _state.value.copy(lastError = turnedOn)
                return@withLock turnedOn
            }

            // 脚本按顺序把镜像装进 LUN 0..n-1；回读确认后逐条建立关联。
            val unconfirmed = recordAssociationsAfterStart(visible, deadlineNs)

            val verified = refreshLockedWithBudget(snapshotBudgetMs(deadlineNs))
            if (unconfirmed.isNotEmpty()) {
                // 设备已写入但回读没确认：不能报成功。界面会显示核验失败与未关联介质，
                // 用户不会误以为可以安全地再次挂载同一镜像。
                val e = "Error: Could not confirm ${unconfirmed.size} of ${visible.size} images"
                _state.value = _state.value.copy(lastError = e)
                return@withLock e
            }
            val final = _state.value.snapshot
            val halReady = when {
                !isHal -> true
                final == null -> false
                sessionForStart?.usesNoAdbBaseline == true -> final.isPureStorage &&
                    final.udcBound && final.fwCurrentFunctions == "CHARGING" &&
                    final.fwCurrentApplied == true && final.fwAdbEnabled == false &&
                    final.luns.singleOrNull()?.let { it.hasMedia && it.readOnly && it.cdrom } == true
                else -> final.halManaged && final.vendorUsbConfig == "mass_storage" &&
                    final.adbLinkPresent && !final.transferLinkPresent && !final.otherFunctionPresent &&
                    final.luns.count { it.hasMedia } == visible.size
            }
            if (!verified || !_state.value.isSharing || !halReady || visible.any { !isMounted(it) }) {
                val e = "Error: Could not verify USB state after starting sharing"
                _state.value = _state.value.copy(lastError = e)
                return@withLock e
            }
            if (turnedOn.contains("waiting-host")) return@withLock "Success:waiting-host"
            "Success"
        } catch (t: Throwable) {
            // 已经写过设备却中断：快照不再可信，必须显式失效而不是留着旧值。
            if (wroteDevice) invalidateSnapshotLocked()
            throw t
        } finally {
            _state.value = _state.value.copy(busy = false)
        }
    }

    /**
     * 批量启动后一次性回读并建立关联。
     *
     * 脚本按顺序装入 LUN 0..n-1，所以每个条目的 LUN 是已知的；只需要读一次快照，
     * 把每条 LUN 上**实际观测到**的原文记录下来。任何一条读不到就不为它建关联
     * —— 没有内核事实就不猜测。
     *
     * @return 没能确认的条目。**必须由调用方报出**：静默跳过会让界面显示成功，
     *   而用户看不到自己以为已共享的镜像其实没有关联，再次挂载就可能重复占用。
     */
    private suspend fun recordAssociationsAfterStart(visible: List<DiskItem>, deadlineNs: Long): List<DiskItem> {
        if (visible.isEmpty()) return emptyList()
        val snapshotTimeout = snapshotBudgetMs(deadlineNs)
        val snapshot = backend.readSnapshot(timeoutMs = snapshotTimeout).getOrNull() ?: return visible
        val currentBootId = bootId()
        val unconfirmed = mutableListOf<DiskItem>()
        visible.forEachIndexed { index, item ->
            val lun = snapshot.luns.firstOrNull { it.lunId == index.toString() && it.hasMedia }
            // R05: verify kernel backing actually targets the requested image (allow FUSE
            // aliases via BackingPath.sameTarget, reject A requested / B observed).
            if (lun == null || lun.readOnly != (item.cdrom || item.effectiveReadOnly()) ||
                lun.cdrom != item.cdrom ||
                !BackingPath.sameTarget(BackingPath.of(item), lun.backingPath)
            ) {
                unconfirmed += item
                return@forEachIndexed
            }
            associations.record(
                MountAssociation(
                    itemId = item.id,
                    requestPath = BackingPath.of(item) ?: "",
                    gadget = GADGET_NAME,
                    function = FUNCTION_NAME,
                    lunId = lun.lunId,
                    observedBackings = listOf(lun.backingPath),
                    readOnly = lun.readOnly,
                    cdrom = lun.cdrom,
                    bootId = currentBootId
                )
            )
            updateItem(item) { it.copy(isSelected = true) }
        }
        return unconfirmed
    }

    /**
     * 在 USB 串行区内重新确认「可以安全修改 USB 配置」，然后执行 [block]。
     *
     * 设置页原先只依据界面上的 `isSharing == false` 就写仓库。界面状态可能是
     * 过期的，更关键的是**核验失败**（无法读到内核）并不等于「已停止」——
     * 此时修改 LUN 上限或 USB 标识会作用在一个未知状态的设备上。
     *
     * @return null 表示已执行；非 null 是拒绝原因
     */
    suspend fun withUsbConfigWritable(block: suspend () -> Unit): String? = usbMutex.withLock {
        _state.value = _state.value.copy(busy = true, lastError = null)
        try {
            if (!refreshLocked()) {
                val e = "Error: Could not verify USB state"
                _state.value = _state.value.copy(lastError = e)
                return@withLock e
            }
            // 仍有介质占用时不允许改配置：改上限会改变哪些槽位会被发布。
            val occupied = _state.value.snapshot?.luns?.count { it.hasMedia } ?: 0
            if (_state.value.isSharing || occupied > 0) {
                val e = "Error: Turn USB sharing off before changing USB settings"
                _state.value = _state.value.copy(lastError = e)
                return@withLock e
            }
            block()
            null
        } finally {
            _state.value = _state.value.copy(busy = false)
        }
    }

    /**
     * 在 USB 串行区内重新读取真实状态，并把**占用事实**交给 [block] 执行。
     *
     * 与 [withUsbConfigWritable] 的区别：这里**不**要求状态可核验，也**不**要求
     * 未共享。目录设置只写 DataStore，不改任何 USB 配置，也不动已挂载 LUN 的
     * configfs `file`；是否允许由调用方按 `LibraryGate` 的规则判定（状态未知时允许）。
     *
     * 存在的意义是**把门禁判定与提交放进同一个短串行区**：SAF 校验可能持续数秒，
     * 若先在区外判定、再在区外提交，校验期间用户启动共享就会在被判定为「空闲」之后
     * 完成换库，违反「共享时禁止换目录」。
     *
     * 传给 [block] 的 [UsbSerialOccupancy] 不含 `busy`：区内的 busy 只代表本次调用
     * 自己，调用方判门禁时不应把它算成「别的操作在跑」。
     *
     * [block] 运行期间本控制器不可被其他 USB 操作插入；因此块内只做短操作
     * （写设置、释放/持久化授权），慢速枚举留在区外。
     *
     * @return [block] 的返回值
     */
    suspend fun <T> withUsbSerialOccupancy(block: suspend (UsbSerialOccupancy) -> T): T = usbMutex.withLock {
        _state.value = _state.value.copy(busy = true, lastError = null)
        try {
            // 重新读内核：本地状态可能已被外部变化（拔插、主机挂载）超越。
            // 读取失败也不拒绝 —— 状态未知不是「已确认占用」的证据。
            refreshLocked()
            val state = _state.value
            block(
                UsbSerialOccupancy(
                    snapshotOk = state.snapshotOk,
                    isSharing = state.isSharing,
                    anyLunHasMedia = state.anyLunHasMedia
                )
            )
        } finally {
            _state.value = _state.value.copy(busy = false)
        }
    }

    /**
     * 停止共享。
     *
     * 遇主机锁定立即停止后续关闭，不自动强制弹出，也不谎报关闭。
     * 在 HAL 模式下，若设备未在共享、无残留介质且不处于待恢复状态（例如用户正常开着系统 MTP），
     * 直接幂等返回 Success，绝不改动用户当前的系统 USB 功能。
     *
     * @param chargeOnly 改选「仅充电」：`f000_mtp` 会话在弹出介质或关闭设备**之前**把磁盘记录
     *   原子改写为 `f000_charge`，于是即便中途进程被杀，重启后也只会恢复充电而不会重放 MTP 授权。
     */
    suspend fun stopSharing(chargeOnly: Boolean = false): String =
        stopSharingInternal(explicitRecover = false, chargeOnly = chargeOnly)

    /** 执行一次受控会话恢复（供开启前自动收尾与后端恢复测试调用，不嵌套自动重发）。 */
    suspend fun recoverUsbMode(): String =
        stopSharingInternal(explicitRecover = true)

    /**
     * 弹出未关联的残留介质（只弹出介质，保持当前系统 USB 模式不变）。
     * 正在共享时只处理未关联槽位，绝不影响已关联镜像、不关闭共享。
     */
    suspend fun cleanupResidualAndRecover(): String =
        cleanupMedia(unassociatedOnly = false)

    /** 单独弹出操作即使在排队期间状态变化，也不能升级为关闭共享。 */
    suspend fun ejectUnassociatedMedia(): String = cleanupMedia(unassociatedOnly = true)

    /**
     * 仅弹出残留介质，系统 USB 模式保持现状。
     */
    suspend fun clearResidualMedia(): String = usbMutex.withLock {
        _state.value = _state.value.copy(busy = true, lastError = null)
        var wroteDevice = false
        var ejectedCount = 0
        val startedNs = nanoTime()
        try {
            if (!refreshLocked()) return@withLock "Error: Could not verify USB state"
            val pre = _state.value.snapshot!!
            val fixedSession = verifiedMtpSession
            if (_state.value.isSharing) {
                val e = "Error: USB sharing is already active with different media"
                _state.value = _state.value.copy(lastError = e)
                return@withLock e
            }
            if (_state.value.usbModeConflict) return@withLock "Error: USB mode conflict"
            val isHal = pre.halManaged
            val deadlineNs = startedNs + if (isHal) HAL_OPERATION_BUDGET_NS else LEGACY_OPERATION_BUDGET_NS
            for (lun in pre.luns.filter { it.hasMedia }) {
                val t = lunWriteBudgetMs(deadlineNs, isHal, capMs = 8_000L)
                    ?: return@withLock budgetExhaustedError(deadlineNs)
                wroteDevice = true
                val result = backend.ejectItem(lun.lunId, timeoutMs = t)
                if (!result.startsWith("Success")) {
                    refreshLockedWithBudget(snapshotBudgetMs(deadlineNs))
                    _state.value = _state.value.copy(lastError = result)
                    return@withLock result
                }
                ejectedCount++
            }
            if (wroteDevice) associations.clearAll()
            val refreshed = refreshLockedWithBudget(snapshotBudgetMs(deadlineNs))
            if (!refreshed) return@withLock "Error: Could not verify USB state"
            val after = _state.value.snapshot
            if (after != null && after.luns.none { it.hasMedia }) {
                if (ejectedCount > 0) {
                    yieldChargeSessionIfExternalMtp(pre, after, fixedSession)?.let { err ->
                        _state.value = _state.value.copy(lastError = err)
                        return@withLock err
                    }
                }
                _state.value = _state.value.copy(lastError = null)
                "Success"
            } else {
                val e = "Error: A LUN still holds media (eject it before stopping)"
                _state.value = _state.value.copy(lastError = e)
                e
            }
        } catch (t: Throwable) {
            if (wroteDevice) invalidateSnapshotLocked()
            throw t
        } finally {
            _state.value = _state.value.copy(busy = false)
        }
    }

    /**
     * 显式确认后的会话记录自愈与介质清理出口（供 UI 确认弹窗调用，单 `usbMutex` 事务完成）。
     *
     * 与 [refresh] 严格区分：刷新绝不删除读取异常的会话文件。确认动作在同一串行区内按序执行：
     * 1. 重新核验快照并确认仍处于 `sessionReadError`（若弹窗期间记录已恢复可读，直接返回 Success，
     *    不删记录、不执行任何设备写入）；
     * 2. 非 F000 的普通共享态（9015）拒绝清记录；HAL F000 帧允许在本次事务内只做纯弹出介质
     *    （旁路 F000 冲突/共享守卫，绝不调用 `turnOff` 或改写拓扑）；
     * 3. 先对残留介质执行安全弹出并回读确认介质已全部为空（无介质时跳过弹出，零设备写）；
     *    **弹出失败或仍有介质时不删记录、保留 `sessionReadError=true`**，让用户可直接重试本入口；
     * 4. 介质确认已空后，要求当前 bootId 非空，调用 `mtpSessionStore.clear()` 并回读为 null，
     *    成功后才清除 `sessionReadError` 并返回 Success；清理失败保留 `sessionReadError=true`。
     */
    suspend fun resetSessionRecordAndCleanMedia(): String = usbMutex.withLock {
        _state.value = _state.value.copy(busy = true, lastError = null)
        var wroteDevice = false
        val startedNs = nanoTime()
        try {
            if (!refreshLockedWithBudget(RootManager.USB_SNAPSHOT_TIMEOUT_MS)) {
                return@withLock "Error: Could not verify USB state"
            }
            if (!_state.value.sessionReadError) {
                // 弹窗停留期间记录已恢复可读：不删除用户的恢复意图，也不对共享中的介质做任何动作。
                return@withLock "Success"
            }
            val pre = _state.value.snapshot
                ?: return@withLock "Error: Could not verify USB state"
            val pureFrameBypass = pre.halManaged && pre.idProduct == "f000"
            if (_state.value.isSharing && !pureFrameBypass) {
                val e = "Error: USB sharing is already active with different media"
                _state.value = _state.value.copy(lastError = e)
                return@withLock e
            }
            if (_state.value.usbModeConflict && !pureFrameBypass) {
                return@withLock "Error: USB mode conflict"
            }
            val currentBoot = try {
                bootId()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ""
            }
            if (currentBoot.isBlank()) {
                val e = "Error: Could not clear USB session record"
                _state.value = _state.value.copy(lastError = e)
                return@withLock e
            }

            // 先安全弹出并回读确认介质为空：只有确认介质无残留后才允许放弃本地恢复记录。
            val deadlineNs = startedNs + if (pre.halManaged) HAL_OPERATION_BUDGET_NS else LEGACY_OPERATION_BUDGET_NS
            var ejectedAny = false
            for (lun in pre.luns.filter { it.hasMedia }) {
                val t = lunWriteBudgetMs(deadlineNs, pre.halManaged, capMs = 8_000L)
                    ?: return@withLock budgetExhaustedError(deadlineNs)
                wroteDevice = true
                val result = backend.ejectItem(lun.lunId, timeoutMs = t)
                if (!result.startsWith("Success")) {
                    // 记录尚未清除；刷新若确认会话仍不可读则保持 sessionReadError=true，
                    // 若恰好恢复可读则沿用刷新结果（verifiedMtpSession 已同步），不制造矛盾状态。
                    refreshLockedWithBudget(snapshotBudgetMs(deadlineNs))
                    _state.value = _state.value.copy(lastError = result)
                    return@withLock result
                }
                ejectedAny = true
            }
            if (ejectedAny) {
                associations.clearAll()
                val refreshed = refreshLockedWithBudget(snapshotBudgetMs(deadlineNs))
                val after = _state.value.snapshot
                if (!refreshed || after == null || after.luns.any { it.hasMedia }) {
                    val e = if (!refreshed) "Error: Could not verify USB state"
                        else "Error: A LUN still holds media (eject it before stopping)"
                    _state.value = _state.value.copy(lastError = e)
                    return@withLock e
                }
            }

            if (!_state.value.sessionReadError) return@withLock "Success"

            val cleared = try {
                withContext(Dispatchers.IO) {
                    mtpSessionStore.clear()
                    mtpSessionStore.read() == null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (!cleared) {
                val e = "Error: Could not clear USB session record"
                _state.value = _state.value.copy(lastError = e)
                return@withLock e
            }
            verifiedMtpSession = null
            unverifiedStopError = null
            _state.value = _state.value.copy(
                sessionReadError = false,
                mtpSessionPending = false,
                pureStorageSession = false,
                recoveryPending = false,
                lastError = null
            )
            "Success"
        } catch (t: Throwable) {
            if (wroteDevice) invalidateSnapshotLocked()
            throw t
        } finally {
            _state.value = _state.value.copy(busy = false)
        }
    }

    private suspend fun cleanupMedia(unassociatedOnly: Boolean): String = usbMutex.withLock {
        _state.value = _state.value.copy(busy = true, lastError = null)
        var wroteDevice = false
        val startedNs = nanoTime()
        try {
            if (!refreshLocked()) return@withLock "Error: Could not verify USB state"
            val pre = _state.value.snapshot!!
            if (_state.value.usbModeConflict) return@withLock "Error: USB mode conflict"
            val deadlineNs = startedNs + if (pre.halManaged) HAL_OPERATION_BUDGET_NS else LEGACY_OPERATION_BUDGET_NS
            val targets = if (unassociatedOnly || pre.isSharing) _state.value.unassociatedLuns else pre.luns.filter { it.hasMedia }
            for (lun in targets) {
                val t = lunWriteBudgetMs(deadlineNs, pre.halManaged, capMs = 8_000L)
                    ?: return@withLock budgetExhaustedError(deadlineNs)
                wroteDevice = true
                val result = backend.ejectItem(lun.lunId, timeoutMs = t)
                if (!result.startsWith("Success")) {
                    refreshLockedWithBudget(snapshotBudgetMs(deadlineNs))
                    _state.value = _state.value.copy(lastError = result)
                    return@withLock result
                }
            }
            if (!refreshLockedWithBudget(snapshotBudgetMs(deadlineNs))) {
                return@withLock "Error: Could not verify USB state"
            }
            val after = _state.value.snapshot!!
            if (after.luns.any { lun -> lun.hasMedia && targets.any { it.lunId == lun.lunId } }) {
                val e = "Error: A LUN still holds media (eject it before stopping)"
                _state.value = _state.value.copy(lastError = e)
                return@withLock e
            }
            _state.value = _state.value.copy(lastError = null)
            "Success"
        } catch (t: Throwable) {
            if (wroteDevice) invalidateSnapshotLocked()
            throw t
        } finally {
            _state.value = _state.value.copy(busy = false)
        }
    }

    private fun UsbGadgetSnapshot.mtpLinkPresentConflict(): Boolean =
        transferLinkPresent || ptpLinkPresent || otherFunctionPresent

    private suspend fun runExplicitRecoveryOnce(
        deadlineNs: Long,
        isHal: Boolean,
        target: UsbRestoreTarget,
        mtpSession: StoredMtpSession?
    ): String {
        val callBudgetMs = minOf(remainingMs(deadlineNs) - SCRIPT_EXIT_MARGIN_MS,
            when {
                !isHal -> RootManager.USB_LEGACY_TURN_TIMEOUT_MS
                target == UsbRestoreTarget.NO_ADB -> 12_000L
                else -> 6_000L
            })
        if (callBudgetMs < MIN_NEW_WRITE_BUDGET_MS) return budgetExhaustedError(deadlineNs)
        val budgetCs = if (isHal) (callBudgetMs - SCRIPT_EXIT_MARGIN_MS) / 10L else null
        val result = backend.turnOffGadget(
            stopRequest(
                target = target,
                recover = true,
                timeoutMs = callBudgetMs,
                budgetCs = budgetCs,
                mtpSession = mtpSession
            )
        )
        val verified = refreshLockedWithBudget(snapshotBudgetMs(deadlineNs))
        val s = _state.value.snapshot
        val ok = verified && s != null &&
            isRestored(s, target, result.startsWith("Success"), mtpSession)
        if (!ok) {
            return recordStopFailure(result, target, mtpSession)
        }
        _state.value = _state.value.copy(recoveryPending = false, mtpSessionPending = false, lastError = null)
        return "Success"
    }

    private fun needsStopRecovery(
        s: UsbGadgetSnapshot,
        stopError: String?,
        mtpSession: StoredMtpSession? = null
    ): Boolean {
        if (mtpSession != null) {
            if (mtpBaselineRestored(s, mtpSession)) return false
            if (s.luns.any { it.hasMedia }) return false
            if (mtpSession.usesNoAdbBaseline &&
                (s.persistSysUsbConfig != "none" || s.vendorUsbConfig.isNotEmpty() ||
                    s.persistVendorUsbConfig.isNotEmpty() || s.fwAdbEnabled == true ||
                    s.fwScreenLocked == true || s.unlockedMode == UnlockedUsbMode.NON_ZERO ||
                    (s.fwCurrentFunctions == "MTP" && mtpSession.expectedFunction != "MTP"))) return false
            // 外部已明确切到其他非目标模式（PTP / RNDIS / 陌生组合）时不保留强制恢复标记。
            val foreign = s.otherFunctionPresent || s.ptpLinkPresent ||
                s.effectiveVendorConfig !in setOf("", "adb", "mass_storage")
            return !foreign && !s.isSharing
        }
        if (s.systemModeActive || s.luns.any { it.hasMedia } || (s.halManaged && s.halBaseTopologyOk)) return false
        if (_state.value.recoveryPending) return true
        // Legacy 拆链后未重绑也要保留重试，但普通刷新看到未绑定不能凭空产生关闭失败。
        // 最后一个条件按「关闭脚本是否真的跑完并自检失败」判定（执行类别），不比对某一句错误文案：
        // 只有确实执行过关闭、却报未恢复干净时，才在 Legacy 看起来健康时仍保留恢复入口；
        // 超时被杀、锁被占用这类「根本没执行关闭」的结果不能凭空造出恢复按钮。
        return stopError != null && (s.halManaged || s.managedLinkPresent || !s.udcBound ||
            closeDispatchOutcome(stopError) == CloseDispatchOutcome.SELF_CHECK_FAILED)
    }

    private suspend fun recordStopFailure(
        result: String,
        target: UsbRestoreTarget,
        mtpSession: StoredMtpSession?
    ): String {
        val state = _state.value
        val s = state.snapshot
        if (s == null && !result.startsWith("Success")) unverifiedStopError = result
        val sessionTarget = target == UsbRestoreTarget.MTP || target == UsbRestoreTarget.NO_ADB
        val error = when {
            s == null -> "Error: Could not verify USB state"
            !sessionTarget && s.usbModeConflict -> "Error: USB mode conflict"
            sessionTarget && s.managedLinkPresent && s.mtpLinkPresentConflict() -> "Error: USB mode conflict"
            result.startsWith("Success") -> "Error: Could not confirm USB sharing has stopped"
            else -> result
        }
        val pending = if (s == null) state.recoveryPending else needsStopRecovery(s, result, mtpSession)
        val mtpPending = sessionTarget && s != null && mtpSession != null &&
            !mtpBaselineRestored(s, mtpSession) && !s.isSharing
        _state.value = state.copy(lastError = error, recoveryPending = pending, mtpSessionPending = mtpPending)
        return error
    }

    /**
     * 统一恢复目标验收（集中一处，所有调用方只传固定 target）：
     * - MTP：必须满足 MTP 物理拓扑 + 原 VID/PID + LUN 全空 + Framework current_functions=MTP applied；
     *   脚本 Error 但最终完整回读正常同样判成功（0 次额外写），绝不用充电判据兜底。
     * - CHARGING：完整充电基础拓扑 + 无介质；脚本 Error 但最终完整干净允许改判成功。
     * - LEGACY：脚本 Error 保留错误，绝不改判成功；脚本 Success 时要求无共享链接且无介质。
     */
    private fun isRestored(
        s: UsbGadgetSnapshot,
        target: UsbRestoreTarget,
        scriptSucceeded: Boolean,
        mtpSession: StoredMtpSession?
    ): Boolean = when (target) {
        UsbRestoreTarget.MTP, UsbRestoreTarget.NO_ADB ->
            s.halManaged && mtpSession != null && mtpBaselineRestored(s, mtpSession)
        UsbRestoreTarget.CHARGING -> s.halManaged && halBaselineRestored(s)
        UsbRestoreTarget.LEGACY -> {
            !s.halManaged && scriptSucceeded && !s.managedLinkPresent && s.luns.none { it.hasMedia } &&
                s.mtpLinkForm !in setOf("FFS_DANGLING", "MIXED")
        }
    }

    private fun remainingMs(deadlineNs: Long): Long =
        ((deadlineNs - nanoTime()) / 1_000_000L).coerceAtLeast(0L)

    private fun snapshotBudgetMs(deadlineNs: Long): Long =
        minOf(RootManager.USB_SNAPSHOT_TIMEOUT_MS, remainingMs(deadlineNs))

    /**
     * 单次 LUN 写操作（挂载 / 弹出 / 强制弹出）可用的外层进程超时。
     *
     * 预算是单调的：先给外层 su 留出 [SCRIPT_EXIT_MARGIN_MS] 的收尾余量，再受脚本自身
     * 上限约束（HAL 用调用方给的 cap；Legacy 再受 15s 的 LUN 脚本上限约束）。
     * 剩余预算不足 [MIN_NEW_WRITE_BUDGET_MS] 时返回 null —— 调用方必须停手并报预算耗尽，
     * 不靠把超时调小来「续命」多写一次。
     */
    private fun lunWriteBudgetMs(deadlineNs: Long, isHal: Boolean, capMs: Long): Long? {
        val rem = remainingMs(deadlineNs) - SCRIPT_EXIT_MARGIN_MS
        if (rem < MIN_NEW_WRITE_BUDGET_MS) return null
        return minOf(capMs, if (isHal) rem else minOf(rem, RootManager.USB_LUN_SCRIPT_TIMEOUT_MS))
    }

    private suspend fun budgetExhaustedError(deadlineNs: Long): String {
        val e = "Error: USB operation timed out; refresh to verify state"
        val left = snapshotBudgetMs(deadlineNs)
        if (left > 0L) refreshLockedWithBudget(left) else invalidateSnapshotLocked()
        _state.value = _state.value.copy(lastError = e)
        return e
    }

    private suspend fun stopSharingInternal(
        explicitRecover: Boolean,
        chargeOnly: Boolean = false
    ): String = usbMutex.withLock {
        _state.value = _state.value.copy(busy = true, lastError = null)
        var wroteDevice = false
        val startedNs = nanoTime()
        try {
            if (!refreshLockedWithBudget(RootManager.USB_SNAPSHOT_TIMEOUT_MS)) return@withLock "Error: Could not verify USB state"
            // 会话记录读取异常时绝不盲用会话或默认充电目标发拓扑恢复写入；仅做 eject 的 clearResidualMedia 不受影响。
            if (_state.value.sessionReadError) {
                val e = "Error: Could not clear USB session record"
                _state.value = _state.value.copy(lastError = e)
                return@withLock e
            }
            val pre = _state.value.snapshot!!
            if (_state.value.usbModeConflict) return@withLock "Error: USB mode conflict"
            val isHal = pre.halManaged
            // 会话恢复目标在操作开始即固定，后续任何快照或会话文件变化都不改变本次目标。
            var fixedMtpSession = verifiedMtpSession
            // X06：f000_mtp 改选仅充电。在任何弹出介质、任何关闭设备写入之前先把恢复意图
            // 原子改写为 f000_charge（saveSession 内部写入后回读逐字段比对）；
            // 保存失败立即返回，零 eject、零 turnOff。
            val mtpNoAdbSession = fixedMtpSession
            if (chargeOnly && !explicitRecover && mtpNoAdbSession != null &&
                mtpNoAdbSession.baseKind == SessionBaseKind.MTP_NO_ADB.wire
            ) {
                val chargeSession = mtpNoAdbSession.copy(baseKind = SessionBaseKind.NO_ADB.wire)
                if (!saveSession(chargeSession)) return@withLock "Error: Could not verify USB state"
                // verifiedMtpSession 已由 saveSession 同步为 chargeSession；这里固定同一份供本次关闭使用。
                fixedMtpSession = chargeSession
            }
            val sessionInput = sessionInputOf(fixedMtpSession)
            val target = resolveRestoreTarget(pre, fixedMtpSession)
            val deadlineNs = startedNs + if (isHal) HAL_OPERATION_BUDGET_NS else LEGACY_OPERATION_BUDGET_NS

            // 关闭/恢复的安全出口由纯函数判定：开启准入不支持新拓扑时，这里的弹出与恢复路径照常可用，
            // 真实占用也照常暴露（EjectOnly），绝不隐藏、不阻断安全退出。
            when (val decision = UsbStrategyResolver.resolveStopOrRecover(
                snapshot = pre,
                snapshotOk = _state.value.snapshotOk,
                session = sessionInput,
                recoveryRequired = _state.value.recoveryRequired,
                explicitRecover = explicitRecover,
                stateUsbModeConflict = _state.value.usbModeConflict
            )) {
                is UsbDecision.Reject -> {
                    val e = decision.reason
                    // 仅在有残留介质且显式恢复失败时写入 lastError；其余预检拒绝通过界面状态原因呈现。
                    if (e == UsbStrategyResolver.ReasonCodes.MEDIA_MOUNTED_BEFORE_RECOVERY) {
                        _state.value = _state.value.copy(lastError = e)
                    }
                    return@withLock e
                }
                is UsbDecision.NoOpAlreadySatisfied -> {
                    // 等待锁期间 USB 状态可能已变为正常空共享或系统 MTP；锁内须按最新快照判定，不强行关闭。
                    if (explicitRecover && isHal && target != UsbRestoreTarget.MTP &&
                        target != UsbRestoreTarget.NO_ADB && !pre.isSharing &&
                        !pre.systemModeActive && !halBaselineRestored(pre)
                    ) {
                        return@withLock "Error: Could not verify USB state"
                    }
                    return@withLock "Success"
                }
                is UsbDecision.AllowStop -> {
                    if (explicitRecover) {
                        wroteDevice = true
                        return@withLock runExplicitRecoveryOnce(deadlineNs, isHal, target, fixedMtpSession)
                    }
                    // 非显式关闭：此刻无残留介质，继续走下面的固定目标关闭流程。
                }
                // 有残留介质：先逐个安全弹出（下面的循环），再关闭共享。
                is UsbDecision.EjectOnly -> Unit
                else -> return@withLock "Error: Could not verify USB state"
            }

            val occupied = pre.luns.filter { it.hasMedia }
            for (lun in occupied) {
                val t = lunWriteBudgetMs(deadlineNs, isHal, capMs = 4_000L)
                if (t == null) return@withLock budgetExhaustedError(deadlineNs)
                wroteDevice = true
                val result = backend.ejectItem(lun.lunId, timeoutMs = t)
                if (!result.startsWith("Success")) {
                    refreshLockedWithBudget(snapshotBudgetMs(deadlineNs))
                    _state.value = _state.value.copy(lastError = result)
                    return@withLock result
                }
                associations.clearLun(lun.lunId)
            }

            val remBeforeOff = remainingMs(deadlineNs)
            if (remBeforeOff - SCRIPT_EXIT_MARGIN_MS < MIN_NEW_WRITE_BUDGET_MS) {
                return@withLock budgetExhaustedError(deadlineNs)
            }
            wroteDevice = true
            // 外层超时 = min(剩余端到端预算 - SCRIPT_EXIT_MARGIN_MS, 目标上限)；
            // HAL 再把「比外层超时更早结束」的 Shell 预算按 (firstBudget - SHELL_CLOSE_POLL_MARGIN_MS) / 10 换算成 cs，
            // 于是脚本总能在 su 被杀之前自己打印状态行（Legacy 没有 cs 预算，走 Shell 自己的上限）。
            val firstBudget = minOf(remBeforeOff - SCRIPT_EXIT_MARGIN_MS, when {
                !isHal -> RootManager.USB_LEGACY_TURN_TIMEOUT_MS
                target == UsbRestoreTarget.NO_ADB -> 12_000L
                else -> 7_500L
            })
            val budgetCs = if (isHal) (firstBudget - SHELL_CLOSE_POLL_MARGIN_MS) / 10L else null
            val turnedOff = backend.turnOffGadget(
                // 目标与恢复参数取自同一份锁内固定值：会话目标只带固定会话的恢复参数，
                // 非会话目标（CHARGING / LEGACY）不带参数，二者不会脱节。
                stopRequest(
                    target = target,
                    recover = false,
                    timeoutMs = firstBudget,
                    budgetCs = budgetCs,
                    mtpSession = fixedMtpSession
                )
            )
            val scriptSucceeded = turnedOff.startsWith("Success")
            val verified = refreshLockedWithBudget(snapshotBudgetMs(deadlineNs))

            // Read-before-write: 脚本 Error 但最终回读满足固定恢复目标 -> Success（0 次额外写）。
            if (verified && isRestored(_state.value.snapshot!!, target, scriptSucceeded, fixedMtpSession)) {
                _state.value = _state.value.copy(
                    recoveryPending = false, mtpSessionPending = false, lastError = null
                )
                return@withLock "Success"
            }

            if (!verified) return@withLock recordStopFailure(turnedOff, target, fixedMtpSession)

            // 进程超时、锁冲突等错误不能证明上一位写入者已经结束。可以复读，不再写。
            if (isHal && remainingMs(deadlineNs) > 2_200L) {
                val first = _state.value.snapshot!!
                delay(400L)
                if (!refreshLockedWithBudget(minOf(snapshotBudgetMs(deadlineNs), 1_500L))) {
                    return@withLock recordStopFailure(turnedOff, target, fixedMtpSession)
                }
                val s = _state.value.snapshot!!
                if (isRestored(s, target, scriptSucceeded, fixedMtpSession)) {
                    _state.value = _state.value.copy(
                        recoveryPending = false, mtpSessionPending = false, lastError = null
                    )
                    return@withLock "Success"
                }
                if (target == UsbRestoreTarget.MTP || target == UsbRestoreTarget.NO_ADB) {
                    // 会话目标第一版策略：只自动只读复核，绝不自动二次派发恢复（用户可点显式恢复再试一次）。
                    return@withLock recordStopFailure(turnedOff, target, fixedMtpSession)
                }
                // 是否「真的执行过关闭」按执行类别判定，不比对某一句英文错误文案（A4）：
                // 脚本跑完并自检失败、或直接报成功才算完成；超时被杀、脚本入口锁被占用
                // 这类根本没进入关闭派发的结果不算完成，绝不据此追加第二次拓扑写入。
                val offCompleted = scriptSucceeded ||
                    closeDispatchOutcome(turnedOff) == CloseDispatchOutcome.SELF_CHECK_FAILED
                val canRecover = target == UsbRestoreTarget.CHARGING &&
                    offCompleted && first.halManaged && !first.systemModeActive &&
                    first.luns.none { it.hasMedia } &&
                    s.halManaged && !s.systemModeActive &&
                    s.luns.none { it.hasMedia } &&
                    (s.effectiveVendorConfig.isEmpty() || s.effectiveVendorConfig == "adb") &&
                    remainingMs(deadlineNs) >= MIN_NEW_WRITE_BUDGET_MS + SCRIPT_EXIT_MARGIN_MS
                if (canRecover) {
                    _state.value = _state.value.copy(recoveryPending = true)
                    return@withLock runExplicitRecoveryOnce(deadlineNs, isHal = true, target, null)
                }
            }

            recordStopFailure(turnedOff, target, fixedMtpSession)
        } catch (t: Throwable) {
            if (wroteDevice) invalidateSnapshotLocked()
            throw t
        } finally {
            _state.value = _state.value.copy(busy = false)
        }
    }

    /** 共享运行时挂载单个镜像；写入并回读成功后才建立关联与选择。 */
    suspend fun mountSelected(item: DiskItem): String = usbMutex.withLock {
        _state.value = _state.value.copy(busy = true, lastError = null)
        var wroteDevice = false
        val startedNs = nanoTime()
        try {
            // 热挂载同样受单调 deadline 约束（F04）：读到快照之前还不知道是不是 HAL，
            // 先按 HAL 预算计时（只读核验），读到快照后按实际栈换成该栈的端到端预算。
            var deadlineNs = startedNs + HAL_OPERATION_BUDGET_NS
            if (!refreshLockedWithBudget(snapshotBudgetMs(deadlineNs))) {
                return@withLock "Error: Could not verify USB state"
            }
            val pre = _state.value.snapshot ?: return@withLock "Error: Could not verify USB state"
            deadlineNs = startedNs + if (pre.halManaged) HAL_OPERATION_BUDGET_NS else LEGACY_OPERATION_BUDGET_NS
            if (_state.value.usbModeConflict) return@withLock "Error: USB mode conflict"
            if (_state.value.pureStorageSession &&
                (item.mode != "ISO" || !item.cdrom || !_state.value.isSharing || _state.value.anyLunHasMedia)) {
                return@withLock "Error: Pure storage requires one ISO"
            }
            // 上一次写入成功但回读失败时会留下未关联介质；身份未知不能当成空闲重试。
            if (_state.value.unassociatedLuns.isNotEmpty()) {
                return@withLock "Error: Unassociated media is still mounted (turn USB sharing off first)"
            }
            if (isBackingMountedElsewhere(item)) {
                val e = "Error: This image is already shared on another slot"
                _state.value = _state.value.copy(lastError = e)
                return@withLock e
            }

            // 剩余预算不足一次安全写入时停手：不靠调小超时续命，也不启动新的写子进程。
            val mountBudgetMs = lunWriteBudgetMs(deadlineNs, pre.halManaged, RootManager.USB_LUN_SCRIPT_TIMEOUT_MS)
                ?: return@withLock budgetExhaustedError(deadlineNs)
            wroteDevice = true
            val result = backend.mountItem(item, timeoutMs = mountBudgetMs)
            if (!result.startsWith("Success")) {
                refreshLockedWithBudget(snapshotBudgetMs(deadlineNs))
                _state.value = _state.value.copy(lastError = result)
                return@withLock result
            }
            // 回读没确认就不能报成功：否则界面显示已装载，再次操作可能重复占用。
            if (!recordAssociationAfterMount(item, result, deadlineNs)) {
                val e = "Error: Could not confirm the image was mounted"
                refreshLockedWithBudget(snapshotBudgetMs(deadlineNs))
                _state.value = _state.value.copy(lastError = e)
                return@withLock e
            }
            if (!refreshLockedWithBudget(snapshotBudgetMs(deadlineNs)) || !isMounted(item)) {
                return@withLock "Error: Could not confirm the image was mounted"
            }
            result
        } catch (t: Throwable) {
            if (wroteDevice) invalidateSnapshotLocked()
            throw t
        } finally {
            _state.value = _state.value.copy(busy = false)
        }
    }

    /**
     * 共享运行时取消某个镜像。
     *
     * 已装载 → 弹出后取消选择。
     * 未装载但**确认未占用** → 只取消选择，不做任何 USB 操作（决策 B 规则 6 对应的行为）。
     * 无法确认 → 不改动，返回错误。
     */
    suspend fun ejectSelected(item: DiskItem): String = usbMutex.withLock {
        _state.value = _state.value.copy(busy = true, lastError = null)
        var wroteDevice = false
        val startedNs = nanoTime()
        try {
            var deadlineNs = startedNs + HAL_OPERATION_BUDGET_NS
            if (!refreshLockedWithBudget(snapshotBudgetMs(deadlineNs))) {
                return@withLock "Error: Could not verify USB state"
            }
            val pre = _state.value.snapshot ?: return@withLock "Error: Could not verify USB state"
            deadlineNs = startedNs + if (pre.halManaged) HAL_OPERATION_BUDGET_NS else LEGACY_OPERATION_BUDGET_NS
            if (_state.value.usbModeConflict) return@withLock "Error: USB mode conflict"
            val lunId = lunIdOf(item)
            if (lunId == null) {
                // 没有关联或关联已失效。只有在确认没有任何介质被占用时才允许只取消选择。
                return@withLock when (occupancyOf(item)) {
                    Occupancy.FREE -> {
                        updateItem(item) { it.copy(isSelected = false) }
                        associations.clearItem(item.id)
                        "Success"
                    }
                    Occupancy.OCCUPIED, Occupancy.UNKNOWN ->
                        "Error: Cannot confirm this image is unmounted"
                }
            }
            val ejectBudgetMs = lunWriteBudgetMs(deadlineNs, pre.halManaged, RootManager.USB_LUN_SCRIPT_TIMEOUT_MS)
                ?: return@withLock budgetExhaustedError(deadlineNs)
            wroteDevice = true
            val result = backend.ejectItem(lunId, timeoutMs = ejectBudgetMs)
            if (result.startsWith("Success")) {
                updateItem(item) { it.copy(isSelected = false) }
                associations.clearItem(item.id)
            } else {
                _state.value = _state.value.copy(lastError = result)
            }
            if (!refreshLockedWithBudget(snapshotBudgetMs(deadlineNs))) {
                return@withLock "Error: Could not verify USB state"
            }
            result
        } catch (t: Throwable) {
            if (wroteDevice) invalidateSnapshotLocked()
            throw t
        } finally {
            _state.value = _state.value.copy(busy = false)
        }
    }

    /** 强制弹出；调用方必须先取得用户对数据风险的确认。 */
    suspend fun forceEjectSelected(item: DiskItem): String = usbMutex.withLock {
        _state.value = _state.value.copy(busy = true, lastError = null)
        var wroteDevice = false
        val startedNs = nanoTime()
        try {
            var deadlineNs = startedNs + HAL_OPERATION_BUDGET_NS
            if (!refreshLockedWithBudget(snapshotBudgetMs(deadlineNs))) {
                return@withLock "Error: Could not verify USB state"
            }
            val pre = _state.value.snapshot ?: return@withLock "Error: Could not verify USB state"
            deadlineNs = startedNs + if (pre.halManaged) HAL_OPERATION_BUDGET_NS else LEGACY_OPERATION_BUDGET_NS
            if (_state.value.usbModeConflict) return@withLock "Error: USB mode conflict"
            val lunId = lunIdOf(item) ?: return@withLock "Error: Not mounted"
            val ejectBudgetMs = lunWriteBudgetMs(deadlineNs, pre.halManaged, RootManager.USB_LUN_SCRIPT_TIMEOUT_MS)
                ?: return@withLock budgetExhaustedError(deadlineNs)
            wroteDevice = true
            val result = backend.forceEjectItem(lunId, timeoutMs = ejectBudgetMs)
            if (result.startsWith("Success")) {
                updateItem(item) { it.copy(isSelected = false) }
                associations.clearItem(item.id)
            }
            if (!refreshLockedWithBudget(snapshotBudgetMs(deadlineNs))) {
                return@withLock "Error: Could not verify USB state"
            }
            result
        } catch (t: Throwable) {
            if (wroteDevice) invalidateSnapshotLocked()
            throw t
        } finally {
            _state.value = _state.value.copy(busy = false)
        }
    }

    /**
     * 删除条目（可同时删除底层文件）。
     *
     * 必须走这里而不是从界面直接调文件删除：弹窗打开后设备状态可能已经变化，
     * 只在界面上禁用删除图标不足以保证安全。这里在串行区内**重新核验**占用。
     */
    suspend fun deleteItem(item: DiskItem, deleteFile: Boolean): String = usbMutex.withLock {
        // 与扫描/创建共用文件锁，顺序固定 USB → 文件；防止旧扫描结果重新登记已删文件。
        // 文件任务可能很长；不能持 USB 锁等待它，否则会阻塞正常停止共享。
        if (!fileOpsMutex.tryLock()) return@withLock "Error: Image library is busy"
        _state.value = _state.value.copy(busy = true, lastError = null)
        try {
            // 重新读取内核状态：不能沿用弹窗打开时的旧判定。
            refreshLocked()

            val occupancy = occupancyOf(item)
            if (occupancy != Occupancy.FREE) {
                val msg = when (occupancy) {
                    Occupancy.OCCUPIED -> "Error: Image is in use by the USB gadget"
                    else -> "Error: Cannot confirm the image is not in use"
                }
                _state.value = _state.value.copy(lastError = msg)
                return@withLock msg
            }

            if (deleteFile) {
                val path = BackingPath.of(item)
                    ?: return@withLock "Error: Missing backing path"
                val deleted = fileOps.deleteFile(path)
                if (!deleted.startsWith("Success")) {
                    _state.value = _state.value.copy(lastError = deleted)
                    return@withLock deleted
                }
            }

            store.remove(item.id)
            associations.clearItem(item.id)
            refreshLocked()
            "Success"
        } finally {
            fileOpsMutex.unlock()
            _state.value = _state.value.copy(busy = false)
        }
    }

    /**
     * 写入成功后回读内核，记录**观察到的原文**。
     *
     * 关键：不要求它等于请求路径 —— 内核通过 FUSE 视图回报的路径会丢失挂载根
     * （实测 `/storage/emulated/0/...` 被回报为 `/0/...`），要求相等就永远建不了关联。
     * 回读失败时不建立关联：没有内核事实就不猜测。
     */
    private suspend fun recordAssociationAfterMount(
        item: DiskItem,
        mountResult: String,
        deadlineNs: Long
    ): Boolean {
        val lunId = mountResult.substringAfter("Success:", "").trim().trimStart(':')
        if (lunId.isEmpty()) return false

        val observed = observeLun(lunId, deadlineNs)
        val lun = observed.lun ?: return false
        if (observed.forms.isEmpty()) return false
        if (lun.readOnly != (item.cdrom || item.effectiveReadOnly()) || lun.cdrom != item.cdrom) return false
        // R05 consistency: same identity rule as batch start — the observed kernel backing
        // must target the requested item (allowing FUSE /storage/emulated/0/... <-> /0/... aliases).
        val requestPath = BackingPath.of(item) ?: return false
        if (observed.forms.any { !BackingPath.sameTarget(requestPath, it) }) return false

        associations.record(
            MountAssociation(
                itemId = item.id,
                requestPath = requestPath,
                gadget = GADGET_NAME,
                function = FUNCTION_NAME,
                lunId = lun.lunId,
                observedBackings = observed.forms,
                readOnly = lun.readOnly,
                cdrom = lun.cdrom,
                bootId = bootId()
            )
        )
        // 只有回读确认后才保存选择。
        updateItem(item) { it.copy(isSelected = true) }
        return true
    }

    /**
     * 同一 backing 是否已装载在**别的** LUN 上。
     *
     * 一个可写镜像被同时装进两个 LUN，主机侧会出现两个可写卷指向同一镜像，
     * 两边的写入互相破坏。装载前必须核验重复占用。
     */
    private fun isBackingMountedElsewhere(item: DiskItem): Boolean {
        val raw = BackingPath.of(item) ?: return false
        val backing = BackingPath.normalize(raw) ?: return false
        return _state.value.validAssociations.any { association ->
            association.itemId == item.id || BackingPath.sameTarget(association.requestPath, backing)
        }
    }

    /** 一次观测的产物：见到的形态集合 + 最后一次读到的 LUN 事实。 */
    private class LunObservation(
        val forms: MutableList<String> = mutableListOf(),
        var lun: io.github.pyjim520.isodroid.models.LunFact? = null
    )

    /**
     * 观测指定 LUN 的 backing 形态。
     *
     * 内核在主机打开 LUN 前后会用不同方式渲染同一路径（写入的原始字符串 / `d_path()` 的结果），
     * 且 `d_path()` 与读取进程的挂载命名空间有关。这里在挂载后做有限次采样，
     * 把**实际观测到**的形态都收集起来；连续两次相同即认为已稳定，提前结束。
     *
     * 只记录观测值，不推断任何未观测形态。顺带返回最后一次读到的 LUN 事实，
     * 避免为了取 ro/cdrom 再多读一次内核。
     *
     * 观测属于同一次热挂载事务：每次采样都带上当时的剩余预算，预算耗尽就停止采样
     * （[LunObservation.lun] 保持已观测到的值，调用方按「未能确认」处理），
     * 既不发 0 超时的读子进程，也不让观测把事务拖出端到端 deadline。
     */
    private suspend fun observeLun(lunId: String, deadlineNs: Long): LunObservation {
        val result = LunObservation()
        repeat(OBSERVE_SAMPLES) { index ->
            if (index > 0) delay(OBSERVE_INTERVAL_MS)
            val budgetMs = snapshotBudgetMs(deadlineNs)
            if (budgetMs <= 0L) return result
            val lun = backend.readSnapshot(budgetMs).getOrNull()
                ?.luns?.firstOrNull { it.lunId == lunId && it.hasMedia } ?: return result
            result.lun = lun
            if (lun.backingPath !in result.forms) result.forms += lun.backingPath
            // 第二次采样仍然只有一个形态 ⇒ 已稳定，无需继续等待。
            if (index >= 1 && result.forms.size == 1) return result
        }
        return result
    }

    /**
     * 内核里被占用、但没有任何有效关联指向它的 LUN。
     *
     * 界面必须显示这类占用，否则用户看到「未选中」却不知道设备正占着介质。
     */
    private fun computeUnassociated(
        snapshot: UsbGadgetSnapshot,
        valid: List<MountAssociation>
    ): List<io.github.pyjim520.isodroid.models.LunFact> {
        val claimed = valid.map { it.lunId }.toSet()
        return snapshot.luns.filter { it.hasMedia && it.lunId !in claimed }
    }

    /**
     * 只从列表移除（隐藏），**不删除文件**。
     *
     * 同时取消选择：隐藏项若仍带选择，下次启动的共享集合会变得难以解释。
     * 占用或核验失败时禁止 —— 隐藏一个正在被内核使用的文件会让用户失去对它的线索。
     */
    suspend fun hideItem(item: DiskItem): String = usbMutex.withLock {
        _state.value = _state.value.copy(busy = true, lastError = null)
        try {
            refreshLocked()
            val occupancy = occupancyOf(item)
            if (occupancy != Occupancy.FREE) {
                val msg = when (occupancy) {
                    Occupancy.OCCUPIED -> "Error: Image is in use by the USB gadget"
                    else -> "Error: Cannot confirm the image is not in use"
                }
                _state.value = _state.value.copy(lastError = msg)
                return@withLock msg
            }
            updateItem(item) { it.copy(isHidden = true, isSelected = false) }
            "Success"
        } finally {
            _state.value = _state.value.copy(busy = false)
        }
    }

    /**
     * 恢复隐藏项：保留 UUID 与模式等配置，并保持未选中。
     *
     * 已经存在于隐藏记录的文件被显式重新添加时也走这里 —— 恢复原记录而不是
     * 新建 UUID，否则同一文件会出现两条历史。
     */
    suspend fun restoreItem(item: DiskItem): String = usbMutex.withLock {
        updateItem(item) { it.copy(isHidden = false, isSelected = false) }
        "Success"
    }

    // ---- 运行时查询 ----

    /** 该条目当前是否真的装载在内核里（来自有效关联 + 内核占用）。 */
    fun lunIdOf(item: DiskItem): String? =
        _state.value.validAssociations.firstOrNull { it.itemId == item.id }?.lunId

    private fun isMounted(item: DiskItem): Boolean = lunIdOf(item) != null

    /**
     * 该条目底层文件的占用判定。
     *
     * 存在任何占用且无法把它关联到本条目时返回 [Occupancy.UNKNOWN]，
     * **不返回 FREE** —— 路径字符串不等不能证明文件空闲。
     */
    fun occupancyOf(item: DiskItem): Occupancy {
        val s = _state.value
        if (!s.snapshotOk) return Occupancy.UNKNOWN
        val snapshot = s.snapshot ?: return Occupancy.UNKNOWN
        if (snapshot.luns.none { it.hasMedia }) return Occupancy.FREE
        // 有介质被占用：只有确认属于本条目时才允许操作，其余一律视为无法确认。
        return if (lunIdOf(item) != null) Occupancy.OCCUPIED else Occupancy.UNKNOWN
    }

    /** 能否编辑该条目。 */
    fun canEdit(item: DiskItem): Boolean = occupancyOf(item) == Occupancy.FREE

    /** 能否移除该条目。 */
    fun canRemove(item: DiskItem): Boolean = occupancyOf(item) == Occupancy.FREE


    // ---- 校验 ----

    /**
     * 启动前校验；返回 null 表示可以继续。
     *
     * 失败发生在任何 unbind/bind 之前，保证不会「先拆掉现有共享再发现参数不对」。
     */
    private suspend fun validateSelection(selected: List<DiskItem>): String? {
        val visible = selected.filter { !it.isHidden }
        if (visible.isEmpty()) return "Error: No images selected"

        val limit = maxDevices()
        if (visible.size > limit) {
            return "Error: Selection exceeds LUN limit ($limit)"
        }

        val backings = visible.mapNotNull { BackingPath.normalize(BackingPath.of(it)) }
        if (backings.size != visible.size) {
            return "Error: Selected image has no usable backing path"
        }
        val duplicates = backings.groupingBy { it }.eachCount().filter { it.value > 1 }.keys
        if (duplicates.isNotEmpty()) {
            return "Error: Duplicate backing path in selection"
        }
        return null
    }
}
