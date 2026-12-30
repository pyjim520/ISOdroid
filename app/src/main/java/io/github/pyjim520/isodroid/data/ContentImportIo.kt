package io.github.pyjim520.isodroid.data

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import io.github.pyjim520.isodroid.manager.RootManager
import io.github.pyjim520.isodroid.models.DocumentIdentity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.InternalSerializationApi

/**
 * 导入流程的真实 I/O 实现。
 *
 * 源一律通过 `ContentResolver` 读取（可能是云 provider，没有任何本地路径）；
 * 目标写入与存在性判断都走**已授权的库 tree**（[LibraryTreeFiles]），
 * 因此不依赖 `MANAGE_EXTERNAL_STORAGE` —— 那是一项需要用户在系统设置里
 * 单独开启的权限，root 授权也不会替 App UID 打开文件权限。
 *
 * 发布仍走 root 的 `publish_file.sh`：那是唯一经过真机验证的「不覆盖 + 核验」
 * 路径，且与创建流程共用。
 */
@OptIn(InternalSerializationApi::class)
class ContentImportIo(
    private val context: Context,
    private val rootManager: RootManager,
    private val libraryTreeUri: String,
    private val libraryPath: String
) : ImportIo {

    private val files = LibraryTreeFiles(context, libraryTreeUri)

    override suspend fun sourceName(sourceUri: String): String? = withContext(Dispatchers.IO) {
        val uri = Uri.parse(sourceUri)
        if (uri.scheme == "file") return@withContext uri.lastPathSegment
        if (uri.scheme != "content") return@withContext null
        try {
            context.contentResolver.query(
                uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) return@withContext cursor.getString(0)
            }
        } catch (e: Exception) {
            Log.w(TAG, "sourceName failed: ${e.message}")
        }
        uri.lastPathSegment
    }

    /**
     * 源是否就是库内的同一个文件。
     *
     * 判定交给纯函数 [DocumentIdentity]：必须 authority、树文档 id、文件名三者
     * 都吻合才算，且正确处理卷根（`primary:` 这类以 `:` 结尾的树 id）。
     */
    override suspend fun sourceIsSameFile(sourceUri: String, fileName: String): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val uri = Uri.parse(sourceUri)
                if (uri.scheme == "file") {
                    // 本地文件：与库内真实路径直接比较。
                    return@withContext uri.path == "$libraryPath/$fileName"
                }
                if (!DocumentsContract.isDocumentUri(context, uri)) return@withContext false

                DocumentIdentity.isSameFile(
                    sourceAuthority = uri.authority,
                    sourceDocId = DocumentsContract.getDocumentId(uri),
                    treeAuthority = Uri.parse(libraryTreeUri).authority,
                    treeDocId = DocumentsContract.getTreeDocumentId(Uri.parse(libraryTreeUri)),
                    fileName = fileName
                )
            } catch (e: Exception) {
                // 无法确认时返回 false：让流程走正常复制，而不是猜。
                Log.w(TAG, "sourceIsSameFile failed: ${e.message}")
                false
            }
        }

    override suspend fun targetExists(fileName: String): Boolean =
        withContext(Dispatchers.IO) { files.exists(fileName) }

    override suspend fun copyToTemp(sourceUri: String, tempName: String): String =
        withContext(Dispatchers.IO) {
            try {
                context.contentResolver.openInputStream(Uri.parse(sourceUri))?.use { source ->
                    if (files.writeTemp(tempName, source) == null) {
                        return@withContext "Error: Could not write the temporary file"
                    }
                } ?: return@withContext "Error: Could not open source file"
                "Success"
            } catch (e: Exception) {
                Log.w(TAG, "copyToTemp failed: ${e.message}")
                "Error: Could not import image"
            }
        }

    override suspend fun publish(tempName: String, finalName: String): String =
        withContext(Dispatchers.IO) {
            // 与创建流程共用同一套不覆盖发布脚本（同目录 root 重命名 + 核验）。
            rootManager.publishFile("$libraryPath/$tempName", "$libraryPath/$finalName")
        }

    override suspend fun cleanup(tempName: String) {
        withContext(Dispatchers.IO) {
            // 先删 SAF 文档，再用 root 兜一次路径：两者都失败才算清理失败，
            // 但不向调用方抛出——清理失败不应覆盖原始错误。
            val byTree = files.deleteByName(tempName)
            if (!byTree) rootManager.deleteFile("$libraryPath/$tempName")
        }
    }

    private companion object {
        const val TAG = "ISOdroid"
    }
}
