package io.github.pyjim520.isodroid.manager

import io.github.pyjim520.isodroid.models.LunFact
import io.github.pyjim520.isodroid.models.UnlockedUsbMode
import io.github.pyjim520.isodroid.models.UsbGadgetSnapshot
import kotlinx.serialization.InternalSerializationApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A3 `UsbStrategyResolver` 纯函数决策器的契约测试。
 *
 * 只覆盖决策器的纯函数边界：不触碰控制器、脚本、Android 依赖，也不写设备。
 * 用例分组：
 * - A 基线与计划映射（HAL 充电 / HAL 临时 MTP / 无 ADB 充电 / 无 ADB 临时 MTP / Legacy）。
 * - B 拒绝原因码与优先级（UI 与锁内准入结论一致，D06 核心）。
 * - C 同证据同决策（D01：厂商标识不改变计划，实现差异才改变计划）。
 * - D 关闭与恢复决策（固定恢复目标、NoOp、冲突与不可信快照）。
 *
 * 所有夹具都在本类内自建，不复用其他测试类的 private 构造器。
 */
@OptIn(InternalSerializationApi::class)
class UsbStrategyResolverTest {

    // ---------- 夹具常量 ----------

    /** HAL 充电 + ADB 支持基线的 VID/PID：PID 必须避开 ff40/ff48/ff10/ff18。 */
    private val halChargingVidPid = "0x2717:0x4e11"
    private val halMtpVidPid = "0x2717:0xff48"
    private val halNoAdbVidPid = "0x2717:0xff40"
    private val halSharingVidPid = "0x05c6:0x9015"
    private val pureSharingVidPid = "0x05c6:0xf000"

    private val emptyLuns = listOf(LunFact("0", "", true, false))
    private val mountedLuns = listOf(LunFact("0", "/a.iso", true, true))

    // ---------- 快照构造器 ----------

    /** HAL「仅充电 + USB 调试」基线：`halBaseTopologyOk && persistSysUsbConfig == "adb"`。 */
    private fun halChargingBaseline(
        vidPid: String = halChargingVidPid,
        persistSys: String = "adb",
        luns: List<LunFact> = emptyLuns,
        ptpLinkPresent: Boolean = false,
        otherFunctionPresent: Boolean = false,
        sysUsbConfig: String = "adb"
    ): UsbGadgetSnapshot = UsbGadgetSnapshot(
        udcBound = true,
        managedLinkPresent = false,
        udcState = "configured",
        luns = luns,
        vendorUsbConfig = "",
        persistVendorUsbConfig = "",
        halManaged = true,
        adbLinkPresent = true,
        // 解析器里 PTP 也算 transfer 链接；这里保持同一派生关系。
        transferLinkPresent = ptpLinkPresent,
        vidPid = vidPid,
        otherFunctionPresent = otherFunctionPresent,
        mtpLinkCount = 0,
        ptpLinkPresent = ptpLinkPresent,
        persistSysUsbConfig = persistSys,
        unlockedMode = UnlockedUsbMode.NONE,
        fwCurrentFunctions = "CHARGING",
        fwCurrentApplied = true,
        fwScreenLocked = false,
        fwAdbEnabled = true,
        sysUsbConfigfs = "2",
        sysUsbConfig = sysUsbConfig,
        mtpLinkForm = "NONE"
    )

    /** HAL「临时 MTP + ADB」基线：快照级 `isHalTemporaryMtpBaseline` 为真（不含静默属性能力）。 */
    private fun halTemporaryMtpBaseline(
        fwScreenLocked: Boolean = false,
        unlocked: UnlockedUsbMode = UnlockedUsbMode.NONE,
        fwCurrentApplied: Boolean = true
    ): UsbGadgetSnapshot = UsbGadgetSnapshot(
        udcBound = true,
        managedLinkPresent = false,
        udcState = "configured",
        luns = emptyLuns,
        vendorUsbConfig = "",
        persistVendorUsbConfig = "",
        halManaged = true,
        adbLinkPresent = true,
        transferLinkPresent = true,
        vidPid = halMtpVidPid,
        otherFunctionPresent = false,
        mtpLinkCount = 1,
        ptpLinkPresent = false,
        persistSysUsbConfig = "adb",
        unlockedMode = unlocked,
        fwCurrentFunctions = "MTP",
        fwCurrentApplied = fwCurrentApplied,
        fwScreenLocked = fwScreenLocked,
        fwAdbEnabled = true,
        sysUsbConfigfs = "2",
        mtpLinkForm = "NONE"
    )

    /**
     * HAL「无 ADB」基线：单个 0xff40 ffs.mtp 同时承载充电与临时 MTP。
     * 两个计划的物理形态逐字段相同，只有 [fwCurrentFunctions] 不同。
     */
    private fun halNoAdbBaseline(
        fwCurrentFunctions: String = "CHARGING",
        persistSys: String = "none"
    ): UsbGadgetSnapshot = UsbGadgetSnapshot(
        udcBound = true,
        managedLinkPresent = false,
        udcState = "configured",
        luns = emptyLuns,
        vendorUsbConfig = "",
        persistVendorUsbConfig = "",
        halManaged = true,
        adbLinkPresent = false,
        transferLinkPresent = true,
        vidPid = halNoAdbVidPid,
        otherFunctionPresent = false,
        mtpLinkCount = 1,
        ptpLinkPresent = false,
        persistSysUsbConfig = persistSys,
        unlockedMode = UnlockedUsbMode.NONE,
        fwCurrentFunctions = fwCurrentFunctions,
        fwCurrentApplied = true,
        fwScreenLocked = false,
        fwAdbEnabled = false,
        sysUsbConfigfs = "2",
        mtpLinkForm = "NONE"
    )

    /** Legacy（sys.usb.configfs=1）未共享基线；Framework 块按未解析处理（UNKNOWN / null）。 */
    private fun legacyBaseline(
        vidPid: String = "0x2717:0x4e11",
        mtpLinkForm: String = "NONE",
        mtpLinkCount: Int = 0,
        transferLinkPresent: Boolean = false,
        adbLinkPresent: Boolean = true,
        otherFunctionPresent: Boolean = false
    ): UsbGadgetSnapshot = UsbGadgetSnapshot(
        udcBound = true,
        managedLinkPresent = false,
        udcState = "configured",
        luns = emptyLuns,
        vendorUsbConfig = "",
        persistVendorUsbConfig = "",
        halManaged = false,
        adbLinkPresent = adbLinkPresent,
        transferLinkPresent = transferLinkPresent,
        vidPid = vidPid,
        otherFunctionPresent = otherFunctionPresent,
        mtpLinkCount = mtpLinkCount,
        ptpLinkPresent = false,
        persistSysUsbConfig = "",
        unlockedMode = UnlockedUsbMode.UNKNOWN,
        fwCurrentFunctions = null,
        fwCurrentApplied = null,
        fwScreenLocked = null,
        fwAdbEnabled = null,
        sysUsbConfigfs = "1",
        mtpLinkForm = mtpLinkForm
    )

    /**
     * Legacy 共享态：受管链接在、系统 MTP 链接让出、PID 切到 9015。
     *
     * 默认**无介质**：带介质时 `resolveStopOrRecover` 走 `EjectOnly` 而不是 `AllowStop`。
     */
    private fun legacySharing(luns: List<LunFact> = emptyLuns) = UsbGadgetSnapshot(
        udcBound = true,
        managedLinkPresent = true,
        udcState = "configured",
        luns = luns,
        vendorUsbConfig = "",
        persistVendorUsbConfig = "",
        halManaged = false,
        adbLinkPresent = true,
        transferLinkPresent = false,
        vidPid = halSharingVidPid,
        otherFunctionPresent = false,
        mtpLinkCount = 0,
        ptpLinkPresent = false,
        persistSysUsbConfig = "",
        sysUsbConfigfs = "1"
    )

    /**
     * HAL 共享态（有 ADB 变体）：厂商组合 mass_storage、受管链接在、PID 9015。
     *
     * 默认**无介质**：带介质时 `resolveStopOrRecover` 走 `EjectOnly` 而不是 `AllowStop`。
     */
    private fun halSharing(luns: List<LunFact> = emptyLuns) = UsbGadgetSnapshot(
        udcBound = true,
        managedLinkPresent = true,
        udcState = "configured",
        luns = luns,
        vendorUsbConfig = "mass_storage",
        persistVendorUsbConfig = "",
        halManaged = true,
        adbLinkPresent = true,
        transferLinkPresent = false,
        vidPid = halSharingVidPid,
        otherFunctionPresent = false,
        mtpLinkCount = 0,
        ptpLinkPresent = false,
        persistSysUsbConfig = "adb",
        unlockedMode = UnlockedUsbMode.NONE,
        fwCurrentFunctions = "CHARGING",
        fwCurrentApplied = true,
        fwScreenLocked = false,
        fwAdbEnabled = true,
        sysUsbConfigfs = "2"
    )

    /** HAL 无 ADB 纯存储共享态：F000 链路、Framework 处于 CHARGING；默认无介质。 */
    private fun pureSharing(luns: List<LunFact> = emptyLuns) = UsbGadgetSnapshot(
        udcBound = true,
        managedLinkPresent = true,
        udcState = "configured",
        luns = luns,
        vendorUsbConfig = "",
        persistVendorUsbConfig = "",
        halManaged = true,
        adbLinkPresent = false,
        transferLinkPresent = false,
        vidPid = pureSharingVidPid,
        otherFunctionPresent = false,
        mtpLinkCount = 0,
        ptpLinkPresent = false,
        persistSysUsbConfig = "none",
        unlockedMode = UnlockedUsbMode.NONE,
        fwCurrentFunctions = "CHARGING",
        fwCurrentApplied = true,
        fwScreenLocked = false,
        fwAdbEnabled = false,
        sysUsbConfigfs = "2"
    )

    /** HAL 切换中的冲突帧：系统功能与共享痕迹同时存在。 */
    private fun halModeConflictSnapshot() = UsbGadgetSnapshot(
        udcBound = true,
        managedLinkPresent = true,
        udcState = "configured",
        luns = emptyLuns,
        vendorUsbConfig = "mass_storage",
        persistVendorUsbConfig = "",
        halManaged = true,
        adbLinkPresent = true,
        transferLinkPresent = true,
        vidPid = halMtpVidPid,
        otherFunctionPresent = false,
        mtpLinkCount = 1,
        ptpLinkPresent = false,
        persistSysUsbConfig = "adb",
        unlockedMode = UnlockedUsbMode.NONE,
        fwCurrentFunctions = "MTP",
        fwCurrentApplied = true,
        fwScreenLocked = false,
        fwAdbEnabled = true,
        sysUsbConfigfs = "2"
    )

    // ---------- 便捷入口 ----------

    private fun stateOf(
        snapshot: UsbGadgetSnapshot,
        silent: Boolean = true,
        snapshotOk: Boolean = true
    ) = UsbStorageState(snapshot = snapshot, snapshotOk = snapshotOk, mtpSilentPropSupported = silent)

    private fun resolveStart(
        snapshot: UsbGadgetSnapshot,
        silent: Boolean = true,
        session: UsbSessionInput = UsbSessionInput(SessionInputStatus.NONE),
        snapshotOk: Boolean = true,
        recoveryRequired: Boolean = false,
        isSharing: Boolean = false,
        hasIso: Boolean = true
    ): UsbDecision = UsbStrategyResolver.resolveStart(
        snapshot = snapshot,
        snapshotOk = snapshotOk,
        mtpSilentPropSupported = silent,
        session = session,
        recoveryRequired = recoveryRequired,
        isSharing = isSharing,
        selectedHasValidSingleOpticalIso = hasIso
    )

    private fun resolveStop(
        snapshot: UsbGadgetSnapshot,
        session: UsbSessionInput = UsbSessionInput(SessionInputStatus.NONE),
        snapshotOk: Boolean = true,
        recoveryRequired: Boolean = false,
        explicitRecover: Boolean = false
    ): UsbDecision = UsbStrategyResolver.resolveStopOrRecover(
        snapshot = snapshot,
        snapshotOk = snapshotOk,
        session = session,
        recoveryRequired = recoveryRequired,
        explicitRecover = explicitRecover
    )

    // ======================================================================
    // A. 基线与计划映射（resolveStart 合法开启路径）
    // ======================================================================

    @Test
    fun halVendorChargingBaselineAllowsVendorChargingPlanRegardlessOfSilentProp() {
        val s = halChargingBaseline()
        assertTrue("夹具必须满足 halBaseTopologyOk", s.halBaseTopologyOk)
        assertEquals("adb", s.persistSysUsbConfig)

        assertEquals(
            UsbDecision.AllowStart(UsbPlanKind.VENDOR_CHARGING),
            resolveStart(s, silent = true)
        )
        // 现行 startBlockReason 不要求静默属性能力：充电基线两种能力结论一致
        assertEquals(
            UsbDecision.AllowStart(UsbPlanKind.VENDOR_CHARGING),
            resolveStart(s, silent = false)
        )
        assertNull(UsbStrategyResolver.startBlockReason(stateOf(s, silent = false)))
    }

    @Test
    fun halFrameworkTemporaryMtpBaselineAllowsFrameworkTemporaryMtpPlan() {
        val s = halTemporaryMtpBaseline()
        assertTrue("夹具必须满足 isHalTemporaryMtpBaseline", s.isHalTemporaryMtpBaseline)

        assertEquals(
            UsbDecision.AllowStart(UsbPlanKind.FRAMEWORK_TEMPORARY_MTP),
            resolveStart(s, silent = true)
        )
        assertNull(UsbStrategyResolver.startBlockReason(stateOf(s, silent = true)))
    }

    @Test
    fun halTemporaryMtpBaselineWithoutSilentPropIsRejectedWithRootCapabilityReason() {
        val s = halTemporaryMtpBaseline()
        val expected = "Error: USB root capability unavailable"

        assertEquals(UsbDecision.Reject(expected), resolveStart(s, silent = false))
        assertEquals(expected, UsbStrategyResolver.startBlockReason(stateOf(s, silent = false)))
    }

    @Test
    fun halNoAdbChargingBaselineAllowsPureStorageChargePlanAndRequiresOneIso() {
        val s = halNoAdbBaseline("CHARGING")
        assertTrue("夹具必须满足 isHalNoAdbBaseline", s.isHalNoAdbBaseline)

        assertEquals(
            UsbDecision.AllowStart(UsbPlanKind.PURE_STORAGE_CHARGE),
            resolveStart(s, hasIso = true)
        )
        assertEquals(
            UsbDecision.Reject("Error: Pure storage requires one ISO"),
            resolveStart(s, hasIso = false)
        )
        assertNull(UsbStrategyResolver.startBlockReason(stateOf(s)))
    }

    @Test
    fun halNoAdbTemporaryMtpBaselineAllowsPureStorageTemporaryMtpPlan() {
        val charge = halNoAdbBaseline("CHARGING")
        val mtp = halNoAdbBaseline("MTP")
        // 物理 FF40 完全相同，只有 Framework 事实不同
        assertEquals("两帧除 fwCurrentFunctions 外必须逐字段一致", mtp, charge.copy(fwCurrentFunctions = "MTP"))
        assertEquals(charge.vidPid, mtp.vidPid)
        assertEquals("ff40", mtp.idProduct)

        val chargeDecision = resolveStart(charge)
        val mtpDecision = resolveStart(mtp)
        assertEquals(UsbDecision.AllowStart(UsbPlanKind.PURE_STORAGE_CHARGE), chargeDecision)
        assertEquals(UsbDecision.AllowStart(UsbPlanKind.PURE_STORAGE_TEMPORARY_MTP), mtpDecision)
        assertNotEquals("同一 FF40 改 Framework 事实必须改变计划", chargeDecision, mtpDecision)
        // 必须落在 f000 纯存储计划，而不是 HAL 临时 MTP 计划
        assertNotEquals(
            UsbDecision.AllowStart(UsbPlanKind.FRAMEWORK_TEMPORARY_MTP),
            mtpDecision
        )
    }

    @Test
    fun legacyBaselinesAllowLegacyRelinkWithoutSilentProp() {
        val adbOnly = legacyBaseline()
        assertEquals(
            UsbDecision.AllowStart(UsbPlanKind.LEGACY_RELINK),
            resolveStart(adbOnly, silent = false)
        )
        assertNull(
            "Legacy 不进入 HAL 的 startBlockReason 准入",
            UsbStrategyResolver.startBlockReason(stateOf(adbOnly, silent = false))
        )

        // cas 的 mtp.gs0 + ffs.adb 基线：真实 legacy mass_storage 链接在，不得误伤
        val gsMtp = legacyBaseline(
            vidPid = halMtpVidPid,
            mtpLinkForm = "GS",
            mtpLinkCount = 0,
            transferLinkPresent = true,
            adbLinkPresent = true,
            otherFunctionPresent = true
        )
        assertTrue(gsMtp.hasLegacyGsMtp)
        assertEquals(
            UsbDecision.AllowStart(UsbPlanKind.LEGACY_RELINK),
            resolveStart(gsMtp, silent = false)
        )
        assertEquals(
            UsbDecision.AllowStart(UsbPlanKind.LEGACY_RELINK),
            resolveStart(gsMtp, silent = true)
        )
    }

    // ======================================================================
    // B. 拒绝原因码与优先级（UI 与锁内准入一致，D06 核心）
    // ======================================================================

    private data class ParityRow(
        val name: String,
        val snapshot: UsbGadgetSnapshot,
        val silent: Boolean,
        val plan: UsbPlanKind?,
        val rejectReason: String?
    )

    @Test
    fun startBlockReasonAndResolveStartAgreeOnEveryHalBoundary() {
        val rows = listOf(
            ParityRow(
                "HAL 充电基线合法", halChargingBaseline(), true,
                UsbPlanKind.VENDOR_CHARGING, null
            ),
            ParityRow(
                "HAL 临时 MTP 基线合法", halTemporaryMtpBaseline(), true,
                UsbPlanKind.FRAMEWORK_TEMPORARY_MTP, null
            ),
            ParityRow(
                "临时 MTP 缺静默属性能力", halTemporaryMtpBaseline(), false,
                null, "Error: USB root capability unavailable"
            ),
            ParityRow(
                "无 ADB 充电基线合法", halNoAdbBaseline("CHARGING"), true,
                UsbPlanKind.PURE_STORAGE_CHARGE, null
            ),
            ParityRow(
                "无 ADB 临时 MTP 基线合法", halNoAdbBaseline("MTP"), true,
                UsbPlanKind.PURE_STORAGE_TEMPORARY_MTP, null
            ),
            ParityRow(
                "锁屏", halTemporaryMtpBaseline(fwScreenLocked = true), true,
                null, "Error: USB screen locked"
            ),
            ParityRow(
                "解锁默认功能偏好非 0", halTemporaryMtpBaseline(unlocked = UnlockedUsbMode.NON_ZERO), true,
                null, "Error: USB default functions enabled"
            ),
            ParityRow(
                "解锁偏好未知", halTemporaryMtpBaseline(unlocked = UnlockedUsbMode.UNKNOWN), true,
                null, "Error: Could not verify USB state"
            ),
            ParityRow(
                "Framework 未 applied", halTemporaryMtpBaseline(fwCurrentApplied = false), true,
                null, "Error: Could not verify USB state"
            ),
            ParityRow(
                "PTP 模式占用", halChargingBaseline(ptpLinkPresent = true, otherFunctionPresent = true), true,
                null, "Error: Unsupported USB baseline"
            ),
            ParityRow(
                "厂商组合覆盖持久偏好", halChargingBaseline(persistSys = "mtp,adb"), true,
                null, "Error: Unsupported USB baseline"
            ),
            ParityRow(
                "FF40 真 MTP 但持久偏好为 adb", halNoAdbBaseline("MTP", persistSys = "adb"), true,
                null, "Error: Unsupported USB baseline"
            )
        )

        for (row in rows) {
            val state = stateOf(row.snapshot, silent = row.silent)
            val reason = UsbStrategyResolver.startBlockReason(state)
            val decision = UsbStrategyResolver.resolveStart(
                snapshot = row.snapshot,
                snapshotOk = true,
                mtpSilentPropSupported = row.silent,
                session = UsbSessionInput(SessionInputStatus.NONE),
                recoveryRequired = state.recoveryRequired,
                isSharing = state.isSharing,
                selectedHasValidSingleOpticalIso = true
            )

            assertEquals("${row.name}: startBlockReason", row.rejectReason, reason)
            // UI 准入与锁内准入必须给出同一结论
            assertEquals(
                "${row.name}: startBlockReason 为空当且仅当 resolveStart 放行开启",
                reason == null,
                decision is UsbDecision.AllowStart
            )
            if (row.plan != null) {
                assertEquals("${row.name}: resolveStart 计划", UsbDecision.AllowStart(row.plan), decision)
            } else {
                assertEquals(
                    "${row.name}: resolveStart 拒绝码必须与 startBlockReason 逐字一致",
                    UsbDecision.Reject(row.rejectReason!!),
                    decision
                )
            }
        }
    }

    @Test
    fun startWithUntrustedSnapshotIsRejectedEvenWhenSnapshotLooksValid() {
        val expected = UsbDecision.Reject("Error: Could not verify USB state")
        // 充电基线快照本身合法，但这一帧不可信
        assertEquals(expected, resolveStart(halChargingBaseline(), snapshotOk = false))
        // 临时 MTP 基线同样不得凭不可信快照放行
        assertEquals(expected, resolveStart(halTemporaryMtpBaseline(), snapshotOk = false))
        // 无 ADB 基线同样
        assertEquals(expected, resolveStart(halNoAdbBaseline("CHARGING"), snapshotOk = false))
    }

    @Test
    fun corruptSessionIsRejectedOnStartInsteadOfDefaultingToCharging() {
        val s = halChargingBaseline()
        val corrupt = UsbSessionInput(SessionInputStatus.CORRUPT)

        assertEquals(
            UsbDecision.Reject("Error: Could not verify USB state"),
            resolveStart(s, session = corrupt)
        )
        assertEquals(
            UsbDecision.Reject("Error: Could not verify USB state"),
            resolveStart(halTemporaryMtpBaseline(), session = corrupt)
        )
    }

    @Test
    fun corruptSessionIsRejectedOnRecoverSoNoDeviceWriteHappens() {
        // 共享中且无介质：若会话被当成「无会话」会走 CHARGING 关闭；损坏会话必须直接拒绝
        val s = halSharing(luns = emptyLuns)
        val decision = resolveStop(
            snapshot = s,
            session = UsbSessionInput(SessionInputStatus.CORRUPT),
            recoveryRequired = true,
            explicitRecover = true
        )
        assertTrue("损坏会话不得落到任何放行决策: $decision", decision is UsbDecision.Reject)
    }

    @Test
    fun halBaselineWithResidualMediaIsRejectedWithoutStarting() {
        val s = halChargingBaseline(luns = mountedLuns)
        assertTrue(s.luns.any { it.hasMedia })

        assertEquals(
            UsbDecision.Reject("Error: A LUN still holds media (turn USB sharing off first)"),
            resolveStart(s)
        )
    }

    @Test
    fun legacyDanglingOrMixedMtpLinkIsRejected() {
        val dangling = legacyBaseline(
            mtpLinkForm = "FFS_DANGLING",
            mtpLinkCount = 0,
            transferLinkPresent = true
        )
        assertEquals(
            UsbDecision.Reject("Error: Unsupported USB baseline"),
            resolveStart(dangling)
        )
        assertEquals(
            "Error: Unsupported USB baseline",
            UsbStrategyResolver.startBlockReason(UsbStorageState(snapshot = dangling, snapshotOk = true))
        )

        val mixed = legacyBaseline(
            mtpLinkForm = "MIXED",
            mtpLinkCount = 1,
            transferLinkPresent = true,
            otherFunctionPresent = true
        )
        assertEquals(
            UsbDecision.Reject("Error: Unsupported USB baseline"),
            resolveStart(mixed)
        )
    }

    @Test
    fun legacyGsMtpLinkIsAllowedSoCasIsNotBroken() {
        val gs = legacyBaseline(
            vidPid = halMtpVidPid,
            mtpLinkForm = "GS",
            mtpLinkCount = 0,
            transferLinkPresent = true,
            adbLinkPresent = true,
            otherFunctionPresent = true
        )
        assertTrue(gs.hasLegacyGsMtp)
        assertEquals(
            UsbDecision.AllowStart(UsbPlanKind.LEGACY_RELINK),
            resolveStart(gs)
        )
    }

    @Test
    fun halSharingStateRejectsAnotherStart() {
        val s = halSharing()
        val state = stateOf(s)
        assertTrue("夹具必须处于共享态", state.isSharing)

        val decision = UsbStrategyResolver.resolveStart(
            snapshot = s,
            snapshotOk = true,
            mtpSilentPropSupported = true,
            session = UsbSessionInput(SessionInputStatus.NONE),
            recoveryRequired = state.recoveryRequired,
            isSharing = state.isSharing,
            selectedHasValidSingleOpticalIso = true
        )
        assertEquals(
            UsbDecision.Reject("Error: Recover USB mode before enabling sharing"),
            decision
        )
    }

    @Test
    fun halVendorCompositionOverrideIsRejectedBeforeBaselineAdmission() {
        // 外部 RNDIS/厂商组合覆盖：基线本身仍是合法充电帧，但组合被别的东西占着
        val s = halChargingBaseline().copy(vendorUsbConfig = "rndis")
        assertTrue("厂商组合覆盖后不得再满足 halBaseTopologyOk", !s.halBaseTopologyOk)
        assertFalse("夹具不得是共享态", s.isSharing)

        assertEquals(
            UsbDecision.Reject("Error: Unsupported vendor USB composition override"),
            resolveStart(s)
        )
        // UI 侧同样必须拦住（原因码允许是厂商组合串或基线串，两者都映射到已翻译文案）
        val uiReason = UsbStrategyResolver.startBlockReason(stateOf(s))
        assertTrue(
            "UI 侧必须同样拒绝厂商组合覆盖: $uiReason",
            uiReason == "Error: Unsupported USB baseline" ||
                uiReason == "Error: Unsupported vendor USB composition override"
        )
    }

    // ======================================================================
    // C. 同证据同决策（D01）与实现差异才改变计划
    // ======================================================================

    @Test
    fun vendorIdentityDoesNotChangeHalDecision() {
        val xiaomi = halChargingBaseline(vidPid = "0x2717:0x4e11")
        val google = halChargingBaseline(vidPid = "0x18d1:0x4e11", sysUsbConfig = "adb")
        assertNotEquals("夹具必须真的换了厂商标识", xiaomi.idVendor, google.idVendor)
        assertEquals(xiaomi.idProduct, google.idProduct)

        val a = resolveStart(xiaomi)
        val b = resolveStart(google)
        assertEquals(UsbDecision.AllowStart(UsbPlanKind.VENDOR_CHARGING), a)
        assertEquals("同证据不同厂商标识必须走同一决策", a, b)
    }

    @Test
    fun vendorIdentityDoesNotChangeLegacyDecision() {
        val a = legacyBaseline(vidPid = "0x2717:0x4e11")
        val b = legacyBaseline(vidPid = "0x19d2:0x4e11")
        assertNotEquals("夹具必须真的换了厂商标识", a.idVendor, b.idVendor)

        val da = resolveStart(a)
        val db = resolveStart(b)
        assertEquals(UsbDecision.AllowStart(UsbPlanKind.LEGACY_RELINK), da)
        assertEquals("Legacy 同样不按厂商标识分流", da, db)
    }

    @Test
    fun sameModelDifferentUsbImplementationChangesPlan() {
        val hal = halChargingBaseline()
        val legacy = legacyBaseline()

        val dHal = resolveStart(hal)
        val dLegacy = resolveStart(legacy)
        assertEquals(UsbDecision.AllowStart(UsbPlanKind.VENDOR_CHARGING), dHal)
        assertEquals(UsbDecision.AllowStart(UsbPlanKind.LEGACY_RELINK), dLegacy)
        assertNotEquals("同一台模型换实现必须换计划", dHal, dLegacy)
    }

    // ======================================================================
    // D. 关闭与恢复决策（resolveStopOrRecover）
    // ======================================================================

    @Test
    fun legacySharingStopsToLegacyTarget() {
        val s = legacySharing()
        val state = stateOf(s)
        assertTrue("夹具必须处于 Legacy 共享态", state.isSharing)

        assertEquals(
            UsbDecision.AllowStop(UsbRestoreTarget.LEGACY),
            resolveStop(s, recoveryRequired = state.recoveryRequired)
        )
    }

    @Test
    fun halSessionMtpStopsToMtpTarget() {
        val s = halSharing()
        assertEquals(
            UsbDecision.AllowStop(UsbRestoreTarget.MTP),
            resolveStop(
                s,
                session = UsbSessionInput(SessionInputStatus.VALID, SessionBaseKind.MTP.wire)
            )
        )
    }

    @Test
    fun halSessionF000ChargeStopsToNoAdbTarget() {
        val s = pureSharing()
        assertEquals(
            UsbDecision.AllowStop(UsbRestoreTarget.NO_ADB),
            resolveStop(
                s,
                session = UsbSessionInput(SessionInputStatus.VALID, SessionBaseKind.NO_ADB.wire)
            )
        )
    }

    @Test
    fun halSessionF000MtpStopsToNoAdbTarget() {
        // 两种 F000 共享拓扑相同，恢复目标同为 NO_ADB（具体原功能由会话记录携带）
        val s = pureSharing()
        assertEquals(
            UsbDecision.AllowStop(UsbRestoreTarget.NO_ADB),
            resolveStop(
                s,
                session = UsbSessionInput(SessionInputStatus.VALID, SessionBaseKind.MTP_NO_ADB.wire)
            )
        )
    }

    @Test
    fun halSharingWithoutSessionStopsToChargingTarget() {
        val s = halSharing()
        assertEquals(
            UsbDecision.AllowStop(UsbRestoreTarget.CHARGING),
            resolveStop(s, session = UsbSessionInput(SessionInputStatus.NONE))
        )
    }

    @Test
    fun bootMismatchSessionIsNotUsedAsARestoreTarget() {
        val s = halSharing()
        val decision = resolveStop(
            s,
            session = UsbSessionInput(SessionInputStatus.BOOT_MISMATCH, SessionBaseKind.MTP.wire)
        )
        // 只有 VALID 会话才认 baseKind；旧 boot 记录按「无会话」处理，回落充电目标
        assertEquals(UsbDecision.AllowStop(UsbRestoreTarget.CHARGING), decision)
        assertNotEquals("过期 boot 的会话不得驱动 MTP 恢复目标", UsbDecision.AllowStop(UsbRestoreTarget.MTP), decision)
    }

    @Test
    fun stopWithMountedMediaExposesEjectOnlyInsteadOfAllowStop() {
        // HAL 共享中仍有介质：不得返回 AllowStop（会绕过安全弹出），必须给出待弹出槽位
        val halMounted = halSharing(
            luns = listOf(
                LunFact("0", "/a.iso", true, true),
                LunFact("1", "", true, true),
                LunFact("2", "/b.iso", true, true)
            )
        )
        assertEquals(
            UsbDecision.EjectOnly(listOf("0", "2")),
            resolveStop(halMounted, session = UsbSessionInput(SessionInputStatus.VALID, SessionBaseKind.MTP.wire))
        )

        // Legacy 共享中仍有介质同理：先弹介质，再谈重链
        assertEquals(
            UsbDecision.EjectOnly(listOf("0")),
            resolveStop(legacySharing(luns = mountedLuns))
        )
    }

    @Test
    fun explicitRecoverOnHealthyChargingBaselineIsNoOp() {
        val s = halChargingBaseline()
        assertTrue("夹具必须满足 halBaseTopologyOk", s.halBaseTopologyOk)
        assertEquals(
            UsbDecision.NoOpAlreadySatisfied,
            resolveStop(s, recoveryRequired = false, explicitRecover = true)
        )
    }

    @Test
    fun explicitRecoverWithMountedMediaIsRejected() {
        val s = halChargingBaseline(luns = mountedLuns)
        assertTrue(s.luns.any { it.hasMedia })

        assertEquals(
            UsbDecision.Reject("Error: Media is now mounted; eject it before recovery"),
            resolveStop(s, recoveryRequired = false, explicitRecover = true)
        )
    }

    @Test
    fun passiveStopOnIdleDeviceIsNoOp() {
        val s = halChargingBaseline()
        assertEquals(
            UsbDecision.NoOpAlreadySatisfied,
            resolveStop(s, recoveryRequired = false, explicitRecover = false)
        )
    }

    @Test
    fun recoverWithUntrustedSnapshotIsRejected() {
        assertEquals(
            UsbDecision.Reject("Error: Could not verify USB state"),
            resolveStop(
                snapshot = halChargingBaseline(),
                snapshotOk = false,
                recoveryRequired = true,
                explicitRecover = true
            )
        )
    }

    @Test
    fun recoverWithSnapshotModeConflictIsRejected() {
        val conflict = halModeConflictSnapshot()
        assertTrue("夹具必须满足 snapshot.usbModeConflict", conflict.usbModeConflict)

        assertEquals(
            UsbDecision.Reject("Error: USB mode conflict"),
            resolveStop(conflict, recoveryRequired = true, explicitRecover = true)
        )
    }

    // ======================================================================
    // 契约常量（脚本侧共享的 wire 字符串）
    // ======================================================================

    @Test
    fun planKindWireStringsStayStableForScripts() {
        val wires = UsbPlanKind.entries.associateWith { it.wire }
        assertEquals("legacy_relink", wires[UsbPlanKind.LEGACY_RELINK])
        assertEquals("vendor_charging", wires[UsbPlanKind.VENDOR_CHARGING])
        assertEquals("framework_temporary_mtp", wires[UsbPlanKind.FRAMEWORK_TEMPORARY_MTP])
        assertEquals("f000_charge", wires[UsbPlanKind.PURE_STORAGE_CHARGE])
        assertEquals("f000_mtp", wires[UsbPlanKind.PURE_STORAGE_TEMPORARY_MTP])
        assertEquals(5, UsbPlanKind.entries.size)
    }
}
