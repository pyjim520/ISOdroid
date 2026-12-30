package io.github.pyjim520.isodroid.models

/**
 * 镜像库位置：SAF 树授权 + 可映射的本地路径。
 *
 * 两者都必须存在且各自有效：树授权用于 SAF 枚举/文件流，本地路径用于 root
 * 创建与内核打开。**授权可用不代表内核可挂载**，最终操作仍要检查错误。
 */
data class LibraryLocation(
    /** SAF 卷标识，例如 `primary`。 */
    val volumeId: String,
    /** 相对卷根的路径（可能为空 = 卷根本身）；目录名允许含冒号。 */
    val relativePath: String,
    /** 卷根对应的本地路径。 */
    val volumeRoot: String
) {
    /** 用于 root / 内核的本地绝对路径。 */
    val localPath: String
        get() = if (relativePath.isEmpty()) volumeRoot else "$volumeRoot/$relativePath"
}

/**
 * 镜像库目录的解析与校验。
 *
 * 全部为纯函数，便于在 JVM 上覆盖各种畸形输入。
 */
object LibraryTree {

    private const val AUTHORITY = "com.android.externalstorage.documents"
    private const val TREE_PREFIX = "content://$AUTHORITY/tree/"
    private const val PRIMARY_ROOT = "/storage/emulated/0"

    /**
     * 解析 `OpenDocumentTree` 返回的树 URI。
     *
     * 关键点（计划 §6.1）：
     * - 只在**第一个** `:` 处分隔 volume 与相对路径。目录名本身可以含冒号
     *   （例如 `a:b/c`），从后面切会把路径截断成错误的位置。
     * - 只接受 externalstorage provider。其它 provider（云端、第三方）无法给出
     *   可靠的本地路径，必须明确失败让调用方**保留原库**，而不是猜一个路径。
     * - 拒绝路径穿越与控制字符：解析结果会被拼进 root 命令与内核 backing。
     */
    fun parse(treeUri: String?): Result<LibraryLocation> {
        if (treeUri.isNullOrBlank()) {
            return Result.failure(IllegalArgumentException("Error: Empty library URI"))
        }
        if (!treeUri.startsWith(TREE_PREFIX)) {
            return Result.failure(IllegalArgumentException("Error: Unsupported library provider"))
        }

        val docId = percentDecode(treeUri.removePrefix(TREE_PREFIX))
        val separator = docId.indexOf(':')
        if (separator <= 0) {
            return Result.failure(IllegalArgumentException("Error: Malformed library document id"))
        }

        val volumeId = docId.substring(0, separator)
        if (!isSimpleSegment(volumeId)) {
            return Result.failure(IllegalArgumentException("Error: Malformed library volume id"))
        }

        val rawRelative = docId.substring(separator + 1)
        val relative = rawRelative.trim('/')
        if (relative.isNotEmpty() && !isSafeRelativePath(relative)) {
            return Result.failure(IllegalArgumentException("Error: Unsafe library path"))
        }

        val root = if (volumeId.equals("primary", ignoreCase = true)) PRIMARY_ROOT else "/storage/$volumeId"
        return Result.success(LibraryLocation(volumeId, relative, root))
    }

    /**
     * 从库位置与单段文件名构造真实路径。
     *
     * 文件名必须是**单段**：含分隔符、`..`、控制字符一律拒绝，绝不静默改名或
     * 逃逸出库目录。
     */
    fun resolveFile(location: LibraryLocation, fileName: String): Result<String> {
        if (!isSafeFileName(fileName)) {
            return Result.failure(IllegalArgumentException("Error: Unsafe file name"))
        }
        return Result.success("${location.localPath}/$fileName")
    }

    /** 单段文件名：非空、非 `.`/`..`、不含分隔符或控制字符。 */
    fun isSafeFileName(name: String): Boolean {
        if (name.isBlank()) return false
        if (name == "." || name == "..") return false
        if (name.contains('/') || name.contains('\\')) return false
        if (name.contains('\u0000')) return false
        // 控制字符（含换行、制表）会被 shell 与 configfs 当成字段分隔，必须拒绝。
        return name.none { it.code < 0x20 || it.code == 0x7f }
    }

    /**
     * 后缀校验：大小写不敏感地接受 `.iso` / `.img`。
     *
     * `.part` 是复制中的临时文件，永远不算镜像；扫描必须忽略以避免把半成品
     * 当成可用镜像（计划 §6.2）。
     */
    fun isImageFileName(name: String): Boolean {
        val lower = name.lowercase()
        if (lower.endsWith(".part")) return false
        return lower.endsWith(".iso") || lower.endsWith(".img")
    }

    /** 多段相对路径：每段都必须是安全单段。 */
    private fun isSafeRelativePath(relative: String): Boolean =
        relative.split('/').all { it.isNotEmpty() && isSafeFileName(it) }

    private fun isSimpleSegment(segment: String): Boolean =
        segment.isNotEmpty() && segment.none { it == '/' || it == '\\' || it.code < 0x20 || it.code == 0x7f }

    /**
     * 百分号解码。
     *
     * 自行实现而不用 `android.net.Uri`：解析规则需要能在 JVM 单测里验证，
     * 而且不能把 `+` 当成空格（目录名里的 `+` 是字面量）。
     *
     * **按 UTF-8 解码字节序列**：`%E9%95%9C%E5%83%8F` 是「镜像」的 UTF-8 字节，
     * 逐字节转字符会得到乱码，中文目录名因此解析失败。
     * 非法字节序列保留原文（`%E9` 原样留下），让上层按「无法确认」处理，
     * 而不是把它替换成 U+FFFD 后当成一个合法目录名。
     */
    private fun percentDecode(input: String): String {
        val out = StringBuilder(input.length)
        // 连续 %XX 组成一个字节序列，遇到字面字符或结束才解码。
        val pending = java.io.ByteArrayOutputStream(8)
        val rawPending = StringBuilder(8)

        fun flush() {
            if (pending.size() == 0) {
                rawPending.setLength(0)
                return
            }
            val decoded = try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(pending.toByteArray()))
                    .toString()
            } catch (_: Exception) {
                null
            }
            // 解不出来就保留原始的 %XX 文本，绝不猜。
            out.append(decoded ?: rawPending.toString())
            pending.reset()
            rawPending.setLength(0)
        }

        var i = 0
        while (i < input.length) {
            val c = input[i]
            val value = if (c == '%' && i + 2 <= input.length - 1) {
                input.substring(i + 1, i + 3).toIntOrNull(16)
            } else {
                null
            }
            if (value == null) {
                flush()
                out.append(c)
                i++
            } else {
                pending.write(value)
                rawPending.append(input, i, i + 3)
                i += 3
            }
        }
        flush()
        return out.toString()
    }
}
