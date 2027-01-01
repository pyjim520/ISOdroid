package io.github.pyjim520.isodroid.manager

import io.github.pyjim520.isodroid.models.UnlockedUsbMode
import io.github.pyjim520.isodroid.models.UsbGadgetSnapshot

/** 内置拓扑计划（封闭集合）：具体参数在执行时由会话/快照固定并校验。 */
enum class UsbPlanKind(val wire: String) {
    /** Legacy（`sys.usb.configfs != 2`）：解绑后重链本应用的 mass_storage 链接。 */
    LEGACY_RELINK("legacy_relink"),

    /** HAL：在已核验的「仅充电 + USB 调试」基线上直接开启，不落会话记录。 */
    VENDOR_CHARGING("vendor_charging"),

    /** HAL：在「临时 MTP + ADB」基线上开启，先落 `mtp` 会话再写拓扑。 */
    FRAMEWORK_TEMPORARY_MTP("framework_temporary_mtp"),

    /** HAL 无 ADB：F000 纯存储，从充电基线开启，先落 `f000_charge` 会话。 */
    PURE_STORAGE_CHARGE("f000_charge"),

    /** HAL 无 ADB：F000 纯存储，从真 MTP 基线开启，先落 `f000_mtp` 会话。 */
    PURE_STORAGE_TEMPORARY_MTP("f000_mtp")
}

/** 会话输入状态：让纯函数区分无会话、有效会话与读取异常，不把异常折叠为充电。 */
enum class SessionInputStatus {
    /** 无持久会话记录。 */
    NONE,

    /** 同 boot 且参数校验通过的活动会话（传入 session 非空）。 */
    VALID,

    /** 记录属于旧 boot（readMtpSession 已清理或视为无有效意图）。 */
    BOOT_MISMATCH,

    /** 读取异常或损坏（绝不放行新开启）。 */
    CORRUPT
}

/**
 * 会话输入：把持久会话折叠成纯函数可判定的三态事实。
 *
 * [baseKind] 只在 [SessionInputStatus.VALID] 时代表恢复意图（`SessionBaseKind.wire` 值）；
 * `NONE` / `BOOT_MISMATCH` 即使携带了字符串也按「无意图」处理。
 */
data class UsbSessionInput(
    val status: SessionInputStatus,
    val baseKind: String? = null
)

/** 决策结果：唯一决定「这次点击到底做什么」，Controller 只负责执行与核验。 */
sealed class UsbDecision {
    /** 允许执行开启（附带固定计划）。 */
    data class AllowStart(val plan: UsbPlanKind) : UsbDecision()

    /**
     * 允许执行关闭/恢复，并给出本次操作固定不变的恢复目标。
     *
     * 在 [UsbStrategyResolver.resolveStart] 里出现的含义是「先完成这个恢复目标，再重试开启」
     * ——即恢复前置步骤，不是拒绝，也不是盲开。
     */
    data class AllowStop(val restoreTarget: UsbRestoreTarget) : UsbDecision()

    /** 已处于目标状态，无需拓扑写入（返回成功即可）。 */
    object NoOpAlreadySatisfied : UsbDecision()

    /** 需要安全弹出指定槽位后再判断（槽位 ID 列表）。 */
    data class EjectOnly(val lunIds: List<String>) : UsbDecision()

    /** 拒绝执行，携带稳定原因码（与现有 UI 错误串一致）。 */
    data class Reject(val reason: String) : UsbDecision()
}

/**
 * USB 拓扑策略的纯函数决策器（A3）。
 *
 * 设计要点：
 * - 只吃事实、只吐决策：不读文件、不碰设备、不看时间，因此 UI 与锁内准入可以共用同一份判据。
 * - **开启准入**（[startBlockReason] / [resolveStart]）与**退出路径**（[resolveStopOrRecover]）
 *   彻底分离：策略不支持新开启时，清理、弹出与恢复 USB 模式的安全出口照常可用，
 *   绝不隐藏真实占用，也不阻断安全退出。
 * - 所有原因码都是现行 UI/脚本消息（`ScriptMessages` 已映射中英文）的原文，
 *   不新增英文串，避免界面出现未翻译文本。
 */
object UsbStrategyResolver {

    /** 稳定原因码：与 `ScriptMessages` 已映射的现行 UI/脚本消息逐字一致。 */
    object ReasonCodes {
        const val UNSUPPORTED_BASELINE = "Error: Unsupported USB baseline"
        const val USB_SCREEN_LOCKED = "Error: USB screen locked"
        const val USB_DEFAULT_FUNCTIONS_ENABLED = "Error: USB default functions enabled"
        const val VERIFY_USB_STATE = "Error: Could not verify USB state"
        const val ROOT_CAPABILITY_UNAVAILABLE = "Error: USB root capability unavailable"
        const val RECOVER_BEFORE_ENABLING = "Error: Recover USB mode before enabling sharing"
        const val PURE_STORAGE_REQUIRES_ONE_ISO = "Error: Pure storage requires one ISO"
        const val USB_MODE_CONFLICT = "Error: USB mode conflict"
        const val LUN_HOLDS_MEDIA = "Error: A LUN still holds media (turn USB sharing off first)"
        const val VENDOR_COMPOSITION_OVERRIDE = "Error: Unsupported vendor USB composition override"
        const val MEDIA_MOUNTED_BEFORE_RECOVERY = "Error: Media is now mounted; eject it before recovery"
    }

    /**
     * 可开启的 Legacy `ffs.mtp` 链路形态白名单：`NONE`（无 ffs.mtp 链接）与 `GS`（真实 mtp.gs 链接）。
     *
     * 其余形态（悬空 `FFS_DANGLING`、以及真实 mtp.gs 与悬空 ffs.mtp 并存的 `MIXED`）都是共享残留断链，
     * 不能当作可开启基线。这里用白名单而不是 `hasLegacyGsMtp`：后者把 `MIXED` 也算真实链接。
     */
    private val LEGACY_STARTABLE_LINK_FORMS = setOf("NONE", "GS")

    /**
     * 点击开启时的准入原因码（唯一来源）。
     *
     * [UsbStorageState.startBlockReason] 直接委托到这里，`UsbStorageController` 锁内也用同一份判据，
     * 保证「输入完全相同 ⇒ 界面与锁内结论一致」。
     *
     * @return null 表示这条路径不在此处拦截：非 HAL（Legacy）的开启可行性由 [resolveStart] 判定，
     *   快照不可信 / 正在共享 / 需要恢复由调用方各自处理。
     */
    fun startBlockReason(state: UsbStorageState): String? {
        val s = state.snapshot ?: return null
        if (!s.halManaged) {
            if (!state.snapshotOk || state.isSharing) return null
            return if (s.mtpLinkForm !in LEGACY_STARTABLE_LINK_FORMS) ReasonCodes.UNSUPPORTED_BASELINE else null
        }
        return blockReason(
            StartFacts(
                snapshot = s,
                snapshotOk = state.snapshotOk,
                mtpSilentPropSupported = state.mtpSilentPropSupported,
                mtpSessionPending = state.mtpSessionPending,
                isSharing = state.isSharing,
                recoveryRequired = state.recoveryRequired
            )
        )
    }

    /**
     * 「点击开启」在新鲜快照下的统一决策（锁内准入）。
     *
     * 优先级（高 → 低）：
     * 1. 快照不可信 → 拒绝（读取失败绝不能当成空闲）。
     * 2. 会话损坏 → 拒绝（读取异常绝不能折叠成「无会话」）。
     * 3. 模式冲突（模型层 `usbModeConflict`）→ 拒绝。
     * 4. Legacy（`!snapshot.halManaged`）：悬空断链形态或仍有介质占用 → 拒绝；否则重链开启。
     *    这一分支**不**看 [isSharing] 与 [recoveryRequired]：现行 Controller 对 Legacy 共享中/恢复中
     *    不在此处拦截，判定顺序保持不变。
     * 5. HAL：正在共享 → 拒绝；仍有残留介质 → 拒绝；[recoveryRequired] → [UsbDecision.AllowStop]
     *    （「先恢复再重试」的前置步骤，语义见 [UsbDecision.AllowStop]）；厂商组合覆盖 → 拒绝；
     *    最后按基线出计划（与 [startBlockReason] 共用同一个原因码核心）。
     *
     * 有效会话（`session.status == VALID` 且未在共享，等价于 `UsbStorageState.mtpSessionPending`）
     * **一律不直接放行**：命中任何原因码（含 `Error: Recover USB mode before enabling sharing`）
     * 都返回 `Reject`，需要恢复的返回 `AllowStop`。这样 `startBlockReason(state) == null`
     * 当且仅当无待恢复会话时 `resolveStart` 返回 [UsbDecision.AllowStart]。
     *
     * 计划映射：
     * - `halBaseTopologyOk && persistSysUsbConfig == "adb"` → [UsbPlanKind.VENDOR_CHARGING]
     * - 临时 MTP + ADB 基线（且静默属性能力可用）→ [UsbPlanKind.FRAMEWORK_TEMPORARY_MTP]
     * - 无 ADB 基线 + `fwCurrentFunctions == "MTP"` → [UsbPlanKind.PURE_STORAGE_TEMPORARY_MTP]
     * - 无 ADB 基线 + 其它 → [UsbPlanKind.PURE_STORAGE_CHARGE]
     *
     * @param selectedHasValidSingleOpticalIso 选中项是否恰好是一个可见 ISO 光驱；
     *   命中无 ADB（纯存储）计划时必须为 true，否则拒绝。
     */
    fun resolveStart(
        snapshot: UsbGadgetSnapshot,
        snapshotOk: Boolean,
        mtpSilentPropSupported: Boolean,
        session: UsbSessionInput,
        recoveryRequired: Boolean,
        isSharing: Boolean,
        selectedHasValidSingleOpticalIso: Boolean
    ): UsbDecision {
        if (!snapshotOk) return UsbDecision.Reject(ReasonCodes.VERIFY_USB_STATE)
        if (session.status == SessionInputStatus.CORRUPT) {
            return UsbDecision.Reject(ReasonCodes.VERIFY_USB_STATE)
        }
        if (snapshot.usbModeConflict) return UsbDecision.Reject(ReasonCodes.USB_MODE_CONFLICT)

        if (!snapshot.halManaged) {
            if (snapshot.mtpLinkForm !in LEGACY_STARTABLE_LINK_FORMS) {
                return UsbDecision.Reject(ReasonCodes.UNSUPPORTED_BASELINE)
            }
            if (snapshot.luns.any { it.hasMedia }) return UsbDecision.Reject(ReasonCodes.LUN_HOLDS_MEDIA)
            return UsbDecision.AllowStart(UsbPlanKind.LEGACY_RELINK)
        }

        if (isSharing) return UsbDecision.Reject(ReasonCodes.RECOVER_BEFORE_ENABLING)
        if (snapshot.luns.any { it.hasMedia }) return UsbDecision.Reject(ReasonCodes.LUN_HOLDS_MEDIA)
        if (recoveryRequired) return UsbDecision.AllowStop(restoreTarget(snapshot, session))

        val effVendor = snapshot.effectiveVendorConfig
        if (effVendor.isNotEmpty() && effVendor != "adb") {
            return UsbDecision.Reject(ReasonCodes.VENDOR_COMPOSITION_OVERRIDE)
        }

        val facts = StartFacts(
            snapshot = snapshot,
            snapshotOk = snapshotOk,
            mtpSilentPropSupported = mtpSilentPropSupported,
            // UsbStorageState.mtpSessionPending 的等价值：有效会话且当前未在共享。
            mtpSessionPending = session.status == SessionInputStatus.VALID && !isSharing,
            isSharing = isSharing,
            recoveryRequired = recoveryRequired
        )
        val reason = blockReason(facts)
        // 原因码非空即拒绝，包括「Error: Recover USB mode before enabling sharing」：
        // 有效会话仍未收敛（mtpSessionPending）时一律不直接放行，保证锁内结论与界面 startBlockReason 一致。
        if (reason != null) return UsbDecision.Reject(reason)
        if (halSupportedBaseline(snapshot)) return UsbDecision.AllowStart(UsbPlanKind.VENDOR_CHARGING)
        if (halNoAdbBaseline(facts)) {
            if (!selectedHasValidSingleOpticalIso) {
                return UsbDecision.Reject(ReasonCodes.PURE_STORAGE_REQUIRES_ONE_ISO)
            }
            return UsbDecision.AllowStart(
                if (snapshot.fwCurrentFunctions == "MTP") UsbPlanKind.PURE_STORAGE_TEMPORARY_MTP
                else UsbPlanKind.PURE_STORAGE_CHARGE
            )
        }
        if (halTemporaryMtpBaseline(facts)) {
            return UsbDecision.AllowStart(UsbPlanKind.FRAMEWORK_TEMPORARY_MTP)
        }
        // 原因码为空却落不到任何基线：宁可拒绝也不猜计划。
        return UsbDecision.Reject(ReasonCodes.VERIFY_USB_STATE)
    }

    /**
     * 「关闭共享 / 显式恢复 USB 模式」的固定恢复目标与安全动作。
     *
     * 安全出口绝不被开启准入规则阻断：策略不支持新开启时，这里照常给出弹出与恢复路径，
     * 真实占用也照常暴露（[UsbDecision.EjectOnly]），不隐藏、不吞掉。
     *
     * 优先级（高 → 低）：
     * 1. 快照不可信 → 拒绝。
     * 2. 模式冲突（模型层 `usbModeConflict`）→ 拒绝。
     * 3. 会话损坏 → 拒绝。
     * 4. [explicitRecover]：仍有介质 → 拒绝（先弹出）；不需要恢复 → [UsbDecision.NoOpAlreadySatisfied]。
     * 5. 非显式：未共享、无介质且不需要恢复 → [UsbDecision.NoOpAlreadySatisfied]。
     * 6. 其余：有介质 → [UsbDecision.EjectOnly]；无介质 → [UsbDecision.AllowStop]。
     */
    fun resolveStopOrRecover(
        snapshot: UsbGadgetSnapshot,
        snapshotOk: Boolean,
        session: UsbSessionInput,
        recoveryRequired: Boolean,
        explicitRecover: Boolean,
        stateUsbModeConflict: Boolean? = null
    ): UsbDecision {
        if (!snapshotOk) return UsbDecision.Reject(ReasonCodes.VERIFY_USB_STATE)
        // Controller 传入状态层冲突结果（含 interruptedMtpPreparation 静默准备中断豁免与纯存储会话判据）；
        // 未传入时回退模型层冲突标志，保持纯函数直接调用兼容。
        val conflict = stateUsbModeConflict ?: snapshot.usbModeConflict
        if (conflict) return UsbDecision.Reject(ReasonCodes.USB_MODE_CONFLICT)
        if (session.status == SessionInputStatus.CORRUPT) {
            return UsbDecision.Reject(ReasonCodes.VERIFY_USB_STATE)
        }
        val occupied = snapshot.luns.filter { it.hasMedia }
        if (explicitRecover) {
            if (occupied.isNotEmpty()) {
                return UsbDecision.Reject(ReasonCodes.MEDIA_MOUNTED_BEFORE_RECOVERY)
            }
            if (!recoveryRequired && !hasLegacyLinkAnomaly(snapshot)) return UsbDecision.NoOpAlreadySatisfied
        } else {
            if (!snapshot.isSharing && occupied.isEmpty() && !recoveryRequired) {
                return UsbDecision.NoOpAlreadySatisfied
            }
        }
        if (occupied.isNotEmpty()) return UsbDecision.EjectOnly(occupied.map { it.lunId })
        return UsbDecision.AllowStop(restoreTarget(snapshot, session))
    }

    /**
     * 关闭/恢复操作的固定恢复目标（唯一规则，Controller 不再各写一份）。
     *
     * - 非 HAL → [UsbRestoreTarget.LEGACY]（Legacy 不占用 HAL 会话）。
     * - 有效会话且 `baseKind` 为 `f000_charge` / `f000_mtp` → [UsbRestoreTarget.NO_ADB]。
     * - 有效会话且 `baseKind` 为 `mtp` → [UsbRestoreTarget.MTP]。
     * - 其它（无会话 / 旧 boot 记录）→ [UsbRestoreTarget.CHARGING]。
     */
    internal fun restoreTarget(
        snapshot: UsbGadgetSnapshot,
        session: UsbSessionInput
    ): UsbRestoreTarget {
        if (!snapshot.halManaged) return UsbRestoreTarget.LEGACY
        if (session.status != SessionInputStatus.VALID) return UsbRestoreTarget.CHARGING
        return when (session.baseKind) {
            SessionBaseKind.NO_ADB.wire, SessionBaseKind.MTP_NO_ADB.wire -> UsbRestoreTarget.NO_ADB
            SessionBaseKind.MTP.wire -> UsbRestoreTarget.MTP
            else -> UsbRestoreTarget.CHARGING
        }
    }

    /** 准入判据的规范化输入：UI 与锁内共用同一组事实，保证结论一致。 */
    private data class StartFacts(
        val snapshot: UsbGadgetSnapshot,
        val snapshotOk: Boolean,
        val mtpSilentPropSupported: Boolean,
        val mtpSessionPending: Boolean,
        val isSharing: Boolean,
        val recoveryRequired: Boolean
    )

    /** 与 `UsbStorageState.isHalSupportedBaseline` 等价；非 HAL 恒为 true。 */
    private fun halSupportedBaseline(s: UsbGadgetSnapshot): Boolean =
        if (!s.halManaged) true else s.halBaseTopologyOk && s.persistSysUsbConfig == "adb"

    /** 与 `UsbStorageState.isHalTemporaryMtpBaseline` 等价（含静默属性能力）。 */
    private fun halTemporaryMtpBaseline(f: StartFacts): Boolean =
        f.snapshotOk && f.snapshot.isHalTemporaryMtpBaseline && f.mtpSilentPropSupported

    /** 与 `UsbStorageState.isHalNoAdbBaseline` 等价。 */
    private fun halNoAdbBaseline(f: StartFacts): Boolean = f.snapshotOk && f.snapshot.isHalNoAdbBaseline

    /** 非 HAL 存在悬空 ffs.mtp 残留断链（与 `UsbStorageState.legacyLinkAnomaly` 一致）。 */
    private fun hasLegacyLinkAnomaly(snapshot: UsbGadgetSnapshot): Boolean =
        !snapshot.halManaged &&
            (snapshot.mtpLinkForm == "FFS_DANGLING" || snapshot.mtpLinkForm == "MIXED")

    /**
     * 原因码核心（[startBlockReason] 与 [resolveStart] 共用的唯一实现）。
     *
     * 逐条与 A2 版 `UsbStorageState.startBlockReason` 保持等价：判断顺序、字符串原文都不变，
     * 现有 UI/脚本断言与 `ScriptMessages` 映射继续成立。
     */
    private fun blockReason(f: StartFacts): String? {
        val s = f.snapshot
        if (!f.snapshotOk || !s.halManaged || f.isSharing || f.recoveryRequired) return null
        if (!f.mtpSessionPending &&
            (halSupportedBaseline(s) || halTemporaryMtpBaseline(f) || halNoAdbBaseline(f))
        ) return null
        val foreignMode = s.ptpLinkPresent || s.otherFunctionPresent ||
            s.effectiveVendorConfig !in setOf("", "adb", "mass_storage") ||
            (s.persistSysUsbConfig.isNotEmpty() && s.persistSysUsbConfig !in setOf("adb", "none"))
        return when {
            foreignMode && (s.ptpLinkPresent || s.otherFunctionPresent) ->
                ReasonCodes.UNSUPPORTED_BASELINE
            s.fwScreenLocked == true -> ReasonCodes.USB_SCREEN_LOCKED
            s.unlockedMode == UnlockedUsbMode.NON_ZERO -> ReasonCodes.USB_DEFAULT_FUNCTIONS_ENABLED
            s.fwCurrentApplied != true || s.unlockedMode == UnlockedUsbMode.UNKNOWN ->
                ReasonCodes.VERIFY_USB_STATE
            s.isHalTemporaryMtpBaseline && !f.mtpSilentPropSupported ->
                ReasonCodes.ROOT_CAPABILITY_UNAVAILABLE
            f.mtpSessionPending -> ReasonCodes.RECOVER_BEFORE_ENABLING
            foreignMode -> ReasonCodes.UNSUPPORTED_BASELINE
            s.fwCurrentFunctions == "MTP" && s.fwCurrentApplied == true &&
                s.mtpLinkCount == 1 && s.transferLinkPresent -> ReasonCodes.UNSUPPORTED_BASELINE
            else -> ReasonCodes.VERIFY_USB_STATE
        }
    }
}
