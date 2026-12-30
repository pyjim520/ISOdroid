package io.github.pyjim520.isodroid.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.Serializer
import androidx.datastore.dataStore
import io.github.pyjim520.isodroid.manager.MountAssociationStore
import io.github.pyjim520.isodroid.models.MountAssociation
import io.github.pyjim520.isodroid.models.MountAssociationSet
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import java.io.InputStream
import java.io.OutputStream

/**
 * 挂载关联记录的独立存储。
 *
 * 刻意与 disk_items.json 分开：关联是**运行时事实**，选择是**用户配置**。
 * 混在一条记录里会重新把两者耦合，正是本方案要避免的。
 */
class MountAssociationRepository(private val context: Context) : MountAssociationStore {

    private val dataStore: DataStore<MountAssociationSet> = context.mountAssociationDataStore

    val associations: Flow<MountAssociationSet> = dataStore.data

    /** 当前整份关联（含 bootId）。 */
    override suspend fun current(): MountAssociationSet = dataStore.data.first()

    /**
     * 记录一次成功的写入。
     *
     * bootId 与已有值不同时整份替换 —— 设备重启后旧关联全部作废。
     */
    override suspend fun record(association: MountAssociation) {
        dataStore.updateData { current ->
            val base = if (current.bootId == association.bootId) current else MountAssociationSet(bootId = association.bootId)
            base.copy(
                associations = base.associations.filterNot {
                    it.lunId == association.lunId || it.itemId == association.itemId
                } + association
            )
        }
    }

    /** 清除某个 LUN 的关联（弹出成功、或核对发现不一致时）。 */
    override suspend fun clearLun(lunId: String) {
        dataStore.updateData { current ->
            current.copy(associations = current.associations.filterNot { it.lunId == lunId })
        }
    }

    /** 清除某个镜像的全部关联。 */
    override suspend fun clearItem(itemId: java.util.UUID) {
        dataStore.updateData { current ->
            current.copy(associations = current.associations.filterNot { it.itemId == itemId })
        }
    }

    /** 清除全部关联（设备启动标识变化时使用）。 */
    override suspend fun clearAll() {
        dataStore.updateData { MountAssociationSet(bootId = it.bootId, associations = emptyList()) }
    }
}

private val Context.mountAssociationDataStore: DataStore<MountAssociationSet> by dataStore(
    fileName = "mount_associations.json",
    serializer = object : Serializer<MountAssociationSet> {
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        override val defaultValue = MountAssociationSet()
        override suspend fun readFrom(input: InputStream): MountAssociationSet {
            val text = input.readBytes().decodeToString()
            if (text.isBlank()) return defaultValue
            return json.decodeFromString(MountAssociationSet.serializer(), text)
        }
        override suspend fun writeTo(t: MountAssociationSet, output: OutputStream) {
            output.write(json.encodeToString(MountAssociationSet.serializer(), t).encodeToByteArray())
        }
    }
)
