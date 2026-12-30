package io.github.pyjim520.isodroid.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LibraryGrantTest {
    private val read = 1
    private val write = 2
    private val both = read or write

    @Test(timeout = 5000)
    fun newGrantIsRolledBackWhenSaveFails() = runTest {
        var held = 0
        val failure = IllegalStateException("save failed")
        val result = runCatching {
            commitLibraryGrant(held, both, { held = held or it }, { held = held and it.inv() },
                prune = { error("failed save must keep historical grants") }) {
                throw failure
            }
        }
        assertEquals(failure.javaClass, result.exceptionOrNull()?.javaClass)
        assertEquals(failure.message, result.exceptionOrNull()?.message)
        assertEquals(0, held)
    }

    @Test(timeout = 5000)
    fun historicalReadWriteGrantSurvivesFailedReselection() = runTest {
        // A → B → 再选 A：A 的历史授权不属于这次选择，保存失败也必须保留。
        var held = both
        var released = false
        var saveAttempted = false
        val result = runCatching {
            commitLibraryGrant(held, both, { held = held or it }, { released = true },
                prune = { error("failed save must keep historical grants") }) {
                saveAttempted = true
                error("save failed")
            }
        }
        assertTrue(saveAttempted)
        assertTrue(result.isFailure)
        assertEquals(both, held)
        assertFalse(released)
    }

    @Test(timeout = 5000)
    fun failedUpgradeReleasesOnlyNewWritePermission() = runTest {
        var held = read
        var released = 0
        runCatching {
            commitLibraryGrant(held, both, { held = held or it }, {
                released = it
                held = held and it.inv()
            }, prune = { error("failed save must keep historical grants") }) { error("save failed") }
        }
        assertEquals(write, released)
        assertEquals(read, held)
    }

    @Test(timeout = 5000)
    fun takeFailureDoesNotSaveOrReleaseHistoricalPermission() = runTest {
        val failure = SecurityException("take denied")
        var saved = false
        var released = false
        val result = runCatching {
            commitLibraryGrant(read, both, { throw failure }, { released = true },
                prune = { error("failed take must keep historical grants") }) { saved = true }
        }
        assertEquals(failure.javaClass, result.exceptionOrNull()?.javaClass)
        assertEquals(failure.message, result.exceptionOrNull()?.message)
        assertFalse(saved)
        assertFalse(released)
    }

    @Test(timeout = 5000)
    fun successfulCommitKeepsGrant() = runTest {
        var held = 0
        var saved = false
        commitLibraryGrant(held, both, { held = held or it }, { error("unexpected rollback") }, prune = {}) {
            saved = true
        }
        assertTrue(saved)
        assertEquals(both, held)
    }

    @Test(timeout = 5000)
    fun cancellationBeforeCommitDoesNotTakePermission() = runTest {
        var taken = false
        val task = launch {
            cancel()
            commitLibraryGrant(0, both, { taken = true }, { error("unexpected rollback") },
                prune = { error("cancelled pick must keep historical grants") }) {
                error("unexpected save")
            }
        }
        task.join()
        assertFalse(taken)
    }

    @Test(timeout = 5000)
    fun cancellationDuringSaveCompletesCommitAndKeepsGrant() = runTest {
        val finishSave = CompletableDeferred<Unit>()
        var held = 0
        var saved = false
        var pruned = false
        val task = launch {
            commitLibraryGrant(held, both, { held = held or it }, { held = held and it.inv() },
                prune = { pruned = true }) {
                finishSave.await()
                saved = true
            }
        }
        runCurrent()
        task.cancel()
        finishSave.complete(Unit)
        task.join()
        assertTrue(saved)
        assertTrue(pruned)
        assertEquals(both, held)
    }

    @Test(timeout = 5000)
    fun explicitSaveCancellationRollsBackNewGrant() = runTest {
        var held = read
        val failure = CancellationException("save cancelled")
        val result = runCatching {
            commitLibraryGrant(held, both, { held = held or it }, { held = held and it.inv() },
                prune = { error("failed save must keep historical grants") }) {
                throw failure
            }
        }
        assertEquals(failure.javaClass, result.exceptionOrNull()?.javaClass)
        assertEquals(failure.message, result.exceptionOrNull()?.message)
        assertEquals(read, held)
    }

    @Test(timeout = 5000)
    fun successfulSaveBeforeCancelledIoReturnKeepsGrant() = runTest {
        val io = StandardTestDispatcher(testScheduler, "grant-io")
        var held = 0
        var saved = false
        var pruned = false
        var returned = false
        val task = launch {
            val caller = currentCoroutineContext().job
            withContext(io) {
                commitLibraryGrant(held, both, { held = held or it }, { held = held and it.inv() },
                    prune = { pruned = true }) {
                    saved = true
                    caller.cancel()
                }
            }
            returned = true
        }
        task.join()
        assertTrue(saved)
        assertTrue(pruned)
        assertFalse(returned)
        assertEquals(both, held)
    }

    @Test(timeout = 5000)
    fun rollbackFailurePreservesSaveFailure() = runTest {
        val failure = IllegalStateException("save failed")
        val rollbackFailure = SecurityException("release denied")
        val result = runCatching {
            commitLibraryGrant(0, both, {}, { throw rollbackFailure },
                prune = { error("failed save must keep historical grants") }) { throw failure }
        }
        assertEquals(failure.javaClass, result.exceptionOrNull()?.javaClass)
        assertEquals(failure.message, result.exceptionOrNull()?.message)
        // 协程调试会复制异常并把原异常放入 cause，回滚错误仍必须随主异常传播。
        assertTrue(generateSequence(result.exceptionOrNull()) { it.cause }
            .any { rollbackFailure in it.suppressed })
    }

    @Test(timeout = 5000)
    fun cleanupRunsAfterSuccessfulSave() = runTest {
        val events = mutableListOf<String>()
        commitLibraryGrant(0, both, { events += "take" }, { events += "rollback" },
            prune = { events += "prune" }) { events += "save" }
        assertEquals(listOf("take", "save", "prune"), events)
    }

    @Test(timeout = 5000)
    fun cleanupFailureDoesNotRollbackCommittedGrant() = runTest {
        var held = 0
        var saved = false
        val failure = SecurityException("release denied")
        val result = runCatching {
            commitLibraryGrant(0, both, { held = held or it }, { held = held and it.inv() },
                prune = { throw failure }) { saved = true }
        }
        assertTrue(saved)
        assertEquals(both, held)
        assertEquals(failure.message, result.exceptionOrNull()?.message)
    }

    @Test
    fun onlyObsoleteLibraryTreesAreEligibleForCleanup() {
        val active = "content://com.android.externalstorage.documents/tree/primary%3AImages"
        assertTrue(isUnusedLibraryTree(
            "content://com.android.externalstorage.documents/tree/primary%3ADownload%2FOld", active))
        assertTrue(isUnusedLibraryTree(
            "content://com.android.externalstorage.documents/tree/ABCD-1234%3AOld", active))
        assertFalse(isUnusedLibraryTree(active, active))
        assertFalse(isUnusedLibraryTree(
            "content://com.android.externalstorage.documents/document/primary%3AOld.img", active))
        assertFalse(isUnusedLibraryTree("$active/document/primary%3AImages%2Ftest.img", active))
        assertFalse(isUnusedLibraryTree("$active?query=keep", active))
        assertFalse(isUnusedLibraryTree("$active#fragment", active))
        assertFalse(isUnusedLibraryTree("content://cloud.provider/tree/folder", active))
        assertFalse(isUnusedLibraryTree("content://com.android.externalstorage.documents/tree/bad", active))
    }

    @Test(timeout = 5000)
    fun successfulSwitchClearsAllHistoricalTreesAndKeepsOtherGrants() = runTest {
        val prefix = "content://com.android.externalstorage.documents/"
        val active = "${prefix}tree/primary%3AC"
        val file = "${prefix}document/primary%3Afile.iso"
        val held = mutableMapOf("${prefix}tree/primary%3AA" to both,
            "${prefix}tree/primary%3AB" to read, file to read)
        val snapshot = held.keys.toList()
        commitLibraryGrant(0, both, { held[active] = it }, { held.remove(active) },
            prune = { snapshot.filter { isUnusedLibraryTree(it, active) }.forEach { held.remove(it) } }) {}
        assertEquals(mapOf(active to both, file to read), held)
    }
}
