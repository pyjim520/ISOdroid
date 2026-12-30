package io.github.pyjim520.isodroid.data

import io.github.pyjim520.isodroid.models.LibraryTree
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** 短授权事务：保存失败回收新增位；保存成功后清理废弃的库授权。 */
internal suspend fun commitLibraryGrant(
    existingFlags: Int,
    requestedFlags: Int,
    take: (Int) -> Unit,
    release: (Int) -> Unit,
    prune: () -> Unit,
    save: suspend () -> Unit
) {
    currentCoroutineContext().ensureActive()
    // 慢速枚举已在外部完成；这段提交必须完成或回滚，避免取消造成设置与授权分离。
    withContext(NonCancellable) {
        val addedFlags = requestedFlags and existingFlags.inv()
        take(requestedFlags)
        try {
            save()
        } catch (error: Throwable) {
            if (addedFlags != 0) {
                try {
                    release(addedFlags)
                } catch (rollbackError: Throwable) {
                    error.addSuppressed(rollbackError)
                }
            }
            throw error
        }
        // 清理属于成功后的收尾，不能进入保存失败的回滚路径，撤掉已提交的新库授权。
        prune()
    }
}

/** 单目录库只消费当前 tree；独立文件、云端及畸形授权保留原状。 */
internal fun isUnusedLibraryTree(uri: String, activeTreeUri: String): Boolean =
    uri != activeTreeUri && LibraryTree.parse(uri).isSuccess &&
        // /tree/ 后应是编码后的单段 id；tree/document URI 是独立文件授权。
        uri.substringAfter("/tree/").none { it == '/' || it == '?' || it == '#' }
