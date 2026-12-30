package io.github.pyjim520.isodroid.models

import kotlinx.serialization.InternalSerializationApi

/**
 * 实际 backing 路径的解释与规范化（计划 §4.4）。
 *
 * 两个用途要分开：
 * - **身份匹配**用规范化路径，避免同一文件被当成两个；
 * - **展示与传参**用原始路径，保留用户看到的原样字符串。
 *
 * 明确不做的事：
 * - 不对整个路径 lowercase：小写会破坏大小写敏感的文件系统上的区分。
 * - 不删除路径内的空格。
 *
 * 已知边界：本机文件系统启用了大小写折叠（实测 `Download` 与 `download`
 * 指向同一 inode）。当内核回报的拼写与记录不同时，本函数不会把它们判为同一
 * 文件，而是让调用方按「无法确认映射」处理 —— 宁可不采纳，也不误判占用状态。
 */
@OptIn(InternalSerializationApi::class)
object BackingPath {

    /** 同一存储的常见别名前缀，统一到 `/storage/emulated/0`。 */
    private val ALIAS_PREFIXES = listOf(
        "/sdcard",
        "/storage/self/primary",
        "/mnt/sdcard",
        "/0"
    )

    private const val CANONICAL_ROOT = "/storage/emulated/0"

    /**
     * 记录对应的实际 backing 文件路径。
     *
     * ISO 用文件 `path`；Disk 优先完整 `imageName`，否则保留基线的
     * `path/name.img` 解释（显示名改动不视为重命名）。
     */
    fun of(item: DiskItem): String? = if (item.mode.equals("Disk", ignoreCase = true)) {
        item.imageName?.takeIf { it.isNotBlank() }
            ?: item.path?.takeIf { it.isNotBlank() }?.let { "$it/${item.name}.img" }
    } else {
        item.path?.takeIf { it.isNotBlank() }
    }

    /**
     * 用于身份匹配的规范化路径。
     *
     * - 折叠重复斜杠、去掉结尾斜杠（根目录除外）
     * - 把已知别名前缀映射为规范根
     * - 保留大小写与内部空格
     *
     * 输入为空或只含空白时返回 null，调用方必须当作「无 backing」处理。
     */
    fun normalize(path: String?): String? {
        val raw = path?.trim() ?: return null
        if (raw.isEmpty()) return null

        val collapsed = collapseSlashes(raw)
        val canonical = applyAlias(collapsed)
        return canonical.trimEnd('/').ifEmpty { "/" }
    }

    /** 判断两个路径是否指向同一记录目标（规范化后精确比较）。 */
    fun sameTarget(a: String?, b: String?): Boolean {
        val na = normalize(a) ?: return false
        val nb = normalize(b) ?: return false
        return na == nb
    }

    /** 当前库仅扫描第一层文件，目录边界不能用字符串前缀代替。 */
    fun isDirectChild(path: String?, directory: String): Boolean {
        val file = normalize(path) ?: return false
        val parent = normalize(directory) ?: return false
        return file.substringBeforeLast('/', "") == parent.trimEnd('/')
    }

    private fun collapseSlashes(path: String): String {
        val sb = StringBuilder(path.length)
        var lastWasSlash = false
        path.forEach { ch ->
            if (ch == '/') {
                if (!lastWasSlash) sb.append(ch)
                lastWasSlash = true
            } else {
                sb.append(ch)
                lastWasSlash = false
            }
        }
        return sb.toString()
    }

    private fun applyAlias(path: String): String {
        ALIAS_PREFIXES.forEach { alias ->
            // 只有整段前缀匹配才替换，避免 /sdcardx 这类同前缀路径被误改。
            if (path == alias) return CANONICAL_ROOT
            if (path.startsWith("$alias/")) {
                return CANONICAL_ROOT + path.removePrefix(alias)
            }
        }
        return path
    }
}
