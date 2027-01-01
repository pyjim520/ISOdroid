package io.github.pyjim520.isodroid.manager

import io.github.pyjim520.isodroid.models.DiskItem
import io.github.pyjim520.isodroid.models.LunFact
import io.github.pyjim520.isodroid.models.MountAssociation
import io.github.pyjim520.isodroid.models.MountAssociationSet
import io.github.pyjim520.isodroid.models.UsbGadgetSnapshot
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.yield
import kotlinx.serialization.InternalSerializationApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/**
 * 控制器行为的单测。
 *
 * 全部使用 fake：真实设备只负责 I/O，规则本身必须能在 JVM 上验证。
 * 断言对象是「后端收到的调用序列」，而不是界面按钮状态 —— 只测按钮会漏掉
 * 「先 bind 后挂载」「失败却报成功」「路径不等被当成空闲」这类真正的错误。
 */
@OptIn(InternalSerializationApi::class)
class UsbStorageControllerTest {

    // ---------- fakes ----------

    private class FakeStore(initial: List<DiskItem> = emptyList()) : DiskItemStore {
        var items: List<DiskItem> = initial
        var mutateCount = 0

        /** 置为 true 时下一次实际变更抛异常，用于验证设备写入后的失败收尾。 */
        var failNextMutation = false
        override suspend fun items(): List<DiskItem> = items
        override suspend fun remove(itemId: UUID) {
            items = items.filterNot { it.id == itemId }
        }
        override suspend fun mutate(transform: (List<DiskItem>) -> List<DiskItem>?): List<DiskItem> {
            mutateCount++
            val updated = transform(items)
            if (updated != null && failNextMutation) {
                failNextMutation = false
                throw IllegalStateException("store failed")
            }
            if (updated != null) items = updated
            return items
        }
    }

    private class FakeAssociations : MountAssociationStore {
        var set = MountAssociationSet()
        var clearAllCount = 0
        override suspend fun current(): MountAssociationSet = set
        override suspend fun record(association: MountAssociation) {
            set = set.copy(
                bootId = association.bootId,
                associations = set.associations.filterNot {
                    it.lunId == association.lunId || it.itemId == association.itemId
                } + association
            )
        }
        override suspend fun clearLun(lunId: String) {
            set = set.copy(associations = set.associations.filterNot { it.lunId == lunId })
        }
        override suspend fun clearItem(itemId: UUID) {
            set = set.copy(associations = set.associations.filterNot { it.itemId == itemId })
        }
        override suspend fun clearAll() {
            clearAllCount++
            set = set.copy(associations = emptyList())
        }
    }

    private class FakeFileOps(var result: String = "Success") : FileOps {
        val deleted = mutableListOf<String>()
        override suspend fun deleteFile(path: String): String {
            deleted += path
            return result
        }
    }

    private class FakeBackend(
        var snapshot: Result<UsbGadgetSnapshot> = Result.success(emptySnapshot()),
        var turnOnResult: String = "Success",
        var turnOffResult: String = "Success",
        var mountResult: String = "Success:0",
        var ejectResults: MutableList<String> = mutableListOf("Success:0"),
        var forceEjectResult: String = "Success:0",
        /** 挂载后重新读取快照时应看到的内容；默认与 snapshot 相同。 */
        var snapshotAfterMount: Result<UsbGadgetSnapshot>? = null,
        /**
         * 启动共享**之后**重新读取快照时应看到的内容。
         *
         * 控制器在写设备前会先核验一次（要求无占用），写完之后再回读确认；
         * 假件必须能区分这两个时点，否则前置核验会看到「已经装好」的快照，
         * 被误判为残留占用。
         */
        var snapshotAfterTurnOn: Result<UsbGadgetSnapshot>? = null
    ) : UsbBackend {
        val log = mutableListOf<String>()
        var startedItems = emptyList<DiskItem>()
        var snapshotReads = 0
        var lastSnapshotTimeoutMs: Long? = null
        val snapshotResponses = mutableListOf<Result<UsbGadgetSnapshot>>()
        var mountStarted: CompletableDeferred<Unit>? = null
        var mountGate: CompletableDeferred<Unit>? = null

        override suspend fun readSnapshot(timeoutMs: Long?): Result<UsbGadgetSnapshot> {
            lastSnapshotTimeoutMs = timeoutMs
            snapshotReads++
            log += "snapshot"
            if (snapshotResponses.isNotEmpty()) return snapshotResponses.removeAt(0)
            val afterMount = snapshotAfterMount
            val afterTurnOn = snapshotAfterTurnOn
            // 按发生过的动作返回对应时点的状态，模拟真实设备。
            return when {
                afterMount != null && log.any { it.startsWith("mount:") } -> afterMount
                afterTurnOn != null && log.any { it.startsWith("turnOn:") } -> afterTurnOn
                else -> snapshot
            }
        }

        override suspend fun turnOnGadget(request: UsbPlanRequest): String {
            startedItems = request.selected
            lastTurnOnTimeoutMs = request.timeoutMs
            lastTurnOnBudgetCs = request.budgetCs
            lastTurnOnMtpBase = request.mtpBase
            log += "turnOn:${request.selected.size}"
            return turnOnResult
        }

        var lastTurnOnMtpBase: MtpBaseSpec? = null
        var lastTurnOffMtpRestore: MtpRestoreSpec? = null
        var lastTurnOffTarget: UsbRestoreTarget? = null
        var lastTurnOffRecoverFlag: Boolean? = null
        var silentPropSupported = true
        override suspend fun supportsSilentProp(): Boolean = silentPropSupported

        var lastTurnOnTimeoutMs: Long? = null
        var lastTurnOnBudgetCs: Long? = null
        var lastOffTimeoutMs: Long? = null
        var lastOffBudgetCs: Long? = null
        var recoverOffCalls = 0
        var afterRecoverSnapshot: Result<UsbGadgetSnapshot>? = null

        val turnOffResultsQueue = mutableListOf<Pair<String, Result<UsbGadgetSnapshot>?>>()

        override suspend fun turnOffGadget(request: UsbStopRequest): String {
            val recover = request.recover
            lastTurnOffMtpRestore = request.mtpRestore
            lastTurnOffTarget = request.target
            lastTurnOffRecoverFlag = request.recover
            lastOffTimeoutMs = request.timeoutMs
            lastOffBudgetCs = request.budgetCs
            turnOffResultsQueue.removeFirstOrNull()?.let { (rResult, newSnap) ->
                log += if (recover) "recoverOff" else "turnOff"
                if (recover) recoverOffCalls++
                if (newSnap != null) snapshot = newSnap
                return rResult
            }
            log += if (recover) "recoverOff" else "turnOff"
            if (recover) {
                recoverOffCalls++
                afterRecoverSnapshot?.let { snapshot = it }
            }
            if (turnOffResult.startsWith("Success")) {
                if (recover && afterRecoverSnapshot != null) {
                    // snapshot already updated by afterRecoverSnapshot
                } else {
                    snapshot = Result.success(emptySnapshot())
                }
                snapshotAfterMount = null
                snapshotAfterTurnOn = null
            }
            return turnOffResult
        }

        override suspend fun mountItem(item: DiskItem, timeoutMs: Long?): String {
            log += "mount:${item.name}"
            mountStarted?.complete(Unit)
            mountGate?.await()
            return mountResult
        }

        var ejectThrow: Throwable? = null
        override suspend fun ejectItem(lunId: String, timeoutMs: Long?): String {
            log += "eject:$lunId"
            ejectThrow?.let { throw it }
            val result = ejectResults.removeFirstOrNull() ?: "Success:$lunId"
            if (result.startsWith("Success")) clearMedia(lunId)
            return result
        }

        override suspend fun forceEjectItem(lunId: String, timeoutMs: Long?): String {
            log += "forceEject:$lunId"
            if (forceEjectResult.startsWith("Success")) clearMedia(lunId)
            return forceEjectResult
        }

        private fun clearMedia(lunId: String) {
            fun cleared(value: Result<UsbGadgetSnapshot>) = value.map { state ->
                state.copy(luns = state.luns.map { if (it.lunId == lunId) it.copy(backingPath = "") else it })
            }
            snapshot = cleared(snapshot)
            snapshotAfterMount = snapshotAfterMount?.let(::cleared)
            snapshotAfterTurnOn = snapshotAfterTurnOn?.let(::cleared)
        }
    }

    private companion object {
        const val BOOT = "boot-A"
        fun emptySnapshot() = UsbGadgetSnapshot(false, false, "", emptyList())
        fun sharingSnapshot(vararg luns: LunFact) =
            UsbGadgetSnapshot(true, true, "configured", luns.toList())
        fun boundNotConfigured(vararg luns: LunFact) =
            UsbGadgetSnapshot(true, true, "", luns.toList())
    }

    private fun iso(
        name: String,
        path: String,
        selected: Boolean = false,
        hidden: Boolean = false
    ) = DiskItem(
        id = UUID.randomUUID(), mode = "ISO", path = path, name = name,
        isSelected = selected, isHidden = hidden, cdrom = true
    )

    private class Harness(
        val backend: FakeBackend,
        val store: FakeStore,
        val associations: FakeAssociations,
        val fileOps: FakeFileOps,
        val controller: UsbStorageController
    )

    private fun harness(
        backend: FakeBackend = FakeBackend(),
        store: FakeStore = FakeStore(),
        associations: FakeAssociations = FakeAssociations(),
        fileOps: FakeFileOps = FakeFileOps(),
        maxDevices: Int = 2,
        boot: String = BOOT,
        fileOpsMutex: Mutex = Mutex()
    ): Harness {
        val c = UsbStorageController(
            backend = backend,
            store = store,
            associations = associations,
            fileOps = fileOps,
            maxDevices = { maxDevices },
            bootId = { boot },
            fileOpsMutex = fileOpsMutex
        )
        return Harness(backend, store, associations, fileOps, c)
    }

    // ---------- 选择与设备动作分离 ----------

    @Test

    // T01
    fun selectingWhileOffPersistsWithoutTouchingTheDevice() = runBlocking {
        val h = harness(store = FakeStore(listOf(iso("a", "/a.iso"))))
        val item = h.store.items.single()

        h.controller.setSelected(item, true)

        assertTrue(h.store.items.single().isSelected)
        assertTrue("只保存选择，不应发生任何 USB 动作", h.backend.log.isEmpty())
    }

    @Test
    fun selectingBeyondLunLimitKeepsExistingSelection() = runBlocking {
        val first = iso("a", "/a.iso")
        val second = iso("b", "/b.iso")
        val h = harness(store = FakeStore(listOf(first, second)), maxDevices = 1)

        assertEquals("Success", h.controller.setSelected(first, true))
        assertEquals("Error: Selection exceeds LUN limit (1)", h.controller.setSelected(second, true))
        assertEquals(listOf(first.copy(isSelected = true), second), h.store.items)
        assertTrue(h.backend.log.isEmpty())
    }

    @Test
    fun repeatingSelectionUsesCurrentRecordEvenWhenAlreadyOverLimit() = runBlocking {
        val stale = iso("a", "/a.iso")
        val current = stale.copy(isSelected = true, name = "renamed")
        val items = listOf(current, iso("b", "/b.iso", selected = true))
        val h = harness(store = FakeStore(items), maxDevices = 1)

        assertEquals("Success", h.controller.setSelected(stale, true))
        assertEquals(items, h.store.items)
    }

    @Test
    fun deselectingIsAllowedWhenExistingSelectionExceedsLunLimit() = runBlocking {
        val first = iso("a", "/a.iso", selected = true)
        val second = iso("b", "/b.iso", selected = true)
        val h = harness(store = FakeStore(listOf(first, second)), maxDevices = 1)

        assertEquals("Success", h.controller.setSelected(second, false))
        assertEquals(listOf(first, second.copy(isSelected = false)), h.store.items)
    }

    @Test
    fun hiddenSelectionDoesNotUseAnAvailableLun() = runBlocking {
        val hidden = iso("hidden", "/hidden.iso", selected = true, hidden = true)
        val visible = iso("visible", "/visible.iso")
        val h = harness(store = FakeStore(listOf(hidden, visible)), maxDevices = 1)

        assertEquals("Success", h.controller.setSelected(visible, true))
        assertEquals(listOf(hidden, visible.copy(isSelected = true)), h.store.items)
    }

    @Test
    fun staleSelectedRecordCannotBypassLunLimit() = runBlocking {
        val first = iso("a", "/a.iso", selected = true)
        val second = iso("b", "/b.iso")
        val items = listOf(first, second)
        val h = harness(store = FakeStore(items), maxDevices = 1)

        assertEquals(
            "Error: Selection exceeds LUN limit (1)",
            h.controller.setSelected(second.copy(isSelected = true), true)
        )
        assertEquals(items, h.store.items)
    }

    @Test(timeout = 5000)
    fun concurrentSelectionRequestsShareTheLunLimit() = runBlocking {
        val first = iso("a", "/a.iso")
        val second = iso("b", "/b.iso")
        val store = FakeStore(listOf(first, second))
        val readingLimit = CompletableDeferred<Unit>()
        val resumeLimitRead = CompletableDeferred<Unit>()
        val controller = UsbStorageController(
            backend = FakeBackend(), store = store, associations = FakeAssociations(),
            fileOps = FakeFileOps(), bootId = { BOOT },
            maxDevices = {
                readingLimit.complete(Unit)
                resumeLimitRead.await()
                1
            }
        )

        val a = async { controller.setSelected(first, true) }
        readingLimit.await()
        val b = async { controller.setSelected(second, true) }
        yield()
        resumeLimitRead.complete(Unit)

        assertEquals("Success", a.await())
        assertEquals("Error: Selection exceeds LUN limit (1)", b.await())
        assertEquals(listOf(first.copy(isSelected = true), second), store.items)
    }

    @Test

    // T10
    fun refreshOnlyReadsAndNeverWritesConfigfs() = runBlocking {
        val h = harness()

        h.controller.refresh()

        assertEquals(listOf("snapshot"), h.backend.log)
    }

    // ---------- 启动前校验 ----------

    @Test

    // T02
    fun startWithNoSelectionFailsBeforeAnyUsbAction() = runBlocking {
        val h = harness()

        val result = h.controller.startSharing(emptyList())

        assertTrue(result.startsWith("Error"))
        assertTrue(h.backend.log.none { it.startsWith("turnOn") })
    }

    @Test

    // T02
    fun startBeyondLunLimitFailsBeforeAnyUsbAction() = runBlocking {
        val h = harness(maxDevices = 1)

        val result = h.controller.startSharing(listOf(iso("a", "/a.iso"), iso("b", "/b.iso")))

        assertEquals("Error: Selection exceeds LUN limit (1)", result)
        assertTrue(h.backend.log.isEmpty())
    }

    @Test
    fun persistedSelectionAboveCurrentLunLimitIsRejectedBeforeAnyUsbAction() = runBlocking {
        val items = listOf(iso("a", "/a.iso", selected = true), iso("b", "/b.iso", selected = true))
        val h = harness(store = FakeStore(items), maxDevices = 1)

        assertEquals("Error: Selection exceeds LUN limit (1)", h.controller.startSharing())
        assertEquals(items, h.store.items)
        assertTrue(h.backend.log.isEmpty())
    }

    @Test

    // T02
    fun startWithDuplicateBackingFailsBeforeAnyUsbAction() = runBlocking {
        val h = harness(maxDevices = 5)

        val result = h.controller.startSharing(listOf(iso("a", "/same.iso"), iso("b", "/same.iso")))

        assertTrue(result.startsWith("Error"))
        assertTrue(h.backend.log.none { it.startsWith("turnOn") })
    }

    @Test

    // T02
    fun hiddenItemsAreNotCountedTowardsSelection() = runBlocking {
        val h = harness()

        val result = h.controller.startSharing(listOf(iso("a", "/a.iso", hidden = true)))

        assertTrue(result.startsWith("Error"))
        assertTrue(h.backend.log.none { it.startsWith("turnOn") })
    }

    // ---------- P1#2：写后必核验 ----------

    @Test
    fun startUsesDisplayOrderForPreloadAndLunAssociations() = runBlocking {
        for (explicitSelection in listOf(false, true)) {
            val ten = iso("Disk 10", "/ten.iso", selected = true)
            val two = iso("disk 2", "/two.iso", selected = true)
            val stored = listOf(ten, two)
            val h = harness(
                store = FakeStore(stored),
                backend = FakeBackend(snapshotAfterTurnOn = Result.success(sharingSnapshot(
                    LunFact("0", "/two.iso", true, true),
                    LunFact("1", "/ten.iso", true, true)
                )))
            )

            val result = h.controller.startSharing(if (explicitSelection) stored else null)

            assertEquals("Success", result)
            assertEquals(listOf(two, ten), h.backend.startedItems)
            val byLun = h.associations.set.associations.associateBy { it.lunId }
            assertEquals(two.id, byLun["0"]?.itemId)
            assertEquals(ten.id, byLun["1"]?.itemId)
            assertEquals("排序不改写持久列表", stored, h.store.items)
        }
    }

    @Test

    // T03
    fun successfulStartPreinstallsEveryItemThenVerifies() = runBlocking {
        val h = harness(
            backend = FakeBackend(
                snapshotAfterTurnOn = Result.success(
                    sharingSnapshot(
                        LunFact("0", "/a.iso", true, true),
                        LunFact("1", "/b.iso", true, true)
                    )
                )
            ),
            maxDevices = 2
        )

        val result = h.controller.startSharing(
            listOf(iso("a", "/a.iso", selected = true), iso("b", "/b.iso", selected = true))
        )

        assertEquals("Success", result)
        // 顺序：启动前核验 → 一次「开启并预装」→ 一次回读建关联 → 一次整体核验。
        assertEquals(
            listOf("snapshot", "turnOn:2", "snapshot", "snapshot"),
            h.backend.log
        )
    }

    @Test

    // T03
    fun batchStartBindsOnceAndNeverMountsPerItem() = runBlocking {
        // 阶段 2 的核心：镜像在绑定前一次装好，绝不逐项挂载后再让主机逐个看到介质。
        val h = harness(
            backend = FakeBackend(
                snapshotAfterTurnOn = Result.success(
                    sharingSnapshot(
                        LunFact("0", "/a.iso", true, true),
                        LunFact("1", "/b.iso", true, true)
                    )
                )
            ),
            maxDevices = 2
        )

        val result = h.controller.startSharing(listOf(iso("a", "/a.iso"), iso("b", "/b.iso")))

        assertEquals("Success", result)
        assertTrue("批量启动不得逐项挂载", h.backend.log.none { it.startsWith("mount:") })
        assertEquals("只允许绑定一次", 1, h.backend.log.count { it.startsWith("turnOn") })
        assertEquals("两条目都应被预装", "turnOn:2", h.backend.log.first { it.startsWith("turnOn") })
    }

    @Test

    // T03
        fun batchStartRecordsAssociationForEveryItemByLunIndex() = runBlocking {
        // 脚本按顺序装入 LUN 0..n-1，关联必须按同样顺序建立。
        val a = iso("a", "/storage/emulated/0/a.iso")
        val b = iso("b", "/storage/emulated/0/b.iso")
        val h = harness(
            backend = FakeBackend(
                snapshotAfterTurnOn = Result.success(
                    sharingSnapshot(
                        LunFact("0", "/0/a.iso", true, true),
                        LunFact("1", "/0/b.iso", true, true)
                    )
                )
            ),
            store = FakeStore(listOf(a, b)),
            maxDevices = 2
        )

        h.controller.startSharing(listOf(a, b))

        val byLun = h.associations.set.associations.associateBy { it.lunId }
        assertEquals(a.id, byLun["0"]?.itemId)
        assertEquals(b.id, byLun["1"]?.itemId)
        assertEquals(listOf("/0/a.iso"), byLun["0"]?.observedBackings)
        assertEquals(listOf("/0/b.iso"), byLun["1"]?.observedBackings)
        assertTrue("两条目都应被采纳为已选中", h.store.items.all { it.isSelected })
    }

    @Test

    // T03
    fun batchStartSkipsAssociationWhenLunHasNoMedia() = runBlocking {
        // LUN 1 没有介质：不为它建关联，也不谎报选中。
        // 同时必须**明确报出**没能确认的条目 —— 静默返回成功会让用户以为两条都共享了。
        val a = iso("a", "/a.iso")
        val b = iso("b", "/b.iso")
        val h = harness(
            backend = FakeBackend(
                snapshotAfterTurnOn = Result.success(
                    sharingSnapshot(LunFact("0", "/a.iso", true, true), LunFact("1", "", false, false))
                )
            ),
            store = FakeStore(listOf(a, b)),
            maxDevices = 2
        )

        val result = h.controller.startSharing(listOf(a, b))

        assertEquals("Error: Could not confirm 1 of 2 images", result)
        assertEquals(1, h.associations.set.associations.size)
        assertTrue(h.store.items.first { it.id == a.id }.isSelected)
        assertFalse("没有内核事实就不得采纳", h.store.items.first { it.id == b.id }.isSelected)
    }

    @Test

    // T04
    fun batchInstallFailureStillRefreshesSnapshot() = runBlocking {
        // 预装失败（任一条目）：必须核验，否则界面会继续显示旧状态。
        val h = harness(backend = FakeBackend(turnOnResult = "Error: Could not install /b.iso"), maxDevices = 2)

        val result = h.controller.startSharing(listOf(iso("a", "/a.iso", selected = true)))

        assertEquals("Error: Could not install /b.iso", result)
        assertTrue("失败后必须重新核验真实结果", h.backend.log.contains("snapshot"))
    }

    @Test

    // T05
    fun turnOnFailureStillRefreshesSnapshot() = runBlocking {
        val h = harness(backend = FakeBackend(turnOnResult = "Error: Could not bind USB controller"))

        val result = h.controller.startSharing(listOf(iso("a", "/a.iso", selected = true)))

        assertTrue(result.startsWith("Error"))
        assertTrue(h.backend.log.contains("snapshot"))
        assertTrue(h.backend.log.none { it.startsWith("mount:") })
    }

    @Test

    // T10
    fun waitingHostIsReportedVerbatim() = runBlocking {
        val h = harness(
            backend = FakeBackend(
                turnOnResult = "Success:waiting-host",
                snapshotAfterTurnOn = Result.success(sharingSnapshot(LunFact("0", "/a.iso", true, true)))
            ),
            maxDevices = 2
        )

        val result = h.controller.startSharing(listOf(iso("a", "/a.iso", selected = true)))

        assertEquals("Success:waiting-host", result)
    }

    // ---------- 启动前必须重新核验（#6） ----------

    @Test
    fun startRefusesWhenStateCannotBeVerified() = runBlocking {
        // 「无法核验」不是「已停止」：核验失败时绝不能继续写 USB 配置。
        val h = harness(
            backend = FakeBackend(snapshot = Result.failure(IllegalStateException("Error: read failed"))),
            maxDevices = 2
        )

        val result = h.controller.startSharing(listOf(iso("a", "/a.iso", selected = true)))

        assertEquals("Error: Could not verify USB state", result)
        assertTrue("核验失败时不得写设备", h.backend.log.none { it.startsWith("turnOn") })
    }

    @Test
    fun startRefusesWhenALunStillHoldsMedia() = runBlocking {
        // 异常残留：启动前发现仍有介质占用时必须拒绝，而不是带着它一起绑定。
        val h = harness(
            backend = FakeBackend(
                snapshot = Result.success(sharingSnapshot(LunFact("0", "/stale.iso", true, true)))
            ),
            maxDevices = 2
        )

        val result = h.controller.startSharing(listOf(iso("a", "/a.iso", selected = true)))

        assertEquals("Error: A LUN still holds media (turn USB sharing off first)", result)
        assertTrue("拒绝时不得写设备", h.backend.log.none { it.startsWith("turnOn") })
    }

    // ---------- 回读未确认必须报出（#7） ----------

    @Test
    fun mountReportsFailureWhenReadBackDoesNotConfirm() = runBlocking {
        // 挂载脚本报告成功，但回读看不到 LUN：不能返回成功，否则用户会再次挂载同一镜像。
        val item = iso("a", "/a.iso", selected = false)
        val h = harness(
            backend = FakeBackend(
                snapshot = Result.success(emptySnapshot()),
                mountResult = "Success:0"
            ),
            store = FakeStore(listOf(item))
        )

        val result = h.controller.mountSelected(item)

        assertEquals("Error: Could not confirm the image was mounted", result)
        assertTrue("未确认时不得建立关联", h.associations.set.associations.isEmpty())
        assertFalse("未确认时不得标记选中", h.store.items.first().isSelected)
    }

    @Test
    fun mountRefusesWhenTheSameBackingIsAlreadyOnAnotherLun() = runBlocking {
        // 同一可写镜像被装进两个 LUN 会让主机看到两个可写卷，互相破坏数据。
        val a = iso("a", "/a.iso", selected = true)
        val b = iso("b", "/a.iso")
        // 快照里必须真的有 LUN 0 持着 /a.iso，否则 reconcile 会丢掉手工放入的关联。
        val h = harness(
            backend = FakeBackend(
                snapshot = Result.success(sharingSnapshot(LunFact("0", "/a.iso", true, true)))
            ),
            store = FakeStore(listOf(a, b))
        )
        h.controller.refresh()
        // 手工放入一条针对 b 的关联，指向与 a 相同的 backing。
        h.associations.record(
            MountAssociation(
                itemId = b.id,
                requestPath = "/a.iso",
                gadget = "g1",
                function = "mass_storage.0",
                lunId = "0",
                observedBackings = listOf("/a.iso"),
                readOnly = true,
                cdrom = true,
                bootId = BOOT
            )
        )
        h.controller.refresh()

        val result = h.controller.mountSelected(a)

        assertEquals("Error: This image is already shared on another slot", result)
        assertTrue("重复占用检查必须在写设备之前", h.backend.log.none { it.startsWith("mount:") })
    }

    // ---------- 异常路径必须使快照失效（#9） ----------

    @Test
    fun exceptionAfterDeviceWriteInvalidatesSnapshot() = runBlocking {
        // 设备已写入后抛异常：旧快照与设备实际状态脱节，必须显式失效。
        val item = iso("a", "/a.iso")
        val h = harness(
            backend = FakeBackend(
                snapshot = Result.success(emptySnapshot()),
                snapshotAfterTurnOn = Result.success(sharingSnapshot(LunFact("0", "/a.iso", true, true)))
            ),
            store = FakeStore(listOf(item)).apply { failNextMutation = true }
        )

        var thrown = false
        try {
            h.controller.startSharing(listOf(item))
        } catch (_: IllegalStateException) {
            thrown = true
        }

        assertTrue("异常必须继续向上抛", thrown)
        val state = h.controller.state.value
        assertFalse("异常后快照必须失效", state.snapshotOk)
        assertNull("失效后不得保留旧快照", state.snapshot)
        assertFalse("busy 必须复位", state.busy)
    }


    @Test
    fun retryAfterUnconfirmedMountCannotWriteTheSameImageAgain() = runBlocking {
        val item = iso("a", "/a.iso")
        val h = harness(store = FakeStore(listOf(item)))
        h.backend.snapshotResponses += listOf(
            Result.success(emptySnapshot()),
            Result.failure(IllegalStateException("read failed")),
            Result.success(sharingSnapshot(LunFact("0", "/0/a.iso", true, false)))
        )
        h.backend.snapshot = Result.success(sharingSnapshot(LunFact("0", "/0/a.iso", true, false)))
        assertTrue(h.controller.mountSelected(item).startsWith("Error"))
        assertTrue(h.controller.mountSelected(item).startsWith("Error"))
        assertEquals(1, h.backend.log.count { it.startsWith("mount:") })
    }

    @Test
    fun mountRefusesWhenSnapshotCannotBeRead() = runBlocking {
        val h = harness(backend = FakeBackend(snapshot = Result.failure(IllegalStateException("read failed"))))
        assertTrue(h.controller.mountSelected(iso("a", "/a.iso")).startsWith("Error"))
        assertTrue(h.backend.log.none { it.startsWith("mount:") })
    }

    @Test
    fun startDoesNotReportSuccessIfItsFinalVerificationFails() = runBlocking {
        val item = iso("a", "/a.iso")
        val h = harness(store = FakeStore(listOf(item)))
        h.backend.snapshotResponses += listOf(
            Result.success(emptySnapshot()),
            Result.success(sharingSnapshot(LunFact("0", "/a.iso", true, true))),
            Result.failure(IllegalStateException("last read failed"))
        )
        assertTrue(h.controller.startSharing(listOf(item)).startsWith("Error"))
        assertFalse(h.controller.state.value.snapshotOk)
    }

    @Test
    fun startDoesNotConfirmUnexpectedFlags() = runBlocking {
        val item = iso("a", "/a.iso")
        val h = harness(
            backend = FakeBackend(snapshotAfterTurnOn = Result.success(sharingSnapshot(LunFact("0", "/a.iso", false, false)))),
            store = FakeStore(listOf(item))
        )
        assertEquals("Error: Could not confirm 1 of 1 images", h.controller.startSharing(listOf(item)))
        assertTrue(h.associations.set.associations.isEmpty())
    }

    @Test
    fun stopDoesNotReportSuccessIfItsFinalVerificationFails() = runBlocking {
        val h = harness()
        h.backend.snapshotResponses += listOf(
            Result.success(sharingSnapshot(LunFact("0", "/a.iso", true, true))),
            Result.failure(IllegalStateException("last read failed"))
        )
        assertTrue(h.controller.stopSharing().startsWith("Error"))
        assertFalse(h.controller.state.value.snapshotOk)
    }

    @Test
    fun queuedOffStateSelectionCannotChangeRunningSharing() = runBlocking {
        val item = iso("a", "/a.iso")
        val h = harness(
            backend = FakeBackend(snapshot = Result.success(sharingSnapshot())),
            store = FakeStore(listOf(item))
        )
        h.controller.refresh()
        h.controller.setSelected(item, true)
        assertFalse(h.store.items.single().isSelected)
    }

    @Test
    fun stopWithoutCachedStateStillChecksHostLockBeforeTurningOff() = runBlocking {
        val h = harness(backend = FakeBackend(
            snapshot = Result.success(sharingSnapshot(LunFact("0", "/a.iso", true, false))),
            ejectResults = mutableListOf("Error: Host locked this LUN")
        ))
        assertTrue(h.controller.stopSharing().startsWith("Error"))
        assertTrue(h.backend.log.contains("eject:0"))
        assertFalse(h.backend.log.contains("turnOff"))
    }

    @Test
    fun stopRefusesWhenSnapshotCannotBeRead() = runBlocking {
        val h = harness(backend = FakeBackend(snapshot = Result.failure(IllegalStateException("read failed"))))
        assertTrue(h.controller.stopSharing().startsWith("Error"))
        assertFalse(h.backend.log.contains("turnOff"))
    }

    @Test
    fun configChangeRefusesBoundSharingEvenWithEmptyLuns() = runBlocking {
        val h = harness(backend = FakeBackend(snapshot = Result.success(sharingSnapshot())))
        var changed = false
        assertNotNull(h.controller.withUsbConfigWritable { changed = true })
        assertFalse(changed)
    }

    // ---------- 目录提交用的短串行区：门禁判定与提交必须同区 ----------

    @Test
    fun serialOccupancyReportsSharingFromTheFreshSnapshot() = runBlocking {
        // 校验期间用户启动了共享：区内重新读取必须看到 sharing，判定才能拒绝。
        val h = harness(backend = FakeBackend(snapshot = Result.success(sharingSnapshot())))

        val occupancy = h.controller.withUsbSerialOccupancy { it }

        assertTrue("必须重新读取而不是沿用旧状态", occupancy.snapshotOk)
        assertTrue(occupancy.isSharing)
    }

    @Test
    fun serialOccupancyReportsResidualMedia() = runBlocking {
        // gadget 已关闭但某个 LUN 仍占着文件：不算共享，但仍必须禁止换目录。
        val h = harness(
            backend = FakeBackend(
                snapshot = Result.success(
                    UsbGadgetSnapshot(
                        udcBound = false,
                        managedLinkPresent = false,
                        udcState = "",
                        luns = listOf(LunFact("0", "/x.iso", readOnly = false, cdrom = false))
                    )
                )
            )
        )

        val occupancy = h.controller.withUsbSerialOccupancy { it }

        assertTrue(occupancy.snapshotOk)
        assertFalse("gadget 已关闭，不算共享", occupancy.isSharing)
        assertTrue("但仍是占用，必须禁止换目录", occupancy.anyLunHasMedia)
    }

    @Test
    fun serialOccupancyMarksUnverifiableStateWithoutRefusing() = runBlocking {
        // 状态未知不是「已确认占用」的证据：块仍然执行，由调用方按规则放行。
        val h = harness(
            backend = FakeBackend(snapshot = Result.failure(IllegalStateException("read failed")))
        )
        var ran = false

        val occupancy = h.controller.withUsbSerialOccupancy { ran = true; it }

        assertTrue("核验失败也必须让调用方拿到结论", ran)
        assertFalse(occupancy.snapshotOk)
        assertFalse(occupancy.isSharing)
        assertFalse(occupancy.anyLunHasMedia)
    }

    @Test
    fun serialSectionHoldsTheUsbMutexAndRestoresBusy() = runBlocking {
        val h = harness()
        var busyInside = false
        var concurrentEntered = false

        // 先排队第二个操作：它只能在第一个操作出区之后才拿到 USB 锁。
        val other = async { h.controller.withUsbSerialOccupancy { concurrentEntered = true } }
        val returned = h.controller.withUsbSerialOccupancy { occupancy ->
            busyInside = h.controller.state.value.busy
            yield()
            assertFalse("区内不得有第二个 USB 操作插入", concurrentEntered)
            occupancy.snapshotOk
        }
        other.await()

        assertTrue("区内必须置忙，界面据此禁用交互", busyInside)
        assertTrue(returned)
        assertTrue("出区后第二个操作才执行", concurrentEntered)
        assertFalse("出区必须复位忙碌", h.controller.state.value.busy)
    }

    @Test
    fun deletingDuringScanIsRejectedWithoutRemovingFileOrRecord() = runBlocking {
        val item = iso("a", "/a.iso")
        val mutex = Mutex(locked = true)
        val h = harness(store = FakeStore(listOf(item)), fileOpsMutex = mutex)
        try {
            assertEquals("Error: Image library is busy", h.controller.deleteItem(item, true))
            assertTrue(h.fileOps.deleted.isEmpty())
            assertEquals(listOf(item), h.store.items)
            // 文件任务占锁不能使 USB 停止挂起。
            assertEquals("Success", h.controller.stopSharing())
        } finally {
            mutex.unlock()
        }
    }

    @Test
    fun selectionOnlyChangesItsOwnFieldOnTheLatestRecord() = runBlocking {
        val stale = iso("a", "/a.iso")
        val current = stale.copy(name = "renamed", readOnly = false)
        val h = harness(store = FakeStore(listOf(current)))
        h.controller.setSelected(stale, true)
        assertEquals(current.copy(isSelected = true), h.store.items.single())
    }

    @Test
    fun configEditPreservesCurrentSelectionAndOtherFields() = runBlocking {
        val stale = iso("a", "/a.iso")
        val current = stale.copy(isSelected = true, readOnly = false)
        val h = harness(store = FakeStore(listOf(current)))
        assertEquals("Success", h.controller.editItem(stale) { it.copy(name = "renamed") })
        assertEquals(current.copy(name = "renamed"), h.store.items.single())
    }

    @Test
    fun configEditRechecksOccupancyAtSubmission() = runBlocking {
        val item = iso("a", "/a.iso")
        val h = harness(
            backend = FakeBackend(snapshot = Result.success(sharingSnapshot(LunFact("0", "/a.iso", true, false)))),
            store = FakeStore(listOf(item))
        )
        assertTrue(h.controller.editItem(item) { it.copy(readOnly = false) }.startsWith("Error"))
        assertEquals(item, h.store.items.single())
    }

    @Test
    fun normalAndForcedEjectInvalidateSnapshotIfPersistenceFails() = runBlocking {
        for (force in listOf(false, true)) {
            val item = iso("a", "/a.iso", selected = true)
            val h = harness(
                backend = FakeBackend(snapshot = Result.success(sharingSnapshot(LunFact("0", "/a.iso", true, false)))),
                store = FakeStore(listOf(item))
            )
            h.associations.record(MountAssociation(
                itemId = item.id, requestPath = "/a.iso", gadget = "g1", function = "mass_storage.0",
                lunId = "0", observedBackings = listOf("/a.iso"), readOnly = true, cdrom = false, bootId = BOOT
            ))
            h.controller.refresh()
            h.store.failNextMutation = true
            var threw = false
            try {
                if (force) h.controller.forceEjectSelected(item) else h.controller.ejectSelected(item)
            } catch (_: IllegalStateException) {
                threw = true
            }
            assertTrue(threw)
            assertFalse(h.controller.state.value.snapshotOk)
            assertNull(h.controller.state.value.snapshot)
            assertFalse(h.controller.state.value.busy)
        }
    }

    // ---------- 停止 ----------

    @Test

    // T06
    fun stopEjectsRealMediaThenTurnsOffAndKeepsSelection() = runBlocking {
        val item = iso("a", "/a.iso", selected = true)
        val h = harness(
            backend = FakeBackend(snapshot = Result.success(sharingSnapshot(LunFact("0", "/a.iso", true, true)))),
            store = FakeStore(listOf(item))
        )
        h.controller.refresh()

        val result = h.controller.stopSharing()

        assertEquals("Success", result)
        assertTrue(h.backend.log.contains("eject:0"))
        assertTrue(h.backend.log.contains("turnOff"))
        assertTrue("关闭共享必须保留选择", h.store.items.single().isSelected)
    }

    @Test

    // T07
    fun stopOnLockStopsImmediatelyWithoutForce() = runBlocking {
        val h = harness(
            backend = FakeBackend(
                snapshot = Result.success(
                    sharingSnapshot(LunFact("0", "/a.iso", true, true), LunFact("1", "/b.iso", false, false))
                ),
                ejectResults = mutableListOf("Success:0", "Error: Host locked this LUN")
            ),
            store = FakeStore(listOf(iso("a", "/a.iso", selected = true))),
            maxDevices = 2
        )
        h.controller.refresh()

        val result = h.controller.stopSharing()

        assertTrue(result.startsWith("Error"))
        assertFalse("锁定时不得自动强制弹出", h.backend.log.any { it.startsWith("forceEject") })
        assertFalse("锁定时不得继续解绑", h.backend.log.contains("turnOff"))
    }

    // ---------- 单项操作 ----------

    @Test

    // T08
    fun failedMountOneKeepsSelectionUnchanged() = runBlocking {
        val item = iso("a", "/a.iso")
        val h = harness(backend = FakeBackend(mountResult = "Error: No free slots"), store = FakeStore(listOf(item)))

        val result = h.controller.mountSelected(item)

        assertTrue(result.startsWith("Error"))
        assertFalse("后端失败必须保留原选择", h.store.items.single().isSelected)
    }

    @Test

    // T08
    fun failedEjectKeepsSelectionSoTheUserCanRetry() = runBlocking {
        val item = iso("a", "/a.iso", selected = true)
        val h = harness(
            backend = FakeBackend(
                snapshot = Result.success(sharingSnapshot(LunFact("0", "/a.iso", true, true))),
                ejectResults = mutableListOf("Error: Host locked this LUN")
            ),
            store = FakeStore(listOf(item))
        )
        h.controller.refresh()

        val result = h.controller.ejectSelected(item)

        assertTrue(result.startsWith("Error"))
        assertTrue("弹出失败必须保留选择", h.store.items.single().isSelected)
    }

    // ---------- P2#6：未装载时可只取消选择 ----------

    @Test

    // T08
    fun deselectNotMountedItemInFreeStateOnlyClearsSelection() = runBlocking {
        val item = iso("a", "/a.iso", selected = true)
        val h = harness(
            backend = FakeBackend(snapshot = Result.success(emptySnapshot())),
            store = FakeStore(listOf(item))
        )
        h.controller.refresh()

        val result = h.controller.ejectSelected(item)

        assertEquals("Success", result)
        assertFalse("确认空闲时应只取消选择", h.store.items.single().isSelected)
        assertTrue("不得发生任何 USB 动作", h.backend.log.none { it.startsWith("eject:") })
    }

    @Test

    // T08
    fun deselectWhileOtherMediaOccupiedIsRefused() = runBlocking {
        // 别的 LUN 占着介质：无法确认该条目空闲，不能只取消选择。
        val item = iso("a", "/a.iso", selected = true)
        val h = harness(
            backend = FakeBackend(snapshot = Result.success(sharingSnapshot(LunFact("0", "/other.iso", true, true)))),
            store = FakeStore(listOf(item))
        )
        h.controller.refresh()

        val result = h.controller.ejectSelected(item)

        assertTrue(result.startsWith("Error"))
        assertTrue("无法确认时不得改动", h.store.items.single().isSelected)
    }

    // ---------- P1#1：占用三分法 ----------

    @Test

    // T25
    fun foreignMediaMakesUnknownNotFree() = runBlocking {
        // 内核回报路径与记录完全不同：绝不能判定为空闲。
        val item = iso("a", "/storage/emulated/0/a.iso")
        val h = harness(
            backend = FakeBackend(snapshot = Result.success(sharingSnapshot(LunFact("0", "/0/a.iso", true, true)))),
            store = FakeStore(listOf(item))
        )
        h.controller.refresh()

        assertEquals(Occupancy.UNKNOWN, h.controller.occupancyOf(item))
        assertFalse("路径不等不得放行编辑", h.controller.canEdit(item))
        assertFalse("路径不等不得放行删除", h.controller.canRemove(item))
    }

    @Test

    // T25
    fun noMediaAnywhereIsFree() = runBlocking {
        val item = iso("a", "/a.iso")
        val h = harness(backend = FakeBackend(snapshot = Result.success(emptySnapshot())), store = FakeStore(listOf(item)))
        h.controller.refresh()

        assertEquals(Occupancy.FREE, h.controller.occupancyOf(item))
        assertTrue(h.controller.canEdit(item))
        assertTrue(h.controller.canRemove(item))
    }

    @Test

    // T25
    fun snapshotFailureMakesEverythingUnknown() = runBlocking {
        val item = iso("a", "/a.iso")
        val h = harness(
            backend = FakeBackend(snapshot = Result.failure(IllegalStateException("Error: boom"))),
            store = FakeStore(listOf(item))
        )
        h.controller.refresh()

        assertEquals(Occupancy.UNKNOWN, h.controller.occupancyOf(item))
        assertFalse(h.controller.canRemove(item))
    }

    // ---------- P1#3：删除走串行区并重新核验 ----------

    @Test

    // T22
    fun deleteRefusesWhenOccupancyUnknown() = runBlocking {
        val item = iso("a", "/a.iso")
        val h = harness(
            backend = FakeBackend(snapshot = Result.success(sharingSnapshot(LunFact("0", "/0/a.iso", true, true)))),
            store = FakeStore(listOf(item))
        )

        val result = h.controller.deleteItem(item, deleteFile = true)

        assertTrue(result.startsWith("Error"))
        assertTrue("不得删除文件", h.fileOps.deleted.isEmpty())
        assertTrue("记录必须保留", h.store.items.isNotEmpty())
    }

    @Test

    // T22
    fun deleteReReadsStateBeforeActing() = runBlocking {
        // 弹窗打开期间设备状态变化：控制器必须重新读内核。
        val item = iso("a", "/a.iso")
        val h = harness(
            backend = FakeBackend(snapshot = Result.success(sharingSnapshot(LunFact("0", "/0/a.iso", true, true)))),
            store = FakeStore(listOf(item))
        )

        val result = h.controller.deleteItem(item, deleteFile = true)

        assertTrue(result.startsWith("Error"))
        assertTrue("删除前必须重新核验", h.backend.log.contains("snapshot"))
    }

    @Test

    // T22
    fun deleteSucceedsWhenConfirmedFree() = runBlocking {
        val item = iso("a", "/a.iso")
        val h = harness(
            backend = FakeBackend(snapshot = Result.success(emptySnapshot())),
            store = FakeStore(listOf(item))
        )

        val result = h.controller.deleteItem(item, deleteFile = true)

        assertEquals("Success", result)
        assertEquals(listOf("/a.iso"), h.fileOps.deleted)
        assertTrue(h.store.items.isEmpty())
    }

    @Test

    // T22
    fun deleteFileFailureKeepsTheEntry() = runBlocking {
        val item = iso("a", "/a.iso")
        val h = harness(
            backend = FakeBackend(snapshot = Result.success(emptySnapshot())),
            store = FakeStore(listOf(item)),
            fileOps = FakeFileOps(result = "Error: rm failed")
        )

        val result = h.controller.deleteItem(item, deleteFile = true)

        assertTrue(result.startsWith("Error"))
        assertTrue("文件删除失败时必须保留记录", h.store.items.isNotEmpty())
    }

    // ---------- 决策 B：经回读确认的关联 ----------

    @Test

    // T11
    fun associationIsRecordedWithObservedBackingNotRequestedPath() = runBlocking {
        // 内核回报的路径与请求路径不同 —— 这是本设备上的常态，必须照原样记录。
        val item = iso("a", "/storage/emulated/0/Download/a.iso")
        val h = harness(
            backend = FakeBackend(
                snapshot = Result.success(emptySnapshot()),
                mountResult = "Success:0",
                snapshotAfterMount = Result.success(
                    sharingSnapshot(LunFact("0", "/0/Download/a.iso", true, true))
                )
            ),
            store = FakeStore(listOf(item))
        )

        val result = h.controller.mountSelected(item)

        assertTrue(result.startsWith("Success"))
        val recorded = h.associations.set.associations.single()
        assertEquals("必须保存内核回读到的原文", listOf("/0/Download/a.iso"), recorded.observedBackings)
        assertEquals("请求路径只作诊断", "/storage/emulated/0/Download/a.iso", recorded.requestPath)
        assertEquals("0", recorded.lunId)
        assertEquals(BOOT, recorded.bootId)
        assertTrue(h.store.items.single().isSelected)
    }

    @Test

    // T11
    fun associationSurvivesProcessRestartWithSameBoot() = runBlocking {
        // 进程重启（同一设备启动）：关联应被核对通过并采纳为已选中。
        val item = iso("a", "/storage/emulated/0/Download/a.iso")
        val store = FakeStore(listOf(item))
        val assoc = FakeAssociations()
        assoc.set = MountAssociationSet(
            bootId = BOOT,
            associations = listOf(
                MountAssociation(
                    itemId = item.id, requestPath = "/storage/emulated/0/Download/a.iso",
                    gadget = "g1", function = "mass_storage.0", lunId = "0",
                    observedBackings = listOf("/0/Download/a.iso"), readOnly = true, cdrom = true, bootId = BOOT
                )
            )
        )
        val h = harness(
            backend = FakeBackend(snapshot = Result.success(sharingSnapshot(LunFact("0", "/0/Download/a.iso", true, true)))),
            store = store,
            associations = assoc
        )

        h.controller.refresh()

        assertEquals("0", h.controller.lunIdOf(item))
        assertTrue("重启后应采纳为已选中", h.store.items.single().isSelected)
    }

    @Test
    fun associationSurvivesKernelPathRenderingAliasSwitch() = runBlocking {
        // 挂载时记录到 /storage/emulated/0/...，主机打开后内核 d_path 回报为 /0/...，应视为同一形态。
        val item = iso("a", "/storage/emulated/0/Download/a.iso")
        val assoc = FakeAssociations()
        assoc.set = MountAssociationSet(
            bootId = BOOT,
            associations = listOf(
                MountAssociation(
                    itemId = item.id,
                    requestPath = "/storage/emulated/0/Download/a.iso",
                    gadget = "g1", function = "mass_storage.0", lunId = "0",
                    observedBackings = listOf("/storage/emulated/0/Download/a.iso"),
                    readOnly = true, cdrom = true, bootId = BOOT
                )
            )
        )
        val h = harness(
            backend = FakeBackend(snapshot = Result.success(sharingSnapshot(LunFact("0", "/0/Download/a.iso", true, true)))),
            store = FakeStore(listOf(item)),
            associations = assoc
        )

        h.controller.refresh()

        assertEquals("0", h.controller.lunIdOf(item))
        assertTrue("规范化等价形态应保持已装载状态", h.controller.state.value.unassociatedLuns.isEmpty())
    }

    @Test
    fun associationIsStillDroppedWhenNormalizedBackingPointsToAnotherFile() = runBlocking {
        val item = iso("a", "/storage/emulated/0/Download/a.iso")
        val assoc = FakeAssociations()
        assoc.set = MountAssociationSet(
            bootId = BOOT,
            associations = listOf(
                MountAssociation(
                    itemId = item.id, requestPath = "/storage/emulated/0/Download/a.iso",
                    gadget = "g1", function = "mass_storage.0", lunId = "0",
                    observedBackings = listOf("/storage/emulated/0/Download/a.iso"),
                    readOnly = true, cdrom = true, bootId = BOOT
                )
            )
        )
        val h = harness(
            backend = FakeBackend(snapshot = Result.success(sharingSnapshot(LunFact("0", "/0/Download/other.iso", true, true)))),
            store = FakeStore(listOf(item)),
            associations = assoc
        )

        h.controller.refresh()

        assertNull(h.controller.lunIdOf(item))
        assertEquals(1, h.controller.state.value.unassociatedLuns.size)
    }

    @Test
    fun ejectUnassociatedMediaEjectsOnlyUnclaimedLunsWithoutTurningOffGadget() = runBlocking {
        val item = iso("a", "/storage/emulated/0/a.iso")
        val assoc = FakeAssociations()
        assoc.set = MountAssociationSet(
            bootId = BOOT,
            associations = listOf(
                MountAssociation(
                    itemId = item.id, requestPath = "/storage/emulated/0/a.iso",
                    gadget = "g1", function = "mass_storage.0", lunId = "0",
                    observedBackings = listOf("/storage/emulated/0/a.iso"),
                    readOnly = true, cdrom = true, bootId = BOOT
                )
            )
        )
        val h = harness(
            backend = FakeBackend(snapshot = Result.success(sharingSnapshot(
                LunFact("0", "/storage/emulated/0/a.iso", true, true),
                LunFact("1", "/foreign.iso", true, true)
            ))),
            store = FakeStore(listOf(item)),
            associations = assoc
        )
        h.controller.refresh()
        assertEquals(listOf("1"), h.controller.state.value.unassociatedLuns.map { it.lunId })

        val result = h.controller.ejectUnassociatedMedia()

        assertEquals("Success", result)
        assertTrue(h.backend.log.contains("eject:1"))
        assertFalse("已关联的 LUN 0 不得被弹出", h.backend.log.contains("eject:0"))
        assertFalse("不得关闭整个 USB gadget", h.backend.log.contains("turnOff"))
        assertTrue(h.controller.state.value.unassociatedLuns.isEmpty())
        assertTrue("已关联的 LUN 0 介质应保持挂载", h.controller.lunIdOf(item) != null)
    }

    @Test
    fun ejectUnassociatedMediaStopsOnSecondLunFailureAndKeepsBusyFalse() = runBlocking {
        val h = harness(
            backend = FakeBackend(
                snapshot = Result.success(sharingSnapshot(
                    LunFact("0", "/foreign0.iso", true, true),
                    LunFact("1", "/foreign1.iso", true, true)
                )),
                ejectResults = mutableListOf("Success:0", "Error: Host locked this LUN")
            )
        )
        h.controller.refresh()

        val result = h.controller.ejectUnassociatedMedia()

        assertEquals("Error: Host locked this LUN", result)
        assertFalse(h.controller.state.value.busy)
        assertTrue("不得关闭整个 USB gadget", h.controller.state.value.isSharing)
        assertEquals("残留 1 个未弹出 LUN", 1, h.controller.state.value.unassociatedLuns.size)
        assertEquals("1", h.controller.state.value.unassociatedLuns.first().lunId)
    }

    @Test
    fun ejectUnassociatedMediaInvalidatesSnapshotAndResetsBusyOnEjectException() = runBlocking {
        val item = iso("a", "/storage/emulated/0/a.iso")
        val assoc = FakeAssociations()
        assoc.set = MountAssociationSet(
            bootId = BOOT,
            associations = listOf(
                MountAssociation(
                    itemId = item.id, requestPath = "/storage/emulated/0/a.iso",
                    gadget = "g1", function = "mass_storage.0", lunId = "0",
                    observedBackings = listOf("/storage/emulated/0/a.iso"),
                    readOnly = true, cdrom = true, bootId = BOOT
                )
            )
        )
        val backend = FakeBackend(
            snapshot = Result.success(sharingSnapshot(
                LunFact("0", "/storage/emulated/0/a.iso", true, true),
                LunFact("1", "/foreign.iso", true, true)
            ))
        )
        val h = harness(backend = backend, store = FakeStore(listOf(item)), associations = assoc)
        h.controller.refresh()
        assertTrue(h.controller.state.value.snapshotOk)
        assertEquals(1, h.controller.state.value.unassociatedLuns.size)
        backend.ejectThrow = IllegalStateException("boom")

        var threw = false
        try {
            h.controller.ejectUnassociatedMedia()
        } catch (_: IllegalStateException) {
            threw = true
        }

        assertTrue("写入中的异常应向调用方传播", threw)
        assertFalse("异常后 busy 必须复位", h.controller.state.value.busy)
        assertFalse("设备已写入却中断时快照必须失效", h.controller.state.value.snapshotOk)
    }

    @Test
    fun ejectUnassociatedMediaReturnsErrorWhenHostLocksLun() = runBlocking {
        val h = harness(
            backend = FakeBackend(
                snapshot = Result.success(sharingSnapshot(LunFact("0", "/foreign.iso", true, true))),
                ejectResults = mutableListOf("Error: Host locked this LUN")
            )
        )
        h.controller.refresh()

        val result = h.controller.ejectUnassociatedMedia()

        assertEquals("Error: Host locked this LUN", result)
        assertEquals(1, h.controller.state.value.unassociatedLuns.size)
    }

    @Test

    // T11
    fun associationIsDroppedWhenObservedBackingChanges() = runBlocking {
        val item = iso("a", "/storage/emulated/0/Download/a.iso")
        val assoc = FakeAssociations()
        assoc.set = MountAssociationSet(
            bootId = BOOT,
            associations = listOf(
                MountAssociation(
                    itemId = item.id, requestPath = "x", gadget = "g1", function = "mass_storage.0",
                    lunId = "0", observedBackings = listOf("/0/Download/a.iso"),
                    readOnly = true, cdrom = true, bootId = BOOT
                )
            )
        )
        val h = harness(
            backend = FakeBackend(snapshot = Result.success(sharingSnapshot(LunFact("0", "/0/other.iso", true, true)))),
            store = FakeStore(listOf(item)),
            associations = assoc
        )

        h.controller.refresh()

        assertNull("原文变化即不得沿用旧关联", h.controller.lunIdOf(item))
        assertEquals(1, h.controller.state.value.unassociatedLuns.size)
    }

    @Test

    // T11
    fun associationIsDroppedWhenFlagsChange() = runBlocking {
        val item = iso("a", "/storage/emulated/0/Download/a.iso")
        val assoc = FakeAssociations()
        assoc.set = MountAssociationSet(
            bootId = BOOT,
            associations = listOf(
                MountAssociation(
                    itemId = item.id, requestPath = "x", gadget = "g1", function = "mass_storage.0",
                    lunId = "0", observedBackings = listOf("/0/Download/a.iso"),
                    readOnly = true, cdrom = true, bootId = BOOT
                )
            )
        )
        val h = harness(
            // ro/cdrom 与记录不符
            backend = FakeBackend(snapshot = Result.success(sharingSnapshot(LunFact("0", "/0/Download/a.iso", false, false)))),
            store = FakeStore(listOf(item)),
            associations = assoc
        )

        h.controller.refresh()

        assertNull(h.controller.lunIdOf(item))
    }

    @Test

    // T11
    fun associationIsDroppedWhenLunBecomesEmpty() = runBlocking {
        val item = iso("a", "/storage/emulated/0/Download/a.iso")
        val assoc = FakeAssociations()
        assoc.set = MountAssociationSet(
            bootId = BOOT,
            associations = listOf(
                MountAssociation(
                    itemId = item.id, requestPath = "x", gadget = "g1", function = "mass_storage.0",
                    lunId = "0", observedBackings = listOf("/0/Download/a.iso"),
                    readOnly = true, cdrom = true, bootId = BOOT
                )
            )
        )
        val h = harness(
            backend = FakeBackend(snapshot = Result.success(sharingSnapshot(LunFact("0", "", false, false)))),
            store = FakeStore(listOf(item)),
            associations = assoc
        )

        h.controller.refresh()

        assertNull(h.controller.lunIdOf(item))
    }

    @Test

    // T11
    fun associationIsDroppedAfterDeviceReboot() = runBlocking {
        val item = iso("a", "/storage/emulated/0/Download/a.iso")
        val assoc = FakeAssociations()
        assoc.set = MountAssociationSet(
            bootId = "boot-A",
            associations = listOf(
                MountAssociation(
                    itemId = item.id, requestPath = "x", gadget = "g1", function = "mass_storage.0",
                    lunId = "0", observedBackings = listOf("/0/Download/a.iso"),
                    readOnly = true, cdrom = true, bootId = "boot-A"
                )
            )
        )
        // 设备已重启：bootId 不同
        val h = harness(
            backend = FakeBackend(snapshot = Result.success(sharingSnapshot(LunFact("0", "/0/Download/a.iso", true, true)))),
            store = FakeStore(listOf(item)),
            associations = assoc,
            boot = "boot-B"
        )

        h.controller.refresh()

        assertNull("设备重启后关联必须失效", h.controller.lunIdOf(item))
        assertEquals(1, assoc.clearAllCount)
        assertFalse("不得采纳为已选中", h.store.items.single().isSelected)
    }

    @Test

    // T10
    fun snapshotFailureDoesNotReuseAssociations() = runBlocking {
        val item = iso("a", "/storage/emulated/0/Download/a.iso")
        val assoc = FakeAssociations()
        assoc.set = MountAssociationSet(
            bootId = BOOT,
            associations = listOf(
                MountAssociation(
                    itemId = item.id, requestPath = "x", gadget = "g1", function = "mass_storage.0",
                    lunId = "0", observedBackings = listOf("/0/Download/a.iso"),
                    readOnly = true, cdrom = true, bootId = BOOT
                )
            )
        )
        val h = harness(
            backend = FakeBackend(snapshot = Result.failure(IllegalStateException("Error: snapshot failed"))),
            store = FakeStore(listOf(item)),
            associations = assoc
        )

        h.controller.refresh()

        assertFalse(h.controller.state.value.snapshotOk)
        assertTrue("读取失败时不得使用关联", h.controller.state.value.validAssociations.isEmpty())
        assertEquals(Occupancy.UNKNOWN, h.controller.occupancyOf(item))
    }

    @Test

    // T11
    fun mountWithoutSuccessfulReadBackDoesNotCreateAssociation() = runBlocking {
        // 回读失败：没有内核事实就不建立关联（宁可不关联，也不猜测）。
        val item = iso("a", "/a.iso")
        val h = harness(
            backend = FakeBackend(
                snapshot = Result.success(emptySnapshot()),
                mountResult = "Success:0",
                snapshotAfterMount = Result.failure(IllegalStateException("Error: readback failed"))
            ),
            store = FakeStore(listOf(item))
        )

        h.controller.mountSelected(item)

        assertTrue("回读失败不得建立关联", h.associations.set.associations.isEmpty())
    }

    // ---------- 未关联占用 ----------

    @Test

    // T11
    fun occupiedLunWithoutAssociationIsReportedUnassociated() = runBlocking {
        val h = harness(
            backend = FakeBackend(
                snapshot = Result.success(sharingSnapshot(LunFact("0", "/0/external.iso", true, true)))
            )
        )

        h.controller.refresh()

        assertEquals(1, h.controller.state.value.unassociatedLuns.size)
    }

    @Test

    // T10
    fun boundByAndroidOnlyIsNotOurSharing() = runBlocking {
        val h = harness(
            backend = FakeBackend(
                snapshot = Result.success(UsbGadgetSnapshot(true, false, "configured", emptyList()))
            )
        )

        h.controller.refresh()

        assertFalse("只有 MTP/ADB 绑定不算本应用在共享", h.controller.state.value.isSharing)
    }

    @Test

    // T10
    fun boundButNotEnumeratedIsWaitingForHost() = runBlocking {
        val h = harness(
            backend = FakeBackend(snapshot = Result.success(boundNotConfigured(LunFact("0", "/a.iso", true, true))))
        )

        h.controller.refresh()

        assertTrue(h.controller.state.value.isSharing)
        assertTrue(h.controller.state.value.waitingForHost)
    }

    @Test

    // T11
    fun occupiedBackingIsAdoptedOnlyAfterConfirmedAssociation() = runBlocking {
        val item = iso("a", "/a.iso")
        val h = harness(
            backend = FakeBackend(snapshot = Result.success(sharingSnapshot(LunFact("0", "/a.iso", true, true)))),
            store = FakeStore(listOf(item))
        )

        h.controller.refresh()

        assertFalse("没有关联记录时不得凭路径采纳", h.store.items.single().isSelected)
        assertNotNull(h.controller.state.value.unassociatedLuns.firstOrNull())
    }

    @Test

    // T11
    fun hiddenRecordIsNeverAdopted() = runBlocking {
        val hidden = iso("h", "/a.iso", hidden = true)
        val h = harness(
            backend = FakeBackend(snapshot = Result.success(sharingSnapshot(LunFact("0", "/a.iso", true, true)))),
            store = FakeStore(listOf(hidden))
        )

        h.controller.refresh()

        assertFalse(h.store.items.single().isSelected)
    }

    @Test

    // T01
    fun selectedButNotCurrentlyMountedKeepsItsSelection() = runBlocking {
        val item = iso("a", "/a.iso", selected = true)
        val h = harness(
            backend = FakeBackend(snapshot = Result.success(emptySnapshot())),
            store = FakeStore(listOf(item))
        )

        h.controller.refresh()

        assertTrue("未装载不影响已保存的选择", h.store.items.single().isSelected)
    }

    @Test

    // T01
    fun refreshDoesNotRewriteRecordsWhenNothingChanges() = runBlocking {
        val item = iso("a", "/a.iso", selected = true)
        val h = harness(
            backend = FakeBackend(snapshot = Result.success(emptySnapshot())),
            store = FakeStore(listOf(item))
        )

        h.controller.refresh()
        val afterFirst = h.store.mutateCount
        h.controller.refresh()

        assertEquals("没有可采纳的变化时不应写盘", afterFirst, h.store.mutateCount)
    }


    // ---------- T19：隐藏与恢复 ----------

    @Test

    // T19
    fun hideClearsSelectionAndKeepsTheFile() = runBlocking {
        val item = iso("a", "/a.iso", selected = true)
        val h = harness(
            backend = FakeBackend(snapshot = Result.success(emptySnapshot())),
            store = FakeStore(listOf(item))
        )

        val result = h.controller.hideItem(item)

        assertEquals("Success", result)
        val kept = h.store.items.single()
        assertTrue(kept.isHidden)
        assertFalse("隐藏必须同时取消选择", kept.isSelected)
        assertEquals("不得删除记录", item.id, kept.id)
        assertTrue("隐藏不得触碰文件", h.fileOps.deleted.isEmpty())
    }

    @Test

    // T25
    fun hideRefusesWhileOccupied() = runBlocking {
        val item = iso("a", "/storage/emulated/0/a.iso")
        val h = harness(
            backend = FakeBackend(snapshot = Result.success(sharingSnapshot(LunFact("0", "/0/a.iso", true, true)))),
            store = FakeStore(listOf(item))
        )

        val result = h.controller.hideItem(item)

        assertTrue(result.startsWith("Error"))
        assertFalse(h.store.items.single().isHidden)
    }

    @Test

    // T25
    fun hideRefusesWhenOccupancyUnknown() = runBlocking {
        val item = iso("a", "/a.iso")
        val h = harness(
            backend = FakeBackend(snapshot = Result.failure(IllegalStateException("Error: boom"))),
            store = FakeStore(listOf(item))
        )

        val result = h.controller.hideItem(item)

        assertTrue(result.startsWith("Error"))
        assertFalse(h.store.items.single().isHidden)
    }

    @Test

    // T19
    fun restoreKeepsUuidAndClearsSelection() = runBlocking {
        val hidden = iso("a", "/a.iso", selected = true, hidden = true)
        val h = harness(store = FakeStore(listOf(hidden)))

        val result = h.controller.restoreItem(hidden)

        assertEquals("Success", result)
        val restored = h.store.items.single()
        assertEquals("必须沿用原 UUID", hidden.id, restored.id)
        assertFalse(restored.isHidden)
        assertFalse("恢复后保持未选中", restored.isSelected)
    }    // ---------- T09：串行化（真并发，不只看 busy 标志） ----------

    @Test
    fun concurrentStartsDoNotInterleave() = runBlocking {
        // 两个启动同时发起：控制器必须让它们完全串行。
        // 串行化的可观测结果不是「两次都成功」——第二次会在启动前核验里看到
        // 第一次已经装好的介质，于是被拒绝。若发生交错，第二次就会在第一次
        // 写入之前通过核验，从而出现两次绑定。
        val h = harness(
            backend = FakeBackend(
                snapshotAfterTurnOn = Result.success(
                    sharingSnapshot(LunFact("0", "/a.iso", true, true))
                )
            ),
            maxDevices = 2
        )
        val items = listOf(iso("a", "/a.iso", selected = true))

        val first = async { h.controller.startSharing(items) }
        val second = async { h.controller.startSharing(items) }
        val results = listOf(first.await(), second.await())

        assertEquals("只有一次能真正启动", 1, results.count { it.startsWith("Success") })
        assertEquals(
            "第二次必须看到第一次留下的介质并明确拒绝",
            1,
            results.count { it == "Error: A LUN still holds media (turn USB sharing off first)" }
        )
        assertEquals("只允许绑定一次", 1, h.backend.log.count { it.startsWith("turnOn") })
        // 真正执行的那次读三次快照（启动前核验 + 建立关联 + 整体核验）；
        // 被拒绝的那次只读到启动前核验。
        assertEquals(4, h.backend.log.count { it == "snapshot" })
        assertTrue(
            "禁止交错：turnOn 之前必须已有核验",
            h.backend.log.indexOfFirst { it == "snapshot" } <
                h.backend.log.indexOfFirst { it.startsWith("turnOn") }
        )
    }

    @Test
    fun concurrentMountAndEjectAreSerialized() = runBlocking {
        val item = iso("a", "/a.iso", selected = true)
        val h = harness(
            backend = FakeBackend(snapshot = Result.success(emptySnapshot())),
            store = FakeStore(listOf(item))
        )
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        h.backend.mountStarted = started
        h.backend.mountGate = gate

        val m = async { h.controller.mountSelected(item) }
        started.await()
        val e = async { h.controller.ejectSelected(item) }
        yield()
        assertEquals("挂载等待期间，弹出不得进入后端核验", listOf("snapshot", "mount:a"), h.backend.log)
        gate.complete(Unit)
        m.await()
        e.await()

        // 挂载前核验、挂载回读、失败后刷新、随后取消选择前核验。
        assertEquals(4, h.backend.log.count { it == "snapshot" })
    }

    // ---------- busy 状态 ----------

    @Test
    fun busyFlagIsClearedAfterOperations() = runBlocking {
        val h = harness(maxDevices = 2)

        h.controller.startSharing(listOf(iso("a", "/a.iso", selected = true)))
        assertFalse("操作完成后必须解除禁用", h.controller.state.value.busy)

        h.controller.stopSharing()
        assertFalse(h.controller.state.value.busy)
    }

    @Test
    fun failedOperationClearsBusyAndRecordsError() = runBlocking {
        val h = harness(backend = FakeBackend(turnOnResult = "Error: nope"), maxDevices = 2)

        h.controller.startSharing(listOf(iso("a", "/a.iso", selected = true)))

        assertFalse(h.controller.state.value.busy)
        assertEquals("Error: nope", h.controller.state.value.lastError)
    }

    // ---------- HAL V2 基线分类、恢复入口与错误状态闭环 ----------

    private fun halBaseSnapshot(
        vendor: String = "",
        linkPresent: Boolean = false,
        udcBound: Boolean = true,
        adbLink: Boolean = true,
        transferLink: Boolean = false,
        luns: List<LunFact> = emptyList(),
        vidPid: String = "0x18d1:0x4e11"
    ) = UsbGadgetSnapshot(
        udcBound = udcBound,
        managedLinkPresent = linkPresent,
        udcState = if (udcBound) "configured" else "",
        luns = luns,
        vendorUsbConfig = vendor,
        halManaged = true,
        persistSysUsbConfig = "adb",
        adbLinkPresent = adbLink,
        transferLinkPresent = transferLink,
        vidPid = vidPid
    )

    @Test
    fun normalHalMtpModeIsUnsupportedBaselineNotRecoveryRequired() = runBlocking {
        val mtp = halBaseSnapshot(
            vendor = "",
            linkPresent = false,
            transferLink = true,
            vidPid = "0x2717:0xff40"
        )
        val h = harness(backend = FakeBackend(snapshot = Result.success(mtp)))
        h.controller.refresh()

        val s = h.controller.state.value
        assertFalse("正常系统 MTP 绝不能标为需要 ISOdroid 恢复", s.recoveryRequired)
        assertFalse(s.isHalSupportedBaseline)
        assertTrue(s.unsupportedHalBaseline)
        // Normal stop in unsupported MTP mode must be a no-op (must not clear user's MTP).
        assertEquals("Success", h.controller.stopSharing())
        assertFalse("正常 MTP 下普通关闭不得调用 turnOff 去改系统模式", h.backend.log.contains("turnOff"))
    }

    @Test
    fun failedHalCloseClearsBusyAndOffersWorkingRecoverUsbMode() = runBlocking {
        val stuck = halBaseSnapshot(linkPresent = true, udcBound = true, vendor = "mass_storage")
        val backend = FakeBackend(
            snapshot = Result.success(stuck),
            turnOffResult = "Error: USB mode did not restore cleanly"
        )
        // After explicit recover, device converges to clean charging baseline:
        backend.afterRecoverSnapshot = Result.success(halBaseSnapshot())
        val h = harness(backend = backend)

        val r1 = h.controller.stopSharing()
        assertTrue(r1.startsWith("Error"))
        assertFalse("脚本失败后 busy 必须复位", h.controller.state.value.busy)
        assertTrue("关闭失败但已停止且无残留介质时应保留可核验快照", h.controller.state.value.snapshotOk)
        assertTrue("关闭失败未完成恢复时 recoveryRequired 必须为 true", h.controller.state.value.recoveryRequired)

        // Switching off recovery button's action calls backend turnOffGadget(recover=true)
        backend.turnOffResult = "Success"
        val r2 = h.controller.recoverUsbMode()
        assertEquals("Success", r2)
        assertEquals(1, backend.recoverOffCalls)
        assertFalse(h.controller.state.value.recoveryRequired)
        assertFalse(h.controller.state.value.busy)
    }

    @Test
    fun halCloseNotReportedSuccessWhenVendorOverrideStillPresent() = runBlocking {
        val stillOverridden = halBaseSnapshot(vendor = "mass_storage", linkPresent = true, udcBound = false)
        val realBackend = object : UsbBackend {
            override suspend fun readSnapshot(timeoutMs: Long?): Result<UsbGadgetSnapshot> = Result.success(stillOverridden)
            override suspend fun turnOnGadget(request: UsbPlanRequest): String = "Success"
            override suspend fun turnOffGadget(request: UsbStopRequest): String = "Success"
            override suspend fun mountItem(item: DiskItem, timeoutMs: Long?): String = "Success:0"
            override suspend fun ejectItem(lunId: String, timeoutMs: Long?): String = "Success:$lunId"
            override suspend fun forceEjectItem(lunId: String, timeoutMs: Long?): String = "Success:$lunId"
        }
        val c = UsbStorageController(
            backend = realBackend,
            store = FakeStore(),
            associations = FakeAssociations(),
            fileOps = FakeFileOps(),
            maxDevices = { 2 },
            bootId = { BOOT }
        )
        val r = c.stopSharing()
        assertTrue(r.startsWith("Error"))
        assertTrue(c.state.value.recoveryRequired)
        assertFalse(c.state.value.busy)
    }

    @Test
    fun startSharingRefusedWhenRecoveryRequiredOrUnsupportedBaseline() = runBlocking {
        val item = iso("a", "/a.iso", selected = true)
        // Recovery required (leftover managed link, no media):
        val stuck = halBaseSnapshot(linkPresent = true)
        val b1 = FakeBackend(snapshot = Result.success(stuck))
        val h1 = harness(backend = b1, store = FakeStore(listOf(item)))
        assertTrue(h1.controller.startSharing(listOf(item)).startsWith("Error"))
        assertFalse(b1.log.any { it.startsWith("turnOn") })

        // Normal MTP baseline:
        val mtp = halBaseSnapshot(transferLink = true, vidPid = "0x2717:0xff40")
        val b2 = FakeBackend(snapshot = Result.success(mtp))
        val h2 = harness(backend = b2, store = FakeStore(listOf(item)))
        assertTrue(h2.controller.startSharing(listOf(item)).startsWith("Error"))
        assertFalse(b2.log.any { it.startsWith("turnOn") })
    }


    // ---------- R01 热插拔与自动补救严格规则回归测试 ----------

    @Test
    fun T01_ejectingLastImageInHalSharingKeepsSwitchAndNeverShowsRecovery() = runBlocking {
        val item = iso("a", "/storage/emulated/0/a.iso", selected = true)
        val started = halBaseSnapshot(
            linkPresent = true, udcBound = true, vendor = "mass_storage",
            luns = listOf(LunFact("0", "/storage/emulated/0/a.iso", true, true)),
            vidPid = "0x05c6:0x9015"
        )
        val backend = FakeBackend(snapshot = Result.success(started))
        val assocStore = FakeAssociations().apply {
            set = MountAssociationSet(
                bootId = BOOT,
                associations = listOf(
                    MountAssociation(item.id, "/storage/emulated/0/a.iso", "g1", "mass_storage.0", "0",
                        listOf("/storage/emulated/0/a.iso"), true, true, BOOT)
                )
            )
        }
        val h = harness(backend = backend, store = FakeStore(listOf(item)), associations = assocStore)
        h.controller.refresh()
        assertTrue("开启后的正常共享不得产生 recoveryRequired", !h.controller.state.value.recoveryRequired)
        assertFalse(h.controller.state.value.recoveryPending)

        val r = h.controller.ejectSelected(item)
        assertEquals("Success:0", r)
        val s = h.controller.state.value
        assertTrue("弹出最后一个镜像后仍是正常共享", s.isSharing)
        assertFalse("正常空共享绝不能显示恢复入口", s.recoveryRequired)
        assertFalse(s.recoveryPending)
        assertFalse(backend.log.contains("turnOff") || backend.log.contains("recoverOff"))
    }

    @Test
    fun T03_adbLinkPresentButUdcUnboundIsNotConsideredRestored() = runBlocking {
        val notBound = halBaseSnapshot(vendor = "", linkPresent = false, udcBound = false, adbLink = true)
        val backend = FakeBackend(snapshot = Result.success(notBound))
        val realB = object : UsbBackend {
            override suspend fun readSnapshot(timeoutMs: Long?): Result<UsbGadgetSnapshot> = Result.success(notBound)
            override suspend fun turnOnGadget(request: UsbPlanRequest): String = "Success"
            override suspend fun turnOffGadget(request: UsbStopRequest): String = "Error: USB mode did not restore cleanly"
            override suspend fun mountItem(item: DiskItem, timeoutMs: Long?): String = "Success:0"
            override suspend fun ejectItem(lunId: String, timeoutMs: Long?): String = "Success:$lunId"
            override suspend fun forceEjectItem(lunId: String, timeoutMs: Long?): String = "Success:$lunId"
        }
        val c = UsbStorageController(realB, FakeStore(), FakeAssociations(), FakeFileOps(), { 2 }, { BOOT })
        val r = c.recoverUsbMode()
        assertTrue("UDC 未绑定时不得判恢复成功", r.startsWith("Error"))
        assertFalse(c.state.value.busy)
    }

    @Test
    fun T05_vendorMassStorageWithoutLinksAfterRestartOffersRecoveryAndSucceeds() = runBlocking {
        val leftoverVendor = halBaseSnapshot(vendor = "mass_storage", linkPresent = false, udcBound = false)
        val restored = halBaseSnapshot(vendor = "", linkPresent = false, udcBound = true)
        val backend = FakeBackend(snapshot = Result.success(leftoverVendor))
                backend.turnOffResultsQueue += "Success" to Result.success(restored)
        val h = harness(backend = backend)
        h.controller.refresh()
        assertTrue("App 重启后残留 vendor=mass_storage 即使链接没了也要识别恢复需求", h.controller.state.value.recoveryRequired)

        assertEquals("Success", h.controller.recoverUsbMode())
        assertFalse(h.controller.state.value.recoveryRequired)
        assertEquals(1, backend.recoverOffCalls)
    }

    @Test
    fun T06_requestedImageAButKernelReportsBIsRejectedNotAssociated() = runBlocking {
        val a = iso("a", "/storage/emulated/0/a.iso", selected = true)
        val afterTurnOn = sharingSnapshot(LunFact("0", "/storage/emulated/0/b.iso", true, true))
        val b = FakeBackend(snapshotAfterTurnOn = Result.success(afterTurnOn))
        val h = harness(backend = b, store = FakeStore(listOf(a)))
        val r = h.controller.startSharing(listOf(a))
        assertTrue(r.startsWith("Error"))
        assertTrue("请求 A 回读 B 绝不能建立 A 的关联", h.associations.set.associations.isEmpty())
    }

    @Test
    fun T07_requestedStoragePathAndKernelFuseZeroPathAreRecognizedAsSameFile() = runBlocking {
        val a = iso("a", "/storage/emulated/0/a.iso", selected = true)
        val afterTurnOn = sharingSnapshot(LunFact("0", "/0/a.iso", true, true))
        val b = FakeBackend(snapshotAfterTurnOn = Result.success(afterTurnOn))
        val h = harness(backend = b, store = FakeStore(listOf(a)))
        val r = h.controller.startSharing(listOf(a))
        assertEquals("Success", r)
        assertEquals(a.id, h.associations.set.associations.single().itemId)
    }

    @Test
    fun closeErrorButReadOnlySnapshotAlreadyCleanReturnsSuccessWithZeroRecovery() = runBlocking {
        val sharing = halBaseSnapshot(vendor = "mass_storage", linkPresent = true, udcBound = true)
        val clean = halBaseSnapshot(vendor = "", linkPresent = false, udcBound = true)
        val backend = FakeBackend(snapshot = Result.success(sharing))
        backend.turnOffResultsQueue += "Error: USB mode did not restore cleanly" to Result.success(clean)
        val h = harness(backend = backend)

        assertEquals("Success", h.controller.stopSharing())
        assertEquals("脚本 Error 但最终快照已恢复时，绝不能触发补救写入", 1, backend.log.count { it == "turnOff" })
        assertEquals(0, backend.recoverOffCalls)
        assertFalse(h.controller.state.value.recoveryRequired)
    }

    @Test
    fun closeFirstReadDirtyButSecondReadCleanReturnsSuccessWithZeroRecovery() = runBlocking {
        val sharing = halBaseSnapshot(vendor = "mass_storage", linkPresent = true, udcBound = true)
        val mid = halBaseSnapshot(vendor = "mass_storage", linkPresent = true, udcBound = false)
        val clean = halBaseSnapshot(vendor = "", linkPresent = false, udcBound = true)
        val backend = FakeBackend(snapshot = Result.success(sharing))
        val h = harness(backend = backend)
        backend.turnOffResultsQueue += "Error: USB mode did not restore cleanly" to Result.success(mid)
        h.backend.snapshotResponses += listOf(
            Result.success(sharing),
            Result.success(mid),
            Result.success(clean)
        )
        assertEquals("Success", h.controller.stopSharing())
        assertEquals(1, backend.log.count { it == "turnOff" })
        assertEquals(0, backend.recoverOffCalls)
    }

    @Test
    fun halPersistentFailureTriggersExactlyOneAutoRemedyAndStops() = runBlocking {
        val sharing = halBaseSnapshot(vendor = "mass_storage", linkPresent = true, udcBound = true)
        val stuckAfterFirst = halBaseSnapshot(vendor = "", linkPresent = true, udcBound = false)
        val backend = FakeBackend(snapshot = Result.success(sharing))
        backend.turnOffResultsQueue += "Error: USB mode did not restore cleanly" to Result.success(stuckAfterFirst)
        backend.turnOffResultsQueue += "Error: USB mode did not restore cleanly" to Result.success(stuckAfterFirst)
        val h = harness(backend = backend)

        val r = h.controller.stopSharing()
        assertTrue(r.startsWith("Error"))
        assertEquals(1, backend.log.count { it == "turnOff" })
        assertEquals("自动补救最多执行一次，失败后不得继续重试", 1, backend.recoverOffCalls)
        assertTrue(h.controller.state.value.recoveryRequired)
        assertFalse(h.controller.state.value.busy)
    }

    @Test
    fun hostLockedMediaNeverRunsTurnOffOrRemedy() = runBlocking {
        val sharing = halBaseSnapshot(vendor = "mass_storage", linkPresent = true, udcBound = true,
            luns = listOf(LunFact("0", "/a.iso", true, true)))
        val b = FakeBackend(snapshot = Result.success(sharing), ejectResults = mutableListOf("Error: Host locked this LUN"))
        val h = harness(backend = b)
        assertTrue(h.controller.stopSharing().startsWith("Error"))
        assertFalse(b.log.contains("turnOff"))
        assertEquals(0, b.recoverOffCalls)
    }

    @Test
    fun explicitRecoverFailureDoesNotNestAnotherAutoRetry() = runBlocking {
        val broken = halBaseSnapshot(vendor = "mass_storage", linkPresent = true, udcBound = false)
        val b = FakeBackend(snapshot = Result.success(broken), turnOffResult = "Error: USB mode did not restore cleanly")
        val h = harness(backend = b)
        assertTrue(h.controller.recoverUsbMode().startsWith("Error"))
        assertEquals(1, b.recoverOffCalls)
        assertEquals(0, b.log.count { it == "turnOff" })
    }

    @Test
    fun legacyCloseFailureDoesNotAutoRemedy() = runBlocking {
        val legacySharing = UsbGadgetSnapshot(true, true, "configured", listOf(LunFact("0", "/a.iso", true, true)), halManaged = false)
        val legacyBroken = UsbGadgetSnapshot(false, true, "", emptyList(), halManaged = false)
        val b = FakeBackend(snapshot = Result.success(legacySharing))
        b.turnOffResultsQueue += "Error: USB config did not restore cleanly" to Result.success(legacyBroken)
        val h = harness(backend = b)
        val r = h.controller.stopSharing()
        assertTrue(r.startsWith("Error"))
        assertEquals("Legacy 关闭失败不得额外触发自动拓扑补救", 1, b.log.count { it == "turnOff" })
        assertEquals(0, b.recoverOffCalls)
    }

    @Test
    fun cleanupResidualWhileSharingEjectsOnlyUnclaimedWithoutTouchingTurnOff() = runBlocking {
        val itemA = iso("a", "/a.iso", selected = true)
        val snap = sharingSnapshot(LunFact("0", "/a.iso", true, true), LunFact("1", "/extra.iso", true, true))
            .copy(halManaged = true, vendorUsbConfig = "mass_storage")
        val b = FakeBackend(snapshot = Result.success(snap))
        val assocStore = FakeAssociations().apply {
            set = MountAssociationSet(
                bootId = BOOT,
                associations = listOf(
                    MountAssociation(itemA.id, "/a.iso", "g1", "mass_storage.0", "0", listOf("/a.iso"), true, true, BOOT)
                )
            )
        }
        val h = harness(backend = b, store = FakeStore(listOf(itemA)), associations = assocStore)
        assertEquals("Success", h.controller.cleanupResidualAndRecover())
        assertEquals(listOf("eject:1"), b.log.filter { it.startsWith("eject:") })
        assertFalse("正在共享时清理额外残留绝不能关闭共享", b.log.contains("turnOff") || b.log.contains("recoverOff"))
        assertTrue(h.controller.state.value.isSharing)
    }

    @Test
    fun cleanupResidualWhenNotSharingEjectsOnlyWithoutReconfiguringUsbMode() = runBlocking {
        val dirty = halBaseSnapshot(vendor = "mass_storage", linkPresent = true, udcBound = false,
            luns = listOf(LunFact("0", "/x.iso", true, true)))
        val b = FakeBackend(snapshot = Result.success(dirty), ejectResults = mutableListOf("Success:0"))
        val h = harness(backend = b)
        assertEquals("Success", h.controller.clearResidualMedia())
        assertEquals(listOf("snapshot", "eject:0", "snapshot"), b.log)
        assertEquals(0, b.recoverOffCalls)
    }

    @Test
    fun refreshAndStartupPerformZeroUsbWrites() = runBlocking {
        val normal = halBaseSnapshot(vendor = "", linkPresent = false, udcBound = true)
        val b = FakeBackend(snapshot = Result.success(normal))
        val h = harness(backend = b)
        h.controller.refresh()
        h.controller.refresh()
        assertTrue(b.log.none { it.startsWith("turnOn") || it.startsWith("turnOff") || it.startsWith("recoverOff") || it.startsWith("eject") })
    }

    // ---------- 第三轮审查回归测试 N01–N14 ----------

    @Test
    fun N01_halStartPassesSharedRemainingBudgetNotNullOrLegacy60s() = runBlocking {
        val item = iso("a", "/a.iso", selected = true)
        val clean = halBaseSnapshot()
        val started = halBaseSnapshot(vendor = "mass_storage", linkPresent = true, udcBound = true,
            luns = listOf(LunFact("0", "/a.iso", true, true)), vidPid = "0x05c6:0x9015")
        val b = FakeBackend(snapshot = Result.success(clean), snapshotAfterTurnOn = Result.success(started))
        val h = harness(backend = b, store = FakeStore(listOf(item)))
        val r = h.controller.startSharing(listOf(item))
        assertEquals("Success", r)
        val t = b.lastTurnOnTimeoutMs
        assertTrue("HAL 开启必须传非空超时，实际=$t", t != null && t in 1L..15_000L)
        assertTrue("HAL 开启不得回退 Legacy 60s", t!! < 60_000L)
        val cs = b.lastTurnOnBudgetCs
        assertTrue("HAL 开启必须传共享脚本预算 budgetCs，实际=$cs", cs != null && cs in 1L..1500L)
    }

    @Test
    fun N01b_legacyStartUsesLegacyBudgetNotHal15s() = runBlocking {
        val item = iso("a", "/a.iso", selected = true)
        val clean = UsbGadgetSnapshot(false, false, "", emptyList(), halManaged = false)
        val started = sharingSnapshot(LunFact("0", "/a.iso", true, true))
        val b = FakeBackend(snapshot = Result.success(clean), snapshotAfterTurnOn = Result.success(started))
        val h = harness(backend = b, store = FakeStore(listOf(item)))
        assertEquals("Success", h.controller.startSharing(listOf(item)))
        assertEquals(60_000L, b.lastTurnOnTimeoutMs)
    }

    @Test
    fun N05_closeFailsWithUdcStillBoundAndLinkLeftoverAndVendorEmptyIsRemediedAndOffersEntry() = runBlocking {
        val sharing = halBaseSnapshot(vendor = "mass_storage", linkPresent = true, udcBound = true)
        val stuck = halBaseSnapshot(vendor = "", linkPresent = true, udcBound = true)
        val clean = halBaseSnapshot(vendor = "", linkPresent = false, udcBound = true)
        val b = FakeBackend(snapshot = Result.success(sharing), turnOffResult = "Error: USB mode did not restore cleanly")
        b.turnOffResultsQueue += "Error: USB mode did not restore cleanly" to Result.success(stuck)
        b.turnOffResultsQueue += "Success" to Result.success(clean)
        val h = harness(backend = b)

        val r1 = h.controller.stopSharing()
        // With enough budget the one auto-remedy succeeds immediately; to test fallback entry,
        // run a variant where recover also fails once:
        assertEquals("Success", r1)
        assertFalse(h.controller.state.value.recoveryRequired)
        assertEquals("恰好触发 1 次受控恢复补救，不能无限重试", 1, b.recoverOffCalls)

        // Now variant where recovery also fails -> recoveryRequired entry must remain visible
        // even though UDC is bound and link is still present, and refresh must not wipe it.
        val stuckB = FakeBackend(snapshot = Result.success(sharing), turnOffResult = "Error: USB mode did not restore cleanly")
        stuckB.turnOffResultsQueue += "Error: USB mode did not restore cleanly" to Result.success(stuck)
        stuckB.turnOffResultsQueue += "Error: USB mode did not restore cleanly" to Result.success(stuck)
        val h2 = harness(backend = stuckB)
        val rFail = h2.controller.stopSharing()
        assertTrue(rFail.startsWith("Error"))
        assertEquals(1, stuckB.recoverOffCalls)
        assertTrue("关闭失败残留链接时即使 UDC 绑定 sharing=true 也必须有恢复入口", h2.controller.state.value.recoveryRequired)
        h2.controller.refresh()
        assertTrue("只读 refresh 不得抹掉真实失败标记", h2.controller.state.value.recoveryRequired)
        // Explicit manual recover works and does NOT nest another auto-remedy:
        stuckB.afterRecoverSnapshot = Result.success(clean)
        stuckB.turnOffResult = "Success"
        assertEquals("Success", h2.controller.recoverUsbMode())
        assertFalse(h2.controller.state.value.recoveryRequired)
    }

    @Test
    fun N06_closeEndsWithOnlyAdbLinkButPidFf48TriggersOneAutoRemedy() = runBlocking {
        val sharing = halBaseSnapshot(vendor = "mass_storage", linkPresent = true, udcBound = true)
        val pidMismatch = halBaseSnapshot(vendor = "", linkPresent = false, udcBound = true, adbLink = true, vidPid = "0x18d1:0xff48")
        val clean = halBaseSnapshot(vendor = "", linkPresent = false, udcBound = true, vidPid = "0x18d1:0x4e11")
        val b = FakeBackend(snapshot = Result.success(sharing))
        b.turnOffResultsQueue += "Error: USB mode did not restore cleanly" to Result.success(pidMismatch)
        b.turnOffResultsQueue += "Success" to Result.success(clean)
        val h = harness(backend = b)
        assertEquals("Success", h.controller.stopSharing())
        assertEquals("无链接但 PID=ff48 错位必须在本次关闭内补救恰好一次", 1, b.recoverOffCalls)
    }

    @Test
    fun N07_legacyCloseScriptErrorNeverOverriddenToSuccessEvenWhenLinksGone() = runBlocking {
        val legacySharing = UsbGadgetSnapshot(true, true, "configured", listOf(LunFact("0", "/a.iso", true, true)), halManaged = false)
        val linksGoneUnbound = UsbGadgetSnapshot(false, false, "", emptyList(), halManaged = false)
        val b = FakeBackend(snapshot = Result.success(legacySharing))
        b.turnOffResultsQueue += "Error: USB config did not restore cleanly" to Result.success(linksGoneUnbound)
        val h = harness(backend = b)
        val r = h.controller.stopSharing()
        assertTrue("Legacy 脚本报错绝不可改判 Success", r.startsWith("Error"))
        assertEquals(0, b.recoverOffCalls)
        assertTrue(h.controller.state.value.recoveryRequired)
        h.controller.refresh()
        assertTrue("链接消失不能清除 Legacy 恢复失败记录", h.controller.state.value.recoveryRequired)
        assertEquals(0, b.recoverOffCalls)
        b.turnOffResultsQueue += "Success" to Result.success(UsbGadgetSnapshot(true, false, "configured", emptyList()))
        assertEquals("Success", h.controller.recoverUsbMode())
        assertEquals(1, b.recoverOffCalls)
        assertFalse(h.controller.state.value.recoveryRequired)
    }

    @Test
    fun legacyUnboundAfterEarlyCloseErrorAllowsManualRetryOnly() = runBlocking {
        for (error in listOf("Error: ConfigFS usb_gadget not found", "Error: Another USB operation is still in progress")) {
            val b = FakeBackend(snapshot = Result.success(sharingSnapshot()))
            b.turnOffResultsQueue += error to Result.success(emptySnapshot())
            val c = harness(backend = b).controller
            assertEquals(error, c.stopSharing())
            assertTrue(c.state.value.recoveryRequired)
            c.refresh()
            assertTrue(c.state.value.recoveryRequired)
            assertEquals(0, b.recoverOffCalls)
            b.turnOffResultsQueue += "Success" to Result.success(UsbGadgetSnapshot(true, false, "configured", emptyList()))
            assertEquals("Success", c.recoverUsbMode())
            assertEquals(1, b.recoverOffCalls)
            assertFalse(c.state.value.recoveryRequired)
        }
    }

    @Test
    fun failedCloseAndFailedReadDeferRecoveryUntilTrustedRefresh() = runBlocking {
        val error = "Error: ConfigFS usb_gadget not found"
        val b = FakeBackend(snapshot = Result.success(sharingSnapshot()))
        b.turnOffResultsQueue += error to Result.failure(IllegalStateException("configfs unavailable"))
        val c = harness(backend = b).controller

        assertTrue(c.stopSharing().startsWith("Error"))
        assertFalse(c.state.value.snapshotOk)
        assertFalse(c.state.value.recoveryRequired)
        c.refresh()
        assertFalse(c.state.value.recoveryRequired)
        b.snapshot = Result.success(emptySnapshot())
        c.refresh()
        assertTrue("重新核验确认 UDC 未绑定后应允许手动恢复", c.state.value.recoveryRequired)
        assertEquals(0, b.recoverOffCalls)
        b.turnOffResultsQueue += "Success" to Result.success(UsbGadgetSnapshot(true, false, "configured", emptyList()))
        assertEquals("Success", c.recoverUsbMode())
        assertEquals(1, b.recoverOffCalls)
        assertFalse(c.state.value.recoveryRequired)
    }

    @Test
    fun failedSecondHalReadNeverWritesOnRefresh() = runBlocking {
        val b = FakeBackend(turnOffResult = "Error: USB mode did not restore cleanly")
        val unbound = halBaseSnapshot(udcBound = false)
        b.snapshotResponses += listOf(
            Result.success(halBaseSnapshot(vendor = "mass_storage", linkPresent = true)),
            Result.success(unbound),
            Result.failure(IllegalStateException("second read failed"))
        )
        val c = harness(backend = b).controller
        assertEquals("Error: Could not verify USB state", c.stopSharing())
        assertFalse(c.state.value.snapshotOk)
        assertFalse(c.state.value.recoveryRequired)
        b.snapshot = Result.success(unbound)
        c.refresh()
        assertTrue(c.state.value.recoveryRequired)
        b.snapshot = Result.success(halBaseSnapshot())
        c.refresh()
        assertFalse(c.state.value.recoveryRequired)
        assertEquals(0, b.recoverOffCalls)
        assertEquals(1, b.log.count { it == "turnOff" })
    }

    @Test
    fun healthyLegacyRefreshDiscardsUnverifiedEarlyCloseFailure() = runBlocking {
        val b = FakeBackend(snapshot = Result.success(sharingSnapshot()))
        b.turnOffResultsQueue += "Error: Another USB operation is still in progress" to
            Result.failure(IllegalStateException("lost snapshot"))
        val c = harness(backend = b).controller
        assertTrue(c.stopSharing().startsWith("Error"))
        b.snapshot = Result.success(UsbGadgetSnapshot(true, false, "configured", emptyList(), adbLinkPresent = true))
        c.refresh()
        assertFalse(c.state.value.recoveryRequired)
        b.snapshot = Result.success(emptySnapshot())
        c.refresh()
        assertFalse(c.state.value.recoveryRequired)
        assertEquals(0, b.recoverOffCalls)
    }

    @Test
    fun legacyIdleWithoutFailedCloseDoesNotRequestRecovery() = runBlocking {
        val b = FakeBackend(snapshot = Result.success(emptySnapshot()))
        val c = harness(backend = b).controller
        c.refresh()
        assertFalse(c.state.value.recoveryRequired)
        assertEquals("Success", c.stopSharing())
        assertTrue(b.log.all { it == "snapshot" })
    }

    private fun legacyDanglingSnapshot(form: String = "FFS_DANGLING") = UsbGadgetSnapshot(
        udcBound = true,
        managedLinkPresent = false,
        udcState = "configured",
        luns = listOf(LunFact("0", "", false, false)),
        halManaged = false,
        adbLinkPresent = true,
        transferLinkPresent = true,
        vidPid = "0x2717:0xff40",
        mtpLinkForm = form,
        mtpLinkCount = if (form == "MIXED") 1 else 0,
        otherFunctionPresent = form == "MIXED"
    )

    @Test
    fun legacyDanglingLinkExposesAnomalyDiagnosisAndControlledRecoveryWithoutRelaxingStart() = runBlocking {
        for (form in listOf("FFS_DANGLING", "MIXED")) {
            val broken = legacyDanglingSnapshot(form)
            val cleaned = broken.copy(mtpLinkForm = "NONE", transferLinkPresent = false)
            val b = FakeBackend(snapshot = Result.success(broken)).apply {
                afterRecoverSnapshot = Result.success(cleaned)
            }
            val c = harness(backend = b, store = FakeStore(listOf(iso("a", "/a.iso", selected = true)))).controller
            c.refresh()

            val s = c.state.value
            assertTrue("断链异常标志必须置位（$form）", s.legacyLinkAnomaly)
            assertFalse("普通 recoveryRequired 语义保持不变", s.recoveryRequired)
            assertEquals("Error: Unsupported USB baseline", s.startBlockReason)
            assertEquals("开启白名单不放宽", "Error: Unsupported USB baseline", c.startSharing())
            assertTrue("开启被拒不得写设备", b.log.all { it == "snapshot" })

            assertEquals("用户显式恢复 USB 模式必须成功", "Success", c.recoverUsbMode())
            assertTrue("Legacy 恢复必须走 recover=true 的 turnOff 请求", b.log.contains("recoverOff"))
            assertEquals(UsbRestoreTarget.LEGACY, b.lastTurnOffTarget)
            assertEquals(true, b.lastTurnOffRecoverFlag)
            assertNull(b.lastTurnOffMtpRestore)
            assertFalse("断链清理完成后异常标记消除", c.state.value.legacyLinkAnomaly)
            assertFalse(c.state.value.isSharing)
        }
    }

    @Test
    fun legacyDanglingRecoveryRejectsFalseSuccessThatStillLeavesDanglingLink() = runBlocking {
        val broken = legacyDanglingSnapshot()
        // 脚本谎报 Success 但快照里断链仍在：isRestored 必须判失败，不能报 Success。
        val b = FakeBackend(snapshot = Result.success(broken), turnOffResult = "Success").apply {
            afterRecoverSnapshot = Result.success(broken)
        }
        val c = harness(backend = b).controller
        c.refresh()
        assertTrue(c.recoverUsbMode().startsWith("Error"))
        assertTrue(c.state.value.legacyLinkAnomaly)
    }

    @Test
    fun N08_legacyResidualEjectUsesNormalEjectWithoutTurnOffScript() = runBlocking {
        val dirtyLink = UsbGadgetSnapshot(false, true, "", listOf(LunFact("0", "/x.iso", true, true)), halManaged = false)
        val b2 = FakeBackend(snapshot = Result.success(dirtyLink), ejectResults = mutableListOf("Success:0"))
        val h2 = harness(backend = b2)
        val r = h2.controller.clearResidualMedia()
        assertEquals("Success", r)
        assertEquals(0, b2.recoverOffCalls)
        assertTrue(b2.log.contains("eject:0"))
    }

    @Test
    fun N10_explicitRecoverDoesNotEjectNewlyAppearedMediaAndReportsRefreshedState() = runBlocking {
        val noMediaBroken = halBaseSnapshot(vendor = "", linkPresent = true, udcBound = false)
        val withNewMedia = halBaseSnapshot(vendor = "mass_storage", linkPresent = true, udcBound = true,
            luns = listOf(LunFact("0", "/new.iso", true, true)), vidPid = "0x05c6:0x9015")
        val b = FakeBackend(snapshot = Result.success(noMediaBroken))
        b.snapshotResponses += listOf(Result.success(noMediaBroken), Result.success(withNewMedia))
        b.snapshot = Result.success(withNewMedia)
        val h = harness(backend = b)
        h.controller.refresh()
        // Simulate new media appearing while waiting for lock / before recover:
        b.snapshot = Result.success(withNewMedia)
        b.snapshotResponses.clear()
        b.snapshotResponses += listOf(Result.success(withNewMedia))
        val r = h.controller.recoverUsbMode()
        assertTrue("获得锁后发现新介质应停止恢复并提示，实际=$r", r.startsWith("Error"))
        assertFalse("恢复分支绝不可弹出刚出现的有效介质", b.log.any { it.startsWith("eject:") })
        assertFalse(h.controller.state.value.recoveryRequired)
        assertEquals(0, b.recoverOffCalls)
    }

    @Test
    fun N12_singleMountRequestedAReportsBIsRejected() = runBlocking {
        val itemA = iso("a", "/storage/emulated/0/a.iso", selected = false)
        val b = FakeBackend(
            snapshot = Result.success(sharingSnapshot()),
            mountResult = "Success:0",
            snapshotAfterMount = Result.success(sharingSnapshot(LunFact("0", "/storage/emulated/0/b.iso", true, true)))
        )
        val h = harness(backend = b, store = FakeStore(listOf(itemA)))
        val r = h.controller.mountSelected(itemA)
        assertEquals("Error: Could not confirm the image was mounted", r)
        assertTrue("单项挂载请求 A 回读 B 不得建立关联", h.associations.set.associations.isEmpty())
    }

    @Test
    fun N12b_singleMountFuseAliasIsAccepted() = runBlocking {
        val itemA = iso("a", "/storage/emulated/0/a.iso", selected = false)
        val b = FakeBackend(
            snapshot = Result.success(sharingSnapshot()),
            mountResult = "Success:0",
            snapshotAfterMount = Result.success(sharingSnapshot(LunFact("0", "/0/a.iso", true, true)))
        )
        val h = harness(backend = b, store = FakeStore(listOf(itemA)))
        assertEquals("Success:0", h.controller.mountSelected(itemA))
        assertEquals(1, h.associations.set.associations.size)
    }

    @Test
    fun exhaustedStopDoesNotStartANewFifteenSecondSnapshot() = runBlocking {
        val b = FakeBackend(snapshot = Result.success(halBaseSnapshot(vendor = "mass_storage", linkPresent = true)))
        var now = 0L
        val c = UsbStorageController(b, FakeStore(), FakeAssociations(), FakeFileOps(), { 1 }, { BOOT },
            nanoTime = { now.also { now = 14_200_000_000L } })
        assertTrue(c.stopSharing().startsWith("Error"))
        assertEquals(800L, b.lastSnapshotTimeoutMs)
        assertEquals(listOf("snapshot", "snapshot"), b.log)
        assertFalse(c.state.value.busy)
    }

    @Test
    fun staleRecoveryNeverStopsNormalEmptySharingOrMtp() = runBlocking {
        for (fresh in listOf(halBaseSnapshot(vendor = "mass_storage", linkPresent = true),
            halBaseSnapshot(transferLink = true), sharingSnapshot())) {
            val b = FakeBackend(snapshot = Result.success(fresh))
            assertEquals("Success", harness(backend = b).controller.recoverUsbMode())
            assertEquals(listOf("snapshot"), b.log)
        }
    }

    @Test
    fun closeDuringSystemMtpSwitchDoesNotOfferRecoveryOrRetry() = runBlocking {
        val b = FakeBackend(snapshot = Result.success(halBaseSnapshot(vendor = "mass_storage", linkPresent = true)))
        b.turnOffResultsQueue += "Error: USB mode did not restore cleanly" to
            Result.success(halBaseSnapshot(transferLink = true, vidPid = "0x2717:0xff48"))
        val c = harness(backend = b).controller
        c.stopSharing()
        assertFalse(c.state.value.recoveryRequired)
        assertTrue(c.state.value.unsupportedHalBaseline)
        assertEquals(0, b.recoverOffCalls)
    }

    @Test
    fun noSecondWriterAfterTimeoutOrBusyLock() = runBlocking {
        for (error in listOf("Error: Script timed out after 7500ms", "Error: Another USB operation is still in progress")) {
            val b = FakeBackend(snapshot = Result.success(halBaseSnapshot(vendor = "mass_storage", linkPresent = true)))
            b.turnOffResultsQueue += error to Result.success(halBaseSnapshot(linkPresent = true))
            val c = harness(backend = b).controller
            assertEquals(error, c.stopSharing())
            assertEquals(0, b.recoverOffCalls)
            assertTrue(c.state.value.recoveryRequired)
        }
    }

    @Test
    fun hotPlugWhilePendingDoesNotMakeCleanupEjectAssociatedMedia() = runBlocking {
        val item = iso("a", "/a.iso", selected = true)
        val snap = halBaseSnapshot(linkPresent = true, vendor = "", luns = listOf(
            LunFact("0", "/a.iso", true, true), LunFact("1", "/extra.iso", true, true)
        ))
        val assoc = FakeAssociations()
        val b = FakeBackend(snapshot = Result.success(snap))
        b.snapshotResponses += Result.success(snap.copy(luns = emptyList()))
        val c = harness(backend = b, store = FakeStore(listOf(item)), associations = assoc).controller
        c.refresh()
        assertTrue(c.state.value.recoveryRequired)
        assoc.record(MountAssociation(item.id, "/a.iso", "g1", "mass_storage.0", "0", listOf("/a.iso"), true, true, BOOT))
        b.log.clear()
        assertEquals("Success", c.cleanupResidualAndRecover())
        assertEquals(listOf("snapshot", "eject:1", "snapshot"), b.log)
        assertEquals("0", c.lunIdOf(item))
        assertFalse(c.state.value.recoveryRequired)
    }

    @Test
    fun foreignFunctionAfterCloseNeverTriggersReconfiguration() = runBlocking {
        val b = FakeBackend(snapshot = Result.success(halBaseSnapshot(vendor = "mass_storage", linkPresent = true)))
        b.turnOffResultsQueue += "Error: USB mode did not restore cleanly" to
            Result.success(halBaseSnapshot().copy(otherFunctionPresent = true))
        val c = harness(backend = b).controller
        assertTrue(c.stopSharing().startsWith("Error"))
        assertEquals(0, b.recoverOffCalls)
        assertFalse(c.state.value.recoveryRequired)
        assertTrue(c.state.value.unsupportedHalBaseline)
    }

    @Test
    fun firstReadShowingMtpBlocksAutomaticWriteEvenIfSecondIsTransientlyEmpty() = runBlocking {
        val b = FakeBackend(turnOffResult = "Error: USB mode did not restore cleanly")
        b.snapshotResponses += listOf(
            Result.success(halBaseSnapshot(vendor = "mass_storage", linkPresent = true)),
            Result.success(halBaseSnapshot(transferLink = true)),
            Result.success(halBaseSnapshot(udcBound = false, adbLink = false))
        )
        val c = harness(backend = b).controller
        assertTrue(c.stopSharing().startsWith("Error"))
        assertEquals(0, b.recoverOffCalls)
    }

    @Test
    fun missingHalFactsCannotMakeFailedCloseLookLikeLegacySuccess() = runBlocking {
        val b = FakeBackend(snapshot = Result.success(halBaseSnapshot(vendor = "mass_storage", linkPresent = true)))
        b.turnOffResultsQueue += "Success" to Result.success(emptySnapshot())
        assertTrue(harness(backend = b).controller.stopSharing().startsWith("Error"))
        assertEquals(0, b.recoverOffCalls)
    }

    @Test
    fun legacyFailedRestoreIsRetiredWhenSystemTransferResumes() = runBlocking {
        val b = FakeBackend(snapshot = Result.success(sharingSnapshot()))
        b.turnOffResultsQueue += "Error: USB config did not restore cleanly" to Result.success(emptySnapshot())
        val c = harness(backend = b).controller
        assertTrue(c.stopSharing().startsWith("Error"))
        assertTrue(c.state.value.recoveryRequired)
        b.snapshot = Result.success(UsbGadgetSnapshot(true, false, "configured", emptyList(), transferLinkPresent = true))
        c.refresh()
        assertFalse(c.state.value.recoveryRequired)
        assertEquals("Success", c.recoverUsbMode())
        assertEquals(0, b.recoverOffCalls)
    }

    @Test
    fun mixedHalSnapshotsAllowRefreshButNeverEjectOrRecompose() = runBlocking {
        for (vendor in listOf("mass_storage", "mtp", "")) {
            for (bound in listOf(true, false)) {
                val mixed = halBaseSnapshot(vendor = vendor, linkPresent = true, transferLink = true, udcBound = bound,
                    luns = listOf(LunFact("0", "/live.iso", true, true)))
                val b = FakeBackend(snapshot = Result.success(mixed))
                val c = harness(backend = b).controller
                c.refresh()
                assertTrue(c.state.value.usbModeConflict)
                assertFalse(c.state.value.recoveryRequired)
                assertEquals("Error: USB mode conflict", c.stopSharing())
                assertEquals("Error: USB mode conflict", c.cleanupResidualAndRecover())
                assertEquals("Error: USB mode conflict", c.ejectUnassociatedMedia())
                assertEquals("Error: USB mode conflict", c.recoverUsbMode())
                assertTrue(b.log.all { it == "snapshot" })
                assertFalse(c.state.value.busy)
            }
        }
    }

    @Test
    fun transferWithStaleVendorWaitsForClearEvidenceBeforeOfferingRecovery() = runBlocking {
        val mixed = halBaseSnapshot(vendor = "mass_storage", transferLink = true)
        val b = FakeBackend(snapshot = Result.success(mixed))
        val c = harness(backend = b).controller
        c.refresh()
        assertTrue(c.state.value.usbModeConflict)
        assertFalse(c.state.value.recoveryRequired)
        b.snapshot = Result.success(mixed.copy(transferLinkPresent = false))
        c.refresh()
        assertFalse(c.state.value.usbModeConflict)
        assertTrue(c.state.value.recoveryRequired)
        assertFalse(c.state.value.recoveryPending)
        // 共享链接稍后自行就绪时，旧快照不能导致「恢复」误关正常的空共享。
        b.snapshot = Result.success(mixed.copy(transferLinkPresent = false, managedLinkPresent = true))
        assertEquals("Success", c.recoverUsbMode())
        assertFalse(c.state.value.recoveryRequired)
        assertEquals(listOf("snapshot", "snapshot", "snapshot"), b.log)
    }

    @Test
    fun turnOffPassesBudgetCsMatchingProcessTimeoutMargin() = runBlocking {
        val sharing = halBaseSnapshot(vendor = "mass_storage", linkPresent = true, udcBound = true)
        val clean = halBaseSnapshot()
        val b = FakeBackend(snapshot = Result.success(sharing))
        b.turnOffResultsQueue += "Success" to Result.success(clean)
        val h = harness(backend = b)
        assertEquals("Success", h.controller.stopSharing())
        val t = b.lastOffTimeoutMs!!
        val cs = b.lastOffBudgetCs!!
        assertTrue("脚本内部预算必须小于进程超时以留出收尾余量：cs=$cs timeoutMs=$t", cs * 10L < t)
    }
}
