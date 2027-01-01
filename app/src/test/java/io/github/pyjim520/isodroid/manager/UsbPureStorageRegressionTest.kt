package io.github.pyjim520.isodroid.manager

import io.github.pyjim520.isodroid.models.DiskItem
import io.github.pyjim520.isodroid.models.LunFact
import io.github.pyjim520.isodroid.models.MountAssociation
import io.github.pyjim520.isodroid.models.MountAssociationSet
import io.github.pyjim520.isodroid.models.UnlockedUsbMode
import io.github.pyjim520.isodroid.models.UsbGadgetSnapshot
import kotlinx.coroutines.CancellationException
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
 * B4b 阶段专项：PureStorage（F000，`0x05c6:0xf000` 单只读 ISO）离线 X 组边界回归。
 *
 * 只跑控制器边界（Fake 后端 / 内存会话存储，不构造 RootManager 或任何 Android 依赖），
 * 重点是现有 [UsbStorageMtpControllerTest] / [UsbSessionLifecycleTest] / [UsbStrategyBaselineTest]
 * 还没有独立钉死的组合：
 *
 * - **X04**：`pure_storage.sh` 回 `Success` 而回读拓扑不合法（多 ADB/MTP 链接、非 F000 PID、
 *   Framework 未回到 CHARGING、未 applied、开了调试、LUN 变可写盘/非光盘、多出第二个槽位）
 *   绝不判成功，`Success:waiting-host` 也要先过同一份拓扑核验；
 * - **X05**：关闭顺序必须是「先安全弹出介质 → 再交还 HAL」，会话记录只在核实回到原基线后才清；
 * - **X06**：`f000_mtp` 改选仅充电时，**弹出失败**（Host locked）之后重启仍只按 `f000_charge`
 *   恢复，绝不重放 MTP 授权；
 * - **X07**：旧 boot 的 `f000_mtp` 记录在 refresh 被丢弃且零设备写入；boot ID 读不出时
 *   新开启 / 显式恢复 / 普通关闭全被拒且零设备写入；
 * - **X09**：Host locked 时绝不 `turnOff`/强制弹出（正常关闭与改选仅充电一致）、
 *   已发布会话拒绝任何挂载（含未知槽位）、可写盘/多槽位/外来 PID 一律判模式冲突且不写拓扑、
 *   槽位被外部替换后旧关联被丢弃且条目占用按「无法确认」暴露；
 * - **X11**：`turnOnGadget` / `ejectItem` 抛出的 `CancellationException` 原样向上传播，
 *   `busy` 在 `finally` 复位，已写过设备则快照失效，且不自动补发 `turnOff` / 强制弹出；
 * - **X02**：纯存储帧的只读刷新不触达任何设备写接口，也不触发静默属性探测。
 *
 * 所有原因码字符串都是现行 UI/脚本契约原文（见 `UsbStrategyResolver.ReasonCodes`、
 * `UsbStorageController`），刻意写成字面量而不是引用常量，避免两边一起改后失去保护。
 */
@OptIn(InternalSerializationApi::class)
class UsbPureStorageRegressionTest {

    // ---------- fakes（本类私有，不复用其它测试文件的 private 类） ----------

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
        var set = MountAssociationSet(bootId = BOOT, associations = emptyList())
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

    /**
     * 记录每一次后端调用与不可变请求对象；可注入「脚本撒谎后回读不合法」「Host locked」
     * 「弹出阶段被取消」三种故障，并允许在 turnOff 调用点观察磁盘会话状态。
     */
    private class FakeBackend(var snap: UsbGadgetSnapshot) : UsbBackend {
        val log = mutableListOf<String>()
        val planRequests = mutableListOf<UsbPlanRequest>()
        val stopRequests = mutableListOf<UsbStopRequest>()
        var turnOnHandler: ((FakeBackend) -> String)? = null
        var turnOffHandler: ((FakeBackend) -> String)? = null
        var onTurnOff: ((UsbStopRequest) -> Unit)? = null
        var turnOnThrows: Throwable? = null
        var ejectThrows: Throwable? = null
        var ejectFails = false
        var turnOnCount = 0
        var turnOffCount = 0
        var mountCalls = 0
        var ejectCalls = 0
        var forceEjectCalls = 0
        var silentProbeCalls = 0
        var silentProp = true

        override suspend fun readSnapshot(timeoutMs: Long?): Result<UsbGadgetSnapshot> = Result.success(snap)

        override suspend fun turnOnGadget(request: UsbPlanRequest): String {
            turnOnCount++
            planRequests += request
            log += "turnOn"
            turnOnThrows?.let { throw it }
            return turnOnHandler?.invoke(this) ?: "Success"
        }

        override suspend fun turnOffGadget(request: UsbStopRequest): String {
            turnOffCount++
            stopRequests += request
            onTurnOff?.invoke(request)
            log += if (request.recover) "recoverOff" else "turnOff"
            return turnOffHandler?.invoke(this) ?: "Success"
        }

        override suspend fun supportsSilentProp(): Boolean {
            silentProbeCalls++
            return silentProp
        }

        override suspend fun mountItem(item: DiskItem, timeoutMs: Long?): String {
            mountCalls++
            log += "mount"
            return "Success:0"
        }

        override suspend fun ejectItem(lunId: String, timeoutMs: Long?): String {
            ejectCalls++
            log += "eject:$lunId"
            ejectThrows?.let { throw it }
            if (ejectFails) return HOST_LOCKED
            snap = snap.copy(luns = snap.luns.map { if (it.lunId == lunId) it.copy(backingPath = "") else it })
            return "Success:$lunId"
        }

        override suspend fun forceEjectItem(lunId: String, timeoutMs: Long?): String {
            forceEjectCalls++
            log += "forceEject:$lunId"
            return "Success:$lunId"
        }
    }

    // ---------- 快照构造 ----------

    /** 无 ADB FF40 物理形态的基线帧；`fwFunctions` 取 CHARGING 或 MTP 时分属逻辑充电与逻辑真 MTP。 */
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
        vidPid = NO_ADB_VID_PID,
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

    /** 已发布的纯存储共享帧：受管 MS 链接 + F000 + 单个只读光驱 + Framework 处于 CHARGING。 */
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
        vidPid = PURE_VID_PID,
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

    private fun isoItem(
        path: String = "/a.iso",
        mode: String = "ISO",
        cdrom: Boolean = true,
        readOnly: Boolean? = null
    ) = DiskItem(
        id = UUID.randomUUID(), mode = mode, path = path, name = "a.iso",
        readOnly = readOnly, cdrom = cdrom, isSelected = true, isHidden = false
    )

    private fun chargeSession() = StoredMtpSession(
        BOOT, "", NO_ADB_VID_PID, SessionBaseKind.NO_ADB.wire, "none", true
    )

    private fun mtpNoAdbSession() = StoredMtpSession(
        BOOT, "", NO_ADB_VID_PID, SessionBaseKind.MTP_NO_ADB.wire, "none", true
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

    // ---------- X04 / X11：脚本 Success 但回读不是合法纯存储 ----------

    @Test
    fun x04_pureStorageStartNeverReportsSuccessUnlessReadbackIsOneReadOnlyOpticalIso() = runBlocking {
        // 共享显示只能建立在「恰好一个只读光驱槽 + F000 + 无 ADB/MTP + Framework 已 applied 到 CHARGING」上。
        val badFrames = listOf(
            Triple(
                "回读多了 ADB 链接",
                pureSharing().copy(adbLinkPresent = true),
                NOT_CONFIRMED_SHARING
            ),
            Triple(
                "回读 VID/PID 不是 0x05c6:0xf000",
                pureSharing().copy(vidPid = "0x05c6:0x9015"),
                NOT_CONFIRMED_SHARING
            ),
            Triple(
                "回读 Framework 仍停在 MTP",
                pureSharing().copy(fwCurrentFunctions = "MTP"),
                NOT_CONFIRMED_SHARING
            ),
            Triple(
                "回读 Framework 未 applied",
                pureSharing().copy(fwCurrentApplied = false),
                NOT_CONFIRMED_SHARING
            ),
            Triple(
                "回读发现 USB 调试被打开",
                pureSharing().copy(fwAdbEnabled = true),
                NOT_CONFIRMED_SHARING
            ),
            Triple(
                "LUN0 变成可写盘（ro=0）",
                pureSharing().copy(luns = listOf(LunFact("0", "/a.iso", false, true))),
                UNCONFIRMED_IMAGES
            ),
            Triple(
                "LUN0 不再声明为光盘（cdrom=0）",
                pureSharing().copy(luns = listOf(LunFact("0", "/a.iso", true, false))),
                UNCONFIRMED_IMAGES
            ),
            Triple(
                "回读出现第二个槽位",
                pureSharing().copy(
                    luns = listOf(LunFact("0", "/a.iso", true, true), LunFact("1", "", true, true))
                ),
                NOT_CONFIRMED_SHARING
            )
        )
        for ((name, frame, expected) in badFrames) {
            // 「Success」与「Success:waiting-host」都必须先过同一份拓扑核验：
            // 等待电脑不是把不合法拓扑当成功的理由。
            for (scriptResult in listOf("Success", "Success:waiting-host")) {
                val label = "$name（脚本回 $scriptResult）"
                val store = InMemoryMtpSessionStore()
                val b = FakeBackend(noAdbBaseline("CHARGING"))
                b.turnOnHandler = { it.snap = frame; scriptResult }
                val c = controller(b, store)

                val result = c.startSharing(listOf(isoItem()))

                assertEquals("$label：回读不合法绝不判成功", expected, result)
                assertEquals("$label：只允许一次开启写入", 1, b.turnOnCount)
                assertTrue("$label：不得自动追加关闭/恢复写入：${b.log}", b.stopRequests.isEmpty())
                assertTrue("$label：不得弹出任何槽位：${b.log}", b.log.none { it.startsWith("eject:") })
                assertEquals("$label：不得挂载任何镜像：${b.log}", 0, b.mountCalls)
                assertFalse("$label：busy 必须复位", c.state.value.busy)
                assertEquals("$label：lastError 必须与返回一致", expected, c.state.value.lastError)
                assertEquals(
                    "$label：f000_charge 意图必须保留供恢复，绝不丢弃",
                    "f000_charge",
                    store.read()?.baseKind
                )
            }
        }
    }

    // ---------- X05：关闭顺序「先弹空、后交还 HAL、核实后才清记录」 ----------

    @Test
    fun x05_pureStorageCloseEjectsBeforeHandingBackHalAndClearsSessionOnlyAfterVerifiedRestore() = runBlocking {
        val store = InMemoryMtpSessionStore().apply { write(chargeSession()) }
        val b = FakeBackend(pureSharing())
        var sessionAtTurnOff: String? = null
        b.onTurnOff = { sessionAtTurnOff = store.read()?.baseKind }
        b.turnOffHandler = { it.snap = noAdbBaseline("CHARGING"); "Success" }
        val c = controller(b, store)

        assertEquals("Success", c.stopSharing())

        assertEquals("必须先安全弹出介质、再交还 HAL：${b.log}", listOf("eject:0", "turnOff"), b.log)
        assertEquals("交还 HAL 时会话记录必须还在（核验前不清）", "f000_charge", sessionAtTurnOff)
        val off = b.stopRequests.single()
        assertEquals(UsbRestoreTarget.NO_ADB, off.target)
        assertEquals("f000_charge", off.mtpRestore?.baseKind)
        assertFalse("普通关闭不是显式恢复", off.recover)
        assertEquals("主机锁定不得自动强制弹出", 0, b.forceEjectCalls)
        assertNull("只有核实回到原无 ADB 基线后才清除会话", store.read())
        assertTrue("回到无 ADB 充电基线", c.state.value.isHalNoAdbBaseline)
        assertFalse(c.state.value.recoveryRequired)
        assertFalse(c.state.value.mtpSessionPending)
        assertFalse("纯存储会话标记必须随记录一起消失", c.state.value.pureStorageSession)
    }

    // ---------- X06：弹出失败（Host locked）后重启不重放 MTP 授权 ----------

    @Test
    fun x06_chargeOnlyEjectFailureKeepsChargedIntentAndRestartNeverReplaysMtp() = runBlocking {
        val store = InMemoryMtpSessionStore().apply { write(mtpNoAdbSession()) }
        val b = FakeBackend(pureSharing()).apply { ejectFails = true }
        val first = controller(b, store)

        val firstResult = first.stopSharing(chargeOnly = true)

        assertEquals("Host locked 原样返回", HOST_LOCKED, firstResult)
        assertEquals(
            "介质弹出之前磁盘意图必须已改写为 f000_charge（先落盘后弹出）",
            "f000_charge",
            store.read()?.baseKind
        )
        assertEquals("介质没弹干净绝不关闭 gadget", 0, b.turnOffCount)
        assertEquals("不得自动强制弹出", 0, b.forceEjectCalls)
        assertEquals(listOf("eject:0"), b.log)
        assertEquals(
            "Host locked 后介质仍在 LUN 上",
            listOf(LunFact("0", "/a.iso", true, true)),
            first.state.value.snapshot?.luns
        )
        assertFalse("失败后 busy 必须复位", first.state.value.busy)

        // 模拟进程重启：同一个会话存储、新的 Controller，这次弹出成功。
        b.ejectFails = false
        b.turnOffHandler = { it.snap = noAdbBaseline("CHARGING"); "Success" }
        val restarted = controller(b, store)
        restarted.refresh()
        assertTrue("重启后按磁盘记录仍判定为纯存储会话", restarted.state.value.pureStorageSession)
        assertEquals("f000_charge", store.read()?.baseKind)

        // 无参 stopSharing：refresh 会把磁盘上的 f000_charge 读成 verifiedMtpSession 并固定为本次恢复目标。
        assertEquals("Success", restarted.stopSharing())

        assertEquals("两次关闭只有重启后这一次真正派发了关闭写入", 1, b.stopRequests.size)
        val off = b.stopRequests.single()
        assertEquals(UsbRestoreTarget.NO_ADB, off.target)
        assertEquals("重启后只恢复充电，绝不重放 MTP 授权", "f000_charge", off.mtpRestore?.baseKind)
        assertTrue(
            "任何一次关闭请求都不得携带 f000_mtp：${b.stopRequests.map { it.mtpRestore?.baseKind }}",
            b.stopRequests.none { it.mtpRestore?.baseKind == SessionBaseKind.MTP_NO_ADB.wire }
        )
        assertNull("核实回到充电基线后记录才清除", store.read())
    }

    // ---------- X11：取消传播不吞 CancellationException，不盲补拓扑 ----------

    @Test
    fun x11_cancellationFromTurnOnPropagatesAndNeverAutoRecovers() = runBlocking {
        val store = InMemoryMtpSessionStore()
        val b = FakeBackend(noAdbBaseline("CHARGING")).apply {
            turnOnThrows = CancellationException("cancelled by user")
        }
        val c = controller(b, store)

        val thrown = try {
            c.startSharing(listOf(isoItem()))
            null
        } catch (e: CancellationException) {
            e
        }

        assertNotNull("开启阶段的取消必须原样向上传播，绝不被 catch(Throwable) 吞掉", thrown)
        assertEquals("cancelled by user", thrown!!.message)
        assertEquals("只派发过那一次开启写入：${b.log}", listOf("turnOn"), b.log)
        assertTrue("取消后不得自动发起 recoverOff/turnOff", b.stopRequests.isEmpty())
        assertFalse("finally 必须把 busy 复位", c.state.value.busy)
        assertFalse("已写过设备后快照必须显式失效", c.state.value.snapshotOk)
        assertEquals(
            "取消不清除已落盘的意图，交由下一次核验按事实处理",
            "f000_charge",
            store.read()?.baseKind
        )
    }

    @Test
    fun x11_cancellationFromEjectPropagatesWithoutTurningOffGadget() = runBlocking {
        val store = InMemoryMtpSessionStore().apply { write(chargeSession()) }
        val b = FakeBackend(pureSharing()).apply {
            ejectThrows = CancellationException("cancelled by user")
        }
        val c = controller(b, store)

        val thrown = try {
            c.stopSharing()
            null
        } catch (e: CancellationException) {
            e
        }

        assertNotNull("弹出阶段的取消必须原样向上传播", thrown)
        assertEquals("cancelled by user", thrown!!.message)
        assertEquals("取消发生在弹出，不得继续到关闭：${b.log}", listOf("eject:0"), b.log)
        assertTrue("取消后不得补发 turnOff/recoverOff", b.stopRequests.isEmpty())
        assertEquals("不得自动强制弹出", 0, b.forceEjectCalls)
        assertFalse("finally 必须把 busy 复位", c.state.value.busy)
        assertFalse("已写过设备后快照必须显式失效", c.state.value.snapshotOk)
        assertEquals("取消不得丢弃恢复意图", "f000_charge", store.read()?.baseKind)
    }

    // ---------- X09：主机锁定不强弹、不谎报关闭 ----------

    @Test
    fun x09_hostLockedLunBlocksCloseWithoutTurningOffGadgetOrForceEjecting() = runBlocking {
        // f000_mtp 改选仅充电（chargeOnly=true）后同样走这条拒绝路径，其改写与重启语义由 X06 用例覆盖。
        for (chargeOnly in listOf(false, true)) {
            val store = InMemoryMtpSessionStore().apply { write(chargeSession()) }
            val b = FakeBackend(pureSharing()).apply { ejectFails = true }
            val c = controller(b, store)

            val result = c.stopSharing(chargeOnly = chargeOnly)

            assertEquals("chargeOnly=$chargeOnly：Host locked 原样返回", HOST_LOCKED, result)
            assertEquals("chargeOnly=$chargeOnly：介质未弹出绝不关闭 gadget", 0, b.turnOffCount)
            assertEquals("chargeOnly=$chargeOnly：不得自动强制弹出", 0, b.forceEjectCalls)
            assertEquals("chargeOnly=$chargeOnly：只尝试过一次弹出", listOf("eject:0"), b.log)
            assertEquals("chargeOnly=$chargeOnly：会话意图保留", "f000_charge", store.read()?.baseKind)
            assertEquals(
                "chargeOnly=$chargeOnly：介质仍在 LUN 上",
                listOf(LunFact("0", "/a.iso", true, true)),
                c.state.value.snapshot?.luns
            )
            assertEquals("chargeOnly=$chargeOnly：lastError 必须与返回一致", HOST_LOCKED, c.state.value.lastError)
            assertFalse("chargeOnly=$chargeOnly：busy 必须复位", c.state.value.busy)
        }
    }

    // ---------- X09：已发布纯存储会话的未知槽位 / 可写盘保护 ----------

    @Test
    fun x09_publishedPureStorageRefusesEveryMountWithoutTouchingTheDevice() = runBlocking {
        val frames = listOf(
            "共享中且 LUN0 有介质" to pureSharing(),
            "已发布但介质被外部弹空" to pureSharing(backing = "")
        )
        val items = listOf(
            "mode=Disk 的可写盘" to isoItem(mode = "Disk"),
            "cdrom=false 的条目" to isoItem(cdrom = false),
            "cdrom=false 且显式可写" to isoItem(cdrom = false, readOnly = false)
        )
        for ((frameName, frame) in frames) {
            for ((itemName, item) in items) {
                val store = InMemoryMtpSessionStore().apply { write(chargeSession()) }
                val b = FakeBackend(frame)
                val c = controller(b, store, items = listOf(item))

                assertEquals("$frameName / $itemName", PURE_STORAGE_REQUIRES_ONE_ISO, c.mountSelected(item))
                assertEquals("$frameName / $itemName：不得发起挂载", 0, b.mountCalls)
                assertTrue("$frameName / $itemName：零设备写入：${b.log}", b.log.isEmpty())
                assertEquals("$frameName / $itemName：会话保持不变", "f000_charge", store.read()?.baseKind)
                assertFalse("$frameName / $itemName：busy 复位", c.state.value.busy)
            }
        }

        // 共享中 LUN0 仍有介质时，连完全合法的单个只读 ISO 也不得再占第二个槽位（未知槽位保护）。
        val store = InMemoryMtpSessionStore().apply { write(chargeSession()) }
        val b = FakeBackend(pureSharing())
        val c = controller(b, store)
        assertEquals(PURE_STORAGE_REQUIRES_ONE_ISO, c.mountSelected(isoItem()))
        assertEquals("共享中不得热挂载任何条目", 0, b.mountCalls)
        assertTrue("共享中不得发生任何设备写入：${b.log}", b.log.isEmpty())
        assertFalse(c.state.value.busy)
    }

    @Test
    fun x04_pureStorageSessionTreatsWritableOrForeignSlotsAsModeConflictAndWritesNothing() = runBlocking {
        val frames = listOf(
            "LUN0 被换成可写盘（ro=0 / cdrom=1）" to
                pureSharing().copy(luns = listOf(LunFact("0", "/a.iso", false, true))),
            "LUN0 不再声明为光盘（ro=1 / cdrom=0）" to
                pureSharing().copy(luns = listOf(LunFact("0", "/a.iso", true, false))),
            "多出第二个槽位" to
                pureSharing().copy(
                    luns = listOf(LunFact("0", "/a.iso", true, true), LunFact("1", "/b.iso", true, true))
                ),
            "共享 PID 换成 0x9015" to pureSharing().copy(vidPid = "0x05c6:0x9015"),
            "共享中多了 ADB 链接" to pureSharing().copy(adbLinkPresent = true)
        )
        for ((name, frame) in frames) {
            val store = InMemoryMtpSessionStore().apply { write(chargeSession()) }
            val b = FakeBackend(frame)
            val c = controller(b, store)

            c.refresh()

            assertTrue("$name：必须判为模式冲突", c.state.value.usbModeConflict)
            assertEquals("$name：冲突时不得强行关闭或写拓扑", USB_MODE_CONFLICT, c.stopSharing())
            assertTrue("$name：不得弹出或关闭任何东西：${b.log}", b.log.isEmpty())
            assertEquals("$name：f000_charge 意图必须保留", "f000_charge", store.read()?.baseKind)

            // 其余写入口在冲突帧上同样必须先拒绝，且一个设备写入都不许发生。
            assertTrue("$name：挂载入口必须拒绝", c.mountSelected(isoItem()).startsWith("Error"))
            assertTrue("$name：弹出入口必须拒绝", c.ejectSelected(isoItem()).startsWith("Error"))
            assertTrue("$name：清残留入口必须拒绝", c.clearResidualMedia().startsWith("Error"))
            assertTrue("$name：所有入口都不得触达设备写：${b.log}", b.log.isEmpty())
            assertEquals("$name：不得发起挂载", 0, b.mountCalls)
            assertFalse("$name：busy 复位", c.state.value.busy)
        }
    }

    @Test
    fun x09_replacedPureStorageSlotDropsTheAssociationAndNeverTreatsTheItemAsFree() = runBlocking {
        val item = isoItem(path = "/a.iso")
        val store = InMemoryMtpSessionStore().apply { write(chargeSession()) }
        val assoc = FakeAssoc().apply {
            set = MountAssociationSet(
                bootId = BOOT,
                associations = listOf(
                    MountAssociation(
                        item.id, "/a.iso", "g1", "mass_storage.0", "0",
                        listOf("/a.iso"), true, true, BOOT
                    )
                )
            )
        }
        // 主机槽位里的文件被换成另一个：内核回报的 backing 与已观测形态不再指向同一目标。
        val b = FakeBackend(pureSharing(backing = "/b.iso"))
        val c = controller(b, store, items = listOf(item), associations = assoc)

        c.refresh()

        assertNull("被替换的槽位必须丢弃旧关联，不得继续当成该条目已装载", c.lunIdOf(item))
        assertTrue("失效关联必须从关联存储里清掉", assoc.set.associations.isEmpty())
        assertTrue(
            "占用但无法关联的槽位必须暴露给界面（不得显示成未占用）",
            c.state.value.unassociatedLuns.any { it.lunId == "0" && it.backingPath == "/b.iso" }
        )
        assertEquals("身份未知绝不能退化成空闲", Occupancy.UNKNOWN, c.occupancyOf(item))
        assertTrue("此时不允许编辑该条目", !c.canEdit(item))
        assertEquals(
            "无法确认是否已弹空时不得取消选择",
            "Error: Cannot confirm this image is unmounted",
            c.ejectSelected(item)
        )
        assertTrue("替换检测本身不得写设备：${b.log}", b.log.isEmpty())
        assertEquals("f000_charge 意图保持不变", "f000_charge", store.read()?.baseKind)
        assertFalse(c.state.value.busy)
    }

    // ---------- X07：跨 boot / boot 未知不重放旧 MTP 目标 ----------

    @Test
    fun x07_staleBootPureStorageSessionIsDroppedOnRefreshWithZeroTopologyWrites() = runBlocking {
        val store = InMemoryMtpSessionStore().apply {
            write(StoredMtpSession("boot-OLD", "", NO_ADB_VID_PID, SessionBaseKind.MTP_NO_ADB.wire, "none", true))
        }
        val b = FakeBackend(pureSharing())
        val c = controller(b, store, bootProvider = { "boot-NEW" })

        c.refresh()

        val s = c.state.value
        assertNull("跨 boot 的 f000_mtp 记录必须在 refresh 被丢弃", store.read())
        assertTrue("物理快照照常可信", s.snapshotOk)
        assertFalse("丢弃过期记录不是读取错误", s.sessionReadError)
        assertFalse("过期记录不得留下待恢复会话", s.mtpSessionPending)
        assertFalse("过期记录不得把当前帧当成纯存储会话", s.pureStorageSession)
        assertFalse(s.recoveryRequired)
        assertEquals("跨 boot 清理必须零开启写入：${b.log}", 0, b.turnOnCount)
        assertEquals("跨 boot 清理必须零关闭/恢复写入：${b.log}", 0, b.turnOffCount)
        assertTrue("跨 boot 绝不重放旧 MTP 目标：${b.log}", b.stopRequests.isEmpty())
        assertTrue("跨 boot 清理不得弹出任何槽位：${b.log}", b.log.isEmpty())
    }

    @Test
    fun x07_unknownBootIdWithF000MtpSessionBlocksStartAndRecoverWithZeroWrites() = runBlocking {
        val store = InMemoryMtpSessionStore().apply { write(mtpNoAdbSession()) }
        val b = FakeBackend(pureSharing())
        val c = controller(b, store, bootProvider = { "" })

        c.refresh()

        val s = c.state.value
        assertTrue("boot ID 读不出不得作废 USB 物理快照", s.snapshotOk)
        assertNotNull("必须保留真实快照", s.snapshot)
        assertTrue("必须标记会话读取错误", s.sessionReadError)
        assertTrue("读取错误期间必须保留待恢复标记", s.mtpSessionPending)
        assertFalse("未知 boot 下不得启用纯存储会话", s.pureStorageSession)
        assertEquals(
            "界面侧稳定原因码",
            SESSION_RECORD_ERROR,
            s.startBlockReason
        )
        assertEquals("未知 boot 下拒绝新开启", SESSION_RECORD_ERROR, c.startSharing(listOf(isoItem())))
        assertEquals("未知 boot 下拒绝显式盲恢复", SESSION_RECORD_ERROR, c.recoverUsbMode())
        assertEquals("未知 boot 下拒绝普通关闭的恢复写入", SESSION_RECORD_ERROR, c.stopSharing())
        assertTrue("未知 boot 下绝不得触达任何设备写入：${b.log}", b.log.isEmpty())
        assertEquals("不得重放旧 MTP 目标", 0, b.turnOnCount)
        assertEquals("不得丢弃原会话记录", "f000_mtp", store.read()?.baseKind)
        assertFalse(c.state.value.busy)
    }

    // ---------- X03：纯存储准入反例 ----------

    @Test
    fun x03_f000AdmissionRejectsEveryFrameThatIsNotTheVerifiedChargingOrTemporaryMtpBaseline() = runBlocking {
        val cases = listOf(
            Triple(
                "Framework 报 RNDIS",
                noAdbBaseline("CHARGING").copy(fwCurrentFunctions = "RNDIS"),
                "Error: Could not verify USB state"
            ),
            Triple(
                "解锁默认偏好未知",
                noAdbBaseline("CHARGING").copy(unlockedMode = UnlockedUsbMode.UNKNOWN),
                "Error: Could not verify USB state"
            ),
            Triple(
                "锁屏",
                noAdbBaseline("CHARGING").copy(fwScreenLocked = true),
                "Error: USB screen locked"
            ),
            Triple(
                "USB 调试被打开",
                noAdbBaseline("CHARGING").copy(fwAdbEnabled = true),
                "Error: Could not verify USB state"
            ),
            Triple(
                "Framework 未 applied",
                noAdbBaseline("CHARGING").copy(fwCurrentApplied = false),
                "Error: Could not verify USB state"
            ),
            Triple(
                "持久偏好不是 none",
                noAdbBaseline("CHARGING").copy(persistSysUsbConfig = "mtp,adb"),
                "Error: Unsupported USB baseline"
            )
        )
        for ((name, frame, expected) in cases) {
            val store = InMemoryMtpSessionStore()
            val b = FakeBackend(frame)
            val c = controller(b, store)

            c.refresh()

            assertFalse("$name：不得判为无 ADB 基线", c.state.value.isHalNoAdbBaseline)
            assertEquals("$name：界面原因码", expected, c.state.value.startBlockReason)
            assertEquals("$name：锁内准入与界面一致", expected, c.startSharing(listOf(isoItem())))
            assertEquals("$name：绝不得发起开启写入", 0, b.turnOnCount)
            assertTrue("$name：零设备写入：${b.log}", b.log.isEmpty())
            assertNull("$name：不得落盘任何会话意图", store.read())
            assertFalse("$name：busy 复位", c.state.value.busy)
        }
    }

    // ---------- X02：纯存储帧的刷新只读 ----------

    @Test
    fun x02_refreshOnPureStorageFramesIsReadOnlyAndNeverProbesSilentProp() = runBlocking {
        val cases = listOf(
            "无会话的充电基线帧" to InMemoryMtpSessionStore(),
            "f000_charge 会话的共享帧" to InMemoryMtpSessionStore().apply { write(chargeSession()) },
            "f000_mtp 会话的共享帧" to InMemoryMtpSessionStore().apply { write(mtpNoAdbSession()) }
        )
        for ((name, store) in cases) {
            val b = FakeBackend(if (name == "无会话的充电基线帧") noAdbBaseline("CHARGING") else pureSharing())
            val c = controller(b, store)

            c.refresh()

            assertTrue("$name：只读核对本身必须成功", c.state.value.snapshotOk)
            assertTrue("$name：刷新不得触达任何设备写接口：${b.log}", b.log.isEmpty())
            assertEquals("$name：零 turnOn", 0, b.turnOnCount)
            assertEquals("$name：零 turnOff/recoverOff", 0, b.turnOffCount)
            assertEquals("$name：零挂载", 0, b.mountCalls)
            assertEquals("$name：零弹出", 0, b.ejectCalls)
            assertEquals(
                "$name：纯存储帧不属于临时 MTP 候选，刷新不得触发 resetprop 探测",
                0,
                b.silentProbeCalls
            )
            assertFalse("$name：busy 复位", c.state.value.busy)
        }
    }

    private companion object {
        const val BOOT = "boot-1"
        const val NO_ADB_VID_PID = "0x2717:0xff40"
        const val PURE_VID_PID = "0x05c6:0xf000"

        /** `ejectItem` 在主机锁定 LUN 时的原样错误串（`RootManager`/脚本契约）。 */
        const val HOST_LOCKED = "Error: Host locked this LUN (eject/unmount on the PC first, then retry)"
        const val PURE_STORAGE_REQUIRES_ONE_ISO = "Error: Pure storage requires one ISO"
        const val USB_MODE_CONFLICT = "Error: USB mode conflict"
        const val SESSION_RECORD_ERROR = "Error: Could not clear USB session record"
        const val NOT_CONFIRMED_SHARING = "Error: Could not verify USB state after starting sharing"
        const val UNCONFIRMED_IMAGES = "Error: Could not confirm 1 of 1 images"
    }
}
