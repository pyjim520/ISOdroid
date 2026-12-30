package io.github.pyjim520.isodroid.data

import android.content.Context
import io.github.pyjim520.isodroid.R
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map

/**
 * Extension property to create a DataStore instance for app settings
 * Stores settings in a preferences file called "settings"
 */
private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

/**
 * USB gadget identity strings shown to the host PC. Empty means keep the
 * Android default for that field.
 */
data class UsbIdentity(
    val manufacturer: String = "",
    val product: String = "",
    val serial: String = ""
)

/**
 * 镜像库目录设置：SAF 树授权 + 可映射的本地路径。
 *
 * 两者必须**成对**存在：树授权用于 SAF 枚举与文件流，本地路径用于 root 创建
 * 与内核打开。任一为空都视为未配置。
 */
data class LibrarySetting(
    val treeUri: String = "",
    val localPath: String = ""
) {
    val isConfigured: Boolean get() = treeUri.isNotEmpty() && localPath.isNotEmpty()
}

/**
 * Repository class for managing app settings
 * Provides methods to access and update app settings
 */
class SettingsRepository(private val context: Context) {

    companion object {
        // Key for storing the maximum number of devices in preferences
        private val MAX_DEVICES_KEY = intPreferencesKey("max_devices")
        // Keys for the USB identity strings (empty = Android default)
        private val USB_MANUFACTURER_KEY = stringPreferencesKey("usb_manufacturer")
        private val USB_PRODUCT_KEY = stringPreferencesKey("usb_product")
        private val USB_SERIAL_KEY = stringPreferencesKey("usb_serial")
        // Key for the disk image format for newly created images.
        private val DISK_FORMAT_KEY = stringPreferencesKey("disk_format")
        // 镜像库目录：树授权与本地路径必须成对保存/读取。
        private val LIBRARY_TREE_URI_KEY = stringPreferencesKey("library_tree_uri")
        private val LIBRARY_PATH_KEY = stringPreferencesKey("library_path")
        // USB string descriptors cap (keep well under the 126-char limit).
        const val USB_STRING_MAX_LEN = 64

        /**
         * Sanitizes a USB string descriptor value: no line breaks or control
         * characters, no single quotes (shell-arg safe), capped to
         * USB_STRING_MAX_LEN.
         */
        fun sanitizeUsbString(value: String): String =
            value.trim().filter { it >= ' ' && it != '\'' }.take(USB_STRING_MAX_LEN)

        /** Disk image formats offered in Settings. */
        val DISK_FORMATS = listOf("exfat", "vfat32", "ntfs", "ext4", "f2fs", "none")

        /** Default format for newly created images. */
        const val DISK_FORMAT_DEFAULT = "exfat"

        /**
         * Human label for a disk format value.
         */
        fun diskFormatLabel(context: Context, format: String): String = when (format) {
            "exfat" -> "exFAT"
            "vfat32" -> "FAT32"
            "ntfs" -> "NTFS"
            "ext4" -> "ext4"
            "f2fs" -> "F2FS"
            "none" -> context.getString(R.string.fmt_none)
            else -> format
        }

        /**
         * Human reason why a format probed unavailable (probe token suffix).
         */
        fun fsProbeReason(context: Context, reason: String): String = when (reason) {
            "no-tool" -> context.getString(R.string.probe_no_tool)
            "no-loop" -> context.getString(R.string.probe_no_loop)
            else -> reason
        }
    }

    // Flow of the maximum number of devices setting that can be observed for changes
    val maxDevicesFlow: Flow<Int> = context.settingsDataStore.data
        .map { preferences ->
            // Return the stored value or 1 as default if not set
            preferences[MAX_DEVICES_KEY] ?: 1
        }

    /**
     * Sets the maximum number of devices setting
     * @param maxDevices The new maximum number of devices value (will be clamped to minimum of 1)
     */
    suspend fun setMaxDevices(maxDevices: Int) {
        // Clamp the value to a minimum of 1
        val clampedValue = if (maxDevices < 1) 1 else maxDevices
        context.settingsDataStore.edit { settings ->
            settings[MAX_DEVICES_KEY] = clampedValue
        }
    }

    // Flow of the USB identity strings (empty fields keep Android defaults).
    val usbIdentityFlow: Flow<UsbIdentity> = combine(
        context.settingsDataStore.data.map { it[USB_MANUFACTURER_KEY] ?: "" },
        context.settingsDataStore.data.map { it[USB_PRODUCT_KEY] ?: "" },
        context.settingsDataStore.data.map { it[USB_SERIAL_KEY] ?: "" }
    ) { manufacturer, product, serial ->
        UsbIdentity(manufacturer, product, serial)
    }

    /**
     * Sets the USB identity strings. Each value is trimmed, stripped of
     * control characters and capped; blank stays blank (Android default).
     */
    suspend fun setUsbIdentity(manufacturer: String, product: String, serial: String) {
        context.settingsDataStore.edit { settings ->
            settings[USB_MANUFACTURER_KEY] = sanitizeUsbString(manufacturer)
            settings[USB_PRODUCT_KEY] = sanitizeUsbString(product)
            settings[USB_SERIAL_KEY] = sanitizeUsbString(serial)
        }
    }

    // Flow of the disk image format for newly created images.
    val diskFormatFlow: Flow<String> = context.settingsDataStore.data
        .map { preferences ->
            preferences[DISK_FORMAT_KEY] ?: DISK_FORMAT_DEFAULT
        }

    /**
     * Sets the disk image format. Unknown values fall back to default.
     */
    suspend fun setDiskFormat(format: String) {
        val safe = if (DISK_FORMATS.contains(format)) format else DISK_FORMAT_DEFAULT
        context.settingsDataStore.edit { settings ->
            settings[DISK_FORMAT_KEY] = safe
        }
    }

    // 镜像库目录（树授权 + 本地路径）。
    //
    // 必须从**同一份 Preferences 快照**一次读出两个键。分成两条 `data.map` 再
    // `combine` 时，两次发射之间可能夹杂一次写入，于是会发出「新 URI + 旧路径」
    // 这样的错配对；拿它去创建或扫描会指向错误的目录。
    val libraryFlow: Flow<LibrarySetting> = context.settingsDataStore.data.map { prefs ->
        LibrarySetting(
            treeUri = prefs[LIBRARY_TREE_URI_KEY] ?: "",
            localPath = prefs[LIBRARY_PATH_KEY] ?: ""
        )
    }

    /**
     * 成对保存目录设置。
     *
     * 必须在**同一次 edit** 内写入两个键：分开写会留下「有 URI 没路径」或
     * 「有路径没 URI」的中间态，重启后可能拿错误的目录去创建或扫描文件。
     * 保存前调用方必须已经确认树授权与本地路径都可用（§6.1）。
     */
    suspend fun setLibrary(treeUri: String, localPath: String) {
        context.settingsDataStore.edit { settings ->
            settings[LIBRARY_TREE_URI_KEY] = treeUri
            settings[LIBRARY_PATH_KEY] = localPath
        }
    }
}
