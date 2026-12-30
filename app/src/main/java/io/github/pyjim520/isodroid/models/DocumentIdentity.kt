package io.github.pyjim520.isodroid.models

/**
 * SAF 文档 id 的同一性判断。
 *
 * 从 `ContentImportIo` 抽出来是为了能在 JVM 上覆盖：这段逻辑决定「源是不是库内
 * 的同一个文件」，判错会导致复制自己、或让恢复/隐藏匹配到无关条目。
 *
 * 只做**可准确确认**的判断：authority、树文档 id、文件名三者都吻合才算同一文件，
 * 任何不确定都返回 false 让流程走正常复制，绝不猜。
 */
object DocumentIdentity {

    /**
     * 源文档是否就是库内 [fileName] 这个文件。
     *
     * @param sourceAuthority 源 URI 的 authority
     * @param sourceDocId 源 URI 的文档 id
     * @param treeAuthority 库树 URI 的 authority
     * @param treeDocId 库树 URI 的树文档 id
     */
    fun isSameFile(
        sourceAuthority: String?,
        sourceDocId: String?,
        treeAuthority: String?,
        treeDocId: String?,
        fileName: String
    ): Boolean {
        if (sourceAuthority.isNullOrEmpty() || treeAuthority.isNullOrEmpty()) return false
        // 不同 provider 可能给出形状相同但完全无关的 id，必须核对 authority。
        if (!sourceAuthority.equals(treeAuthority, ignoreCase = true)) return false
        if (sourceDocId.isNullOrEmpty() || treeDocId.isNullOrEmpty()) return false
        if (!LibraryTree.isSafeFileName(fileName)) return false

        // 卷根（`primary:`、`A1B2-3C4D:`）的树 id 已经以 `:` 结尾，
        // 子文档 id 是直接拼接文件名，不能再补一个 `/`。
        val separator = if (treeDocId.endsWith(":")) "" else "/"
        return sourceDocId == "$treeDocId$separator$fileName"
    }
}
