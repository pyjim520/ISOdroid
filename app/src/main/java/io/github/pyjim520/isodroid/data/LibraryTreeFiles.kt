package io.github.pyjim520.isodroid.data

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import java.io.InputStream

/**
 * 通过**已授权的库 tree** 操作库内文件。
 *
 * 为什么不能用 `java.io.File`：应用只拿到 SAF 树授权，`MANAGE_EXTERNAL_STORAGE`
 * 是另一项需要用户在系统设置里单独开启的权限，不能假定它已生效；root 授权也
 * 不会改变 App UID 的文件权限。直接 `File.exists()` 会恒为 false、直接
 * `File.outputStream()` 会 EACCES，于是「同名拒绝」形同虚设、导入直接失败。
 *
 * 所有方法都在调用方的 IO 线程上执行，内部不做调度。
 */
class LibraryTreeFiles(
    private val context: Context,
    private val treeUri: String
) {

    private val tree: Uri get() = Uri.parse(treeUri)

    // createDocument 要求父文档 URI；选择器返回的裸 tree URI 不能直接作为父文档。
    internal val parentDocumentUri: Uri
        get() = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))

    private fun childUri(): Uri = DocumentsContract.buildChildDocumentsUriUsingTree(
        tree, DocumentsContract.getTreeDocumentId(tree)
    )

    /**
     * 库目录下是否已存在同名文件。
     *
     * 只查**第一层**：与扫描的范围一致，避免把子目录里的同名文件误当成目标冲突。
     */
    fun exists(fileName: String): Boolean {
        if (fileName.isEmpty()) return false
        return try {
            val cursor = context.contentResolver.query(
                childUri(),
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null, null, null
            ) ?: error("Error: Could not read the image folder")
            cursor.use {
                while (cursor.moveToNext()) {
                    if (cursor.getString(0) == fileName) return true
                }
            }
            false
        } catch (e: Exception) {
            // 查不到时按「存在」处理更安全，但这里返回 false 会让上层误判可写；
            // 因此调用方必须把异常当成失败：抛出而不是吞掉。
            throw IllegalStateException("Error: Could not read the image folder", e)
        }
    }

    /**
     * 在库目录下创建一个临时文档并写入 [source]。
     *
     * 用 SAF 创建而不是直接写路径：这样只需要树授权。返回新建文档的 URI，
     * 失败返回 null（调用方负责清理）。
     */
    fun writeTemp(tempName: String, source: InputStream): Uri? {
        val created = try {
            DocumentsContract.createDocument(
                context.contentResolver,
                parentDocumentUri,
                MIME_OCTET_STREAM,
                tempName
            )
        } catch (e: Exception) {
            Log.w(TAG, "writeTemp create failed: ${e.message}")
            null
        } ?: return null

        return try {
            val out = context.contentResolver.openOutputStream(created)
                ?: run {
                    deleteDocument(created)
                    return null
                }
            out.use { target -> source.copyTo(target) }
            created
        } catch (e: Exception) {
            Log.w(TAG, "writeTemp write failed: ${e.message}")
            deleteDocument(created)
            null
        }
    }

    /** 删除库内的一个文档；失败静默，由调用方决定是否报告。 */
    fun deleteDocument(documentUri: Uri): Boolean = try {
        DocumentsContract.deleteDocument(context.contentResolver, documentUri)
    } catch (e: Exception) {
        Log.w(TAG, "deleteDocument failed: ${e.message}")
        false
    }

    /** 按文件名找到库内文档的 URI；找不到返回 null。 */
    private fun findDocument(fileName: String): Uri? {
        if (fileName.isEmpty()) return null
        return try {
            context.contentResolver.query(
                childUri(),
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME
                ),
                null, null, null
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    if (cursor.getString(1) == fileName) {
                        val id = cursor.getString(0)
                        return DocumentsContract.buildDocumentUriUsingTree(tree, id)
                    }
                }
            }
            null
        } catch (e: Exception) {
            Log.w(TAG, "findDocument failed: ${e.message}")
            null
        }
    }

    /** 按文件名删除库内文档。 */
    fun deleteByName(fileName: String): Boolean =
        findDocument(fileName)?.let { deleteDocument(it) } ?: false

    private companion object {
        const val TAG = "ISOdroid"
        const val MIME_OCTET_STREAM = "application/octet-stream"
    }
}
