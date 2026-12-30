package io.github.pyjim520.isodroid.data

import io.github.pyjim520.isodroid.models.DiskImageNaming
import io.github.pyjim520.isodroid.models.DiskItem
import io.github.pyjim520.isodroid.models.LibraryTree
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.InternalSerializationApi

/**
 * 导入流程需要的最小 I/O 面。
 *
 * 全部按**库内文件名**寻址：目标可能只通过 SAF 树授权可见，`java.io.File`
 * 在这条路径上不可用（见 [LibraryTreeFiles]）。
 */
interface ImportIo {
    /** 源的显示名（用于推导最终文件名）；无法读取时返回 null。 */
    suspend fun sourceName(sourceUri: String): String?

    /** 源是否就是库内 [fileName] 这个文件（可准确确认才算）。 */
    suspend fun sourceIsSameFile(sourceUri: String, fileName: String): Boolean

    /** 库内是否已存在该名字。 */
    suspend fun targetExists(fileName: String): Boolean

    /** 把源复制到库内临时文档；返回 "Success" 或 "Error: ..."。 */
    suspend fun copyToTemp(sourceUri: String, tempName: String): String

    /** 同目录不覆盖发布并核验；返回 "Success" 或 "Error: ..."。 */
    suspend fun publish(tempName: String, finalName: String): String

    /** 删除本次产生的临时文档。 */
    suspend fun cleanup(tempName: String)
}

/**
 * 导入结果。
 *
 * [alreadyInLibrary] 表示源就是库内的同一个文件：调用方应当**登记或恢复已有记录**，
 * 而不是复制自己。
 */
@OptIn(InternalSerializationApi::class)
data class ImportOutcome(val item: DiskItem, val alreadyInLibrary: Boolean)

/**
 * 导入镜像到当前镜像库。
 *
 * 顺序（计划 §6.5）：解析源名 → 判断是否就是库内同一文件 → 同名拒绝 →
 * 复制到 `.part` → 不覆盖发布 → 返回待入库条目。
 *
 * 任何一步失败都只清理本次的临时文件，源文件不受影响。
 *
 * @param libraryPath 库目录的真实路径，仅用于构造条目字段（不做文件访问）
 */
@OptIn(InternalSerializationApi::class)
internal suspend fun importImageSafely(
    io: ImportIo,
    libraryPath: String,
    sourceUri: String,
    token: String
): Result<ImportOutcome> {
    val base = libraryPath.trimEnd('/')
    val tempName = DiskImageNaming.tempFileName(token)
    var tempStarted = false
    var published = false

    return try {
        val name = io.sourceName(sourceUri)
            ?: return Result.failure(IllegalStateException("Error: Could not read source file name"))
        // provider 的 DISPLAY_NAME 应当是纯文件名。含分隔符或控制字符说明它不可信，
        // 直接拒绝而不是静默截取 —— 静默修正会把一个畸形名字变成看似正常的名字。
        if (!LibraryTree.isSafeFileName(name) || !LibraryTree.isImageFileName(name)) {
            return Result.failure(IllegalArgumentException("Error: Only .iso and .img files can be imported"))
        }

        // 源就是库内的同一个文件：不复制自己，交给调用方登记/恢复已有记录。
        if (io.sourceIsSameFile(sourceUri, name)) {
            return Result.success(ImportOutcome(buildItem(name, base), alreadyInLibrary = true))
        }

        // 同名但非同一个文件：提示改名，绝不覆盖。
        if (io.targetExists(name)) {
            return Result.failure(IllegalStateException("Error: Target already exists"))
        }

        if (io.targetExists(tempName)) io.cleanup(tempName)

        tempStarted = true
        val copied = io.copyToTemp(sourceUri, tempName)
        if (copied != "Success") {
            return Result.failure(
                IllegalStateException(copied.ifBlank { "Error: Could not import image" })
            )
        }

        val result = io.publish(tempName, name)
        if (result != "Success") {
            return Result.failure(
                IllegalStateException(result.ifBlank { "Error: Could not publish imported image" })
            )
        }

        published = true
        Result.success(ImportOutcome(buildItem(name, base), alreadyInLibrary = false))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.failure(error)
    } finally {
        // 取消仍需删除本次 .part；不在已取消的上下文里启动 IO 清理。
        if (tempStarted && !published) withContext(NonCancellable) {
            runCatching { io.cleanup(tempName) }
        }
    }
}

/**
 * 导入后的条目：新导入的 ISO 显式光盘只读，IMG 按 Disk 可写。
 *
 * `cdrom` 的全局缺省值仍是 false —— 只有新导入/新发现的 ISO 才显式置位，
 * 以免改变旧数据中省略该字段的含义。
 */
@OptIn(InternalSerializationApi::class)
private fun buildItem(name: String, libraryPath: String): DiskItem =
    if (name.lowercase().endsWith(".iso")) {
        DiskItem(mode = "ISO", path = "$libraryPath/$name", name = name, cdrom = true, readOnly = true)
    } else {
        DiskItem(
            mode = "Disk",
            path = libraryPath,
            imageName = "$libraryPath/$name",
            name = name,
            cdrom = false
        )
    }
