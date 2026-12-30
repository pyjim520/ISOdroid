package io.github.pyjim520.isodroid.data

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.InternalSerializationApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T22 / T23：安全导入。
 *
 * 断言对象是「I/O 调用序列」：只有序列能证明「源就是库内同一文件时不复制自己」
 * 以及「复制失败只影响本次临时文件」。
 *
 * 全部按**库内文件名**寻址 —— 目标只通过 SAF 树可见，`java.io.File` 在这条
 * 路径上不可用。
 */
@OptIn(InternalSerializationApi::class)
class ImportImageTest {

    private val lib = "/storage/emulated/0/Download/PE"
    private val name = "WinPE 2026.iso"
    private val temp = ".isodroid-tok.part"
    private val uri = "content://com.example.cloud/document/abc"

    private class FakeIo(
        var name: String? = "WinPE 2026.iso",
        var sameFile: Boolean = false,
        var existing: MutableSet<String> = mutableSetOf(),
        var copyResult: String = "Success",
        var publishResult: String = "Success"
    ) : ImportIo {
        val log = mutableListOf<String>()
        val cleaned = mutableListOf<String>()

        override suspend fun sourceName(sourceUri: String): String? {
            log += "name"
            return name
        }

        override suspend fun sourceIsSameFile(sourceUri: String, fileName: String): Boolean {
            log += "same:$fileName"
            return sameFile
        }

        override suspend fun targetExists(fileName: String): Boolean {
            log += "exists:$fileName"
            return fileName in existing
        }

        override suspend fun copyToTemp(sourceUri: String, tempName: String): String {
            log += "copy:$tempName"
            return copyResult
        }

        override suspend fun publish(tempName: String, finalName: String): String {
            log += "publish:$tempName->$finalName"
            return publishResult
        }

        override suspend fun cleanup(tempName: String) {
            log += "cleanup:$tempName"
            cleaned += tempName
        }
    }

    private suspend fun run(io: ImportIo) = importImageSafely(
        io = io,
        libraryPath = lib,
        sourceUri = uri,
        token = "tok"
    )

    // ---------- 成功路径 ----------

    @Test
    fun copyThenPublishThenRegisterAsIso() = runBlocking {
        val io = FakeIo()

        val outcome = run(io).getOrThrow()

        assertEquals(
            listOf("name", "same:$name", "exists:$name", "exists:$temp", "copy:$temp", "publish:$temp->$name"),
            io.log
        )
        assertFalse(outcome.alreadyInLibrary)
        val item = outcome.item
        assertEquals("ISO", item.mode)
        assertEquals("新导入的 ISO 必须显式光盘只读", true, item.cdrom)
        assertEquals(true, item.readOnly)
        assertEquals("$lib/$name", item.path)
        assertEquals(name, item.name)
        assertFalse("导入不得自动选中", item.isSelected)
    }

    @Test
    fun importedImgRegistersAsWritableDisk() = runBlocking {
        val io = FakeIo(name = "data.img")

        val item = run(io).getOrThrow().item

        assertEquals("Disk", item.mode)
        assertEquals("库路径是父目录", lib, item.path)
        assertEquals("imageName 指向最终文件", "$lib/data.img", item.imageName)
        assertFalse(item.cdrom)
    }

    @Test
    fun cloudProviderSourceIsCopiedThrough() = runBlocking {
        // 源是云 provider：没有任何本地路径，只能靠 ContentResolver 复制。
        val io = FakeIo(name = "cloud.iso")

        val item = run(io).getOrThrow().item

        assertEquals("$lib/cloud.iso", item.path)
        assertTrue("复制必须作用于临时文件", io.log.any { it == "copy:$temp" })
    }

    // ---------- T23：已在库内同一文件 ----------

    @Test
    fun sameFileInLibraryIsRegisteredWithoutCopying() = runBlocking {
        val io = FakeIo(sameFile = true)

        val outcome = run(io).getOrThrow()

        assertTrue(outcome.alreadyInLibrary)
        assertEquals("$lib/$name", outcome.item.path)
        assertTrue("不得复制自己", io.log.none { it.startsWith("copy:") })
        assertTrue("不得发布", io.log.none { it.startsWith("publish:") })
    }

    @Test
    fun copyFailureOnlyTouchesThisRunsTempFile() = runBlocking {
        val io = FakeIo(copyResult = "Error: Source stream closed")

        val result = run(io)

        assertEquals("Error: Source stream closed", result.exceptionOrNull()?.message)
        assertEquals("只清理本次临时文件", listOf(temp), io.cleaned)
        assertTrue("失败时不得发布", io.log.none { it.startsWith("publish:") })
    }

    @Test
    fun publishFailureCleansTemp() = runBlocking {
        val io = FakeIo(publishResult = "Error: Publish did not complete")

        val result = run(io)

        assertEquals("Error: Publish did not complete", result.exceptionOrNull()?.message)
        assertEquals(listOf(temp), io.cleaned)
    }

    @Test
    fun staleTempIsCleanedBeforeCopying() = runBlocking {
        val io = FakeIo(existing = mutableSetOf(temp))

        val result = run(io)

        assertTrue(result.isSuccess)
        val cleanupIndex = io.log.indexOf("cleanup:$temp")
        val copyIndex = io.log.indexOfFirst { it.startsWith("copy:") }
        assertTrue(cleanupIndex in 0 until copyIndex)
    }

    // ---------- T22：同名拒绝 ----------

    @Test
    fun sameNameDifferentFileIsRefusedWithoutCopying() = runBlocking {
        val io = FakeIo(existing = mutableSetOf(name))

        val result = run(io)

        assertEquals("Error: Target already exists", result.exceptionOrNull()?.message)
        assertTrue("同名时必须先改名，不得复制", io.log.none { it.startsWith("copy:") })
        assertTrue(io.cleaned.isEmpty())
    }

    // ---------- 源校验 ----------

    @Test
    fun nonImageSourceIsRefusedWithoutAnyIo() = runBlocking {
        for (bad in listOf("notes.txt", "archive.zip", "image.iso.part", "")) {
            val io = FakeIo(name = bad)
            val result = run(io)
            assertTrue("源 '$bad' 必须被拒绝", result.isFailure)
            assertTrue(
                "拒绝时不得复制或发布",
                io.log.none { it.startsWith("copy:") || it.startsWith("publish:") }
            )
        }
    }

    @Test
    fun missingSourceNameIsRefused() = runBlocking {
        val io = FakeIo(name = null)

        val result = run(io)

        assertTrue(result.isFailure)
        assertTrue(io.log.none { it.startsWith("copy:") })
    }

    @Test
    fun unsafeSourceNameIsRefused() = runBlocking {
        val io = FakeIo(name = "../evil.iso")

        val result = run(io)

        assertTrue("路径穿越必须被拒绝", result.isFailure)
        assertTrue(io.log.none { it.startsWith("copy:") })
    }

    @Test
    fun folderQueryFailureReturnsAnErrorWithoutCopying() = runBlocking {
        val fake = FakeIo()
        val io = object : ImportIo by fake {
            override suspend fun targetExists(fileName: String): Boolean = error("folder unavailable")
        }
        assertEquals("folder unavailable", run(io).exceptionOrNull()?.message)
        assertTrue(fake.log.none { it.startsWith("copy:") })
        assertTrue(fake.cleaned.isEmpty())
    }

    @Test
    fun sourceQueryExceptionReturnsFailure() = runBlocking {
        val io = object : ImportIo by FakeIo() {
            override suspend fun sourceName(sourceUri: String): String? = error("source unavailable")
        }
        assertEquals("source unavailable", run(io).exceptionOrNull()?.message)
    }

    @Test
    fun publishExceptionReturnsFailureAndCleansTemp() = runBlocking {
        val fake = FakeIo()
        val io = object : ImportIo by fake {
            override suspend fun publish(tempName: String, finalName: String): String = error("publish failed")
        }
        assertEquals("publish failed", run(io).exceptionOrNull()?.message)
        assertEquals(listOf(temp), fake.cleaned)
    }

    @Test(timeout = 5000)
    fun cancellingImportStillRunsSuspendingCleanup() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var cleaned = false
        val io = object : ImportIo by FakeIo() {
            override suspend fun copyToTemp(sourceUri: String, tempName: String): String {
                started.complete(Unit)
                awaitCancellation()
            }
            override suspend fun cleanup(tempName: String) = withContext(Dispatchers.Default) {
                cleaned = true
            }
        }
        val job = launch(start = CoroutineStart.UNDISPATCHED) { run(io) }
        started.await()
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertTrue("真实取消后仍需完成 IO 清理", cleaned)
    }
}
