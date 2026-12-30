package io.github.pyjim520.isodroid.manager

/**
 * 一次 root 脚本执行的结构化结果。
 *
 * 拆开三个通道是必要的：
 * - stdout 承载协议（脚本的状态行、快照的定长多行文本）。
 * - stderr 只用于诊断，**不能覆盖状态** —— 之前的实现把 stderr 追加到 stdout 尾部，
 *   于是任何一行诊断都会变成「最后一行」，把真正的成功/失败状态挤掉。
 * - exitCode 是独立信号：脚本可能打印了 Success 却在之后失败退出。
 */
data class ScriptResult(
    val stdout: String,
    val stderr: String,
    val exitCode: Int
) {
    /**
     * 最终状态行：只取 **stdout** 的最后非空行。
     *
     * 两种情况下返回空串，调用者一律按失败处理：
     * - stdout 没有任何非空行（没有可依据的状态）。
     * - 非零退出却声称 Success —— 退出码说失败而输出说成功时不能信成功，
     *   否则会把「脚本中途死掉但之前打印过 Success」当成成功。
     */
    fun status(): String {
        val line = stdout.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .lastOrNull()
            ?: return ""
        if (exitCode != 0 && line.startsWith("Success")) return ""
        return line
    }

    /** 严格成功：退出码为 0 且状态行以 Success 开头。 */
    fun isSuccess(): Boolean = exitCode == 0 && status().startsWith("Success")

    /** 退出码非零，或状态行明确以 Error 开头。 */
    fun isFailure(): Boolean = exitCode != 0 || status().startsWith("Error")

    /** 诊断文本；为空表示没有 stderr 输出。 */
    fun diagnostics(): String = stderr.trim()
}
