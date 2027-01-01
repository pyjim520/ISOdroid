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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
        var snapshotFails = false

        override suspend fun readSnapshot(timeoutMs: Long?): Result<UsbGadgetSnapshot> =
            if (snapshotFails) Result.failure(java.io.IOException("io")) else Result.success(snap)
        override suspend fun turnOnGadget(request: UsbPlanRequest): String {
            log += "turnOn"
            onMtpArgs += request.mtpBase
            return turnOnHandler?.invoke(this) ?: "Success"
        }
        override suspend fun turnOffGadget(request: UsbStopRequest): String {
            log += if (request.recover) "recoverOff" else "turnOff"
            if (request.recover) recoverCalls++
            offMtpArgs += request.mtpRestore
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
    fun unreadableSessionOrUnknownBootKeepsSnapshotAndBlocksStartAndExplicitRecover() = runBlocking {
        // B1（M01/M02）迁移自 unreadableSessionOrUnknownBootNeverDispatchesChargingOrEjects：
        // 会话记录不可读或 bootId 未知时，USB 物理快照不再被作废，而是降级成 sessionReadError：
        // 快照保留、mtpSessionPending=true、verifiedMtpSession=null；新开启与显式盲恢复在锁内被拒绝，
        // 绝不把读取异常折叠成「无会话 → 充电」去写拓扑。保护的风险不变：不可读会话期间零设备写入。
        val unreadable = object : MtpSessionStore by InMemoryMtpSessionStore() {
            override fun read(): StoredMtpSession? = throw java.io.IOException("read failed")
        }
        val saved = InMemoryMtpSessionStore().apply { write(StoredMtpSession(boot, "", mtpVidPid)) }
        for (session in listOf(unreadable, saved)) {
            val b = FakeBackend(sharingFromMtp())
            val c = controller(b, session, bootProvider = { if (session === saved) "" else boot })

            c.refresh()

            val s = c.state.value
            assertTrue("会话不可读不得作废 USB 物理快照", s.snapshotOk)
            assertNotNull("必须保留真实 USB 快照", s.snapshot)
            assertTrue("必须标记会话读取错误", s.sessionReadError)
            assertTrue("读取错误期间必须保留待恢复标记", s.mtpSessionPending)
            assertEquals(
                "UI 侧必须禁止新开启并给出稳定原因码",
                "Error: Could not clear USB session record",
                s.startBlockReason
            )

            assertEquals(
                "Error: Could not clear USB session record",
                c.startSharing(listOf(diskItem()))
            )
            assertEquals("读取错误期间绝不得开启设备写入", 0, b.log.count { it == "turnOn" })

            assertEquals(
                "Error: Could not clear USB session record",
                c.recoverUsbMode()
            )
            assertEquals("普通关闭同样不得把读取异常折叠成充电写拓扑", "Error: Could not clear USB session record", c.stopSharing())
            assertEquals(
                "读取错误期间绝不得盲用旧会话发恢复写入",
                0,
                b.log.count { it == "turnOff" || it == "recoverOff" }
            )
            assertEquals("读取错误期间不得弹出任何 LUN", 0, b.log.count { it.startsWith("eject:") })
            assertFalse(c.state.value.busy)
        }
        assertNotNull("不可读记录本身不得被当成「无会话」清掉", saved.read())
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
        // 介质清空且外部 MTP 健康存在：仅刷新不清记录；用户主动开启新共享才结束旧意图。
        b.snap = noAdbBaseline().copy(fwCurrentFunctions = "MTP")
        c.refresh()
        assertNotNull(store.read())
        assertTrue(c.state.value.mtpSessionPending)
        assertFalse(c.state.value.usbModeConflict)
        b.turnOnHandler = { it.snap = pureSharing(); "Success" }
        assertEquals("Success", c.startSharing(listOf(diskItem())))
        assertEquals(SessionBaseKind.MTP_NO_ADB.wire, store.read()!!.baseKind)
        assertTrue(b.log.none { it == "turnOff" || it == "recoverOff" })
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
        assertNotNull(store.read())
        assertTrue(c.state.value.mtpSessionPending)
        assertTrue(b.log.isEmpty())
        b.turnOnHandler = { it.snap = pureSharing(); "Success" }
        assertEquals("Success", c.startSharing(listOf(diskItem())))
        assertEquals(SessionBaseKind.MTP_NO_ADB.wire, store.read()?.baseKind)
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

    /** 外部把 F000 会话切到系统真 MTP 后的典型快照（ff40 无调试 persist=none；ff48 带调试 persist=adb）。 */
    private fun externalMtpSnapshot(
        withAdb: Boolean = false,
        media: String = "",
        screenLocked: Boolean = false,
        unlockedNonZero: Boolean = false,
        vendor: String = ""
    ) = noAdbBaseline(fakeMtpLink = true).copy(
        vidPid = if (withAdb) "0x2717:0xff48" else "0x2717:0xff40",
        adbLinkPresent = withAdb,
        vendorUsbConfig = vendor,
        persistSysUsbConfig = if (withAdb) "adb" else "none",
        luns = listOf(LunFact("0", media, true, false)),
        unlockedMode = if (unlockedNonZero) UnlockedUsbMode.NON_ZERO else UnlockedUsbMode.NONE,
        fwCurrentFunctions = "MTP",
        fwCurrentApplied = true,
        fwScreenLocked = screenLocked,
        fwAdbEnabled = withAdb
    )

    private fun chargeSession() = StoredMtpSession(
        boot, "", "0x2717:0xff40", SessionBaseKind.NO_ADB.wire, "none", true
    )

    @Test
    fun x08_explicitCleanupOnExternalRealMtpEndsChargeSession() = runBlocking {
        val store = InMemoryMtpSessionStore().apply { write(chargeSession()) }
        val b = FakeBackend(externalMtpSnapshot(media = "/a.iso"))
        val c = controller(b, store)
        c.refresh()
        assertNotNull(store.read())
        assertTrue(c.state.value.mtpSessionPending)
        assertFalse(c.state.value.usbModeConflict)
        assertTrue(c.state.value.hasResidualMediaNotSharing)

        assertEquals("Success", c.clearResidualMedia())
        assertNull(store.read())
        assertFalse(c.state.value.mtpSessionPending)
        assertFalse(c.state.value.pureStorageSession)
        assertFalse(c.state.value.recoveryRequired)
        assertEquals(listOf("eject:0"), b.log)
        assertEquals("MTP", b.snap.fwCurrentFunctions)

        // 进程重启后旧冲突不再出现，可直接开启
        val restarted = controller(b, store)
        restarted.refresh()
        assertFalse(restarted.state.value.mtpSessionPending)
        assertNull(restarted.state.value.startBlockReason)
        b.turnOnHandler = { it.snap = pureSharing(); "Success" }
        assertEquals("Success", restarted.startSharing(listOf(diskItem())))
    }

    @Test
    fun x08_explicitCleanupAlsoYieldsWhenExternalMtpHasAdbOn() = runBlocking {
        val store = InMemoryMtpSessionStore().apply { write(chargeSession()) }
        val b = FakeBackend(externalMtpSnapshot(withAdb = true, media = "/a.iso"))
        val c = controller(b, store)
        c.refresh()
        assertEquals("Success", c.clearResidualMedia())
        assertNull(store.read())
        assertFalse(c.state.value.mtpSessionPending)
        assertFalse(c.state.value.recoveryRequired)
        assertNotEquals("Error: Recover USB mode before enabling sharing", c.state.value.startBlockReason)
        assertEquals(listOf("eject:0"), b.log)
    }

    @Test
    fun x08_refreshAloneAndStartWithExternalAdbMtpNeverWritesTopology() = runBlocking {
        // 仅刷新（含编辑、隐藏等内部 refresh）均不抹掉会话
        val store = InMemoryMtpSessionStore().apply { write(chargeSession()) }
        val b = FakeBackend(externalMtpSnapshot(withAdb = true, vendor = "").copy(persistVendorUsbConfig = "adb"))
        val c = controller(b, store)
        c.refresh()
        c.refresh()
        assertEquals("Success", c.editItem(diskItem(), { it }))
        assertNotNull(store.read())
        assertTrue(c.state.value.mtpSessionPending)
        assertTrue(b.log.isEmpty())

        // 介质已空时点开启：让出旧充电会话，按当前基线原因码返回且不再报“需先恢复 USB 模式”，零拓扑写
        assertEquals("Error: USB root capability unavailable", c.startSharing(listOf(diskItem())))
        assertNull(store.read())
        assertFalse(c.state.value.mtpSessionPending)
        assertTrue(b.log.isEmpty())

        // 外部 vendor=mass_storage 之外的厂商覆盖也不被开启覆盖
        val c2 = controller(FakeBackend(externalMtpSnapshot(withAdb = true, vendor = "mtp")), InMemoryMtpSessionStore())
        assertEquals("Error: Unsupported vendor USB composition override", c2.startSharing(listOf(diskItem())))
    }

    @Test
    fun x08_ejectFailureSnapshotFailureAndForeignModesNeverYield() = runBlocking {
        // 弹出失败
        val s1 = InMemoryMtpSessionStore().apply { write(chargeSession()) }
        val b1 = FakeBackend(externalMtpSnapshot(media = "/a.iso")).apply { ejectFails = true }
        assertTrue(controller(b1, s1).clearResidualMedia().startsWith("Error"))
        assertNotNull(s1.read())

        // 弹出后快照不可读
        val s2 = InMemoryMtpSessionStore().apply { write(chargeSession()) }
        val b2 = FakeBackend(externalMtpSnapshot(media = "/a.iso"))
        val c2 = controller(b2, s2)
        c2.refresh()
        b2.ejectItem("0")
        b2.snapshotFails = true
        assertTrue(c2.clearResidualMedia().startsWith("Error"))
        assertNotNull(s2.read())

        // 外部 PTP / RNDIS / applied=false / ADB 物理与逻辑不同步的中间帧均不让出
        val foreign = listOf(
            externalMtpSnapshot().copy(ptpLinkPresent = true, fwCurrentFunctions = "PTP"),
            externalMtpSnapshot().copy(otherFunctionPresent = true, fwCurrentFunctions = "RNDIS"),
            externalMtpSnapshot().copy(fwCurrentApplied = false),
            externalMtpSnapshot(withAdb = true).copy(vidPid = "0x2717:0xff40", adbLinkPresent = false),
            externalMtpSnapshot().copy(vidPid = "0x05c6:0xf000", managedLinkPresent = true)
        )
        for (snap in foreign) {
            val store = InMemoryMtpSessionStore().apply { write(chargeSession()) }
            val b = FakeBackend(snap)
            val c = controller(b, store)
            c.refresh()
            c.startSharing(listOf(diskItem()))
            assertNotNull("不应让出: $snap", store.read())
            c.clearResidualMedia()
            assertNotNull("清理也不应让出: $snap", store.read())
        }
    }

    @Test
    fun x08_otherSessionKindsAreNeverYielded() = runBlocking {
        val sessions = listOf(
            StoredMtpSession(boot, "", "0x2717:0xff40", SessionBaseKind.MTP_NO_ADB.wire, "none", true),
            StoredMtpSession(boot, "adb", "0x2717:0xff48", SessionBaseKind.MTP.wire, "", false)
        )
        for (session in sessions) {
            for (snap in listOf(noAdbBaseline(), externalMtpSnapshot(withAdb = true), externalMtpSnapshot(media = "/a.iso"))) {
                val store = InMemoryMtpSessionStore().apply { write(session) }
                val c = controller(FakeBackend(snap), store)
                c.refresh()
                c.startSharing(listOf(diskItem()))
                assertNotNull(store.read())
            }
        }
    }

    @Test
    fun x08_sessionChangedBeforeClearIsPreservedAndConflictFrameDoesNotEject() = runBlocking {
        // 清理过程中会话被外部改写：只保留新记录
        val inner = InMemoryMtpSessionStore().apply { write(chargeSession()) }
        val replacement = StoredMtpSession(boot, "", "0x2717:0xff40", SessionBaseKind.MTP_NO_ADB.wire, "none", true)
        val swapping = object : MtpSessionStore by inner {
            override fun read(): StoredMtpSession? {
                inner.read()
                return replacement
            }
        }
        val c = controller(FakeBackend(externalMtpSnapshot(media = "/a.iso")), swapping)
        assertEquals("Success", c.clearResidualMedia())

        // 冲突过渡帧拒绝弹出介质
        val store2 = InMemoryMtpSessionStore().apply { write(chargeSession()) }
        val conflictSnap = externalMtpSnapshot(media = "/a.iso").copy(
            managedLinkPresent = true, vendorUsbConfig = "mass_storage", vidPid = "0x05c6:0xf000"
        )
        val b2 = FakeBackend(conflictSnap)
        val c2 = controller(b2, store2)
        assertEquals("Error: USB mode conflict", c2.clearResidualMedia())
        assertTrue(b2.log.isEmpty())
        assertNotNull(store2.read())
    }

    @Test
    fun x08_clearFailureKeepsSnapshotReadableAndReportsSessionError() = runBlocking {
        val inner = InMemoryMtpSessionStore().apply { write(chargeSession()) }
        val failing = object : MtpSessionStore by inner {
            override fun clear() { throw java.io.IOException("disk full") }
        }
        val b = FakeBackend(externalMtpSnapshot(media = "/a.iso"))
        val c = controller(b, failing)
        c.refresh()
        assertEquals("Error: Could not clear USB session record", c.clearResidualMedia())
        assertTrue(c.state.value.snapshotOk)
        assertNotNull(c.state.value.snapshot)
        assertTrue(c.state.value.mtpSessionPending)
        assertNotNull(inner.read())
        assertEquals(listOf("eject:0"), b.log)
        assertTrue(c.refresh().let { c.state.value.snapshotOk })
    }

    @Test
    fun interruptedSilentPreparationCanBeRecoveredAfterMediaEjectWithoutFalseConflict() = runBlocking {
        val store = InMemoryMtpSessionStore().apply { write(StoredMtpSession(boot, "", mtpVidPid)) }
        val b = FakeBackend(mtpBaseline(vendor = "mass_storage").copy(
            luns = listOf(LunFact("0", "/a.iso", true, true))
        ))
        b.turnOffHandler = {
            assertEquals(true, it.offMtpArgs.last() != null)
            assertEquals("mtp", it.offMtpArgs.last()!!.baseKind)
            it.snap = mtpBaseline(vendor = "")
            "Success"
        }
        val c = controller(b, store)
        c.refresh()
        assertTrue(c.state.value.interruptedMtpPreparation)
        assertFalse(c.state.value.usbModeConflict)
        assertEquals("Success", c.clearResidualMedia())
        // LUN 已清空但仍停在 vendor=mass_storage 中断准备态：显式恢复与普通关闭都不得误报 usbModeConflict
        assertEquals("Success", c.recoverUsbMode())
        assertNull(store.read())
        assertEquals("mtp", b.offMtpArgs.last()!!.baseKind)
        assertTrue(b.log.none { it == "turnOn" })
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
