package io.github.pyjim520.isodroid.data

import android.content.Context
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.Serializer
import androidx.datastore.dataStore
import io.github.pyjim520.isodroid.manager.DiskItemStore
import io.github.pyjim520.isodroid.models.BackingPath
import io.github.pyjim520.isodroid.models.DiskItem
import io.github.pyjim520.isodroid.models.DiskItemRegistration
import io.github.pyjim520.isodroid.util.IsoLog
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.catch
import kotlinx.serialization.InternalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.InputStream
import java.io.OutputStream
/**
 * Extension property to create a DataStore instance for disk items
 * Stores disk items in a JSON file called "disk_items.json"
 */
@OptIn(InternalSerializationApi::class)
/**
 * 读取损坏时不返回空列表替换原文件，而是直接抛出异常（DataStore 因此保留磁盘原文件）。
 * 备份与日志由订阅流上的 [catch] 分支在每次流异常时执行一次。
 */
internal fun backUpCorruptDiskItems(filesDir: File, nowMs: Long = System.currentTimeMillis()): File? {
    return try {
        val src = File(filesDir, "datastore/disk_items.json")
        if (!src.isFile) return null
        val dstDir = File(filesDir, "corrupt_backup").apply { mkdirs() }
        val dst = File(dstDir, "disk_items-corrupt-$nowMs.json")
        src.copyTo(dst, overwrite = false)
        dst
    } catch (_: Exception) {
        null
    }
}

@OptIn(InternalSerializationApi::class)
private val Context.diskItemDataStore: DataStore<List<DiskItem>> by dataStore(
    fileName = "disk_items.json",
    serializer = DiskItemSerializer
)


/**
 * Repository class for managing disk items
 * Provides methods to add, update, and remove disk items
 * Uses DataStore for persistent storage
 */
@OptIn(InternalSerializationApi::class)
class DiskItemRepository(private val context: Context) : DiskItemStore {

    // Flow of disk items that can be observed for changes.
    // Corruption is never silently replaced with an empty list: the handler logs and
    // rethrows so the original file stays untouched; UI observers keep their previous
    // in-memory list via catch-and-return.
    val diskItems: kotlinx.coroutines.flow.Flow<List<DiskItem>>
        get() = context.diskItemDataStore.data.catch { e ->
            if (e is CorruptionException) {
                val backed = backUpCorruptDiskItems(context.filesDir)
                IsoLog.e("disk_items.json read failed (backedUp=${backed != null})", e)
            } else {
                IsoLog.e("disk_items.json flow error", e)
            }
        }

    /**
     * 按 backing **原子**登记新创建的镜像。
     *
     * 与 [addDiskItemIfAbsent] 的区别只有一点，但很关键：同 backing 已有历史
     * 记录时按**重建**语义更新它 —— 保留 UUID（关联、选择、隐藏都以 UUID 为键），
     * 但把记录恢复成刚创建好的新文件：取消隐藏、取消选择。
     *
     * 外部删除文件后重新创建同名镜像时，原样返回旧记录会让用户看到
     * 「文件已重建，但仍显示隐藏/已选中」。
     *
     * @return 实际生效的记录
     */
    @OptIn(InternalSerializationApi::class)
    suspend fun registerCreatedDiskImage(diskItem: DiskItem): DiskItem {
        var effective = diskItem
        context.diskItemDataStore.updateData { currentItems ->
            val plan = DiskItemRegistration.plan(currentItems, diskItem)
            effective = plan.item
            plan.applyTo(currentItems)
        }
        return effective
    }

    /**
     * 按 backing **原子**登记：同 backing 已存在就返回既有记录，不重复插入。
     *
     * 检查与插入必须在同一次 `updateData` 内完成。分开做（先 `items()` 查、
     * 再 `addDiskItem`）时，「创建/导入发布成功」与「扫描登记」两个并发流程
     * 会各插一条，产生两个 UUID 指向同一个文件：删除其一后另一条仍在，
     * 用户看到幽灵条目。
     *
     * @return 实际生效的记录（新插入的，或已存在的既有记录）
     */
    @OptIn(InternalSerializationApi::class)
    suspend fun addDiskItemIfAbsent(diskItem: DiskItem): DiskItem {
        val backing = BackingPath.normalize(BackingPath.of(diskItem))
        var effective = diskItem
        context.diskItemDataStore.updateData { currentItems ->
            val existing = currentItems.firstOrNull {
                BackingPath.normalize(BackingPath.of(it)) == backing
            }
            if (existing != null) {
                effective = existing
                currentItems
            } else {
                currentItems + diskItem
            }
        }
        return effective
    }

    /**
     * 在 DataStore 的原子更新区内变换整份列表。
     *
     * 扫描合并与选择采纳必须走这里：先读一份列表、稍后整体覆盖会丢掉期间
     * 用户或其他协程写入的更新。变换函数返回 null 表示无需改动。
     *
     * @return 变换后的列表；未改动时返回当前列表。
     */
    suspend fun mutateItems(transform: (List<DiskItem>) -> List<DiskItem>?): List<DiskItem> {
        var result: List<DiskItem> = emptyList()
        context.diskItemDataStore.updateData { currentItems ->
            val updated = transform(currentItems)
            result = updated ?: currentItems
            result
        }
        return result
    }

    // ---- DiskItemStore ----

    override suspend fun items(): List<DiskItem> = diskItems.first()

    override suspend fun remove(itemId: java.util.UUID) {
        context.diskItemDataStore.updateData { currentItems ->
            currentItems.filterNot { it.id == itemId }
        }
    }

    override suspend fun mutate(transform: (List<DiskItem>) -> List<DiskItem>?): List<DiskItem> =
        mutateItems(transform)
}

/**
 * Serializer for the list of disk items
 * Handles reading and writing disk items to/from the DataStore
 */
@OptIn(InternalSerializationApi::class)
object DiskItemSerializer : Serializer<List<DiskItem>> {
    override val defaultValue: List<DiskItem>
        get() = emptyList()

    /**
     * 读写共用同一个 Json 实例。
     *
     * `ignoreUnknownKeys = true` 让旧版本写入的字段（例如已迁出的 isActive/lunId）
     * 被忽略而不是让整次解码失败 —— 解码失败会走 CorruptionException，进而清空
     * 用户全部记录，那是不可接受的数据丢失。
     *
     * `encodeDefaults = false` 保持文件紧凑，并让「缺省即 false」的字段在未设置时
     * 不出现在 JSON 里，与旧文件格式一致。
     */
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    /**
     * Reads the disk items from the input stream
     * @param input The input stream to read from
     * @return List of disk items
     * @throws CorruptionException if the data can't be read properly
     */
    override suspend fun readFrom(input: InputStream): List<DiskItem> {
        val text = input.readBytes().decodeToString()
        // 空文件是首次启动的正常状态，按缺省值处理而不是当成损坏。
        if (text.isBlank()) return defaultValue
        try {
            return json.decodeFromString(text)
        } catch (exception: SerializationException) {
            throw CorruptionException("Cannot read disk items.", exception)
        }
    }

    /**
     * Writes the disk items to the output stream
     * @param t The list of disk items to write
     * @param output The output stream to write to
     */
    override suspend fun writeTo(t: List<DiskItem>, output: OutputStream) {
        output.write(
            json.encodeToString(t).encodeToByteArray()
        )
    }
}
