package io.github.pyjim520.isodroid.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import io.github.pyjim520.isodroid.models.LibraryLocation
import io.github.pyjim520.isodroid.models.LibraryTree
import io.github.pyjim520.isodroid.models.ScannedImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 镜像库：目录授权与 SAF 枚举。
 *
 * 扫描通道固定走 SAF（`ContentResolver`），**不用应用 UID 下的
 * `File.isDirectory/listFiles` 去推断路径** —— 那在 scoped storage 下必然失败，
 * 会把「路径不可用」误判成「目录不存在」（计划 §6.1）。
 */
class LibraryManager(private val context: Context) {

    /**
     * 用选择器的临时授权验证目录。持久授权在最终门禁通过后与设置一起提交。
     */
    suspend fun validateTree(treeUri: Uri): Result<LibrarySetting> = withContext(Dispatchers.IO) {
        val location = LibraryTree.parse(treeUri.toString()).getOrElse {
            return@withContext Result.failure(it)
        }

        // 所选目录本身必须能枚举。不能因为子目录不可访问就回退到卷根扩大扫描范围。
        // 这一步用选择器返回的临时授权即可，不需要先持久化。
        val probe = enumerateChildren(treeUri)
        if (probe.isFailure) {
            return@withContext Result.failure(
                IllegalStateException("Error: Selected folder is not accessible")
            )
        }

        Result.success(LibrarySetting(treeUri.toString(), location.localPath))
    }

    /** 调用方持有文件与 USB 串行区；新库保存成功后，释放废弃的库 tree 授权。 */
    suspend fun persistTree(setting: LibrarySetting, save: suspend () -> Unit) = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val treeUri = Uri.parse(setting.treeUri)
        val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
        val write = Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val permissions = resolver.persistedUriPermissions
        val existingFlags = permissions.filter { it.uri == treeUri }
            .fold(0) { flags, permission ->
                flags or (if (permission.isReadPermission) read else 0) or
                    (if (permission.isWritePermission) write else 0)
            }
        commitLibraryGrant(
            existingFlags = existingFlags,
            requestedFlags = read or write,
            take = { flags ->
                try {
                    resolver.takePersistableUriPermission(treeUri, flags)
                } catch (error: SecurityException) {
                    throw IllegalStateException("Error: Could not persist library permission", error)
                }
            },
            release = { flags ->
                try {
                    resolver.releasePersistableUriPermission(treeUri, flags)
                } catch (error: Exception) {
                    Log.w(TAG, "Library permission rollback failed", error)
                    throw error
                }
            },
            prune = {
                // 历史镜像记录使用绝对路径交给 root；SAF tree 只供当前库的文件任务使用。
                // 文件锁保证此时旧库任务已结束。遍历全部存量库授权也能清理升级前的残留。
                for (permission in permissions) {
                    if (isUnusedLibraryTree(permission.uri.toString(), setting.treeUri)) {
                        val flags = (if (permission.isReadPermission) read else 0) or
                            (if (permission.isWritePermission) write else 0)
                        try {
                            resolver.releasePersistableUriPermission(permission.uri, flags)
                        } catch (error: Exception) {
                            // 新库已提交，回收失败只记诊断，保持新库可用；下次确认目录会重试。
                            Log.w(TAG, "Unused library permission release failed: ${permission.uri}", error)
                        }
                    }
                }
            },
            save = save
        )
    }

    /**
     * 枚举目录**第一层**子文件。
     *
     * 失败与「目录确实为空」必须可区分：失败返回 failure，调用方不清库。
     */
    suspend fun scan(setting: LibrarySetting): Result<List<ScannedImage>> = withContext(Dispatchers.IO) {
        if (!setting.isConfigured) {
            return@withContext Result.failure(IllegalStateException("Error: No library configured"))
        }
        val location = LibraryTree.parse(setting.treeUri).getOrElse {
            return@withContext Result.failure(it)
        }
        // 保存的路径与重新解析的结果不一致，说明设置被改坏：宁可报错也不扫错目录。
        if (location.localPath != setting.localPath) {
            return@withContext Result.failure(IllegalStateException("Error: Library path mismatch"))
        }

        enumerateChildren(Uri.parse(setting.treeUri)).map { names ->
            names.mapNotNull { name ->
                if (!LibraryTree.isImageFileName(name)) return@mapNotNull null
                val full = LibraryTree.resolveFile(location, name).getOrNull() ?: return@mapNotNull null
                ScannedImage(name, full)
            }
        }
    }

    /**
     * 读取树的第一层**文件**显示名（忽略子目录）。
     *
     * 只使用 `DocumentsContract`，不构造 provider 私有 URI。
     */
    private fun enumerateChildren(treeUri: Uri): Result<List<String>> {
        val treeDocId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (e: Exception) {
            return Result.failure(IllegalArgumentException("Error: Malformed library URI"))
        }
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocId)

        return try {
            val names = mutableListOf<String>()
            context.contentResolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE
                ),
                null,
                null,
                null
            )?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                if (nameIndex < 0) {
                    return Result.failure(IllegalStateException("Error: Library listing unavailable"))
                }
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameIndex) ?: continue
                    val mime = if (mimeIndex >= 0) cursor.getString(mimeIndex) else null
                    // 只取文件：目录不能当镜像登记。
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) continue
                    names += name
                }
            } ?: return Result.failure(IllegalStateException("Error: Library listing unavailable"))
            Result.success(names)
        } catch (e: Exception) {
            Log.w(TAG, "enumerateChildren failed: ${e.message}")
            Result.failure(IllegalStateException("Error: Library listing failed"))
        }
    }

    /** 检查持久授权是否仍在；失效时状态显示为不可用而不是空目录。 */
    fun hasPersistedAccess(setting: LibrarySetting): Boolean {
        if (!setting.isConfigured) return false
        return try {
            context.contentResolver.persistedUriPermissions.any {
                it.uri.toString() == setting.treeUri && it.isReadPermission
            }
        } catch (e: Exception) {
            false
        }
    }

    private companion object {
        const val TAG = "ISOdroid"
    }
}

/** 供调用方读取解析后的位置（不重复解析）。 */
fun LibrarySetting.location(): LibraryLocation? =
    LibraryTree.parse(treeUri).getOrNull()
