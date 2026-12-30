package io.github.pyjim520.isodroid.manager

import android.content.Context
import io.github.pyjim520.isodroid.data.DiskImageIo
import io.github.pyjim520.isodroid.data.LibraryTreeFiles
import kotlinx.serialization.InternalSerializationApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 把 [RootManager] 适配成创建流程需要的 I/O 面。
 *
 * `targetExists` 走**已授权的库 tree**，不用 `java.io.File`：镜像库在
 * `/storage/emulated/0` 下，但应用可能只持有 SAF 树授权
 * （`MANAGE_EXTERNAL_STORAGE` 需要用户单独开启），此时 `File.exists()` 恒为
 * false，「同名拒绝」会失效。
 *
 * 格式化与发布仍走 root 脚本：脚本操作真实路径，不受 App UID 权限影响。
 */
@OptIn(InternalSerializationApi::class)
class RootManagerDiskImageIo(
    private val context: Context,
    private val rootManager: RootManager,
    private val libraryTreeUri: String,
    private val libraryPath: String
) : DiskImageIo {

    private val files = LibraryTreeFiles(context, libraryTreeUri)

    override suspend fun targetExists(fileName: String): Boolean =
        withContext(Dispatchers.IO) { files.exists(fileName) }

    override suspend fun createTemp(tempName: String, sizeBytes: Long, format: String): String =
        rootManager.createDiskImageToTemp("$libraryPath/$tempName", sizeBytes, format)

    override suspend fun publish(tempName: String, finalName: String): String =
        rootManager.publishFile("$libraryPath/$tempName", "$libraryPath/$finalName")

    override suspend fun cleanup(tempName: String) {
        // 先按 SAF 文档删，再用 root 兜一次真实路径。
        withContext(Dispatchers.IO) {
            if (!files.deleteByName(tempName)) rootManager.deleteFile("$libraryPath/$tempName")
        }
    }
}
