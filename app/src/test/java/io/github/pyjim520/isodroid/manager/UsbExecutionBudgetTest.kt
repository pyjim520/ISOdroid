package io.github.pyjim520.isodroid.manager

import io.github.pyjim520.isodroid.models.DiskItem
import io.github.pyjim520.isodroid.models.LunFact
import io.github.pyjim520.isodroid.models.MountAssociation
import io.github.pyjim520.isodroid.models.MountAssociationSet
import io.github.pyjim520.isodroid.models.UnlockedUsbMode
import io.github.pyjim520.isodroid.models.UsbGadgetSnapshot
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.InternalSerializationApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/**
 * A4 阶段专项测试：执行链固定计划贯通、单调 deadline 预算、去英文文本判定。
 *
 * 全部只在控制器边界内运行（不构造 `RootManager` / 任何 Android 依赖），保护以下不变量：
 *
 * 1. **固定计划贯通**：`startSharing` 下发给后端的 [UsbPlanRequest] 必须携带与准入决策一致的
 *    [UsbPlanKind]（Legacy 重链 / 临时 MTP / F000 充电 / F000 真 MTP），并同时带上会话基线
 *    `mtpBase` 与 Shell 预算 `budgetCs`；Shell 预算必须严格早于外层进程超时结束。
 * 2. **F04 单调 deadline**：`nanoTime` 注入的虚拟单调时钟证明，关闭后的每一次 `readSnapshot`
 *    只拿「剩余预算」，绝不每一次回读都重新拿满 15s；预算耗尽后不再发起新的拓扑写入。
 * 3. **F03 预算耗尽零写入**：开启预检 / Legacy 关闭弹出 / 显式恢复三条路径在预算耗尽后
 *    都不得发起新的 `turnOnGadget` / `turnOffGadget` 写入。
 * 4. **不可变 [UsbStopRequest]**：普通关闭与用户显式恢复共享同一个固定 `target` 与
 *    `mtpRestore`；落到充电中间态时不自动二次派发恢复（用户可显式再试一次）。
 * 5. **去英文文本判定**：`canRecover` 受控补救只取决于脚本是否完成与安全前置条件，
 *    不依赖匹配某一句英文文案；锁冲突必须 0 次补救。Legacy 关闭失败保留恢复标记同样
 *    不依赖英文句子的特定匹配（C05）。
 * 6. **LUN 单项操作预算透传**：`mountItem` / `ejectItem` 必须收到非空且不超过
 *    [RootManager.USB_LUN_SCRIPT_TIMEOUT_MS] 的 `timeoutMs`。
 */
@OptIn(InternalSerializationApi::class)
class UsbExecutionBudgetTest {

    // ---------- 常量（与生产代码逐字一致） ----------

    private val mtpVidPid = "0x2717:0xff48"
    private val noAdbVidPid = "0x2717:0xff40"
    private val halChargingVidPid = "0x18d1:0x4e11"
    private val halSharingVidPid = "0x05c6:0x9015"
    private val pureSharingVidPid = "0x05c6:0xf000"

    // ---------- fakes（本类私有，不复用其它测试文件的类） ----------

    private class FakeStore(var items: MutableList<DiskItem>) : DiskItemStore {
        override suspend fun items(): List<DiskItem> = items.toList()
        override suspend fun remove(itemId: UUID) {
            items.removeAll { it.id == itemId }
        }

        override suspend fun mutate(transform: (List<DiskItem>) -> List<DiskItem>?): List<DiskItem> {
            val next = transform(items.toList())
            if (next != null) items = next.toMutableList()
            return items.toList()
        }
    }

    private class FakeAssoc : MountAssociationStore {
        var set = MountAssociationSet(bootId = "boot-1", associations = emptyList())
        override suspend fun current(): MountAssociationSet = set
        override suspend fun record(association: MountAssociation) {
            set = set.copy(associations = set.associations.filterNot { it.lunId == association.lunId } + association)
        }

        override suspend fun clearLun(lunId: String) {
            set = set.copy(associations = set.associations.filterNot { it.lunId == lunId })
        }

        override suspend fun clearItem(itemId: UUID) {
            set = set.copy(associations = set.associations.filterNot { it.itemId == itemId })
        }

        override suspend fun clearAll() {
            set = set.copy(associations = emptyList())
        }
    }

    /** 虚拟单调时钟：测试自己推进它，用来证明 deadline 预算是「剩余量」而不是每步重新计时。 */
    private class FakeClock {
        var nowMs: Long = 0L
        fun advance(ms: Long) {
            nowMs += ms
        }

        fun nanoTime(): Long = nowMs * 1_000_000L
    }

    /** 记录每一次后端调用的参数，用来锁定预算与固定计划/固定恢复目标契约。 */
    private class FakeBackend(var snap: UsbGadgetSnapshot) : UsbBackend {
        val log = mutableListOf<String>()
        val snapshotTimeouts = mutableListOf<Long?>()
        val planRequests = mutableListOf<UsbPlanRequest>()
        val stopRequests = mutableListOf<UsbStopRequest>()
        val mountTimeouts = mutableListOf<Long?>()
        val ejectTimeouts = mutableListOf<Long?>()

        var turnOnHandler: ((FakeBackend) -> String)? = null
        var turnOffHandler: ((FakeBackend, UsbStopRequest) -> String)? = null
        var onSnapshot: (() -> Unit)? = null
        var onEject: ((String) -> Unit)? = null
        var afterMount: UsbGadgetSnapshot? = null
        var silentProp = true

        override suspend fun readSnapshot(timeoutMs: Long?): Result<UsbGadgetSnapshot> {
            snapshotTimeouts += timeoutMs
            log += "snapshot"
            onSnapshot?.invoke()
            return Result.success(snap)
        }

        override suspend fun turnOnGadget(request: UsbPlanRequest): String {
            planRequests += request
            log += "turnOn"
            return turnOnHandler?.invoke(this) ?: "Success"
        }

        override suspend fun turnOffGadget(request: UsbStopRequest): String {
            stopRequests += request
            log += if (request.recover) "recoverOff" else "turnOff"
            return turnOffHandler?.invoke(this, request) ?: "Success"
        }

        override suspend fun supportsSilentProp(): Boolean = silentProp

        override suspend fun mountItem(item: DiskItem, timeoutMs: Long?): String {
            mountTimeouts += timeoutMs
            log += "mount:${item.name}"
            afterMount?.let { snap = it }
            return "Success:0"
        }

        override suspend fun ejectItem(lunId: String, timeoutMs: Long?): String {
            ejectTimeouts += timeoutMs
            log += "eject:$lunId"
            onEject?.invoke(lunId)
            snap = snap.copy(luns = snap.luns.map { if (it.lunId == lunId) it.copy(backingPath = "") else it })
            return "Success:$lunId"
        }

        override suspend fun forceEjectItem(lunId: String, timeoutMs: Long?): String {
            log += "forceEject:$lunId"
            return "Success:$lunId"
        }

        /** 显式恢复（`recover=true`）被派发的次数。 */
        val recoverOffCount: Int get() = stopRequests.count { it.recover }
    }

    // ---------- 快照构造 ----------

    /** Legacy 未共享基线：udc 已绑定、无受管链接、系统 MTP 链路在、无介质。 */
    private fun legacyBaseline() = UsbGadgetSnapshot(
        udcBound = true,
        managedLinkPresent = false,
        udcState = "configured",
        luns = listOf(LunFact("0", "", true, false)),
        vendorUsbConfig = "",
        persistVendorUsbConfig = "",
        halManaged = false,
        adbLinkPresent = true,
        transferLinkPresent = true,
        vidPid = mtpVidPid,
        otherFunctionPresent = false,
        mtpLinkCount = 0,
        ptpLinkPresent = false,
        persistSysUsbConfig = ""
    )

    /** Legacy 共享态：受管链接在、PID 切到 9015、LUN 0 有介质。 */
    private fun legacySharing(backing: String = "/a.iso") = UsbGadgetSnapshot(
        udcBound = true,
        managedLinkPresent = true,
        udcState = "configured",
        luns = listOf(LunFact("0", backing, true, true)),
        vendorUsbConfig = "",
        persistVendorUsbConfig = "",
        halManaged = false,
        adbLinkPresent = true,
        transferLinkPresent = false,
        vidPid = halSharingVidPid,
        otherFunctionPresent = false,
        mtpLinkCount = 0,
        ptpLinkPresent = false,
        persistSysUsbConfig = ""
    )

    /** Legacy 关闭失败后的回读：UDC 未绑定、无受管链接、无系统传输链接、LUN 全空。 */
    private fun legacyUnboundNoLink() = UsbGadgetSnapshot(
        udcBound = false,
        managedLinkPresent = false,
        udcState = "",
        luns = listOf(LunFact("0", "", true, false)),
        vendorUsbConfig = "",
        persistVendorUsbConfig = "",
        halManaged = false,
        adbLinkPresent = false,
        transferLinkPresent = false,
        vidPid = "",
        otherFunctionPresent = false,
        mtpLinkCount = 0,
        ptpLinkPresent = false,
        persistSysUsbConfig = ""
    )

    /** HAL 充电 + ADB 支持基线（VendorCharging 计划起点，也是干净充电恢复目标）。 */
    private fun halChargingBaseline() = UsbGadgetSnapshot(
        udcBound = true,
        managedLinkPresent = false,
        udcState = "configured",
        luns = emptyList(),
        vendorUsbConfig = "",
        persistVendorUsbConfig = "",
        halManaged = true,
        adbLinkPresent = true,
        transferLinkPresent = false,
        vidPid = halChargingVidPid,
        otherFunctionPresent = false,
        mtpLinkCount = 0,
        ptpLinkPresent = false,
        persistSysUsbConfig = "adb"
    )

    /**
     * HAL 关闭后的「未共享、LUN 空、vendor 组合已回基础值，但 PID 还停在 ff48」中间态：
     * 未满足 `halBaselineRestored`，也不是 `systemModeActive`。
     */
    private fun halPendingRestore() = halChargingBaseline().copy(vidPid = mtpVidPid)

    /** HAL 共享态（有 ADB 变体）：厂商组合 mass_storage、受管链接在、PID 9015。 */
    private fun halSharing(backing: String = "/a.iso") = UsbGadgetSnapshot(
        udcBound = true,
        managedLinkPresent = true,
        udcState = "configured",
        luns = listOf(LunFact("0", backing, true, true)),
        vendorUsbConfig = "mass_storage",
        persistVendorUsbConfig = "",
        halManaged = true,
        adbLinkPresent = true,
        transferLinkPresent = false,
        vidPid = halSharingVidPid,
        otherFunctionPresent = false,
        mtpLinkCount = 0,
        ptpLinkPresent = false,
        persistSysUsbConfig = "adb"
    )

    /** HAL 共享痕迹仍在但 UDC 已解绑：无介质且需要恢复（`recoveryRequired`）。 */
    private fun halBrokenSharing() = halSharing(backing = "").copy(udcBound = false)

    /** HAL 临时 MTP + ADB 基线（FrameworkTemporaryMtp 计划起点）。 */
    private fun mtpBaseline() = UsbGadgetSnapshot(
        udcBound = true,
        managedLinkPresent = false,
        udcState = "configured",
        luns = listOf(LunFact("0", "", true, false)),
        vendorUsbConfig = "",
        persistVendorUsbConfig = "",
        halManaged = true,
        adbLinkPresent = true,
        transferLinkPresent = true,
        vidPid = mtpVidPid,
        otherFunctionPresent = false,
        mtpLinkCount = 1,
        ptpLinkPresent = false,
        persistSysUsbConfig = "adb",
        unlockedMode = UnlockedUsbMode.NONE,
        fwCurrentFunctions = "MTP",
        fwCurrentApplied = true,
        fwScreenLocked = false,
        fwAdbEnabled = true
    )

    /**
     * HAL 无 ADB 充电 / 真 MTP 基线（单 0xff40 ffs.mtp 拓扑）。
     * 两个计划物理形态完全一致，只有 [fwFunctions] 不同。
     */
    private fun noAdbBaseline(fwFunctions: String = "CHARGING") = UsbGadgetSnapshot(
        udcBound = true,
        managedLinkPresent = false,
        udcState = "configured",
        luns = listOf(LunFact("0", "", true, false)),
        vendorUsbConfig = "",
        persistVendorUsbConfig = "",
        halManaged = true,
        adbLinkPresent = false,
        transferLinkPresent = true,
        vidPid = noAdbVidPid,
        otherFunctionPresent = false,
        mtpLinkCount = 1,
        ptpLinkPresent = false,
        persistSysUsbConfig = "none",
        unlockedMode = UnlockedUsbMode.NONE,
        fwCurrentFunctions = fwFunctions,
        fwCurrentApplied = true,
        fwScreenLocked = false,
        fwAdbEnabled = false
    )

    /** HAL 无 ADB 纯存储共享态：F000 链路、单个只读 CD-ROM、Framework 处于 CHARGING。 */
    private fun pureSharing(backing: String = "/a.iso") = UsbGadgetSnapshot(
        udcBound = true,
        managedLinkPresent = true,
        udcState = "configured",
        luns = listOf(LunFact("0", backing, true, true)),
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
        fwAdbEnabled = false
    )

    private fun isoItem(path: String = "/a.iso") = DiskItem(
        id = UUID.randomUUID(), mode = "ISO", path = path, name = "a.iso",
        isSelected = true, isHidden = false, cdrom = true
    )

    // ---------- 控制器装配 ----------

    private fun controller(
        backend: FakeBackend,
        items: List<DiskItem> = listOf(isoItem()),
        sessionStore: MtpSessionStore = InMemoryMtpSessionStore(),
        clock: FakeClock? = null
    ): UsbStorageController {
        val nanoSource: () -> Long = if (clock != null) ({ clock.nanoTime() }) else ({ System.nanoTime() })
        return UsbStorageController(
            backend = backend,
            store = FakeStore(items.toMutableList()),
            associations = FakeAssoc(),
            fileOps = object : FileOps {
                override suspend fun deleteFile(path: String): String = "Success"
            },
            maxDevices = { 2 },
            bootId = { BOOT },
            nanoTime = nanoSource,
            mtpSessionStore = sessionStore
        )
    }

    /** Shell 内部预算必须严格早于外层进程超时结束（外层还要留出退出与结果读取余量）。 */
    private fun assertShellBudgetPrecedesProcessTimeout(request: UsbPlanRequest, label: String) {
        assertTrue("$label：开启超时必须为正，实际=${request.timeoutMs}", request.timeoutMs > 0L)
        val cs = request.budgetCs
        if (cs != null) {
            assertTrue(
                "$label：Shell 预算必须严格早于外层进程超时：cs=$cs timeout=${request.timeoutMs}",
                cs * 10L < request.timeoutMs
            )
        }
    }

    // ---------- 1. 固定计划贯通 ----------

    @Test
    fun startSharingPassesFixedPlanKindMatchingSessionAndBudget() = runBlocking {
        // ① Legacy 基线：脚本侧重链，不落 HAL 会话、不带 cs 预算、不带 HAL 会话恢复目标。
        val legacyItem = isoItem()
        val legacyBackend = FakeBackend(legacyBaseline())
        legacyBackend.turnOnHandler = { it.snap = legacySharing(); "Success" }
        val legacySessions = InMemoryMtpSessionStore()
        val legacyController = controller(legacyBackend, items = listOf(legacyItem), sessionStore = legacySessions)
        assertEquals("Legacy 开启应成功", "Success", legacyController.startSharing(listOf(legacyItem)))
        val legacyPlan = legacyBackend.planRequests.single()
        assertEquals("Legacy 必须固定走 LEGACY_RELINK", UsbPlanKind.LEGACY_RELINK, legacyPlan.plan)
        assertNull("Legacy 计划不得携带 HAL 会话恢复目标", legacyPlan.mtpBase)
        assertNull("Legacy 计划不得携带 cs 预算", legacyPlan.budgetCs)
        assertNull("Legacy 开启不得写 HAL 会话记录", legacySessions.read())
        assertShellBudgetPrecedesProcessTimeout(legacyPlan, "Legacy")
        assertEquals("Legacy 计划必须携带被选中的镜像", listOf(legacyItem), legacyPlan.selected)

        // ② HAL 临时 MTP + ADB 基线：先落 mtp 会话，再带 mtpBase + cs 预算写拓扑。
        val mtpItem = isoItem()
        val mtpBackend = FakeBackend(mtpBaseline())
        mtpBackend.turnOnHandler = { it.snap = halSharing(); "Success" }
        val mtpController = controller(mtpBackend, items = listOf(mtpItem))
        assertEquals("临时 MTP 基线开启应成功", "Success", mtpController.startSharing(listOf(mtpItem)))
        val mtpPlan = mtpBackend.planRequests.single()
        assertEquals(
            "HAL 临时 MTP 基线必须固定走 FRAMEWORK_TEMPORARY_MTP",
            UsbPlanKind.FRAMEWORK_TEMPORARY_MTP, mtpPlan.plan
        )
        assertEquals("临时 MTP 计划的会话基线必须是 mtp", "mtp", requireNotNull(mtpPlan.mtpBase).baseKind)
        assertNotNull("HAL 开启必须携带 cs 预算", mtpPlan.budgetCs)
        assertTrue("HAL 开启超时不得超过 15s 上限", mtpPlan.timeoutMs in 1L..RootManager.USB_HAL_TURN_TIMEOUT_MS)
        assertShellBudgetPrecedesProcessTimeout(mtpPlan, "FrameworkTemporaryMtp")

        // ③ HAL 无 ADB 充电基线：F000 纯存储，从充电基线开启。
        val chargeItem = isoItem()
        val chargeBackend = FakeBackend(noAdbBaseline("CHARGING"))
        chargeBackend.turnOnHandler = { it.snap = pureSharing(); "Success" }
        val chargeController = controller(chargeBackend, items = listOf(chargeItem))
        assertEquals("无 ADB 充电基线开启应成功", "Success", chargeController.startSharing(listOf(chargeItem)))
        val chargePlan = chargeBackend.planRequests.single()
        assertEquals("无 ADB 充电基线必须固定走 PURE_STORAGE_CHARGE", UsbPlanKind.PURE_STORAGE_CHARGE, chargePlan.plan)
        assertEquals("充电基线的会话类型必须是 f000_charge", "f000_charge", requireNotNull(chargePlan.mtpBase).baseKind)
        assertEquals("无 ADB 会话必须记录原始 persist.sys 值", "none", chargePlan.mtpBase!!.origPersistSys)
        assertNotNull("HAL 纯存储开启必须携带 cs 预算", chargePlan.budgetCs)
        assertShellBudgetPrecedesProcessTimeout(chargePlan, "PureStorageCharge")

        // ④ HAL 无 ADB 真 MTP 基线：物理形态与 ③ 完全相同，只有 Framework 目标不同。
        val pureMtpItem = isoItem()
        val pureMtpBackend = FakeBackend(noAdbBaseline("MTP"))
        pureMtpBackend.turnOnHandler = { it.snap = pureSharing(); "Success" }
        val pureMtpController = controller(pureMtpBackend, items = listOf(pureMtpItem))
        assertEquals("无 ADB 真 MTP 基线开启应成功", "Success", pureMtpController.startSharing(listOf(pureMtpItem)))
        val pureMtpPlan = pureMtpBackend.planRequests.single()
        assertEquals(
            "无 ADB 真 MTP 基线必须固定走 PURE_STORAGE_TEMPORARY_MTP",
            UsbPlanKind.PURE_STORAGE_TEMPORARY_MTP, pureMtpPlan.plan
        )
        assertEquals("真 MTP 基线的会话类型必须是 f000_mtp", "f000_mtp", requireNotNull(pureMtpPlan.mtpBase).baseKind)
        assertEquals("无 ADB 会话必须记录原始 ffs.mtp 链接", true, pureMtpPlan.mtpBase!!.origMtpLink)
        assertNotNull("HAL 纯存储开启必须携带 cs 预算", pureMtpPlan.budgetCs)
        assertShellBudgetPrecedesProcessTimeout(pureMtpPlan, "PureStorageTemporaryMtp")
    }

    // ---------- 2. F04：回读只拿剩余预算（单调时钟注入证明） ----------

    @Test
    fun snapshotReadbacksNeverReuseFullBudgetUnderMonotonicClock() = runBlocking {
        val clock = FakeClock()
        val b = FakeBackend(halSharing(backing = ""))
        b.turnOffHandler = { fake, _ ->
            // 关闭脚本自己就吃掉了 12s（HAL 端到端总预算 15s），只剩约 3s。
            clock.advance(12_000L)
            fake.snap = halSharing(backing = "")
            "Error: USB mode did not restore cleanly"
        }
        val c = controller(b, clock = clock)

        val r = c.stopSharing()
        assertTrue("关闭未收敛必须报错：$r", r.startsWith("Error"))
        assertEquals("剩余预算内只允许一次关闭写入", 1, b.stopRequests.size)
        assertEquals("关闭写入不得自动升级为恢复", 0, b.recoverOffCount)

        val timeouts = b.snapshotTimeouts.map { requireNotNull(it) }
        assertEquals("首次预检拿满只读快照上限", RootManager.USB_SNAPSHOT_TIMEOUT_MS, timeouts.first())
        val afterOff = timeouts.drop(1)
        assertTrue("关闭后必须至少再做一次只读复核：$timeouts", afterOff.isNotEmpty())
        assertTrue(
            "关闭后的每一次回读都必须缩小到剩余预算内，绝不能重新拿满 15s：$afterOff",
            afterOff.all { it < RootManager.USB_SNAPSHOT_TIMEOUT_MS }
        )
        assertTrue(
            "回读预算必须随虚拟时间推进单调不增：$afterOff",
            afterOff == afterOff.sortedDescending()
        )
        assertTrue(
            "虚拟时间推进 12s 后剩余预算约 3s，回读不得再超过它：$afterOff",
            afterOff.all { it <= 3_000L }
        )
    }

    // ---------- 3. F03：预算耗尽时不发起新的拓扑写入 ----------

    @Test
    fun exhaustedBudgetBlocksNewTurnOnTopologyWrite() = runBlocking {
        val clock = FakeClock()
        val b = FakeBackend(halChargingBaseline())
        // 预检只读快照就吃掉 16s，超过 HAL 端到端 15s 预算。
        b.onSnapshot = { clock.advance(16_000L) }
        val c = controller(b, clock = clock)

        val r = c.startSharing(listOf(isoItem()))

        assertTrue("预算耗尽的开启必须报错：$r", r.startsWith("Error"))
        assertTrue("预算耗尽绝不得发起开启写入：${b.log}", b.planRequests.isEmpty())
        assertFalse("失败后必须释放 busy", c.state.value.busy)
    }

    @Test
    fun exhaustedLegacyBudgetBlocksTurnOffAfterEject() = runBlocking {
        val clock = FakeClock()
        val b = FakeBackend(legacySharing())
        // Legacy 总预算 75s：一次弹出就把虚拟时间推过预算。
        b.onEject = { clock.advance(80_000L) }
        val c = controller(b, clock = clock)

        val r = c.stopSharing()

        assertTrue("预算耗尽的 Legacy 关闭必须报错：$r", r.startsWith("Error"))
        val ejectTimeout = b.ejectTimeouts.single()
        assertTrue(
            "安全弹出本身仍必须发生一次且受 4s 单次上限约束，实际=$ejectTimeout",
            ejectTimeout != null && ejectTimeout in 1L..4_000L
        )
        assertTrue("预算耗尽后绝不得再发起 turnOff：${b.log}", b.stopRequests.isEmpty())
        assertFalse("失败后必须释放 busy", c.state.value.busy)
    }

    @Test
    fun exhaustedBudgetBlocksExplicitRecoveryWrite() = runBlocking {
        val clock = FakeClock()
        val b = FakeBackend(halBrokenSharing())
        b.onSnapshot = { clock.advance(16_000L) }
        val c = controller(b, clock = clock)

        val r = c.recoverUsbMode()

        assertTrue("预算耗尽的显式恢复必须报错：$r", r.startsWith("Error"))
        assertTrue("预算耗尽绝不得发起恢复写入：${b.log}", b.stopRequests.isEmpty())
        assertFalse("失败后必须释放 busy", c.state.value.busy)
    }

    // ---------- 4. 不可变 UsbStopRequest：固定目标贯穿普通关闭与显式恢复 ----------

    @Test
    fun stopAndExplicitRecoverKeepFixedNoAdbTargetAndNeverAutoRedispatch() = runBlocking {
        val session = StoredMtpSession(BOOT, "", noAdbVidPid, SessionBaseKind.MTP_NO_ADB.wire, "none", true)
        val sessions = InMemoryMtpSessionStore().apply { write(session) }
        val b = FakeBackend(pureSharing())
        b.turnOffHandler = { fake, request ->
            if (request.recover) {
                fake.snap = noAdbBaseline("MTP")
                "Success"
            } else {
                // 普通关闭脚本报 Success，但回读仍停在充电中间态（fwCurrentFunctions=CHARGING）。
                fake.snap = noAdbBaseline("CHARGING")
                "Success"
            }
        }
        val c = controller(b, sessionStore = sessions)

        val first = c.stopSharing()

        assertTrue("落到充电中间态不得报成功：$first", first.startsWith("Error"))
        assertEquals("普通关闭只派发一次 turnOff，绝不自动二次派发 MTP 恢复", 1, b.stopRequests.size)
        val normal = b.stopRequests.single()
        assertEquals(UsbRestoreTarget.NO_ADB, normal.target)
        assertFalse("普通关闭请求不得标记 recover", normal.recover)
        assertEquals("f000_mtp", requireNotNull(normal.mtpRestore).baseKind)
        assertNotNull("中间态必须保留会话记录供显式恢复使用", sessions.read())
        assertTrue("中间态必须暴露恢复入口", c.state.value.recoveryRequired)

        val recovered = c.recoverUsbMode()

        assertEquals("显式恢复到原真 MTP 基线应成功", "Success", recovered)
        assertEquals("显式恢复只追加一次写入", 2, b.stopRequests.size)
        val explicit = b.stopRequests.last()
        assertTrue("显式恢复必须标记 recover", explicit.recover)
        assertEquals("恢复目标不得被充电中间态改掉", UsbRestoreTarget.NO_ADB, explicit.target)
        assertEquals(
            "恢复目标不得被充电中间态改掉",
            "f000_mtp", requireNotNull(explicit.mtpRestore).baseKind
        )
        assertNull("恢复到原真 MTP 基线后才清除会话记录", sessions.read())
        assertFalse("恢复完成后不得再要求恢复", c.state.value.recoveryRequired)
        assertTrue("恢复完成后应回到无 ADB 基线", c.state.value.isHalNoAdbBaseline)
    }

    // ---------- 5. canRecover：受控补救次数上限与固定目标 ----------

    @Test
    fun chargingRemedyStaysBoundedToOneAndKeepsChargingTarget() = runBlocking {
        val b = FakeBackend(halSharing(backing = ""))
        b.turnOffHandler = { fake, request ->
            if (request.recover) {
                fake.snap = halChargingBaseline()
                "Success"
            } else {
                fake.snap = halPendingRestore()
                "Success"
            }
        }
        val c = controller(b)

        val r = c.stopSharing()

        assertEquals("一次受控补救后应报告成功", "Success", r)
        assertEquals("C04：VendorCharging 至多一次受控补救", 1, b.recoverOffCount)
        assertTrue(
            "关闭写入总数不得超过一次普通关闭 + 一次补救：${b.log}",
            b.stopRequests.size <= 2
        )
        assertTrue(
            "全程恢复目标必须固定在 CHARGING：${b.stopRequests.map { it.target }}",
            b.stopRequests.all { it.target == UsbRestoreTarget.CHARGING }
        )
        assertNotNull("HAL 补救必须带 cs 预算", b.stopRequests.last().budgetCs)
        assertFalse("补救成功后不得再要求恢复", c.state.value.recoveryRequired)
    }

    // ---------- 6. canRecover：去英文文本判定 ----------

    @Test
    fun chargingRemedyDecisionFollowsScriptOutcomeNotEnglishText() = runBlocking {
        // 同一份回读中间态，只改 turnOff 的错误文案：补救决策取决于脚本是否完成与安全前置条件，
        // 不取决于某一句英文文案是否出现；锁冲突在任何实现下都必须 0 次补救。
        val cases = listOf(
            "Success" to 1,
            "Error: USB mode did not restore cleanly" to 1,
            "Error: Another USB operation is still in progress" to 0
        )
        for ((errorText, expectedRemedies) in cases) {
            val b = FakeBackend(halSharing(backing = ""))
            b.turnOffHandler = { fake, request ->
                if (request.recover) {
                    fake.snap = halChargingBaseline()
                    "Success"
                } else {
                    fake.snap = halPendingRestore()
                    errorText
                }
            }
            val c = controller(b)

            val r = c.stopSharing()

            assertEquals(
                "「$errorText」下的受控补救次数",
                expectedRemedies, b.recoverOffCount
            )
            assertEquals(
                "「$errorText」下只允许一次普通关闭写入",
                1, b.stopRequests.count { !it.recover }
            )
            if (expectedRemedies == 0) {
                assertTrue("锁冲突绝不得补救，也不得谎报成功：$r", r.startsWith("Error"))
            } else {
                assertEquals("「$errorText」下补救完成后应报告成功", "Success", r)
            }
            assertTrue(
                "「$errorText」下所有关闭写入的目标都必须固定为 CHARGING：${b.stopRequests.map { it.target }}",
                b.stopRequests.all { it.target == UsbRestoreTarget.CHARGING }
            )
        }
    }

    // ---------- 7. LUN 单项操作的预算透传 ----------

    @Test
    fun mountAndEjectPropagateBudgetBoundedLunTimeouts() = runBlocking {
        val item = isoItem()
        val b = FakeBackend(halSharing(backing = ""))
        b.afterMount = halSharing(backing = item.path!!)
        val c = controller(b, items = listOf(item))

        val mounted = c.mountSelected(item)

        assertEquals("单项挂载应成功", "Success:0", mounted)
        val mountTimeout = requireNotNull(b.mountTimeouts.single()) { "单项挂载必须传递非空 timeoutMs" }
        assertTrue("挂载超时必须为正，实际=$mountTimeout", mountTimeout > 0L)
        assertTrue(
            "挂载超时不得超过 LUN 脚本上限，实际=$mountTimeout",
            mountTimeout <= RootManager.USB_LUN_SCRIPT_TIMEOUT_MS
        )

        val ejected = c.ejectSelected(item)

        assertEquals("单项弹出应成功", "Success:0", ejected)
        val ejectTimeout = requireNotNull(b.ejectTimeouts.single()) { "单项弹出必须传递非空 timeoutMs" }
        assertTrue("弹出超时必须为正，实际=$ejectTimeout", ejectTimeout > 0L)
        assertTrue(
            "弹出超时不得超过 LUN 脚本上限，实际=$ejectTimeout",
            ejectTimeout <= RootManager.USB_LUN_SCRIPT_TIMEOUT_MS
        )
    }

    // ---------- 8. 关闭路径的单次写入上限与 cs 换算 ----------

    @Test
    fun ejectAndCloseTimeoutsAreCappedByPerWriteBudgetCaps() = runBlocking {
        val b = FakeBackend(halSharing(backing = "/a.iso"))
        b.turnOffHandler = { fake, _ ->
            fake.snap = halChargingBaseline()
            "Success"
        }
        val c = controller(b)

        val r = c.stopSharing()

        assertEquals("关闭应成功", "Success", r)
        val ejectTimeout = requireNotNull(b.ejectTimeouts.single())
        assertTrue("关闭前的安全弹出必须受 4s 单次上限约束，实际=$ejectTimeout", ejectTimeout in 1L..4_000L)
        val off = b.stopRequests.single()
        assertTrue("HAL 普通关闭必须受 7.5s 单次上限约束，实际=${off.timeoutMs}", off.timeoutMs in 1L..7_500L)
        val cs = requireNotNull(off.budgetCs)
        assertEquals("关闭 Shell 预算换算必须是 (timeoutMs - 200) / 10", (off.timeoutMs - 200L) / 10L, cs)
        assertTrue("Shell 预算必须严格早于外层进程超时：cs=$cs timeout=${off.timeoutMs}", cs * 10L < off.timeoutMs)
        assertTrue("全程只有一次关闭写入", b.stopRequests.size == 1)
    }

    // ---------- 9. C05：Legacy 关闭失败保留重试不依赖英文特定句子 ----------

    @Test
    fun legacyStopErrorKeepsRecoveryRequiredRegardlessOfMessageText() = runBlocking {
        val b = FakeBackend(legacySharing())
        b.turnOffHandler = { fake, _ ->
            fake.snap = legacyUnboundNoLink()
            // 刻意不是 "Error: USB config did not restore cleanly"。
            "Error: Some new legacy restore failure"
        }
        val c = controller(b)

        val r = c.stopSharing()

        assertEquals("Legacy 关闭必须原样回传错误", "Error: Some new legacy restore failure", r)
        assertEquals("Legacy 关闭失败不得自动重发写入", 1, b.stopRequests.size)
        assertEquals("Legacy 关闭失败不得自动派发恢复", 0, b.recoverOffCount)
        assertTrue(
            "恢复标记不得因英文串不匹配而丢失（C05）",
            c.state.value.recoveryRequired
        )
        assertFalse("失败后必须释放 busy", c.state.value.busy)

        b.turnOffHandler = { fake, _ ->
            fake.snap = legacyBaseline()
            "Success"
        }

        val recovered = c.recoverUsbMode()

        assertEquals("显式恢复应成功", "Success", recovered)
        assertTrue("显式恢复必须走 recover=true 的写入", b.recoverOffCount == 1)
        assertFalse("恢复完成后不得再要求恢复", c.state.value.recoveryRequired)
    }

    private companion object {
        const val BOOT = "boot-1"
    }
}
