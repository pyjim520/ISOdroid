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
        val snapshotResponses = mutableListOf<Result<UsbGadgetSnapshot>>()
        var mountStarted: CompletableDeferred<Unit>? = null
        var mountGate: CompletableDeferred<Unit>? = null

        override suspend fun readSnapshot(): Result<UsbGadgetSnapshot> {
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

        override suspend fun turnOnGadget(selected: List<DiskItem>): String {
            startedItems = selected
            log += "turnOn:${selected.size}"
            return turnOnResult
        }

        override suspend fun turnOffGadget(): String {
            log += "turnOff"
            if (turnOffResult.startsWith("Success")) {
                snapshot = Result.success(emptySnapshot())
                snapshotAfterMount = null
                snapshotAfterTurnOn = null
            }
            return turnOffResult
        }

        override suspend fun mountItem(item: DiskItem): String {
            log += "mount:${item.name}"
            mountStarted?.complete(Unit)
            mountGate?.await()
            return mountResult
        }

        var ejectThrow: Throwable? = null
        override suspend fun ejectItem(lunId: String): String {
            log += "eject:$lunId"
            ejectThrow?.let { throw it }
            val result = ejectResults.removeFirstOrNull() ?: "Success:$lunId"
            if (result.startsWith("Success")) clearMedia(lunId)
            return result
        }

        override suspend fun forceEjectItem(lunId: String): String {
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
        val a = iso("a", "/a.iso")
        val b = iso("b", "/b.iso")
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
                    sharingSnapshot(LunFact("0", "/0/a.iso", true, true), LunFact("1", "", false, false))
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
            Result.success(emptySnapshot()),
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
}
