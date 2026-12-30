package io.github.pyjim520.isodroid.data

import io.github.pyjim520.isodroid.models.DiskItem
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
 * T21 / T22：安全创建。
 *
 * 断言对象是「I/O 调用序列」而不是最终按钮状态 —— 只有序列能证明
 * 「先临时、后发布」以及「失败不留成品」这两件事真的发生了。
 *
 * 全部按库内文件名寻址（库只通过 SAF 树授权可见）。
 */
@OptIn(InternalSerializationApi::class)
class CreateDiskImageTest {

    private val lib = "/storage/emulated/0/Download/PE"
    private val temp = ".isodroid-abc123.part"
    private val finalName = "data.img"

    private class FakeIo(
        var existing: MutableSet<String> = mutableSetOf(),
        var createResult: String = "Success",
        var publishResult: String = "Success"
    ) : DiskImageIo {
        val log = mutableListOf<String>()
        val cleaned = mutableListOf<String>()

        override suspend fun targetExists(fileName: String): Boolean {
            log += "exists:$fileName"
            return fileName in existing
        }

        override suspend fun createTemp(tempName: String, sizeBytes: Long, format: String): String {
            log += "create:$tempName:$sizeBytes:$format"
            return createResult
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

    private suspend fun run(
        io: DiskImageIo,
        name: String = "data",
        sizeBytes: Long = 4_000_000_000L,
        format: String = "exfat"
    ): Result<DiskItem> = createDiskImageSafely(
        io = io,
        libraryPath = lib,
        rawName = name,
        sizeBytes = sizeBytes,
        format = format,
        token = "abc123"
    )

    // ---------- T21：成功路径 ----------

    @Test
    fun successCreatesTempFormatsThenPublishes() = runBlocking {
        val io = FakeIo()

        val item = run(io).getOrThrow()

        assertEquals(
            "顺序必须是：查目标 → 查残留 → 临时格式化 → 发布",
            listOf(
                "exists:$finalName",
                "exists:$temp",
                "create:$temp:4000000000:exfat",
                "publish:$temp->$finalName"
            ),
            io.log
        )
        assertEquals("Disk", item.mode)
        assertEquals("imageName 必须指向最终文件", "$lib/$finalName", item.imageName)
        assertEquals("path 是库目录", lib, item.path)
        assertEquals("data", item.name)
        assertFalse("新镜像不得自动选中", item.isSelected)
        assertFalse(item.cdrom)
        assertEquals(4.0, item.diskSizeGB, 0.0001)
    }

    @Test
    fun tempIsNeverTheFinalTarget() = runBlocking {
        val io = FakeIo()

        run(io)

        val createCall = io.log.first { it.startsWith("create:") }
        assertTrue("truncate/mkfs 只能作用于临时文件", createCall.contains(".part"))
        assertFalse("绝不能直接格式化最终文件", createCall.contains(finalName))
    }

    // ---------- T21：失败不留成品 ----------

    @Test
    fun truncateOrMkfsFailureCleansTempAndReturnsFailure() = runBlocking {
        val io = FakeIo(createResult = "Error: mkfs.exfat failed")

        val result = run(io)

        assertEquals("Error: mkfs.exfat failed", result.exceptionOrNull()?.message)
        assertTrue("失败必须清理临时文件", io.cleaned.contains(temp))
        assertFalse("失败时不得发布", io.log.any { it.startsWith("publish:") })
    }

    @Test
    fun fat32TooSmallIsReportedAndCleaned() = runBlocking {
        val io = FakeIo(createResult = "Error: FAT32_TOO_SMALL")

        val result = run(io, sizeBytes = 10_000_000L, format = "vfat32")

        assertEquals("Error: FAT32_TOO_SMALL", result.exceptionOrNull()?.message)
        assertTrue(io.cleaned.isNotEmpty())
    }

    @Test
    fun publishFailureCleansTempAndReturnsFailure() = runBlocking {
        val io = FakeIo(publishResult = "Error: Target already exists")

        val result = run(io)

        assertEquals("Error: Target already exists", result.exceptionOrNull()?.message)
        assertTrue("发布失败必须清理临时文件", io.cleaned.contains(temp))
    }

    @Test
    fun emptyErrorIsReplacedWithAUsableMessage() = runBlocking {
        val io = FakeIo(createResult = "")

        val result = run(io)

        assertEquals("Error: Could not create disk image", result.exceptionOrNull()?.message)
    }

    // ---------- T22：同名与残留 ----------

    @Test
    fun existingTargetIsRefusedBeforeTouchingAnything() = runBlocking {
        val io = FakeIo(existing = mutableSetOf(finalName))

        val result = run(io)

        assertEquals("Error: Target already exists", result.exceptionOrNull()?.message)
        assertTrue("目标存在时不得创建临时文件", io.log.none { it.startsWith("create:") })
    }

    @Test
    fun staleTempFileIsCleanedBeforeCreating() = runBlocking {
        val io = FakeIo(existing = mutableSetOf(temp))

        val result = run(io)

        assertTrue(result.isSuccess)
        val cleanupIndex = io.log.indexOf("cleanup:$temp")
        val createIndex = io.log.indexOfFirst { it.startsWith("create:") }
        assertTrue("必须先清掉残留临时文件再创建", cleanupIndex in 0 until createIndex)
    }

    // ---------- 名称与尺寸校验 ----------

    @Test
    fun unsafeNamesAreRefusedWithoutAnyIo() = runBlocking {
        for (bad in listOf("", "  ", "../evil", "sub/evil", "a\\b", "a\nb", "data.img")) {
            val io = FakeIo()
            val result = run(io, name = bad)
            assertTrue("名称 '$bad' 必须被拒绝", result.isFailure)
            assertTrue("拒绝时不得发生任何 I/O", io.log.isEmpty())
        }
    }

    @Test
    fun nonPositiveSizeIsRefused() = runBlocking {
        val io = FakeIo()

        val result = run(io, sizeBytes = 0L)

        assertEquals("Error: Disk size must be greater than 0", result.exceptionOrNull()?.message)
        assertTrue(io.log.isEmpty())
    }

    @Test
    fun folderQueryFailureReturnsAnErrorWithoutCreatingTemp() = runBlocking {
        val fake = FakeIo()
        val io = object : DiskImageIo by fake {
            override suspend fun targetExists(fileName: String): Boolean = error("permission expired")
        }
        assertEquals("permission expired", run(io).exceptionOrNull()?.message)
        assertTrue(fake.log.isEmpty())
    }

    @Test
    fun publishExceptionReturnsFailureAndCleansTemp() = runBlocking {
        val fake = FakeIo()
        val io = object : DiskImageIo by fake {
            override suspend fun publish(tempName: String, finalName: String): String = error("publish failed")
        }
        assertEquals("publish failed", run(io).exceptionOrNull()?.message)
        assertEquals(listOf(temp), fake.cleaned)
    }

    @Test(timeout = 5000)
    fun cancellingCreationStillRunsSuspendingCleanup() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var cleaned = false
        val io = object : DiskImageIo by FakeIo() {
            override suspend fun createTemp(tempName: String, sizeBytes: Long, format: String): String {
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

    // ---------- 迁移自旧 AddItemDialog 路由的断言（U09 / U12） ----------

    @Test
    fun createdItemIsAlwaysADiskEntry() = runBlocking {
        // 创建入口只产生 Disk 条目：ISO 只能由扫描或导入进入列表。
        // 创建路径会 truncate/格式化目标，任何 ISO 走到这里都可能毁掉已有文件。
        val item = run(FakeIo()).getOrThrow()

        assertEquals("Disk", item.mode)
        assertFalse("创建结果不得是光盘", item.cdrom)
        assertFalse("创建结果不得默认只读", item.readOnly == true)
    }

    @Test
    fun requestedFormatReachesTheCreateStep() = runBlocking {
        val io = FakeIo()

        run(io, format = "ext4")

        assertTrue(
            "格式覆盖必须传给创建脚本",
            io.log.any { it.startsWith("create:") && it.endsWith(":ext4") }
        )
    }

    @Test
    fun everyScriptErrorIsReturnedVerbatimWithoutPublishing() = runBlocking {
        val errors = listOf(
            "Error: Failed to create image with truncate",
            "Error: exFAT formatting needs a missing tool (mkfs.exfat)",
            "Error: mkfs.exfat failed",
            "Error: FAT32 formatting needs a missing tool (newfs_msdos/mkfs.vfat)",
            "Error: FAT32 formatting needs a free loop device",
            "Error: FAT32 formatting failed",
            "Error: ext4 formatting needs a missing tool (mkfs.ext4)",
            "Error: mkfs.ext4 failed",
            "Error: NTFS formatting needs a missing tool (mkfs.ntfs)",
            "Error: mkfs.ntfs failed",
            "Error: F2FS formatting needs a missing tool (mkfs.f2fs)",
            "Error: F2FS formatting needs a free loop device",
            "Error: mkfs.f2fs failed",
            "Error: Could not detach loop device"
        )
        for (scriptError in errors) {
            val io = FakeIo(createResult = scriptError)

            val result = run(io)

            assertEquals(scriptError, result.exceptionOrNull()?.message)
            assertTrue("$scriptError 不得发布", io.log.none { it.startsWith("publish:") })
            assertTrue("$scriptError 必须清理临时文件", io.cleaned.contains(temp))
        }
    }
}
