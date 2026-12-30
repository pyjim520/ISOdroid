package io.github.pyjim520.isodroid.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FileTaskGateTest {
    @Test(timeout = 5000)
    fun directoryTaskWaitsForExistingScanAndSkipsResumeScanBeforeItsUsbStep() = runTest {
        val gate = FileTaskGate(Mutex())
        val releaseScan = CompletableDeferred<Unit>()
        val scan = launch { gate.scan { releaseScan.await() } }
        runCurrent()
        var enteredUsbStep = false

        val task = async { gate.run { enteredUsbStep = true } }
        runCurrent()

        assertTrue(gate.busy.value)
        assertFalse(enteredUsbStep)
        gate.scan { error("ON_RESUME scan must not overtake directory acceptance") }
        releaseScan.complete(Unit)
        scan.join()
        assertTrue(task.await())
        assertTrue(enteredUsbStep)
        assertFalse(gate.busy.value)
    }

    @Test(timeout = 5000)
    fun rejectedOverlappingTaskDoesNotClearTheRunningTasksBusyFlag() = runTest {
        val gate = FileTaskGate(Mutex())
        val release = CompletableDeferred<Unit>()
        val first = async { gate.run { release.await() } }
        runCurrent()

        assertFalse(gate.run { error("duplicate file operation") })
        assertTrue(gate.busy.value)
        release.complete(Unit)
        assertTrue(first.await())
        assertFalse(gate.busy.value)
    }

    @Test(timeout = 5000)
    fun exceptionClearsBusyAndAllowsTheNextTask() = runTest {
        val gate = FileTaskGate(Mutex())
        val failure = runCatching { gate.run { error("storage failed") } }

        assertTrue(failure.isFailure)
        assertFalse(gate.busy.value)
        assertTrue(gate.run { })
    }

    @Test(timeout = 5000)
    fun cancellationWhileDrainingScanClearsBusyWithoutCancellingTheScan() = runTest {
        val gate = FileTaskGate(Mutex())
        val release = CompletableDeferred<Unit>()
        val scan = launch { gate.scan { release.await() } }
        runCurrent()
        val task = launch { gate.run { error("cancelled task must not enter USB step") } }
        runCurrent()

        task.cancel()
        task.join()
        assertFalse(gate.busy.value)
        assertTrue(scan.isActive)
        release.complete(Unit)
        scan.join()
        assertTrue(gate.run { })
    }

    // ---------- runScan：需要独占的扫描（「重试」用） ----------

    @Test(timeout = 5000)
    fun runScanHoldsTheFileTaskSoEntriesAreRejectedWhileItRuns() = runTest {
        val gate = FileTaskGate(Mutex())
        val release = CompletableDeferred<Unit>()
        var inside = false
        val retry = async {
            gate.runScan {
                inside = true
                release.await()
            }
        }
        runCurrent()

        assertTrue("重试期间必须置忙，入口点击才会被拒绝", gate.busy.value)
        assertTrue(inside)
        // 这是本次修复的关键：重试扫描期间新的入口点击拿不到所有权，
        // 因此不会改写待执行动作、结果也不会被算到新动作头上。
        assertFalse(gate.run { error("entry must not overtake the retry scan") })
        assertFalse(gate.runScan { error("a second retry must not overtake either") })

        release.complete(Unit)
        assertTrue(retry.await())
        assertFalse(gate.busy.value)
    }

    @Test(timeout = 5000)
    fun runScanExecutesInsideTheFileLock() = runTest {
        val gate = FileTaskGate(Mutex())
        val release = CompletableDeferred<Unit>()
        val blockingScan = launch { gate.scan { release.await() } }
        runCurrent()
        var entered = false
        val retry = async { gate.runScan { entered = true } }
        runCurrent()

        // 排在前面的扫描还持着文件锁：重试不得越过它执行。
        assertFalse(entered)
        release.complete(Unit)
        blockingScan.join()
        assertTrue(retry.await())
        assertTrue(entered)
    }

    @Test(timeout = 5000)
    fun runScanIsRejectedWhileAFileTaskIsRunning() = runTest {
        val gate = FileTaskGate(Mutex())
        val release = CompletableDeferred<Unit>()
        val task = async { gate.run { release.await() } }
        runCurrent()

        assertFalse("已有文件任务在跑时不得插队", gate.runScan { error("must not run") })
        release.complete(Unit)
        assertTrue(task.await())
        assertFalse(gate.busy.value)
    }

    @Test(timeout = 5000)
    fun runScanClearsBusyWhenTheBlockThrows() = runTest {
        val gate = FileTaskGate(Mutex())

        assertTrue(runCatching { gate.runScan { error("scan failed") } }.isFailure)
        assertFalse("异常后必须复位忙碌，否则入口永久不可用", gate.busy.value)
        assertTrue(gate.runScan { })
    }
}
