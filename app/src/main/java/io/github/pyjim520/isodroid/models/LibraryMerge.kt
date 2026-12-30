package io.github.pyjim520.isodroid.models

import kotlinx.serialization.InternalSerializationApi

/**
 * 扫描到的一个候选镜像文件。
 *
 * [fullPath] 必须由**已验证的库路径**与**单段文件名**拼成，不能直接采信 provider
 * 返回的任意字符串，否则路径穿越会传播到 root 命令与内核 backing。
 */
data class ScannedImage(val fileName: String, val fullPath: String)

/**
 * 扫描结果与现有记录的合并。
 *
 * 纯函数：不读盘、不写盘，因此可以在 JVM 上完整覆盖各种交错场景。
 * 调用方必须在 DataStore 的原子更新区内、用**当时**的记录调用它，
 * 这样用户同时进行的重命名/勾选不会被扫描结果覆盖（计划 §6.2 / T17）。
 */
@OptIn(InternalSerializationApi::class)
object LibraryMerge {

    /** 按同一次成功扫描标记缺失，别名与目录边界均使用共享的 backing 规则。 */
    fun missingBackings(existing: List<DiskItem>, scanned: List<ScannedImage>, libraryPath: String): Set<String> {
        val available = scanned.mapNotNull { BackingPath.normalize(it.fullPath) }.toSet()
        return existing.mapNotNull { item ->
            val backing = BackingPath.of(item) ?: return@mapNotNull null
            if (BackingPath.isDirectChild(backing, libraryPath) && BackingPath.normalize(backing) !in available) backing
            else null
        }.toSet()
    }

    /**
     * 只做新增，绝不覆盖已有条目。
     *
     * - 按规范化 backing 路径建立索引，**包含隐藏记录** —— 隐藏过的文件再次被
     *   扫到时不能重新冒出来（T19）。
     * - 已有同路径条目原样保留 UUID、选择、显示名、模式、读写设置与 imageName。
     * - 新 ISO 默认光盘只读；新 IMG 默认 Disk 可写。
     * - 扫描现成 IMG 只登记，绝不触发会 truncate/格式化的创建入口。
     */
    fun merge(
        existing: List<DiskItem>,
        scanned: List<ScannedImage>,
        libraryPath: String
    ): List<DiskItem> {
        // 索引包含隐藏项：扫描的去重依据是文件本身，与是否显示无关。
        val knownBackings = existing
            .mapNotNull { BackingPath.normalize(BackingPath.of(it)) }
            .toMutableSet()

        val normalizedLibrary = libraryPath.trimEnd('/')
        val added = mutableListOf<DiskItem>()

        for (candidate in scanned) {
            if (!LibraryTree.isImageFileName(candidate.fileName)) continue
            if (!LibraryTree.isSafeFileName(candidate.fileName)) continue

            // 只接受库目录**直属**的文件：防止枚举结果里混进子目录或越界路径。
            val parent = candidate.fullPath.substringBeforeLast('/', "")
            if (parent != normalizedLibrary) continue
            if (candidate.fullPath != "$normalizedLibrary/${candidate.fileName}") continue

            val normalized = BackingPath.normalize(candidate.fullPath) ?: continue
            if (!knownBackings.add(normalized)) continue

            added += buildItem(candidate, normalizedLibrary)
        }

        return existing + added
    }

    private fun buildItem(candidate: ScannedImage, libraryPath: String): DiskItem {
        val isIso = candidate.fileName.lowercase().endsWith(".iso")
        return if (isIso) {
            DiskItem(
                mode = "ISO",
                path = candidate.fullPath,
                name = candidate.fileName,
                cdrom = true,
                readOnly = true
            )
        } else {
            DiskItem(
                mode = "Disk",
                path = libraryPath,
                imageName = candidate.fullPath,
                name = candidate.fileName,
                cdrom = false
            )
        }
    }
}
