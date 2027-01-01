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
 * B1 阶段专项：USB 会话生命周期（M01/M02/M03/X06）。
 *
 * 本文件只跑控制器边界（不构造 RootManager / 任何 Android 依赖），保护以下不变量：
 *
 * 1. **四态会话区分（M01/M02）**：无记录 / 跨 boot 过期 / 读取异常或 bootId 未知 / 恢复可读。
 *    读取异常绝不作废 USB 物理快照、绝不折叠成「无会话 → 充电」，但新开启与显式盲恢复被锁内拒绝；
 *    安全弹出介质照常可用；下一次成功读取会话后 `sessionReadError` 自动消除。
 * 2. **VendorCharging 独立会话（M03）**：HAL 充电 + ADB 基线开启时，先落盘 `vendor_charging`
 *    恢复意图再写拓扑；`mtpBase` 恒为 null（绝不把 `vendor_charging` 传给 Shell）；
 *    关闭落到 `CHARGING` 目标且不带会话恢复参数，恢复到干净充电基线后磁盘记录被清除。
 * 3. **重启后的恢复目标固定**：会话仍在时，进程重启只按 `vendor_charging → CHARGING` 处理，
 *    绝不从 9015 共享 PID 或系统临时 MTP 反推成「恢复 MTP」；对照 `mtp` 会话则仍恢复 MTP。
 * 4. **`f000_mtp` 改选仅充电（X06）**：`stopSharing(chargeOnly = true)` 在第一次 eject / turnOff
 *    之前先把磁盘会话原子改写为 `f000_charge`，于是重启后只会恢复充电、绝不重放 MTP 授权；
 *    改写失败零弹出零关闭，原 `f000_mtp` 记录保留。
 * 5. **默认行为回归**：不带参的 `stopSharing()` 对 `f000_mtp` 仍恢复原 MTP 目标；
 *    `chargeOnly` 不会改写非 `f000_mtp` 会话。
 *
 * 说明：`MtpBaseSpec` / `MtpRestoreSpec` / `StoredMtpSession` 的序列化、parse 与派生属性
 * 在 [MtpSessionStoreTest] 里扩充；本文件只断言控制器可见的落盘内容与后端收到的请求对象。
 */
@OptIn(InternalSerializationApi::class)
class UsbSessionLifecycleTest {

    // ---------- 常量（与生产实现逐字一致） ----------

    private val halChargingVidPid = "0x18d1:0x4e11"
    private val mtpVidPid = "0x2717:0xff48"
    private val noAdbVidPid = "0x2717:0xff40"
    private val sharingVidPid = "0x05c6:0x9015"
    private val pureVidPid = "0x05c6:0xf000"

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

    /** 记录每一次后端调用与不可变请求对象，并允许在调用点观察磁盘会话状态。 */
    private class FakeBackend(var snap: UsbGadgetSnapshot) : UsbBackend {
        val log = mutableListOf<String>()
        val planRequests = mutableListOf<UsbPlanRequest>()
        val stopRequests = mutableListOf<UsbStopRequest>()
        var turnOnHandler: ((FakeBackend) -> String)? = null
        var turnOffHandler: ((FakeBackend) -> String)? = null
        var onEject: ((String) -> Unit)? = null
        var onTurnOff: ((UsbStopRequest) -> Unit)? = null
        var turnOnCount = 0
        var ejectCount = 0
        var silentProp = true

        override suspend fun readSnapshot(timeoutMs: Long?): Result<UsbGadgetSnapshot> = Result.success(snap)

        override suspend fun turnOnGadget(request: UsbPlanRequest): String {
            turnOnCount++
            planRequests += request
            log += "turnOn"
            return turnOnHandler?.invoke(this) ?: "Success"
        }

        override suspend fun turnOffGadget(request: UsbStopRequest): String {
            stopRequests += request
            onTurnOff?.invoke(request)
            log += if (request.recover) "recoverOff" else "turnOff"
            return turnOffHandler?.invoke(this) ?: "Success"
        }

        override suspend fun supportsSilentProp(): Boolean = silentProp

        override suspend fun mountItem(item: DiskItem, timeoutMs: Long?): String = "Success:0"

        var ejectFailure: String? = null
        var ignoreEjectMediaClear: Boolean = false
        override suspend fun ejectItem(lunId: String, timeoutMs: Long?): String {
            ejectCount++
            log += "eject:$lunId"
            onEject?.invoke(lunId)
            val fail = ejectFailure
            if (fail != null) return fail
            if (ignoreEjectMediaClear) return "Success:$lunId"
            snap = snap.copy(luns = snap.luns.map { if (it.lunId == lunId) it.copy(backingPath = "") else it })
            return "Success:$lunId"
        }

        override suspend fun forceEjectItem(lunId: String, timeoutMs: Long?): String = "Success:$lunId"
    }

    /** 计数包装：断言某条路径写/清会话记录的次数（预置记录时直接写内部 delegate，不计入 writes）。 */
    private class CountingSessionStore(private val delegate: MtpSessionStore) : MtpSessionStore {
        var writes = 0
        var clears = 0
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

    /** 可控会话存储：模拟「记录损坏读不出 → 之后又能正常读」的恢复过程。 */
    private class ScriptedSessionStore(var value: StoredMtpSession? = null) : MtpSessionStore {
        var failRead = false
        override fun read(): StoredMtpSession? {
            if (failRead) throw IOException("session record is unreadable")
            return value
        }

        override fun write(session: StoredMtpSession) {
            value = session
        }

        override fun clear() {
            value = null
        }
    }

    // ---------- 快照构造 ----------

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
        vidPid = sharingVidPid,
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

    /** HAL 无 ADB 充电 / 真 MTP 基线（单 0xff40 ffs.mtp 拓扑）。 */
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
        vidPid = pureVidPid,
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
        items: List<DiskItem> = listOf(isoItem()),
        associations: FakeAssoc = FakeAssoc(),
        bootProvider: suspend () -> String = { BOOT }
    ) = UsbStorageController(
        backend = backend,
        store = FakeStore(items.toMutableList()),
        associations = associations,
        fileOps = object : FileOps {
            override suspend fun deleteFile(path: String): String = "Success"
        },
        maxDevices = { 2 },
        bootId = bootProvider,
        mtpSessionStore = sessionStore
    )

    // ---------- 1. 四态会话（M01/M02） ----------

    @Test
    fun missingSessionRecordIsCleanStateWithoutReadError() = runBlocking {
        val b = FakeBackend(halChargingBaseline())
        val c = controller(b, ScriptedSessionStore())

        c.refresh()

        val s = c.state.value
        assertTrue(s.snapshotOk)
        assertNotNull(s.snapshot)
        assertFalse("没有会话记录不得报读取错误", s.sessionReadError)
        assertFalse("没有会话记录不得留下待恢复会话", s.mtpSessionPending)
        assertFalse(s.recoveryRequired)
        assertNull("干净充电基线必须允许开启", s.startBlockReason)
        assertTrue("只读刷新不得触达任何设备写接口：${b.log}", b.log.isEmpty())
    }

    @Test
    fun staleBootSessionIsClearedOnRefreshWithZeroTopologyWrites() = runBlocking {
        val store = InMemoryMtpSessionStore().apply {
            write(StoredMtpSession("old-boot", "", mtpVidPid, SessionBaseKind.MTP.wire, "", false))
        }
        val b = FakeBackend(halSharing(backing = ""))
        val c = controller(b, store)

        c.refresh()

        assertNull("跨 boot 的旧记录必须在下次 refresh 被清理", store.read())
        assertFalse("清理过期记录不是读取错误", c.state.value.sessionReadError)
        assertFalse("过期记录不得留下待恢复会话", c.state.value.mtpSessionPending)
        assertTrue("物理快照照常可信", c.state.value.snapshotOk)
        assertTrue("清理过期记录必须是零拓扑写入：${b.log}", b.log.isEmpty())
        assertTrue(b.planRequests.isEmpty())
        assertTrue(b.stopRequests.isEmpty())

        // 旧 boot 的 mtp 意图不得再驱动 MTP 恢复：普通关闭落到 CHARGING 且不带任何恢复参数。
        b.turnOffHandler = { it.snap = halChargingBaseline(); "Success" }
        assertEquals("Success", c.stopSharing())
        val off = b.stopRequests.single()
        assertEquals("过期记录不得把关闭目标改成 MTP", UsbRestoreTarget.CHARGING, off.target)
        assertNull("过期记录不得驱动任何会话恢复参数", off.mtpRestore)
        assertFalse(off.recover)
    }

    @Test
    fun corruptSessionKeepsSnapshotBlocksStartAndExplicitRecoverButStillAllowsSafeEject() = runBlocking {
        val item = isoItem()
        val store = ScriptedSessionStore().apply { failRead = true }
        // 非共享的残留介质帧：快照可信、LUN0 有介质待安全弹出。
        val residual = halChargingBaseline().copy(
            managedLinkPresent = true,
            udcBound = false,
            udcState = "",
            luns = listOf(LunFact("0", item.path!!, true, true))
        )
        val b = FakeBackend(residual)
        val c = controller(b, store, items = listOf(item))

        c.refresh()

        val s = c.state.value
        assertTrue("读取异常绝不作废 USB 物理快照", s.snapshotOk)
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
            c.startSharing(listOf(item))
        )
        assertTrue("读取错误期间绝不得发起开启写入：${b.log}", b.planRequests.isEmpty())
        assertEquals(0, b.turnOnCount)

        assertEquals(
            "Error: Could not clear USB session record",
            c.recoverUsbMode()
        )
        assertTrue("读取错误期间绝不得盲用旧会话发恢复写入：${b.log}", b.stopRequests.isEmpty())
        assertTrue("读取错误期间绝不得触达任何写接口：${b.log}", b.log.isEmpty())

        // 安全弹出介质不受会话读取错误阻断，且只动 LUN、不改拓扑。
        assertEquals("Success", c.clearResidualMedia())
        assertEquals(1, b.ejectCount)
        assertEquals(listOf("eject:0"), b.log)
        assertTrue("弹出介质不得升级成关闭/恢复写入", b.stopRequests.isEmpty())
        assertFalse(c.state.value.busy)
    }

    @Test
    fun corruptSessionStillAllowsEjectingAnAssociatedImage() = runBlocking {
        val item = isoItem()
        val store = ScriptedSessionStore().apply { failRead = true }
        val snap = halChargingBaseline().copy(
            managedLinkPresent = true,
            luns = listOf(LunFact("0", item.path!!, true, true))
        )
        val assoc = FakeAssoc().apply {
            set = MountAssociationSet(
                bootId = BOOT,
                associations = listOf(
                    MountAssociation(
                        item.id, item.path!!, "g1", "mass_storage.0", "0",
                        listOf(item.path!!), true, true, BOOT
                    )
                )
            )
        }
        val b = FakeBackend(snap)
        val c = controller(b, store, items = listOf(item), associations = assoc)

        c.refresh()

        assertTrue(c.state.value.sessionReadError)
        assertEquals("已关联镜像仍必须能被安全弹出", "0", c.lunIdOf(item))
        assertEquals("Success:0", c.ejectSelected(item))
        assertEquals(1, b.ejectCount)
        assertTrue("弹出已关联镜像只动 LUN，不得改拓扑", b.stopRequests.isEmpty())
    }

    @Test
    fun sessionReadErrorClearsAutomaticallyOnceTheRecordIsReadableAgain() = runBlocking {
        val item = isoItem()
        val store = ScriptedSessionStore().apply { failRead = true }
        val b = FakeBackend(halChargingBaseline())
        b.turnOnHandler = { it.snap = halSharing(); "Success" }
        val c = controller(b, store, items = listOf(item))

        c.refresh()
        assertTrue(c.state.value.sessionReadError)
        assertTrue(c.state.value.mtpSessionPending)
        assertEquals("Error: Could not clear USB session record", c.startSharing(listOf(item)))
        assertEquals("读取错误期间零开启写入", 0, b.turnOnCount)

        store.failRead = false
        c.refresh()

        assertFalse("记录恢复可读后读取错误标记必须自动消除", c.state.value.sessionReadError)
        assertFalse(c.state.value.mtpSessionPending)
        assertTrue(c.state.value.snapshotOk)
        assertNull("读取恢复后必须重新允许开启", c.state.value.startBlockReason)

        assertEquals("Success", c.startSharing(listOf(item)))
        assertEquals(1, b.turnOnCount)
        assertEquals(UsbPlanKind.VENDOR_CHARGING, b.planRequests.single().plan)
        assertNull(b.planRequests.single().mtpBase)
        assertTrue(c.state.value.isSharing)
    }

    @Test
    fun explicitSessionResetClearsUnreadableRecordAndOnlyEjectsResidualMedia() = runBlocking {
        // F000 共享态残留介质（isSharing=true、usbModeConflict=true，普通弹出被拒）。
        var fileBroken = true
        val store = object : MtpSessionStore {
            override fun read(): StoredMtpSession? {
                if (fileBroken) throw IOException("corrupt session file")
                return null
            }
            override fun write(session: StoredMtpSession) { fileBroken = false }
            override fun clear() { fileBroken = false }
        }
        // 非共享且残留介质（F000 帧带残留介质：状态层 pureStorageSession=false 会把 usbModeConflict 判为 true）。
        val residualPure = pureSharing("/storage/emulated/0/a.iso")
        val b = FakeBackend(residualPure)
        val c = controller(b, store)

        c.refresh()
        assertTrue(c.state.value.sessionReadError)
        assertTrue("纯存储夹具确实处于物理共享帧", c.state.value.isSharing)
        assertTrue("确认前 F000 帧确实会因无会话证据触发 usbModeConflict 挡住普通弹出", c.state.value.usbModeConflict)
        assertEquals("Success", c.resetSessionRecordAndCleanMedia())

        assertNull("显式确认后损坏会话文件必须被清除", store.read())
        assertFalse("损坏文件必须已被删除", fileBroken)
        assertFalse(c.state.value.sessionReadError)
        assertFalse(c.state.value.mtpSessionPending)
        assertEquals("残留介质已被纯弹出清空", 1, b.ejectCount)
        assertTrue("自愈路径绝不发拓扑恢复或关闭请求", b.stopRequests.isEmpty())
        assertEquals("自愈路径绝不发开启请求", 0, b.turnOnCount)
        assertTrue("清理后剩余的无会话 F000 帧继续如实报模式冲突，绝不谎报已恢复充电",
            c.state.value.usbModeConflict)
        assertFalse(c.state.value.busy)
    }

    @Test
    fun explicitSessionResetWithoutMediaOnlyClearsRecordAndSendsZeroWrites() = runBlocking {
        var fileBroken = true
        val store = object : MtpSessionStore {
            override fun read(): StoredMtpSession? {
                if (fileBroken) throw IOException("corrupt session file")
                return null
            }
            override fun write(session: StoredMtpSession) { fileBroken = false }
            override fun clear() { fileBroken = false }
        }
        val b = FakeBackend(halChargingBaseline())
        val c = controller(b, store)

        c.refresh()
        assertTrue(c.state.value.sessionReadError)
        assertEquals("Success", c.resetSessionRecordAndCleanMedia())

        assertNull(store.read())
        assertFalse(c.state.value.sessionReadError)
        assertEquals(0, b.ejectCount)
        assertTrue(b.stopRequests.isEmpty())
        assertEquals(0, b.turnOnCount)
        assertEquals("无残留介质时仅清本地记录，零设备写", emptyList<String>(), b.log)
        assertNull(c.state.value.startBlockReason)
    }

    @Test
    fun sessionResetWhenRecordAlreadyRecoveredDoesNotBypassSharingGuardOnF000() = runBlocking {
        val store = ScriptedSessionStore().apply { failRead = true }
        val b = FakeBackend(pureSharing("/storage/emulated/0/a.iso"))
        val c = controller(b, store)
        c.refresh()
        assertTrue(c.state.value.sessionReadError)

        // 弹窗停留期间会话文件恢复为可读的同 boot f000_charge 会话：确认动作不得删它，也不得弹出正在共享的介质。
        store.failRead = false
        store.write(StoredMtpSession(BOOT, "", noAdbVidPid, SessionBaseKind.NO_ADB.wire, "none", true))
        assertEquals("Success", c.resetSessionRecordAndCleanMedia())
        assertTrue("恢复可读的记录必须完整保留", store.value != null)
        assertFalse(c.state.value.sessionReadError)
        assertEquals(0, b.ejectCount)
        assertTrue(b.stopRequests.isEmpty())
        assertTrue(c.state.value.isSharing)
    }

    @Test
    fun explicitSessionResetFailureOrBlankBootKeepsErrorStateAndMediaUntouched() = runBlocking {
        // 1) 清理抛异常：记录与 sessionReadError 保留、零关闭/开启写入（介质已先被安全弹出后才尝试清记录）。
        val failingStore = object : MtpSessionStore {
            override fun read(): StoredMtpSession? = throw IOException("corrupt bytes")
            override fun write(session: StoredMtpSession) = Unit
            override fun clear() { throw IOException("disk io error on delete") }
        }
        val mediaSnap = halChargingBaseline().copy(
            managedLinkPresent = true,
            udcBound = false,
            udcState = "",
            luns = listOf(LunFact("0", "/a.iso", true, true))
        )
        val b1 = FakeBackend(mediaSnap)
        val c1 = controller(b1, failingStore)
        c1.refresh()
        assertEquals("Error: Could not clear USB session record", c1.resetSessionRecordAndCleanMedia())
        assertTrue("清记录失败后必须保留 sessionReadError 供重试", c1.state.value.sessionReadError)
        assertEquals("必须先安全弹出介质后才尝试清记录", 1, b1.ejectCount)
        assertEquals("清记录失败仅保留本地记录错误态，绝不回写 USB 拓扑", 0, b1.stopRequests.size)
        assertEquals(0, b1.turnOnCount)

        // 2) bootId 为空：拒绝删除记录，保持 sessionReadError 与零设备写。
        var file2Broken = true
        val store2 = object : MtpSessionStore {
            override fun read(): StoredMtpSession? {
                if (file2Broken) throw IOException("corrupt session file")
                return null
            }
            override fun write(session: StoredMtpSession) { file2Broken = false }
            override fun clear() { file2Broken = false }
        }
        val b2 = FakeBackend(mediaSnap)
        val c2 = controller(b2, store2, bootProvider = { "" })
        c2.refresh()
        assertTrue(c2.state.value.sessionReadError)
        assertEquals("Error: Could not clear USB session record", c2.resetSessionRecordAndCleanMedia())
        assertTrue(c2.state.value.sessionReadError)
        assertTrue("bootId 未知时记录文件不得被删除", file2Broken)
        assertEquals(0, b2.ejectCount)
        assertTrue(b2.stopRequests.isEmpty())
    }

    @Test
    fun ejectFailureDuringSessionResetKeepsRecordAndErrorStateAndAllowsRetry() = runBlocking {
        var fileBroken = true
        val store = object : MtpSessionStore {
            override fun read(): StoredMtpSession? {
                if (fileBroken) throw IOException("corrupt session file")
                return null
            }
            override fun write(session: StoredMtpSession) { fileBroken = false }
            override fun clear() { fileBroken = false }
        }
        val b = FakeBackend(pureSharing("/storage/emulated/0/a.iso"))
        b.ejectFailure = "Error: Host locked this LUN (eject/unmount on the PC first, then retry)"
        val c = controller(b, store)
        c.refresh()
        assertTrue(c.state.value.sessionReadError)

        // 第一次：主机锁定导致弹出失败 -> 记录未删、sessionReadError 保持 true、零拓扑写、重置按钮条件仍满足。
        val first = c.resetSessionRecordAndCleanMedia()
        assertEquals("Error: Host locked this LUN (eject/unmount on the PC first, then retry)", first)
        assertTrue("弹出失败时记录文件不得被删除", fileBroken)
        assertTrue("弹出失败后 sessionReadError 必须仍为 true", c.state.value.sessionReadError)
        // 与 MainActivity 中「重置会话记录」按钮显示条件保持一致的布尔判据：失败后按钮仍可见。
        assertTrue(
            "失败后 UI 重置入口必须保持可见",
            c.state.value.sessionReadError &&
                (!c.state.value.isSharing ||
                    (c.state.value.snapshot?.let { it.halManaged && it.idProduct == "f000" } == true))
        )
        assertEquals(1, b.ejectCount)
        assertTrue("全程零拓扑关闭/恢复写入", b.stopRequests.isEmpty())
        assertEquals(0, b.turnOnCount)

        // 第二次：用户在电脑端解锁后重试同一入口 -> 弹出成功并清除记录。
        b.ejectFailure = null
        assertEquals("Success", c.resetSessionRecordAndCleanMedia())
        assertFalse(fileBroken)
        assertNull(store.read())
        assertFalse(c.state.value.sessionReadError)
        assertEquals(2, b.ejectCount)
        assertTrue(b.stopRequests.isEmpty())
        assertEquals(0, b.turnOnCount)
        assertFalse(c.state.value.busy)
    }

    @Test
    fun ejectSuccessButMediaStillPresentOnReadbackKeepsRecordAndBlocksClearUntilRetry() = runBlocking {
        var fileBroken = true
        val store = object : MtpSessionStore {
            override fun read(): StoredMtpSession? {
                if (fileBroken) throw IOException("corrupt session file")
                return null
            }
            override fun write(session: StoredMtpSession) { fileBroken = false }
            override fun clear() { fileBroken = false }
        }
        val b = FakeBackend(pureSharing("/storage/emulated/0/a.iso"))
        // 弹出脚本报告 Success，但内核回读 LUN0 介质仍未清空：回读才是最终依据。
        b.ignoreEjectMediaClear = true
        val c = controller(b, store)
        c.refresh()
        assertTrue(c.state.value.sessionReadError)

        val r = c.resetSessionRecordAndCleanMedia()
        assertTrue("回读仍有介质时必须返回错误，实际=$r", r.startsWith("Error:"))
        assertTrue("回读介质未空时损坏记录不得被删除", fileBroken)
        assertTrue("回读介质未空时 sessionReadError 必须保持 true", c.state.value.sessionReadError)
        assertTrue(c.state.value.anyLunHasMedia)
        assertEquals(1, b.ejectCount)
        assertTrue("回读未收敛时绝不重发 turnOff", b.stopRequests.isEmpty())
        assertEquals(0, b.turnOnCount)

        // 解除“假成功不弹介质”模拟后重试，第二次弹出成功回读为空后才清记录。
        b.ignoreEjectMediaClear = false
        assertEquals("Success", c.resetSessionRecordAndCleanMedia())
        assertFalse(fileBroken)
        assertFalse(c.state.value.sessionReadError)
        assertFalse(c.state.value.anyLunHasMedia)
        assertEquals(2, b.ejectCount)
        assertTrue(b.stopRequests.isEmpty())
        assertEquals(0, b.turnOnCount)
    }

    @Test
    fun sessionResetRejectsNormal9015SharingAndLeavesRecordIntact() = runBlocking {
        var fileBroken = true
        val store = object : MtpSessionStore {
            override fun read(): StoredMtpSession? {
                if (fileBroken) throw IOException("corrupt session file")
                return null
            }
            override fun write(session: StoredMtpSession) { fileBroken = false }
            override fun clear() { fileBroken = false }
        }
        val b = FakeBackend(halSharing("/storage/emulated/0/a.iso"))
        val c = controller(b, store)
        c.refresh()
        assertTrue(c.state.value.sessionReadError)
        assertTrue("9015 夹具处于普通共享态", c.state.value.isSharing)

        assertEquals("Error: USB sharing is already active with different media", c.resetSessionRecordAndCleanMedia())
        assertTrue("非 F000 普通共享态绝不能删除会话恢复记录", fileBroken)
        assertTrue(c.state.value.sessionReadError)
        assertEquals(0, b.ejectCount)
        assertTrue(b.stopRequests.isEmpty())
        assertEquals(0, b.turnOnCount)
    }

    @Test
    fun recordRecoveringReadableDuringEjectUsesRefreshedStateNotStaleErrorFlag() = runBlocking {
        var fileBroken = true
        val validSession = StoredMtpSession(BOOT, "", noAdbVidPid, SessionBaseKind.NO_ADB.wire, "none", true)
        val store = object : MtpSessionStore {
            override fun read(): StoredMtpSession? {
                if (fileBroken) throw IOException("corrupt session file")
                return validSession
            }
            override fun write(session: StoredMtpSession) { fileBroken = false }
            override fun clear() { fileBroken = false }
        }
        val b = FakeBackend(pureSharing("/storage/emulated/0/a.iso"))
        b.ejectFailure = "Error: Host locked this LUN (eject/unmount on the PC first, then retry)"
        b.onEject = { fileBroken = false } // 弹出尝试期间外部重写了合法记录（或文件恢复可读）
        val c = controller(b, store)
        c.refresh()
        assertTrue(c.state.value.sessionReadError)

        assertEquals("Error: Host locked this LUN (eject/unmount on the PC first, then retry)", c.resetSessionRecordAndCleanMedia())
        // 不得出现「sessionReadError=true 且 verifiedMtpSession 非空」的混合矛盾状态。
        assertFalse(c.state.value.sessionReadError)
        assertTrue("恢复可读的合法会话参数生效：pureStorageSession 恢复为 true", c.state.value.pureStorageSession)
        assertEquals(validSession, store.read())
        assertEquals(0, b.stopRequests.size)
    }

    // ---------- 2. VendorCharging 独立会话（M03） ----------

    @Test
    fun vendorChargingStartPersistsIntentBeforeTurnOnAndNeverPassesVendorChargingToShell() = runBlocking {
        val store = CountingSessionStore(InMemoryMtpSessionStore())
        val b = FakeBackend(halChargingBaseline())
        b.turnOnHandler = {
            // 先落盘、后写设备：后端被调用的这一刻磁盘上必须已经是 vendor_charging。
            val stored = requireNotNull(store.peek) { "开启前必须已落盘 vendor_charging 意图" }
            assertEquals("开启前必须已落盘 vendor_charging 意图", "vendor_charging", stored.baseKind)
            assertEquals("原持久偏好必须是 adb", "adb", stored.origPersistSys)
            assertFalse("原拓扑不是 F000 假 MTP 链接", stored.origMtpLink)
            assertTrue(stored.isVendorCharging)
            assertFalse(stored.usesNoAdbBaseline)
            it.snap = halSharing()
            "Success"
        }
        val c = controller(b, store)

        c.refresh()
        assertTrue("充电+ADB 基线应判定为 HAL 支持基线", c.state.value.isHalSupportedBaseline)
        assertNull(c.state.value.startBlockReason)

        assertEquals("Success", c.startSharing(listOf(isoItem())))

        val stored = requireNotNull(store.peek) { "VendorCharging 开启必须落盘 vendor_charging 会话" }
        assertEquals("vendor_charging", stored.baseKind)
        assertEquals("adb", stored.origPersistSys)
        assertEquals("", stored.origVendorConfig)
        assertFalse(stored.origMtpLink)
        assertEquals(halChargingVidPid, stored.expectedVidPid)
        assertTrue("vendor_charging 必须是厂商充电会话", stored.isVendorCharging)
        assertFalse("vendor_charging 不是 F000 纯存储会话", stored.usesNoAdbBaseline)
        assertEquals("vendor_charging 的恢复功能目标是充电", "CHARGING", stored.expectedFunction)
        assertEquals("VendorCharging 开启只写一次会话记录", 1, store.writes)

        val plan = b.planRequests.single()
        assertEquals(UsbPlanKind.VENDOR_CHARGING, plan.plan)
        assertNull("vendor_charging 绝不能作为 mtpBase 传给 Shell", plan.mtpBase)
        assertTrue(c.state.value.isSharing)
    }

    @Test
    fun vendorChargingCloseRestoresChargingTargetAndClearsSession() = runBlocking {
        val store = CountingSessionStore(InMemoryMtpSessionStore())
        val b = FakeBackend(halChargingBaseline())
        b.turnOnHandler = { it.snap = halSharing(); "Success" }
        b.turnOffHandler = { it.snap = halChargingBaseline(); "Success" }
        val c = controller(b, store)

        assertEquals("Success", c.startSharing(listOf(isoItem())))
        assertEquals("vendor_charging", store.peek?.baseKind)

        assertEquals("Success", c.stopSharing())

        val off = b.stopRequests.single()
        assertEquals("vendor_charging 关闭必须落回 CHARGING 目标", UsbRestoreTarget.CHARGING, off.target)
        assertNull("CHARGING 目标不得携带任何会话恢复参数", off.mtpRestore)
        assertFalse("普通关闭不得标记 recover", off.recover)
        assertNull("恢复到干净充电基线后磁盘会话必须被清除", store.peek)
        assertEquals("会话只清除一次", 1, store.clears)
        assertEquals("关闭过程不得再写会话记录", 1, store.writes)
        assertFalse("会话不再 pending", c.state.value.mtpSessionPending)
        assertFalse("充电基线恢复后不得要求恢复", c.state.value.recoveryRequired)
        assertTrue("关闭后回到充电+ADB 基线", c.state.value.isHalSupportedBaseline)
        assertTrue(c.state.value.snapshotOk)
    }

    @Test
    fun vendorChargingIntentWriteFailureBlocksAllDeviceWrites() = runBlocking {
        val failing = object : MtpSessionStore {
            override fun read(): StoredMtpSession? = null
            override fun write(session: StoredMtpSession) {
                throw IOException("session write failed")
            }

            override fun clear() = Unit
        }
        val b = FakeBackend(halChargingBaseline())
        b.turnOnHandler = { it.snap = halSharing(); "Success" }
        val c = controller(b, failing)

        c.refresh()
        assertNull("写入失败前基线本身必须允许开启", c.state.value.startBlockReason)

        val r = c.startSharing(listOf(isoItem()))

        assertTrue("会话意图未落盘必须拒绝开启，实际=$r", r.startsWith("Error"))
        assertEquals("意图落盘失败不得发起开启写入", 0, b.turnOnCount)
        assertTrue("不得调用任何设备写接口：${b.log}", b.log.isEmpty())
        assertTrue(b.planRequests.isEmpty())
        assertFalse("写入失败后快照必须显式失效", c.state.value.snapshotOk)
    }

    @Test
    fun vendorChargingSessionSurvivesRestartAndStillRestoresCharging() = runBlocking {
        val store = InMemoryMtpSessionStore()
        val b = FakeBackend(halChargingBaseline())
        b.turnOnHandler = { it.snap = halSharing(); "Success" }
        val first = controller(b, store)
        assertEquals("Success", first.startSharing(listOf(isoItem())))
        assertEquals("vendor_charging", store.read()?.baseKind)

        // 模拟进程被杀：新 Controller 复用同一份磁盘会话，设备仍停在 MS+ADB 共享态。
        val restarted = controller(b, store)
        restarted.refresh()
        assertEquals("共享中会话必须保留", "vendor_charging", store.read()?.baseKind)
        assertFalse("共享中不得把会话算成待恢复", restarted.state.value.mtpSessionPending)
        assertFalse(restarted.state.value.sessionReadError)

        b.turnOffHandler = { it.snap = halChargingBaseline(); "Success" }
        assertEquals("Success", restarted.stopSharing())

        val off = b.stopRequests.single()
        assertEquals("重启后目标仍固定为 CHARGING", UsbRestoreTarget.CHARGING, off.target)
        assertNull("重启后的关闭请求不得携带 MTP 恢复参数", off.mtpRestore)
        assertFalse(off.recover)
        assertNull("恢复到充电基线后磁盘会话被清除", store.read())
        assertFalse(restarted.state.value.mtpSessionPending)
        assertFalse(restarted.state.value.recoveryRequired)
    }

    @Test
    fun vendorChargingRestartFromStuckStateRecoversToChargingNeverMtp() = runBlocking {
        // 设备停在「受管链接还在、UDC 未绑定、无介质」的未恢复态：重启后必须保留恢复入口。
        val stuck = halChargingBaseline().copy(managedLinkPresent = true, udcBound = false, udcState = "")
        val store = InMemoryMtpSessionStore().apply {
            write(
                StoredMtpSession(
                    BOOT, "", halChargingVidPid,
                    SessionBaseKind.VENDOR_CHARGING.wire, "adb", false
                )
            )
        }
        val b = FakeBackend(stuck)
        val c = controller(b, store)

        c.refresh()
        assertTrue("未恢复态必须暴露恢复入口", c.state.value.recoveryRequired)
        assertTrue("会话必须仍被认作待恢复", c.state.value.mtpSessionPending)
        assertFalse(c.state.value.sessionReadError)
        assertNotNull(store.read())

        b.turnOffHandler = { it.snap = halChargingBaseline(); "Success" }
        assertEquals("Success", c.recoverUsbMode())

        val off = b.stopRequests.single()
        assertEquals("vendor_charging 的显式恢复目标仍是 CHARGING", UsbRestoreTarget.CHARGING, off.target)
        assertTrue("显式恢复必须标记 recover", off.recover)
        assertNull("vendor_charging 恢复绝不携带 MTP/F000 参数", off.mtpRestore)
        assertNull("恢复到充电基线后会话被清除", store.read())
        assertFalse(c.state.value.mtpSessionPending)
        assertFalse(c.state.value.recoveryRequired)
    }

    @Test
    fun vendorChargingRestoreStaysChargingEvenWhenSystemSwitchesToTemporaryMtp() = runBlocking {
        // 用户随后在系统里切到临时 MTP（同 boot、ff48 物理形态），或共享帧的厂商组合不同：
        // vendor_charging 的恢复目标仍是充电，绝不从当前 PID 反推成「恢复 MTP」。
        val frames = listOf(
            "系统临时 MTP + ADB" to mtpBaseline(),
            "9015 共享帧但厂商组合不同" to halSharing(backing = "").copy(vendorUsbConfig = "adb")
        )
        for ((name, frame) in frames) {
            val store = InMemoryMtpSessionStore().apply {
                write(
                    StoredMtpSession(
                        BOOT, "", halChargingVidPid,
                        SessionBaseKind.VENDOR_CHARGING.wire, "adb", false
                    )
                )
            }
            val b = FakeBackend(frame)
            b.turnOffHandler = { it.snap = halChargingBaseline(); "Success" }
            val c = controller(b, store)

            assertEquals("$name：vendor_charging 会话必须被保留到恢复完成", "Success", c.stopSharing())

            val off = b.stopRequests.single()
            assertEquals("$name：目标必须是 CHARGING", UsbRestoreTarget.CHARGING, off.target)
            assertNull("$name：不得携带任何 MTP/F000 恢复参数", off.mtpRestore)
            assertFalse("$name：普通关闭不得标记 recover", off.recover)
            assertNull("$name：恢复完成后会话被清除", store.read())
            assertFalse("$name：恢复后不得再要求恢复", c.state.value.recoveryRequired)
        }
    }

    @Test
    fun same9015SharingSnapshotRestoresMtpForMtpSessionAndChargingForVendorSession() = runBlocking {
        // 同一份物理共享帧（0x05c6:0x9015 + mass_storage + ADB），只有磁盘会话类型不同：
        // mtp 会话必须恢复到 MTP 原基线；vendor_charging 会话必须恢复到充电基线，参数不得串。
        val shared = halSharing(backing = "")

        val mtpStore = InMemoryMtpSessionStore().apply {
            write(StoredMtpSession(BOOT, "", mtpVidPid, SessionBaseKind.MTP.wire, "", false))
        }
        val mtpBackend = FakeBackend(shared)
        mtpBackend.turnOffHandler = { it.snap = mtpBaseline(); "Success" }
        assertEquals("Success", controller(mtpBackend, mtpStore).stopSharing())
        val mtpOff = mtpBackend.stopRequests.single()
        assertEquals("mtp 会话必须恢复 MTP 目标", UsbRestoreTarget.MTP, mtpOff.target)
        val mtpSpec = requireNotNull(mtpOff.mtpRestore) { "mtp 会话关闭必须携带 mtpRestore" }
        assertEquals("mtp", mtpSpec.baseKind)
        assertEquals(mtpVidPid, mtpSpec.expectedVidPid)
        assertNull("mtp 会话恢复完成后记录被清除", mtpStore.read())

        val vendorStore = InMemoryMtpSessionStore().apply {
            write(
                StoredMtpSession(
                    BOOT, "", halChargingVidPid,
                    SessionBaseKind.VENDOR_CHARGING.wire, "adb", false
                )
            )
        }
        val vendorBackend = FakeBackend(shared)
        vendorBackend.turnOffHandler = { it.snap = halChargingBaseline(); "Success" }
        assertEquals("Success", controller(vendorBackend, vendorStore).stopSharing())
        val vendorOff = vendorBackend.stopRequests.single()
        assertEquals("vendor_charging 会话必须恢复充电目标", UsbRestoreTarget.CHARGING, vendorOff.target)
        assertNull("vendor_charging 会话绝不携带 mtpRestore", vendorOff.mtpRestore)
        assertNull(vendorStore.read())
    }

    // ---------- 3. f000_mtp 改选仅充电（X06）与默认行为回归 ----------

    @Test
    fun f000MtpDefaultStopStillRestoresOriginalMtpTarget() = runBlocking {
        val store = InMemoryMtpSessionStore().apply {
            write(StoredMtpSession(BOOT, "", noAdbVidPid, SessionBaseKind.MTP_NO_ADB.wire, "none", true))
        }
        val b = FakeBackend(pureSharing())
        b.turnOffHandler = { it.snap = noAdbBaseline("MTP"); "Success" }
        val c = controller(b, store)

        assertEquals("Success", c.stopSharing())

        val off = b.stopRequests.single()
        assertEquals(UsbRestoreTarget.NO_ADB, off.target)
        assertFalse(off.recover)
        val spec = requireNotNull(off.mtpRestore) { "默认关闭必须携带原 f000_mtp 恢复参数" }
        assertEquals("不带参的 stopSharing 必须仍恢复原 MTP 目标", "f000_mtp", spec.baseKind)
        assertEquals("none", spec.origPersistSys)
        assertTrue(spec.origMtpLink)
        assertNull("恢复到原真 MTP 基线后记录被清除", store.read())
        assertEquals(1, b.ejectCount)
    }

    @Test
    fun chargeOnlyNeverRewritesNonF000MtpSession() = runBlocking {
        val store = CountingSessionStore(
            InMemoryMtpSessionStore().apply {
                write(StoredMtpSession(BOOT, "", mtpVidPid, SessionBaseKind.MTP.wire, "", false))
            }
        )
        val b = FakeBackend(halSharing(backing = ""))
        b.turnOffHandler = { it.snap = mtpBaseline(); "Success" }
        val c = controller(b, store)

        assertEquals("Success", c.stopSharing(chargeOnly = true))

        val off = b.stopRequests.single()
        assertEquals("chargeOnly 不得把 mtp 会话改造成纯存储目标", UsbRestoreTarget.MTP, off.target)
        val spec = requireNotNull(off.mtpRestore)
        assertEquals("mtp", spec.baseKind)
        assertEquals(mtpVidPid, spec.expectedVidPid)
        assertEquals("非 f000_mtp 会话不得被改写", 0, store.writes)
        assertEquals(1, store.clears)
        assertNull(store.read())
    }

    @Test
    fun f000MtpChargeOnlyRewritesSessionBeforeEjectAndTurnsOffToChargeTarget() = runBlocking {
        val store = CountingSessionStore(
            InMemoryMtpSessionStore().apply {
                write(StoredMtpSession(BOOT, "", noAdbVidPid, SessionBaseKind.MTP_NO_ADB.wire, "none", true))
            }
        )
        val b = FakeBackend(pureSharing())
        var baseKindAtEject: String? = null
        var baseKindAtTurnOff: String? = null
        b.onEject = { baseKindAtEject = store.peek?.baseKind }
        b.onTurnOff = { baseKindAtTurnOff = store.peek?.baseKind }
        b.turnOffHandler = { it.snap = noAdbBaseline("CHARGING"); "Success" }
        val c = controller(b, store)

        assertEquals("Success", c.stopSharing(chargeOnly = true))

        assertEquals("弹出介质之前磁盘会话必须已是 f000_charge", "f000_charge", baseKindAtEject)
        assertEquals("关闭脚本运行时会话必须仍是 f000_charge", "f000_charge", baseKindAtTurnOff)
        assertEquals("改写恰好一次", 1, store.writes)

        val off = b.stopRequests.single()
        assertEquals(UsbRestoreTarget.NO_ADB, off.target)
        assertFalse(off.recover)
        val spec = requireNotNull(off.mtpRestore) { "NO_ADB 目标必须携带改写后的会话参数" }
        assertEquals("关闭脚本只会恢复充电，绝不请求恢复 MTP", "f000_charge", spec.baseKind)
        assertEquals(noAdbVidPid, spec.expectedVidPid)
        assertEquals("none", spec.origPersistSys)
        assertTrue(spec.origMtpLink)

        assertEquals(1, b.ejectCount)
        assertNull("恢复到无 ADB 充电基线后记录被清除", store.read())
        assertEquals(1, store.clears)
        assertFalse(c.state.value.mtpSessionPending)
        assertFalse(c.state.value.recoveryRequired)
    }

    @Test
    fun f000MtpChargeOnlyRewriteFailureWritesNothingToDevice() = runBlocking {
        val inner = InMemoryMtpSessionStore().apply {
            write(StoredMtpSession(BOOT, "", noAdbVidPid, SessionBaseKind.MTP_NO_ADB.wire, "none", true))
        }
        val failing = object : MtpSessionStore by inner {
            override fun write(session: StoredMtpSession) {
                if (inner.read()?.baseKind == SessionBaseKind.MTP_NO_ADB.wire &&
                    session.baseKind == SessionBaseKind.NO_ADB.wire
                ) {
                    throw IOException("chargeOnly rewrite failed")
                }
                inner.write(session)
            }
        }
        val b = FakeBackend(pureSharing())
        b.turnOffHandler = { it.snap = noAdbBaseline("CHARGING"); "Success" }
        val c = controller(b, failing)

        assertEquals("Error: Could not verify USB state", c.stopSharing(chargeOnly = true))

        assertEquals("改写失败绝不得弹出任何 LUN", 0, b.ejectCount)
        assertTrue("改写失败绝不得派发任何关闭写入：${b.log}", b.stopRequests.isEmpty())
        assertTrue("改写失败不得触达任何设备写接口：${b.log}", b.log.isEmpty())
        assertEquals("原 f000_mtp 会话必须原样保留", "f000_mtp", inner.read()?.baseKind)
        assertFalse("改写失败后快照必须显式失效", c.state.value.snapshotOk)
        assertFalse(c.state.value.busy)
    }

    @Test
    fun f000MtpChargeOnlyRewriteSurvivesRestartWithoutReplayingMtp() = runBlocking {
        val store = InMemoryMtpSessionStore().apply {
            write(StoredMtpSession(BOOT, "", noAdbVidPid, SessionBaseKind.MTP_NO_ADB.wire, "none", true))
        }
        val b = FakeBackend(pureSharing())
        // 关闭脚本没有把设备带回 MTP 原基线：改写后的 f000_charge 记录必须留下。
        b.turnOffHandler = { "Error: USB mode did not restore cleanly" }
        val first = controller(b, store)

        assertTrue(first.stopSharing(chargeOnly = true).startsWith("Error"))
        assertEquals("改写后的会话必须落盘为 f000_charge", "f000_charge", store.read()?.baseKind)
        assertEquals(1, b.ejectCount)

        // 模拟进程重启：新 Controller 只按充电目标处理，绝不回到 f000_mtp。
        val restarted = controller(b, store)
        b.turnOffHandler = { it.snap = noAdbBaseline("CHARGING"); "Success" }
        assertEquals("Success", restarted.stopSharing())

        assertEquals("两次关闭各派发一次写入", 2, b.stopRequests.size)
        val off = b.stopRequests.last()
        assertEquals(UsbRestoreTarget.NO_ADB, off.target)
        assertEquals("重启后只能恢复充电，绝不重放 MTP 授权", "f000_charge", off.mtpRestore?.baseKind)
        assertEquals(
            "首次（改写后）关闭请求同样不得携带 f000_mtp",
            "f000_charge",
            b.stopRequests.first().mtpRestore?.baseKind
        )
        assertNull(store.read())
        assertFalse(restarted.state.value.mtpSessionPending)
        assertFalse(restarted.state.value.recoveryRequired)
    }

    private companion object {
        const val BOOT = "boot-1"
    }
}
