package com.rodrig20.isodroid.data

import com.rodrig20.isodroid.models.DiskItem
import kotlinx.serialization.InternalSerializationApi

/** 创建镜像后保存条目；返回原始错误交给界面处理，null 表示已保存。 */
@OptIn(InternalSerializationApi::class)
internal suspend fun createAndAddDiskItem(
    newItem: DiskItem,
    createImage: suspend (String, String, Double, String?) -> String,
    addItem: suspend (DiskItem) -> Unit,
    formatOverride: String? = null
): String? {
    if (!newItem.mode.equals("Disk", ignoreCase = true)) {
        addItem(newItem)
        return null
    }

    // Disk 条目来自已校验的添加弹窗；脚本只返回 Success，不返回镜像路径。
    val folder = requireNotNull(newItem.path)
    val result = createImage(folder, newItem.name, newItem.diskSizeGB, formatOverride)
    if (result != "Success") {
        // 执行器可能无输出；创建未确认成功时不能保存一个无法挂载的条目。
        return result.ifBlank { "Error: Could not create disk image" }
    }

    addItem(newItem.copy(imageName = "$folder/${newItem.name}.img"))
    return null
}
