package io.github.pyjim520.isodroid.models

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.InternalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import java.util.UUID

/**
 * Data class representing a disk item (ISO file or disk image)
 * Contains information about the item and its current state
 */
@InternalSerializationApi
@Serializable
data class DiskItem(
    @Serializable(with = UUIDSerializer::class)
    val id: UUID = UUID.randomUUID(), // Unique identifier for the disk item
    val mode: String,                 // Mode of the item (e.g. "ISO" or "Disk")
    val path: String? = null,        // Path to the file or folder
    val name: String = "",           // Display name for the item
    val diskSizeGB: Double = 0.0,    // Size of the disk in GB (for disk mode)
    // Per-LUN flags, editable only while ejected. Null readOnly = auto
    // from mode (ISO ro, Disk rw), preserving pre-existing items on upgrade.
    val readOnly: Boolean? = null,
    val cdrom: Boolean = false,      // CD-ROM emulation (forces read-only)
    // Fixed image file for Disk mode (folder/name.img at creation time).
    // Display renames never touch the file; null = legacy fallback.
    val imageName: String? = null,
    // 持久化的用户选择。与「实际装载到 LUN」是两回事：关闭共享后选择仍然保留，
    // 实际装载状态一律来自内核快照，不写回这里。
    val isSelected: Boolean = false,
    // 「只从列表移除」的标记。隐藏项不出现在正常列表，但仍参与路径去重，
    // 避免下一次扫描把它重新加回来。
    val isHidden: Boolean = false
) {
    /** Effective read-only flag: explicit choice, else mode default. */
    fun effectiveReadOnly(): Boolean = readOnly ?: !mode.equals("Disk", ignoreCase = true)
}

/**
 * Custom serializer for UUID to ensure proper serialization/deserialization
 * Converts UUIDs to/from strings
 */
@OptIn(ExperimentalSerializationApi::class)
object UUIDSerializer : KSerializer<UUID> {
    override val descriptor = PrimitiveSerialDescriptor("UUID", PrimitiveKind.STRING)

    /**
     * Serializes a UUID to a string
     * @param encoder Encoder to use for serialization
     * @param value UUID to serialize
     */
    override fun serialize(encoder: Encoder, value: UUID) {
        encoder.encodeString(value.toString())
    }

    /**
     * Deserializes a UUID from a string
     * @param decoder Decoder to use for deserialization
     * @return Deserialized UUID
     */
    override fun deserialize(decoder: Decoder): UUID {
        return UUID.fromString(decoder.decodeString())
    }
}