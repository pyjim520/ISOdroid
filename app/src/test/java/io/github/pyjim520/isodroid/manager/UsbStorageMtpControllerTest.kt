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
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.UUID

@OptIn(InternalSerializationApi::class)
class UsbStorageMtpControllerTest {

    private val boot = "boot-1"
    private val mtpVidPid = "0x2717:0xff48"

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
        override suspend fun clearLun(lunId: String) { set = set.copy(associations = set.associations.filterNot { it.lunId == lunId }) }
        override suspend fun clearItem(itemId: UUID) { set = set.copy(associations = set.associations.filterNot { it.itemId == itemId }) }
        override suspend fun clearAll() { set = set.copy(associations = emptyList()) }
    }

    private class FakeBackend(var snap: UsbGadgetSnapshot) : UsbBackend {
        val log = mutableListOf<String>()
        var turnOnHandler: ((FakeBackend) -> String)? = null
        var turnOffHandler: ((FakeBackend) -> String)? = null
        val onMtpArgs = mutableListOf<MtpBaseSpec?>()
        val offMtpArgs = mutableListOf<MtpRestoreSpec?>()
        var recoverCalls = 0
        var silentProp = true

        override suspend fun readSnapshot(timeoutMs: Long?): Result<UsbGadgetSnapshot> = Result.success(snap)
        override suspend fun turnOnGadget(
            selected: List<DiskItem>, timeoutMs: Long?, budgetCs: Long?, mtpBase: MtpBaseSpec?
        ): String {
            log += "turnOn"
            onMtpArgs += mtpBase
            return turnOnHandler?.invoke(this) ?: "Success"
        }
        override suspend fun turnOffGadget(
            recover: Boolean, timeoutMs: Long?, budgetCs: Long?, mtpRestore: MtpRestoreSpec?
        ): String {
            log += if (recover) "recoverOff" else "turnOff"
            if (recover) recoverCalls++
            offMtpArgs += mtpRestore
            return turnOffHandler?.invoke(this) ?: "Success"
        }
        override suspend fun mountItem(item: DiskItem, timeoutMs: Long?) = "Success:0"
        var ejectFails = false
        override suspend fun ejectItem(lunId: String, timeoutMs: Long?): String {
            log += "eject:$lunId"
            if (ejectFails) return "Error: Host locked this LUN (eject/unmount on the PC first, then retry)"
            snap = snap.copy(luns = snap.luns.map { if (it.lunId == lunId) it.copy(backingPath = "") else it })
            return "Success:$lunId"
        }
        override suspend fun forceEjectItem(lunId: String, timeoutMs: Long?) = "Success:$lunId"
        override suspend fun supportsSilentProp() = silentProp
    }

    private fun mtpBaseline(
        unlocked: UnlockedUsbMode = UnlockedUsbMode.NONE,
        persistSys: String = "adb",
        vendor: String = "",
        screenLocked: Boolean = false,
        unlockedPrefNonZero: Boolean = false
    ) = UsbGadgetSnapshot(
        udcBound = true,
        managedLinkPresent = false,
        udcState = "configured",
        luns = listOf(LunFact("0", "", true, false)),
        vendorUsbConfig = vendor,
        persistVendorUsbConfig = "",
        halManaged = true,
        adbLinkPresent = true,
        transferLinkPresent = true,
        vidPid = mtpVidPid,
        otherFunctionPresent = false,
        mtpLinkCount = 1,
        ptpLinkPresent = false,
        persistSysUsbConfig = persistSys,
        unlockedMode = if (unlockedPrefNonZero) UnlockedUsbMode.NON_ZERO else unlocked,
        fwCurrentFunctions = "MTP",
        fwCurrentApplied = true,
        fwScreenLocked = screenLocked,
        fwAdbEnabled = true
    )

    private fun sharingFromMtp(backing: String = "/a.iso") = UsbGadgetSnapshot(
        udcBound = true,
        managedLinkPresent = true,
        udcState = "configured",
        luns = listOf(LunFact("0", backing, true, true)),
        vendorUsbConfig = "mass_storage",
        halManaged = true,
        adbLinkPresent = true,
        transferLinkPresent = false,
        vidPid = "0x05c6:0x9015",
        mtpLinkCount = 0,
        persistSysUsbConfig = "adb",
        fwCurrentFunctions = "CHARGING",
        fwCurrentApplied = true,
        fwScreenLocked = false
    )

    private fun diskItem(path: String = "/a.iso") = DiskItem(
        id = UUID.randomUUID(), mode = "ISO", path = path, name = "a.iso",
        isSelected = true, isHidden = false, cdrom = true
    )

    @org.junit.Before
    fun debugVariantOnly() {
        assumeTrue("F000 baselines are Debug-only", io.github.pyjim520.isodroid.BuildConfig.DEBUG)
    }

    private fun controller(
        backend: FakeBackend,
        sessionStore: MtpSessionStore = InMemoryMtpSessionStore(),
        bootProvider: suspend () -> String = { boot }
    ) = UsbStorageController(
        backend = backend,
        store = FakeStore(mutableListOf(diskItem())),
        associations = FakeAssoc(),
        fileOps = object : FileOps { override suspend fun deleteFile(path: String) = "Success" },
        maxDevices = { 2 },
        bootId = bootProvider,
        mtpSessionStore = sessionStore
    )

    @Test
    fun temporaryMtpBaselineIsAllowedAndPtpAndPersistentMtpAreRejected() = runBlocking {
        val okB = FakeBackend(mtpBaseline())
        val okC = controller(okB)
        okC.refresh()
        assertTrue(okC.state.value.isHalTemporaryMtpBaseline)
        assertFalse(okC.state.value.unsupportedHalBaseline)

        val unlockedMtp = FakeBackend(mtpBaseline(unlocked = UnlockedUsbMode.NON_ZERO))
        val c1 = controller(unlockedMtp)
        c1.refresh()
        assertTrue(c1.state.value.unsupportedHalBaseline)
        assertTrue(c1.startSharing(listOf(diskItem())).startsWith("Error"))
        assertTrue(unlockedMtp.log.isEmpty())

        // persist.sys.usb.config != adb -> 不支持
        val persistMtp = FakeBackend(mtpBaseline(persistSys = "mtp,adb"))
        val c2 = controller(persistMtp)
        c2.refresh()
        assertTrue(c2.state.value.unsupportedHalBaseline)

        // PTP -> 不支持
        val ptp = mtpBaseline().copy(transferLinkPresent = true, ptpLinkPresent = true, mtpLinkCount = 0, vidPid = "0x2717:0xff18")
        val c3 = controller(FakeBackend(ptp))
        c3.refresh()
        assertTrue(c3.state.value.unsupportedHalBaseline)
    }

    @Test
    fun mtpSessionLifecyclePersistsBeforeStartAndClearsOnlyAfterVerifiedMtpRestore() = runBlocking {
        val store = InMemoryMtpSessionStore()
        val b = FakeBackend(mtpBaseline())
        b.turnOnHandler = {
            // 验证「先写会话文件，再执行设备写入」
            assertNotNull("设备写入前会话意图必须已落盘", store.read())
            it.snap = sharingFromMtp()
            "Success"
        }
        val c = controller(b, store)
        assertEquals("Success", c.startSharing(listOf(diskItem())))
        assertNotNull("开启成功后保留会话文件", store.read())
        assertEquals("0x2717:0xff48", store.read()!!.expectedVidPid)

        // 模拟 App 被杀重启：新 Controller 共享同一 store 读会话文件
        b.turnOffHandler = {
            assertNotNull("关闭时收到固定 MTP 恢复参数", it.offMtpArgs.last())
            assertEquals("0x2717:0xff48", it.offMtpArgs.last()!!.expectedVidPid)
            it.snap = mtpBaseline()
            "Success"
        }
        val c2 = controller(b, store)
        assertEquals("Success", c2.stopSharing())
        assertNull("Controller 最终核验 MTP 后才删除会话文件", store.read())
        assertTrue(c2.state.value.isHalTemporaryMtpBaseline)
        assertFalse(c2.state.value.recoveryRequired)
        assertFalse(c2.state.value.recoveryPending)
    }

    @Test
    fun mtpCloseFallingBackToPureAdbIsNeverJudgedAsSuccessAndNeverAutoRetriesSvc() = runBlocking {
        val store = InMemoryMtpSessionStore().apply {
            write(StoredMtpSession(boot, "", mtpVidPid))
        }
        val pureAdb = UsbGadgetSnapshot(
            udcBound = true, managedLinkPresent = false, udcState = "configured",
            luns = listOf(LunFact("0", "", true, false)), vendorUsbConfig = "",
            halManaged = true, adbLinkPresent = true, transferLinkPresent = false,
            vidPid = "0x18d1:0x4e11", mtpLinkCount = 0,
            fwCurrentFunctions = "MTP", fwCurrentApplied = true // Java 谎称 MTP，物理纯 ADB
        )
        val b = FakeBackend(sharingFromMtp().copy(luns = listOf(LunFact("0", "", true, false))))
        b.turnOffHandler = { it.snap = pureAdb; "Error: USB mode did not restore cleanly" }
        val c = controller(b, store)
        val r = c.stopSharing()
        assertTrue("纯 ADB 绝不能被判为 MTP 恢复成功", r.startsWith("Error"))
        assertEquals("MTP 关闭绝不触发自动二次 turnOff/recoverOff", 1, b.log.count { it == "turnOff" || it == "recoverOff" })
        assertEquals(0, b.recoverCalls)
        assertTrue("失败保留会话供显式恢复入口使用", store.read() != null)
        assertTrue(c.state.value.recoveryRequired)
    }

    @Test
    fun mtpCloseScriptErrorButFinalReadbackRestoredReturnsSuccessWithoutSessionFileDeletionInsideShell() = runBlocking {
        val store = InMemoryMtpSessionStore().apply {
            write(StoredMtpSession(boot, "", mtpVidPid))
        }
        val b = FakeBackend(sharingFromMtp().copy(luns = listOf(LunFact("0", "", true, false))))
        b.turnOffHandler = { it.snap = mtpBaseline(); "Error: USB mode did not restore cleanly" }
        val c = controller(b, store)
        assertEquals("Success", c.stopSharing())
        assertNull(store.read())
        assertEquals(0, b.recoverCalls)
    }

    @Test
    fun unsuccessfulSessionReadbackBlocksStartBeforeDeviceWrites() = runBlocking {
        val lost = object : MtpSessionStore by InMemoryMtpSessionStore() {
            override fun write(session: StoredMtpSession) = Unit
        }
        val b = FakeBackend(mtpBaseline())
        val c = controller(b, lost)
        assertTrue(c.startSharing(listOf(diskItem())).startsWith("Error"))
        assertTrue(b.log.isEmpty())
        assertFalse(c.state.value.busy)
    }

    @Test
    fun recoveryTargetIsReadOnceBeforeEjectAndNotReselected() = runBlocking {
        var reads = 0
        val session = StoredMtpSession(boot, "adb", mtpVidPid)
        val b = FakeBackend(sharingFromMtp())
        val data = InMemoryMtpSessionStore().apply { write(session) }
        val store = object : MtpSessionStore by data {
            override fun read(): StoredMtpSession? {
                if (b.log.isEmpty()) reads++
                return data.read()
            }
        }
        b.turnOffHandler = { it.snap = mtpBaseline(vendor = "adb"); "Success" }
        assertEquals("Success", controller(b, store).stopSharing())
        assertEquals(1, reads)
        assertEquals(session.toSpec(), b.offMtpArgs.single())
    }

    @Test
    fun unreadableSessionOrUnknownBootNeverDispatchesChargingOrEjects() = runBlocking {
        val unreadable = object : MtpSessionStore by InMemoryMtpSessionStore() {
            override fun read(): StoredMtpSession? = throw java.io.IOException("read failed")
        }
        val saved = InMemoryMtpSessionStore().apply { write(StoredMtpSession(boot, "", mtpVidPid)) }
        for (session in listOf(unreadable, saved)) {
            val b = FakeBackend(sharingFromMtp())
            val c = controller(b, session, bootProvider = { if (session === saved) "" else boot })
            assertTrue(c.stopSharing().startsWith("Error"))
            assertTrue(b.log.isEmpty())
            assertFalse(c.state.value.snapshotOk)
            assertFalse(c.state.value.busy)
        }
        assertNotNull(saved.read())
    }

    @Test
    fun interruptedSilentPreparationCanBeCleanedOnlyWithMatchingSession() = runBlocking {
        val store = InMemoryMtpSessionStore().apply { write(StoredMtpSession(boot, "", mtpVidPid)) }
        val b = FakeBackend(mtpBaseline(vendor = "mass_storage").copy(
            luns = listOf(LunFact("0", "/a.iso", true, true))
        ))
        val unknown = controller(b)
        unknown.refresh()
        assertTrue(unknown.state.value.usbModeConflict)
        val c = controller(b, store)
        c.refresh()
        assertFalse(c.state.value.usbModeConflict)
        assertTrue(c.state.value.hasResidualMediaNotSharing)
        assertTrue(b.log.isEmpty())
        assertEquals("Success", c.clearResidualMedia())
        assertEquals(listOf("eject:0"), b.log)
        assertEquals(0, b.recoverCalls)
    }

    @Test
    fun restoreRequiresOriginalVendorAndConfirmedFrameworkPolicy() = runBlocking {
        val store = InMemoryMtpSessionStore().apply { write(StoredMtpSession(boot, "adb", mtpVidPid)) }
        val b = FakeBackend(mtpBaseline())
        val c = controller(b, store)
        for (s in listOf(mtpBaseline(), mtpBaseline(vendor = "adb", screenLocked = true),
            mtpBaseline(vendor = "adb", unlocked = UnlockedUsbMode.NON_ZERO),
            mtpBaseline(vendor = "adb").copy(fwAdbEnabled = false))) {
            b.snap = s
            c.refresh()
            assertNotNull(store.read())
        }
        b.snap = mtpBaseline(vendor = "adb")
        c.refresh()
        assertNull(store.read())
        assertTrue(b.log.isEmpty())
    }

    @Test
    fun bootIdChangeInvalidatesStoredMtpSession() = runBlocking {
        val store = InMemoryMtpSessionStore().apply {
            write(StoredMtpSession("old-boot", "", mtpVidPid))
        }
        val b = FakeBackend(sharingFromMtp().copy(luns = listOf(LunFact("0", "", true, false))))
        b.turnOffHandler = { it.snap = mtpBaseline(); "Success" }
        val c = controller(b, store, bootProvider = { "new-boot" })
        // 旧 boot 会话作废，按普通充电路径处理（不会把 MTP 误当恢复目标）
        c.stopSharing()
        assertEquals(listOf<MtpRestoreSpec?>(null), b.offMtpArgs)
        assertNull(store.read())
    }

    @Test
    fun externalRndisTakeoverIsRespectedNotOverwrittenByMtpRecovery() = runBlocking {
        val store = InMemoryMtpSessionStore().apply {
            write(StoredMtpSession(boot, "", mtpVidPid))
        }
        val rndis = mtpBaseline().copy(
            transferLinkPresent = false, mtpLinkCount = 0, otherFunctionPresent = true,
            vidPid = "0x18d1:0x4ee4", fwCurrentFunctions = "RNDIS"
        )
        val b = FakeBackend(rndis)
        val c = controller(b, store)
        c.refresh()
        assertFalse("外部 RNDIS 接管时不显示强制切回 MTP 的恢复入口", c.state.value.recoveryRequired)
        assertEquals("Success", c.recoverUsbMode())
        assertTrue(b.log.isEmpty())
    }

    @Test
    fun writableMediaSafetyPreventsClosingBeforeSafeEject() = runBlocking {
        val store = InMemoryMtpSessionStore().apply {
            write(StoredMtpSession(boot, "", mtpVidPid))
        }
        val b = FakeBackend(sharingFromMtp().copy(luns = listOf(LunFact("0", "/rw.img", false, false))))
        b.ejectFails = true
        val c = controller(b, store)
        val r = c.stopSharing()
        assertTrue(r.startsWith("Error"))
        // turnOffGadget 绝不在 LUN 仍有介质时被调用
        assertTrue("turnOff" !in b.log)
    }

    private fun noAdbBaseline(fakeMtpLink: Boolean = true) = UsbGadgetSnapshot(
        udcBound = true,
        managedLinkPresent = false,
        udcState = "configured",
        luns = listOf(LunFact("0", "", true, false)),
        vendorUsbConfig = "",
        persistVendorUsbConfig = "",
        halManaged = true,
        adbLinkPresent = !fakeMtpLink,
        transferLinkPresent = fakeMtpLink,
        vidPid = if (fakeMtpLink) "0x2717:0xff40" else "0x18d1:0x4e11",
        otherFunctionPresent = false,
        mtpLinkCount = if (fakeMtpLink) 1 else 0,
        ptpLinkPresent = false,
        persistSysUsbConfig = "none",
        unlockedMode = UnlockedUsbMode.NONE,
        fwCurrentFunctions = "CHARGING",
        fwCurrentApplied = true,
        fwScreenLocked = false,
        fwAdbEnabled = false
    )

    private fun pureSharing() = sharingFromMtp().copy(
        vidPid = "0x05c6:0xf000", adbLinkPresent = false, vendorUsbConfig = "",
        fwAdbEnabled = false, persistSysUsbConfig = "none", unlockedMode = UnlockedUsbMode.NONE
    )

    @Test
    fun noAdbChargingBaselineIncludingFakeMtpIsSupportedAndRestoresExactPriorState() = runBlocking {
        val store = InMemoryMtpSessionStore()
        val startSnap = noAdbBaseline(fakeMtpLink = true)
        val b = FakeBackend(startSnap)
        b.turnOnHandler = {
            assertNotNull(store.read())
            assertEquals(SessionBaseKind.NO_ADB.wire, store.read()!!.baseKind)
            assertEquals("none", store.read()!!.origPersistSys)
            assertTrue(store.read()!!.origMtpLink)
            it.snap = pureSharing()
            "Success"
        }
        b.turnOffHandler = {
            val spec = it.offMtpArgs.last()
            assertNotNull(spec)
            assertEquals(SessionBaseKind.NO_ADB.wire, spec!!.baseKind)
            assertEquals("none", spec.origPersistSys)
            assertTrue(spec.origMtpLink)
            it.snap = noAdbBaseline(fakeMtpLink = true)
            "Success"
        }
        val c = controller(b, store)
        c.refresh()
        assertTrue("无 ADB 充电基线（含厂商 ff40 组合）应直接允许开启", c.state.value.isHalNoAdbBaseline)
        assertFalse(c.state.value.unsupportedHalBaseline)
        assertFalse(c.state.value.recoveryRequired)

        assertEquals("Success", c.startSharing(listOf(diskItem())))
        assertTrue(c.state.value.pureStorageSession)
        assertFalse(c.state.value.recoveryRequired)
        assertEquals("Success", c.stopSharing())
        assertNull(store.read())
        assertFalse(c.state.value.recoveryRequired)
    }

    @Test
    fun noAdbRestoreRejectsWrongPhysicalTopologyEvenWithSamePid() = runBlocking {
        val session = StoredMtpSession(
            bootId = boot, origVendorConfig = "", expectedVidPid = "0x2717:0xff40",
            baseKind = SessionBaseKind.NO_ADB.wire, origPersistSys = "none", origMtpLink = true
        )
        val store = InMemoryMtpSessionStore().apply { write(session) }
        // 残留 mass_storage 共享态，脚本返回 Error 且未恢复到原 ffs.mtp 拓扑（例如变成纯 ADB）
        val b = FakeBackend(pureSharing().copy(luns = listOf(LunFact("0", "", true, false))))
        b.turnOffHandler = { it.snap = noAdbBaseline(fakeMtpLink = false).copy(vidPid = "0x2717:0xff40"); "Error: USB mode did not restore cleanly" }
        val c = controller(b, store)
        val r = c.stopSharing()
        assertTrue(r.startsWith("Error"))
        assertEquals(0, b.recoverCalls)
        assertNotNull(store.read())
        assertTrue(c.state.value.recoveryRequired)
    }

    @Test
    fun trueMtpWithoutAdbRestoresItsLogicalTargetAcrossRestart() = runBlocking {
        val store = InMemoryMtpSessionStore()
        val original = noAdbBaseline().copy(fwCurrentFunctions = "MTP")
        val b = FakeBackend(original)
        b.turnOnHandler = { it.snap = pureSharing(); "Success" }
        val c = controller(b, store)
        c.refresh()
        assertNull(c.state.value.startBlockReason)
        assertEquals("Success", c.startSharing(listOf(diskItem())))
        assertEquals("f000_mtp", b.onMtpArgs.single()?.baseKind)
        val saved = store.read()!!
        assertEquals(saved, AtomicFileMtpSessionStore.parse(AtomicFileMtpSessionStore.serialize(saved)))
        // 第一次恢复返回充电桥接态（脚本未完整回 MTP），重启 App 后目标仍固定为 f000_mtp。
        val restarted = controller(b, store)
        b.turnOffHandler = { it.snap = noAdbBaseline(); "Success" }
        restarted.refresh()
        assertTrue(restarted.stopSharing().startsWith("Error"))
        assertEquals(saved, store.read())
        assertEquals(0, b.recoverCalls)
        assertEquals("f000_mtp", b.offMtpArgs.single()?.baseKind)
        b.turnOffHandler = { it.snap = original; "Success" }
        assertEquals("Success", restarted.recoverUsbMode())
        assertNull(store.read())
        assertEquals(listOf("f000_mtp", "f000_mtp"), b.offMtpArgs.map { it?.baseKind })
    }

    @Test
    fun pendingRecoveryFromPriorCloseCompletesAutomaticallyWhenUserEnablesSharing() = runBlocking {
        val store = InMemoryMtpSessionStore().apply {
            write(StoredMtpSession(boot, "", "0x2717:0xff40", "f000_mtp", "none", true))
        }
        val original = noAdbBaseline().copy(fwCurrentFunctions = "MTP")
        val b = FakeBackend(noAdbBaseline()) // 停在充电桥接态，无介质
        val c = controller(b, store)
        c.refresh()
        assertTrue(c.state.value.recoveryRequired)
        // 用户点开启：后端先自动恢复至 f000_mtp 原目标，再开启新共享
        b.turnOffHandler = { it.snap = original; "Success" }
        b.turnOnHandler = { it.snap = pureSharing(); "Success" }
        assertEquals("Success", c.startSharing(listOf(diskItem())))
        assertEquals(1, b.recoverCalls)
        assertNotNull(b.onMtpArgs.single())
        assertTrue(c.state.value.isSharing)
    }

    @Test
    fun failedStopKeepsSessionTargetAndRetryRestoresOriginalMtpBaseline() = runBlocking {
        val store = InMemoryMtpSessionStore().apply {
            write(StoredMtpSession(boot, "", "0x2717:0xff40", "f000_mtp", "none", true))
        }
        val b = FakeBackend(pureSharing()).apply { ejectFails = true }
        assertTrue(controller(b, store).stopSharing().startsWith("Error"))
        assertEquals("f000_mtp", store.read()!!.baseKind)
        b.ejectFails = false
        b.turnOffHandler = { it.snap = noAdbBaseline().copy(fwCurrentFunctions = "MTP"); "Success" }
        assertEquals("Success", controller(b, store).stopSharing())
        assertEquals("f000_mtp", b.offMtpArgs.single()?.baseKind)
        assertNull(store.read())
    }

    @Test
    fun externalSwitchToMtpClearsSupersededChargeTargetOnceMediaIsEmpty() = runBlocking {
        val store = InMemoryMtpSessionStore().apply {
            write(StoredMtpSession(boot, "", "0x2717:0xff40", "f000_charge", "none", true))
        }
        val b = FakeBackend(pureSharing())
        // 外部切到 MTP 且介质仍占用：会话保留，介质仍由用户处理。
        b.snap = noAdbBaseline().copy(
            fwCurrentFunctions = "MTP",
            luns = listOf(LunFact("0", "/storage/emulated/0/iso.iso", true, false))
        )
        val c = controller(b, store)
        c.refresh()
        assertNotNull(store.read())
        // 介质清空且外部 MTP 健康存在：会话目标被外部选择取代，自动清除并恢复可开启状态。
        b.snap = noAdbBaseline().copy(fwCurrentFunctions = "MTP")
        c.refresh()
        assertNull(store.read())
        assertFalse(c.state.value.mtpSessionPending)
        assertFalse(c.state.value.usbModeConflict)
        assertNull(c.state.value.startBlockReason)
    }

    @Test
    fun f000WithoutOpenSessionReportsModeConflictAndLeavesMediaUntouched() = runBlocking {
        val b = FakeBackend(pureSharing())
        val c = controller(b)
        c.refresh()
        assertTrue(c.state.value.usbModeConflict)
        assertEquals("Error: USB mode conflict", c.stopSharing())
        assertTrue(b.log.isEmpty())
    }

    @Test
    fun externalTakeoverKeepsPureStorageSessionInConflict() = runBlocking {
        val store = InMemoryMtpSessionStore().apply {
            write(StoredMtpSession(boot, "", "0x2717:0xff40", "f000_charge", "none", true))
        }
        for (s in listOf(
            pureSharing().copy(fwAdbEnabled = true),
            pureSharing().copy(fwCurrentFunctions = "RNDIS"),
            pureSharing().copy(luns = listOf(LunFact("0", "/else.img", false, false)))
        )) {
            val b = FakeBackend(s)
            assertEquals("Error: USB mode conflict", controller(b, store).stopSharing())
            assertTrue(b.log.isEmpty())
        }
    }

    @Test
    fun emptyOwnedF000RemainsSharingAndCannotMountWritableDisk() = runBlocking {
        val store = InMemoryMtpSessionStore().apply {
            write(StoredMtpSession(boot, "", "0x2717:0xff40", "f000_charge", "none", true))
        }
        val b = FakeBackend(pureSharing().copy(luns = listOf(LunFact("0", "", false, false))))
        val c = controller(b, store)
        c.refresh()
        assertTrue(c.state.value.isSharing)
        assertFalse(c.state.value.recoveryRequired)
        assertEquals("Error: Pure storage requires one ISO", c.mountSelected(diskItem().copy(cdrom = false)))
    }

    @Test
    fun f000RequiresItsOwnSharedComposition() = runBlocking {
        val store = InMemoryMtpSessionStore()
        val b = FakeBackend(noAdbBaseline()).apply {
            silentProp = false
            turnOnHandler = { it.snap = sharingFromMtp(); "Success" }
        }
        val c = controller(b, store)
        assertTrue(c.startSharing(listOf(diskItem())).startsWith("Error"))
        assertTrue(c.state.value.usbModeConflict)
        assertEquals("Error: USB mode conflict", c.stopSharing())
        assertEquals(listOf("turnOn"), b.log)
        assertNotNull(store.read())
    }

    @Test
    fun f000RejectsNonOpticalMediaBeforeWritingIntent() = runBlocking {
        val store = InMemoryMtpSessionStore()
        val b = FakeBackend(noAdbBaseline())
        val c = controller(b, store)
        assertEquals("Error: Pure storage requires one ISO", c.startSharing(listOf(diskItem().copy(cdrom = false))))
        assertTrue(b.log.isEmpty())
        assertNull(store.read())
    }

    @Test
    fun interruptedNoneWithPreloadedMediaClearsOnlyMediaWithoutChangingMode() = runBlocking {
        val store = InMemoryMtpSessionStore().apply {
            write(StoredMtpSession(boot, "", "0x2717:0xff40", "f000_charge", "none", true))
        }
        val b = FakeBackend(pureSharing().copy(udcBound = false, managedLinkPresent = false, udcState = ""))
        val c = controller(b, store)
        c.refresh()
        assertTrue(c.state.value.hasResidualMediaNotSharing)
        assertEquals("Success", c.clearResidualMedia())
        assertEquals(listOf("eject:0"), b.log)
        assertEquals(0, b.recoverCalls)
    }

    @Test
    fun externalRealMtpSupersedesIdleChargingSession() = runBlocking {
        val session = StoredMtpSession(boot, "", "0x2717:0xff40", "f000_charge", "none", true)
        val store = InMemoryMtpSessionStore().apply { write(session) }
        val b = FakeBackend(noAdbBaseline().copy(fwCurrentFunctions = "MTP"))
        val c = controller(b, store)
        c.refresh()
        assertFalse(c.state.value.recoveryRequired)
        assertNull(store.read())
        assertFalse(c.state.value.unsupportedHalBaseline)
        assertFalse(c.state.value.usbModeConflict)
        assertTrue(b.log.none { it.contains("turn_off") || it.startsWith("eject:") })
    }

    @Test
    fun startSharingValidatesBaselineAtClickTimeAndKeepsTransitionalErrorsNeutral() = runBlocking {
        val mtp = noAdbBaseline().copy(fwCurrentFunctions = "MTP")
        for ((s, reason) in listOf(
            mtp.copy(fwScreenLocked = true) to "Error: USB screen locked",
            mtp.copy(unlockedMode = UnlockedUsbMode.NON_ZERO) to "Error: USB default functions enabled",
            mtp.copy(unlockedMode = UnlockedUsbMode.UNKNOWN) to "Error: Could not verify USB state",
            mtp.copy(fwCurrentApplied = false) to "Error: Could not verify USB state",
            mtp.copy(ptpLinkPresent = true, otherFunctionPresent = true) to "Error: Unsupported USB baseline",
            mtp.copy(persistSysUsbConfig = "mtp,adb") to "Error: Unsupported USB baseline"
        )) {
            val b = FakeBackend(s)
            val c = controller(b)
            c.refresh()
            assertEquals(reason, c.startSharing(listOf(diskItem())))
            assertTrue(b.log.isEmpty())
        }
    }

    @Test
    fun sessionStoreRoundTripsBothMtpAndNoAdbFormats() {
        val mtp = StoredMtpSession("b1", "adb", "0x2717:0xff48")
        assertEquals(mtp, AtomicFileMtpSessionStore.parse(AtomicFileMtpSessionStore.serialize(mtp)))
        val na = StoredMtpSession("b1", "", "0x2717:0xff40", SessionBaseKind.NO_ADB.wire, "none", true)
        assertEquals(na, AtomicFileMtpSessionStore.parse(AtomicFileMtpSessionStore.serialize(na)))
        // 6 行 BASE_KIND=f000_charge 缺少 origPersistSys 时不予解析
        val bad = AtomicFileMtpSessionStore.serialize(na).replace("ORIG_SYS_PERSIST=none", "ORIG_SYS_PERSIST=")
        assertNull(AtomicFileMtpSessionStore.parse(bad))
        val raw = AtomicFileMtpSessionStore.serialize(na)
        assertNull(AtomicFileMtpSessionStore.parse(raw.substringBefore("BASE_KIND=")))
        assertNull(AtomicFileMtpSessionStore.parse(raw.replace("none", "mtp,adb")))
        assertNull(AtomicFileMtpSessionStore.parse(raw.replace("LINK=1", "LINK=0")))
    }

    @Test
    fun mtpCapabilityDisabledWhenSilentPropUnsupported() = runBlocking {
        val b = FakeBackend(mtpBaseline())
        b.silentProp = false
        val c = controller(b)
        c.refresh()
        assertFalse(c.state.value.isHalTemporaryMtpBaseline)
        assertTrue(c.state.value.unsupportedHalBaseline)
    }
}
