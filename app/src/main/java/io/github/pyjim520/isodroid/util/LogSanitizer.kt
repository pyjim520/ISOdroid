package io.github.pyjim520.isodroid.util

/**
 * 导出诊断日志前的隐私脱敏。
 *
 * 应用内私有日志保留完整信息以便排查，分享出去的文件经过这里处理。
 */
object LogSanitizer {
    /**
     * @param text 原始日志文本
     * @param redactStorageDirs 为 true 时把 `/storage/emulated/0/<目录>/` 中的顶层目录名替换为 `<dir>`
     */
    fun sanitize(text: String, redactStorageDirs: Boolean = true): String {
        val sb = StringBuilder(text.length)
        for (line in text.lineSequence()) {
            sb.append(sanitizeLine(line, redactStorageDirs)).append('\n')
        }
        return sb.toString()
    }

    fun sanitizeLine(line: String, redactStorageDirs: Boolean = true): String {
        var out = line
        // 序列号键值对或 JSON 字段（不截断长度信息之外的任何提示）
        out = SERIAL_PATTERN.replace(out) { m -> "${m.groupValues[1]}<redacted>" }
        // RootManager args=[max, manufacturer, product, serial] 形式：第 4 个元素替换为 <redacted>
        out = ARGS_SERIAL_PATTERN.replace(out) { m -> "${m.groupValues[1]}<redacted>]" }
        if (redactStorageDirs) {
            out = STORAGE_DIR_PATTERN.replace(out, "/storage/emulated/0/<dir>/")
        }
        return out
    }

    private val SERIAL_PATTERN = Regex(
        """((?i:serialnumber|serial_no|usb_serial|serial)\s*[=:]\s*"?)([A-Za-z0-9]{4,})"""
    )

    private val ARGS_SERIAL_PATTERN = Regex(
        """(args=\[[^\]\n]*,[^\]\n]*,[^\]\n]*,)([^\]\n]*)(\])"""
    )

    private val STORAGE_DIR_PATTERN = Regex(
        """/storage/emulated/0/([^/\s'"(),]+)/"""
    )
}
