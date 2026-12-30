package io.github.pyjim520.isodroid.data

import io.github.pyjim520.isodroid.models.DiskImageNaming
import io.github.pyjim520.isodroid.models.DiskItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.InternalSerializationApi

/**
 * 创建流程需要的最小 I/O 面。
 *
 * 抽出来是为了让顺序与失败分支能在 JVM 上断言：真实实现只是转发到 root 脚本。
 * 按**库内文件名**寻址：库只通过 SAF 树授权可见，`java.io.File` 不可靠
 * （见 [LibraryTreeFiles]）。
 */
interface DiskImageIo {
    /** 库内是否已存在该名字（同名检查、残留临时文件检查）。 */
    suspend fun targetExists(fileName: String): Boolean

    /** 在库内临时文件上 truncate 并格式化；返回 "Success" 或 "Error: ..."。 */
    suspend fun createTemp(tempName: String, sizeBytes: Long, format: String): String

    /** 同目录不覆盖发布并核验；返回 "Success" 或 "Error: ..."。 */
    suspend fun publish(tempName: String, finalName: String): String

    /** 删除本次产生的临时文件；不递归、不使用通配符。 */
    suspend fun cleanup(tempName: String)
}

/**
 * 创建磁盘镜像：临时路径 → 格式化 → 不覆盖发布 → 登记。
 *
 * 为什么这样分步（计划 §6.4）：
 * - truncate 与 mkfs 会破坏目标内容，所以只在 `.part` 临时文件上做；
 * - 只有格式化**精确成功**才发布，发布本身不覆盖并核验结果，
 *   避免把「因同名被跳过」的退出码当成成功；
 * - 任何一步失败都只清理本次的临时文件，绝不留下看起来正常的半成品。
 *
 * @param libraryPath 库目录的真实路径，仅用于构造条目字段（不做文件访问）
 * @return 成功时返回待入库的 Disk 条目；失败返回错误信息。
 */
@OptIn(InternalSerializationApi::class)
internal suspend fun createDiskImageSafely(
    io: DiskImageIo,
    libraryPath: String,
    rawName: String,
    sizeBytes: Long,
    format: String,
    token: String
): Result<DiskItem> {
    if (sizeBytes <= 0L) {
        return Result.failure(IllegalArgumentException("Error: Disk size must be greater than 0"))
    }

    val name = DiskImageNaming.validateName(rawName).getOrElse {
        return Result.failure(it)
    }

    val base = libraryPath.trimEnd('/')
    val finalName = DiskImageNaming.finalFileName(name)
    val finalPath = "$base/$finalName"

    val tempName = DiskImageNaming.tempFileName(token)
    var tempStarted = false
    var published = false
    return try {
        // 授权失效等查询异常也属于操作失败，不能逃逸为未处理的协程异常。
        if (io.targetExists(finalName)) {
            return Result.failure(IllegalStateException("Error: Target already exists"))
        }
        if (io.targetExists(tempName)) io.cleanup(tempName)

        tempStarted = true
        val created = io.createTemp(tempName, sizeBytes, format)
        if (created != "Success") {
            return Result.failure(IllegalStateException(created.ifBlank { "Error: Could not create disk image" }))
        }
        val result = io.publish(tempName, finalName)
        if (result != "Success") {
            return Result.failure(IllegalStateException(result.ifBlank { "Error: Could not publish disk image" }))
        }
        published = true
        Result.success(
            DiskItem(
                mode = "Disk",
                path = base,
                imageName = finalPath,
                name = name,
                diskSizeGB = sizeBytes.toDouble() / (1000.0 * 1000.0 * 1000.0),
                cdrom = false
            )
        )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.failure(error)
    } finally {
        // 已取消的 Job 无法执行 cleanup 内的 withContext(IO)，必须独立完成收尾。
        if (tempStarted && !published) withContext(NonCancellable) {
            runCatching { io.cleanup(tempName) }
        }
    }
}
