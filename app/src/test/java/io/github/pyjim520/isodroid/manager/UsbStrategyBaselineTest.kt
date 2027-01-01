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
import java.io.IOException
import java.util.UUID

/**
 * A1 阶段 JVM 行为基线与预算/策略不变量测试。
 *
 * 全部在控制器边界内运行（不触碰 Android 依赖），保护以下不变量：
 * 1. Legacy 共享不占用 HAL 的 [MtpSessionStore]（脚本侧快照与 HAL 会话是两套恢复通道）。
 * 2. Legacy 与 HAL 的预算单位、超时上限与恢复目标参数契约（为 A4 锁死接口）。
 * 3. Legacy 正常空共享保持 ON 且不产生恢复入口（C01）。
 * 4. Legacy 关闭失败 C05：普通刷新不凭空造恢复按钮，真实失败保留重试直到显式恢复。
 * 5. 同证据不同厂商标识走同一恢复目标（D01：快照不含品牌字段，行为不按品牌分流）。
 * 6. HAL 四种计划（VendorCharging / FrameworkTemporaryMtp / PureStorage(Charge) /
 *    PureStorage(TemporaryMtp)）的会话类型、落盘与清除时机。
 * 7. 相同 PID 0xff40 下由 Framework current_functions 决定恢复目标（X03）。
 * 8. 会话意图写入失败时零设备写入（M02 安全底线）。
 *
 * 基线演进说明：A1 阶段本文件冻结的「VendorCharging 不写会话」是当时实现的真实行为；
 * B1 已把 VendorCharging 演进为独立的 vendor_charging 会话记录（M03），对应断言已按新契约
 * 迁移为 `halVendorChargingPlanPersistsVendorChargingSessionAndClearsOnChargingRestore`，
 * 保护的用户风险不变：进程被杀后仍能把设备收回厂商充电基线，且绝不给 Shell 传 vendor_charging。
 */
@OptIn(InternalSerializationApi::class)
class UsbStrategyBaselineTest {

    private val boot = "boot-1"
    private val legacyMtpVidPid = "0x2717:0xff48"
    private val otherVendorMtpVidPid = "0x19d2:0xff48"
    private val noAdbVidPid = "0x2717:0xff40"
    private val halChargingVidPid = "0x18d1:0x4e11"
    private val halSharingVidPid = "0x05c6:0x9015"
    private val pureSharingVidPid = "0x05c6:0xf000"

    // ---------- fakes（与现有测试同构，但类名独立放在本类内部） ----------

    private class FakeStore(var items: MutableList<DiskItem>) : DiskItemStore {
        override suspend fun items(): List<DiskItem> = items.toList()
        override suspend fun remove(itemId: UUID) { items.removeAll { it.id == itemId } }
        override suspend fun mutate(transform: (List<DiskItem>) -> List<DiskItem>?): List<DiskItem> {
            val next = transform(items.toList())
            if (next != null) items = next.toMutableList()
            return items.toList()
        }
    }

    private class FakeAssoc : MountAssociationStore {
        var set = MountAssociationSet(bootId = "boot-1", associations = emptyList())
        override suspend fun current() = set
        override suspend fun record(association: MountAssociation) {
            set = set.copy(associations = set.associations.filterNot { it.lunId == association.lunId } + association)
        }
        override suspend fun clearLun(lunId: String) {
            set = set.copy(associations = set.associations.filterNot { it.lunId == lunId })
        }
        override suspend fun clearItem(itemId: UUID) {
            set = set.copy(associations = set.associations.filterNot { it.itemId == itemId })
        }
        override suspend fun clearAll() { set = set.copy(associations = emptyList()) }
    }

    /** 记录全部 UsbBackend 调用与开启/关闭参数，用来锁定预算与恢复目标契约。 */
    private class FakeBackend(var snap: UsbGadgetSnapshot) : UsbBackend {
        val log = mutableListOf<String>()
        var turnOnHandler: ((FakeBackend) -> String)? = null
        var turnOffHandler: ((FakeBackend) -> String)? = null
        val onMtpArgs = mutableListOf<MtpBaseSpec?>()
        val offMtpArgs = mutableListOf<MtpRestoreSpec?>()
        val onTimeouts = mutableListOf<Long?>()
        val onBudgets = mutableListOf<Long?>()
        val offTimeouts = mutableListOf<Long?>()
        val offBudgets = mutableListOf<Long?>()

        /** A4：后端收到的不可变请求对象原样留存，用来锁定「固定计划 / 固定恢复目标」。 */
        val planRequests = mutableListOf<UsbPlanRequest>()
        val stopRequests = mutableListOf<UsbStopRequest>()
        var turnOnCount = 0
        var turnOffCount = 0
        var recoverOffCount = 0
        var ejectCount = 0
        var silentProbeCount = 0
        var silentProp = true

        override suspend fun readSnapshot(timeoutMs: Long?): Result<UsbGadgetSnapshot> = Result.success(snap)

        override suspend fun turnOnGadget(request: UsbPlanRequest): String {
            turnOnCount++
            planRequests += request
            log += "turnOn"
            onTimeouts += request.timeoutMs
            onBudgets += request.budgetCs
            onMtpArgs += request.mtpBase
            return turnOnHandler?.invoke(this) ?: "Success"
        }

        override suspend fun turnOffGadget(request: UsbStopRequest): String {
            stopRequests += request
            log += if (request.recover) "recoverOff" else "turnOff"
            if (request.recover) recoverOffCount++ else turnOffCount++
            offTimeouts += request.timeoutMs
            offBudgets += request.budgetCs
            offMtpArgs += request.mtpRestore
            return turnOffHandler?.invoke(this) ?: "Success"
        }

        override suspend fun supportsSilentProp(): Boolean {
            silentProbeCount++
            return silentProp
        }

        override suspend fun mountItem(item: DiskItem, timeoutMs: Long?): String = "Success:0"

        override suspend fun ejectItem(lunId: String, timeoutMs: Long?): String {
            ejectCount++
            log += "eject:$lunId"
            snap = snap.copy(luns = snap.luns.map { if (it.lunId == lunId) it.copy(backingPath = "") else it })
            return "Success:$lunId"
        }

        override suspend fun forceEjectItem(lunId: String, timeoutMs: Long?): String = "Success:$lunId"
    }

    /** 计数包装：断言某条策略路径完全不写/不清除 HAL 的会话记录。 */
    private class CountingSessionStore(
        private val delegate: MtpSessionStore = InMemoryMtpSessionStore()
    ) : MtpSessionStore {
        var writes = 0
        var clears = 0

        /** 不计数地偷看当前落盘值。 */
        val peek: StoredMtpSession? get() = delegate.read()

        override fun read(): StoredMtpSession? = delegate.read()
        override fun write(session: StoredMtpSession) {
            writes++
            delegate.write(session)
        }
        override fun clear() {
            clears++
            delegate.clear()
        }
    }

    /**
     * 意图落盘失败的两个变体：
     * - swallow=false：write 直接抛 IOException；
     * - swallow=true：write "成功"但不落盘，让回读一致性校验失败。
     */
    private class FailingWriteSessionStore(private val swallow: Boolean) : MtpSessionStore {
        override fun read(): StoredMtpSession? = null
        override fun write(session: StoredMtpSession) {
            if (!swallow) throw IOException("session write failed")
        }
        override fun clear() {}
    }

    // ---------- 快照构造 ----------

    /** Legacy 未共享基线：udc 已绑定、受管链接不在、系统 ffs.mtp 链接在、无介质。 */
    private fun legacyBaseline(
        vidPid: String = legacyMtpVidPid,
        mtpLinkCount: Int = 0
    ) = UsbGadgetSnapshot(
        udcBound = true,
        managedLinkPresent = false,
        udcState = "configured",
        luns = listOf(LunFact("0", "", true, false)),
        vendorUsbConfig = "",
        persistVendorUsbConfig = "",
        halManaged = false,
        adbLinkPresent = true,
        transferLinkPresent = true,
        vidPid = vidPid,
        otherFunctionPresent = false,
        mtpLinkCount = mtpLinkCount,
        ptpLinkPresent = false,
        persistSysUsbConfig = ""
    )

    /** Legacy 共享态：受管链接在、系统 MTP 链接让出、PID 切到 9015。 */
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

    /** HAL 充电 + ADB 支持基线（VendorCharging 计划起点）。 */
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
        vidPid = legacyMtpVidPid,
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

    private fun controller(
        backend: FakeBackend,
        sessionStore: MtpSessionStore = InMemoryMtpSessionStore(),
        items: List<DiskItem> = listOf(isoItem())
    ) = UsbStorageController(
        backend = backend,
        store = FakeStore(items.toMutableList()),
        associations = FakeAssoc(),
        fileOps = object : FileOps { override suspend fun deleteFile(path: String) = "Success" },
        maxDevices = { 2 },
        bootId = { boot },
        mtpSessionStore = sessionStore
    )

    // ---------- 1. Legacy 与 HAL 会话存储隔离 ----------

    @Test
    fun legacyStartNeverWritesHalMtpSessionStoreAndPassesNoMtpBase() = runBlocking {
        val store = CountingSessionStore()
        val b = FakeBackend(legacyBaseline(mtpLinkCount = 0))
        b.turnOnHandler = { it.snap = legacySharing(); "Success" }
        val c = controller(b, store)

        assertEquals("Success", c.startSharing(listOf(isoItem())))

        assertNull("Legacy 用脚本侧快照文件，绝不写 HAL 的 MtpSessionStore", store.peek)
        assertEquals("Legacy 开启不得写会话记录", 0, store.writes)
        assertEquals("Legacy 开启不得清除 HAL 会话记录", 0, store.clears)
        assertNull("Legacy 开启不得携带 HAL 的 mtpBase 恢复目标", b.onMtpArgs.single())
        assertTrue(c.state.value.isSharing)
    }

    @Test
    fun refreshOnHalTemporaryMtpBaselineRunsSilentProbeExactlyOnceWithoutDeviceWrites() = runBlocking {
        // 对应 UsbStorageController.refreshLockedWithBudget 的
        // `if (snapshot.isHalTemporaryMtpBaseline && session == null) backend.supportsSilentProp()` 分支：
        // 临时 MTP 基线的准入需要额外的只读静默属性能力探测，但探测本身不得触碰设备写接口。
        val b = FakeBackend(mtpBaseline())
        val c = controller(b)

        c.refresh()

        assertEquals("一次刷新只做一次静默能力只读探测", 1, b.silentProbeCount)
        assertTrue("探测结果必须落到状态里", c.state.value.mtpSilentPropSupported)
        assertTrue("只有临时 MTP 基线才需要该探测", c.state.value.isHalTemporaryMtpBaseline)
        assertEquals("刷新不得开启共享", 0, b.turnOnCount)
        assertEquals("刷新不得关闭共享", 0, b.turnOffCount)
        assertEquals("刷新不得启动任何恢复", 0, b.recoverOffCount)
        assertEquals("刷新不得弹出任何 LUN", 0, b.ejectCount)
        assertTrue("只读刷新不得留下任何写类命令记录：${b.log}", b.log.isEmpty())
    }

    // ---------- 2. 预算单位与参数边界 ----------

    @Test
    fun legacyAndHalBudgetAndRestoreArgumentsStayInSeparateContracts() = runBlocking {
        // Legacy：cs 预算与 HAL 恢复目标都为 null，超时走 Shell Legacy 上限。
        val lb = FakeBackend(legacyBaseline(mtpLinkCount = 0))
        lb.turnOnHandler = { it.snap = legacySharing(); "Success" }
        lb.turnOffHandler = { it.snap = legacyBaseline(mtpLinkCount = 0); "Success" }
        val lc = controller(lb)
        assertEquals("Success", lc.startSharing(listOf(isoItem())))
        assertEquals("Success", lc.stopSharing())

        assertNull("Legacy 开启不得传 cs 预算", lb.onBudgets.single())
        assertNull("Legacy 关闭不得传 cs 预算", lb.offBudgets.single())
        assertEquals(
            "Legacy 开启超时必须取 Shell Legacy 上限（不是 HAL 的 15s）",
            RootManager.USB_LEGACY_TURN_TIMEOUT_MS,
            lb.onTimeouts.single()
        )
        val legacyOffTimeout = requireNotNull(lb.offTimeouts.single())
        assertTrue(
            "Legacy 关闭超时不得超过 Shell Legacy 上限，实际=$legacyOffTimeout",
            legacyOffTimeout in 1L..RootManager.USB_LEGACY_TURN_TIMEOUT_MS
        )
        assertNull("Legacy 开启不携带 HAL 恢复目标", lb.onMtpArgs.single())
        assertNull("Legacy 关闭必须落在 LEGACY 目标（mtpRestore 为 null）", lb.offMtpArgs.single())
        // A4：请求对象必须携带固定计划与固定恢复目标（不可变，不随路径漂移）。
        assertEquals(
            "Legacy 开启必须携带固定计划 LEGACY_RELINK",
            UsbPlanKind.LEGACY_RELINK,
            lb.planRequests.single().plan
        )
        assertNull("Legacy 开启请求的 mtpBase 必须为 null", lb.planRequests.single().mtpBase)
        assertEquals(
            "Legacy 关闭必须携带固定恢复目标 LEGACY",
            UsbRestoreTarget.LEGACY,
            lb.stopRequests.single().target
        )
        assertNull("Legacy 关闭请求的 mtpRestore 必须为 null", lb.stopRequests.single().mtpRestore)
        assertFalse("Legacy 普通关闭请求不得标记 recover", lb.stopRequests.single().recover)

        // HAL VendorCharging：必须带 cs 预算，且 Shell 预算严格早于外层进程超时结束。
        val hb = FakeBackend(halChargingBaseline())
        hb.turnOnHandler = { it.snap = halSharing(); "Success" }
        hb.turnOffHandler = { it.snap = halChargingBaseline(); "Success" }
        val hc = controller(hb)
        assertEquals("Success", hc.startSharing(listOf(isoItem())))
        assertEquals("Success", hc.stopSharing())

        val onTimeout = requireNotNull(hb.onTimeouts.single())
        val onBudgetCs = requireNotNull(hb.onBudgets.single())
        assertTrue("HAL 开启必须带正的 cs 预算，实际=$onBudgetCs", onBudgetCs > 0L)
        assertEquals(
            "开启 Shell 预算换算必须为 (timeoutMs - SCRIPT_EXIT_MARGIN_MS=600) / 10",
            (onTimeout - 600L) / 10L,
            onBudgetCs
        )
        assertTrue(
            "Shell 预算必须早于外层进程超时结束：cs=$onBudgetCs timeout=$onTimeout",
            onBudgetCs * 10L + 600L <= onTimeout
        )
        assertTrue(
            "HAL 开启超时上限 15s，不得回退 Legacy 60s，实际=$onTimeout",
            onTimeout in 1L..RootManager.USB_HAL_TURN_TIMEOUT_MS
        )

        val offTimeout = requireNotNull(hb.offTimeouts.single())
        val offBudgetCs = requireNotNull(hb.offBudgets.single())
        assertTrue("HAL 关闭必须带正的 cs 预算，实际=$offBudgetCs", offBudgetCs > 0L)
        assertEquals(
            "关闭 Shell 预算换算必须为 (timeoutMs - 200) / 10（控制器常量，与开启的 600 余量不同）",
            (offTimeout - 200L) / 10L,
            offBudgetCs
        )
        assertTrue(
            "关闭 Shell 预算必须严格小于外层进程超时：cs=$offBudgetCs timeout=$offTimeout",
            offBudgetCs * 10L <= offTimeout
        )
        assertTrue("HAL 关闭超时上限 7.5s，实际=$offTimeout", offTimeout in 1L..7_500L)
        assertNull("VendorCharging 无 HAL 会话恢复目标", hb.offMtpArgs.single())
        // A4：VendorCharging 同样必须传递固定计划与固定恢复目标。
        assertEquals(
            "VendorCharging 开启必须携带固定计划 VENDOR_CHARGING",
            UsbPlanKind.VENDOR_CHARGING,
            hb.planRequests.single().plan
        )
        assertNull("VendorCharging 开启请求的 mtpBase 必须为 null", hb.planRequests.single().mtpBase)
        assertEquals(
            "VendorCharging 关闭必须携带固定恢复目标 CHARGING",
            UsbRestoreTarget.CHARGING,
            hb.stopRequests.single().target
        )
        assertNull("VendorCharging 关闭请求的 mtpRestore 必须为 null", hb.stopRequests.single().mtpRestore)
        assertFalse("VendorCharging 普通关闭请求不得标记 recover", hb.stopRequests.single().recover)
    }

    // ---------- 3. Legacy 正常空共享保持 ON（C01） ----------

    @Test
    fun legacyEmptySharingStaysOnWithoutRecoveryEntryAndCloseStillRunsScriptOnce() = runBlocking {
        // 受管链接仍在、UDC 仍绑定，只是 LUN0 介质已被弹出为空。
        val b = FakeBackend(legacySharing(backing = ""))
        b.turnOffHandler = { it.snap = legacyBaseline(mtpLinkCount = 0); "Success" }
        val c = controller(b)

        c.refresh()
        assertTrue("受管链接仍在即为共享态（空共享不算异常）", c.state.value.isSharing)
        assertFalse("正常空共享不得显示恢复入口", c.state.value.recoveryRequired)
        assertFalse("空共享没有残留介质", c.state.value.anyLunHasMedia)

        // 按 stopSharingInternal：isSharing=true 时不会幂等提前返回，而是走一次关闭脚本。
        assertEquals("Success", c.stopSharing())
        assertEquals("Legacy 空共享关闭仍必须派发一次关闭脚本", 1, b.log.count { it == "turnOff" })
        assertEquals("Legacy 不嵌套自动拓扑补救", 0, b.recoverOffCount)
        assertFalse(c.state.value.isSharing)
    }

    // ---------- 4. Legacy 关闭失败 C05 状态机 ----------

    @Test
    fun freshLegacyUnboundRefreshNeverInventsRecoveryEntry() = runBlocking {
        val neverShared = UsbGadgetSnapshot(
            udcBound = false, managedLinkPresent = false, udcState = "", luns = emptyList(),
            halManaged = false, adbLinkPresent = false, transferLinkPresent = false,
            vidPid = "", mtpLinkCount = 0
        )
        val b = FakeBackend(neverShared)
        val c = controller(b)

        c.refresh()
        assertFalse("普通刷新看到未绑定绝不能凭空产生恢复按钮", c.state.value.recoveryRequired)
        assertFalse(c.state.value.recoveryPending)
        assertTrue("只读刷新不得触达任何设备写接口：${b.log}", b.log.isEmpty())
    }

    @Test
    fun legacyCloseFailureKeepsRetryUntilExplicitRecoverSucceeds() = runBlocking {
        val unboundEmpty = UsbGadgetSnapshot(
            udcBound = false, managedLinkPresent = false, udcState = "", luns = emptyList(),
            halManaged = false, adbLinkPresent = false, transferLinkPresent = false,
            vidPid = "", mtpLinkCount = 0
        )
        val b = FakeBackend(legacySharing())
        b.turnOffHandler = {
            it.snap = unboundEmpty
            "Error: USB config did not restore cleanly"
        }
        val c = controller(b)

        val r = c.stopSharing()
        assertEquals("Error: USB config did not restore cleanly", r)
        assertTrue("关闭脚本报错必须留下恢复入口", c.state.value.recoveryRequired)
        assertEquals("Legacy 不嵌套自动拓扑补救", 0, b.recoverOffCount)
        assertEquals("Legacy 关闭只派发一次 turnOff", 1, b.log.count { it == "turnOff" })

        c.refresh()
        assertTrue("只读 refresh 不得抹掉真实关闭失败记录", c.state.value.recoveryRequired)
        assertEquals("刷新不得补发恢复脚本", 0, b.recoverOffCount)

        b.turnOffHandler = {
            it.snap = legacyBaseline(mtpLinkCount = 0)
            "Success"
        }
        assertEquals("Success", c.recoverUsbMode())
        assertEquals("显式恢复恰好派发一次 recoverOff", 1, b.recoverOffCount)
        assertNull("Legacy 恢复目标仍是 LEGACY（mtpRestore 为 null）", b.offMtpArgs.last())
        assertFalse("恢复成功后恢复入口消失", c.state.value.recoveryRequired)
    }

    // ---------- 5. 同证据不同厂商标识（D01） ----------

    @Test
    fun sameLegacyMechanismDifferentVendorModelFollowsTheSameLegacyPath() = runBlocking {
        suspend fun runOnce(vidPid: String): Pair<FakeBackend, List<String>> {
            val b = FakeBackend(legacyBaseline(vidPid = vidPid, mtpLinkCount = 0))
            b.turnOnHandler = { it.snap = legacySharing(); "Success" }
            b.turnOffHandler = { it.snap = legacyBaseline(vidPid = vidPid, mtpLinkCount = 0); "Success" }
            val c = controller(b)
            assertEquals("Success", c.startSharing(listOf(isoItem())))
            assertEquals("Success", c.stopSharing())
            return b to b.log.toList()
        }

        val (xiaomi, xiaomiLog) = runOnce(legacyMtpVidPid)
        val (otherVendor, otherVendorLog) = runOnce(otherVendorMtpVidPid)

        assertEquals("不同厂商标识但机制证据相同，动作序列必须完全一致", xiaomiLog, otherVendorLog)
        assertEquals(listOf("turnOn", "eject:0", "turnOff"), xiaomiLog)
        assertEquals(1, xiaomi.turnOnCount)
        assertEquals(1, otherVendor.turnOnCount)
        assertEquals(1, xiaomi.turnOffCount)
        assertEquals(1, otherVendor.turnOffCount)
        assertEquals(0, xiaomi.recoverOffCount)
        assertEquals(0, otherVendor.recoverOffCount)
        assertNull("品牌不同也必须落到同一个 LEGACY 恢复目标", xiaomi.offMtpArgs.single())
        assertNull("品牌不同也必须落到同一个 LEGACY 恢复目标", otherVendor.offMtpArgs.single())
    }

    // ---------- 6. HAL 四种计划的会话类型与预算隔离 ----------

    @Test
    fun halVendorChargingPlanPersistsVendorChargingSessionAndClearsOnChargingRestore() = runBlocking {
        // B1（M03）演进自 halVendorChargingPlanKeepsSessionStoreUntouched：
        // VendorCharging 从「不写会话存储」改为「写拓扑前先落盘独立 vendor_charging 恢复意图」，
        // 于是进程被杀后仍知道要收回厂商充电基线；但 Shell 侧基线参数仍必须为 null
        // —— 绝不把 vendor_charging 这个 baseKind 交给任何脚本。
        val store = CountingSessionStore()
        val b = FakeBackend(halChargingBaseline())
        b.turnOnHandler = {
            // 先落盘、后写设备：后端被调用的这一刻磁盘上必须已经是 vendor_charging。
            val stored = requireNotNull(store.peek) { "开启前必须已落盘 vendor_charging 意图" }
            assertEquals("开启前必须已落盘 vendor_charging 意图", "vendor_charging", stored.baseKind)
            assertEquals("原持久偏好必须是 adb", "adb", stored.origPersistSys)
            assertFalse("原拓扑不是 F000 假 MTP 链接", stored.origMtpLink)
            assertFalse("vendor_charging 不是 F000 纯存储会话", stored.usesNoAdbBaseline)
            it.snap = halSharing()
            "Success"
        }
        b.turnOffHandler = { it.snap = halChargingBaseline(); "Success" }
        val c = controller(b, store)
        c.refresh()
        assertTrue("充电+ADB 基线应判定为 HAL 支持基线", c.state.value.isHalSupportedBaseline)

        assertEquals("Success", c.startSharing(listOf(isoItem())))

        val stored = requireNotNull(store.peek) { "VendorCharging 开启必须落盘 vendor_charging 会话" }
        assertEquals("vendor_charging", stored.baseKind)
        assertEquals("原持久偏好必须是 adb", "adb", stored.origPersistSys)
        assertEquals("原厂商组合是基础值", "", stored.origVendorConfig)
        assertFalse("原拓扑不是 F000 假 MTP 链接", stored.origMtpLink)
        assertEquals("会话核验身份必须是充电+ADB 基线 VID/PID", halChargingVidPid, stored.expectedVidPid)
        assertTrue("vendor_charging 必须被识别为厂商充电会话", stored.isVendorCharging)
        assertFalse("vendor_charging 不是 F000 纯存储会话", stored.usesNoAdbBaseline)
        assertEquals("vendor_charging 的功能目标是充电", "CHARGING", stored.expectedFunction)
        assertEquals("VendorCharging 开启只写一次会话记录", 1, store.writes)

        assertNull("vendor_charging 绝不能作为 mtpBase 传给 Shell", b.onMtpArgs.single())
        assertNull("VendorCharging 开启请求的 mtpBase 必须为 null", b.planRequests.single().mtpBase)
        assertEquals("VendorCharging 开启必须携带固定计划", UsbPlanKind.VENDOR_CHARGING, b.planRequests.single().plan)

        assertEquals("Success", c.stopSharing())

        val off = b.stopRequests.single()
        assertEquals("vendor_charging 关闭必须落回 CHARGING 目标", UsbRestoreTarget.CHARGING, off.target)
        assertNull("CHARGING 目标不得携带任何会话恢复参数", off.mtpRestore)
        assertNull("VendorCharging 关闭无会话恢复目标", b.offMtpArgs.single())
        assertFalse("普通关闭请求不得标记 recover", off.recover)
        assertNull("恢复到干净充电基线后磁盘会话必须被清除", store.peek)
        assertEquals("会话只清除一次", 1, store.clears)
        assertEquals("关闭过程不得再写会话记录", 1, store.writes)
        assertFalse("会话不再 pending", c.state.value.mtpSessionPending)
        assertFalse("关闭后不得要求恢复", c.state.value.recoveryRequired)
        assertTrue("关闭后回到充电+ADB 基线", c.state.value.isHalSupportedBaseline)
    }

    @Test
    fun halTemporaryMtpPlanPersistsAndClearsSessionAcrossClose() = runBlocking {
        val store = CountingSessionStore()
        val b = FakeBackend(mtpBaseline())
        b.turnOnHandler = {
            assertEquals("开启前必须已落盘会话意图", "mtp", store.peek?.baseKind)
            it.snap = halSharing()
            "Success"
        }
        b.turnOffHandler = {
            it.snap = mtpBaseline()
            "Success"
        }
        val c = controller(b, store)
        c.refresh()
        assertTrue("临时 MTP + ADB 基线必须被支持", c.state.value.isHalTemporaryMtpBaseline)

        assertEquals("Success", c.startSharing(listOf(isoItem())))
        val onBase = requireNotNull(b.onMtpArgs.single())
        assertEquals("开启必须传 baseKind=mtp 的 mtpBase", "mtp", onBase.baseKind)
        assertEquals("开启会话必须落盘一次", 1, store.writes)
        val stored = requireNotNull(store.peek)
        assertEquals("mtp", stored.baseKind)
        assertEquals(legacyMtpVidPid, stored.expectedVidPid)

        assertEquals("Success", c.stopSharing())
        val offSpec = requireNotNull(b.offMtpArgs.single())
        assertEquals("关闭必须携带同一 baseKind 的 mtpRestore", "mtp", offSpec.baseKind)
        // A4：临时 MTP 计划固定为 FRAMEWORK_TEMPORARY_MTP，关闭目标固定为 MTP。
        assertEquals(
            "临时 MTP 开启必须携带固定计划 FRAMEWORK_TEMPORARY_MTP",
            UsbPlanKind.FRAMEWORK_TEMPORARY_MTP,
            b.planRequests.single().plan
        )
        assertEquals(
            "临时 MTP 关闭必须携带固定恢复目标 MTP",
            UsbRestoreTarget.MTP,
            b.stopRequests.single().target
        )
        assertNull("恢复到 MTP 原基线后会话记录必须被清除", store.peek)
        assertEquals("清除只发生一次", 1, store.clears)
        assertFalse("会话不再 pending", c.state.value.mtpSessionPending)
        assertFalse("MTP 会话不是纯存储会话", c.state.value.pureStorageSession)
    }

    @Test
    fun halNoAdbChargePlanPersistsF000ChargeAndClearsOnRestore() = runBlocking {
        val store = CountingSessionStore()
        val b = FakeBackend(noAdbBaseline("CHARGING"))
        b.turnOnHandler = {
            assertEquals("开启前必须已落盘 f000_charge 意图", "f000_charge", store.peek?.baseKind)
            it.snap = pureSharing()
            "Success"
        }
        b.turnOffHandler = {
            it.snap = noAdbBaseline("CHARGING")
            "Success"
        }
        val c = controller(b, store)
        c.refresh()
        assertTrue("无 ADB 充电基线必须被支持", c.state.value.isHalNoAdbBaseline)

        assertEquals("Success", c.startSharing(listOf(isoItem())))
        assertEquals("f000_charge", requireNotNull(b.onMtpArgs.single()).baseKind)
        val stored = requireNotNull(store.peek)
        assertEquals("f000_charge", stored.baseKind)
        assertEquals("none", stored.origPersistSys)
        assertTrue(stored.origMtpLink)
        assertEquals(noAdbVidPid, stored.expectedVidPid)
        assertTrue("纯存储会话标记", c.state.value.pureStorageSession)

        assertEquals("Success", c.stopSharing())
        assertEquals("f000_charge", requireNotNull(b.offMtpArgs.single()).baseKind)
        // A4：F000 纯存储（充电基线）计划固定为 PURE_STORAGE_CHARGE，关闭目标固定为 NO_ADB。
        assertEquals(
            "f000_charge 开启必须携带固定计划 PURE_STORAGE_CHARGE",
            UsbPlanKind.PURE_STORAGE_CHARGE,
            b.planRequests.single().plan
        )
        assertEquals(
            "f000_charge 关闭必须携带固定恢复目标 NO_ADB",
            UsbRestoreTarget.NO_ADB,
            b.stopRequests.single().target
        )
        assertNull("恢复到原充电基线后必须清除会话", store.peek)
        assertTrue("恢复回无 ADB 充电基线", c.state.value.isHalNoAdbBaseline)
        assertFalse(c.state.value.recoveryRequired)
    }

    @Test
    fun halNoAdbMtpPlanKeepsSessionWhenCloseLandsOnChargingFrame() = runBlocking {
        val store = CountingSessionStore()
        val b = FakeBackend(noAdbBaseline("MTP"))
        b.turnOnHandler = {
            assertEquals("开启前必须已落盘 f000_mtp 意图", "f000_mtp", store.peek?.baseKind)
            it.snap = pureSharing()
            "Success"
        }
        b.turnOffHandler = {
            // 关闭脚本只把设备带回充电中间态（fwCurrentFunctions=CHARGING），未回到 MTP 原基线。
            it.snap = noAdbBaseline("CHARGING")
            "Success"
        }
        val c = controller(b, store)
        c.refresh()
        assertTrue(c.state.value.isHalNoAdbBaseline)

        assertEquals("Success", c.startSharing(listOf(isoItem())))
        assertEquals("f000_mtp", requireNotNull(b.onMtpArgs.single()).baseKind)
        val stored = requireNotNull(store.peek)
        assertEquals("f000_mtp", stored.baseKind)
        assertEquals("MTP", stored.expectedFunction)

        val r = c.stopSharing()
        assertEquals(
            "PID 同为 0xff40 但 Framework 未回到 MTP，不得报成功",
            "Error: Could not confirm USB sharing has stopped",
            r
        )
        assertNotNull("充电中间态不得清除 f000_mtp 会话", store.peek)
        assertEquals("f000_mtp", requireNotNull(store.peek).baseKind)
        assertTrue("未回到 MTP 目标必须保留待恢复", c.state.value.mtpSessionPending)
        assertTrue("同一 PID 0xff40 也不得把充电中间态误判为 MTP 已恢复", c.state.value.recoveryRequired)
        assertEquals("只做只读复核，不自动二次派发恢复", 0, b.recoverOffCount)
        assertEquals("关闭只派发一次 turnOff", 1, b.turnOffCount)
    }

    // ---------- 7. 相同 PID 0xff40 下 Framework 事实决定目标（X03） ----------

    @Test
    fun samePhysicalFf40FrameResolvesDifferentSessionTargetsByFrameworkFunctions() = runBlocking {
        val chargeFrame = noAdbBaseline("CHARGING")
        val mtpFrame = noAdbBaseline("MTP")
        assertEquals(
            "两帧除 fwCurrentFunctions 外必须逐字段完全一致（物理同形）",
            chargeFrame.copy(fwCurrentFunctions = null),
            mtpFrame.copy(fwCurrentFunctions = null)
        )

        suspend fun startFrom(
            base: UsbGadgetSnapshot
        ): Triple<UsbStorageController, FakeBackend, CountingSessionStore> {
            val store = CountingSessionStore()
            val b = FakeBackend(base)
            b.turnOnHandler = { it.snap = pureSharing(); "Success" }
            val c = controller(b, store)
            assertEquals("Success", c.startSharing(listOf(isoItem())))
            return Triple(c, b, store)
        }

        val (chargeController, chargeBackend, chargeStore) = startFrom(chargeFrame)
        val (mtpController, mtpBackend, mtpStore) = startFrom(mtpFrame)

        assertEquals("同 PID 充电基线必须落盘 f000_charge", "f000_charge", requireNotNull(chargeStore.peek).baseKind)
        assertEquals("同 PID 真 MTP 基线必须落盘 f000_mtp", "f000_mtp", requireNotNull(mtpStore.peek).baseKind)

        // 未恢复目标前，两个会话都只看见同一帧 fwCurrentFunctions=CHARGING 的快照。
        chargeBackend.snap = noAdbBaseline("CHARGING")
        mtpBackend.snap = noAdbBaseline("CHARGING")
        chargeController.refresh()
        mtpController.refresh()

        assertNull("f000_charge 会话在充电帧上判定为已恢复并清除", chargeStore.peek)
        assertFalse(chargeController.state.value.mtpSessionPending)
        assertNotNull("f000_mtp 会话在同一充电帧上不得被清除", mtpStore.peek)
        assertEquals("f000_mtp", requireNotNull(mtpStore.peek).baseKind)
        assertTrue("f000_mtp 会话仍未回到 MTP 目标", mtpController.state.value.mtpSessionPending)
        assertTrue("f000_mtp 会话必须保留待恢复入口", mtpController.state.value.recoveryRequired)
    }

    // ---------- 8. 意图写入失败时零设备写入（M02） ----------

    @Test
    fun sessionWriteFailureBlocksAllDeviceWrites() = runBlocking {
        for (swallow in listOf(false, true)) {
            val b = FakeBackend(mtpBaseline())
            b.turnOnHandler = { it.snap = halSharing(); "Success" }
            val c = controller(b, FailingWriteSessionStore(swallow))

            val r = c.startSharing(listOf(isoItem()))
            assertTrue("会话意图未落盘必须拒绝开启（swallow=$swallow），实际=$r", r.startsWith("Error"))
            assertEquals("意图写入失败时不得触达设备（swallow=$swallow）", 0, b.turnOnCount)
            assertTrue("不得调用任何设备写接口（swallow=$swallow）：${b.log}", b.log.isEmpty())
            assertEquals("设备快照必须保持原样（swallow=$swallow）", mtpBaseline(), b.snap)
            assertFalse("写入失败后快照必须显式失效（swallow=$swallow）", c.state.value.snapshotOk)
        }
    }
}
