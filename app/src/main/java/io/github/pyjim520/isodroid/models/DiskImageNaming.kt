package io.github.pyjim520.isodroid.models

/**
 * 磁盘镜像的命名与临时文件规则。
 *
 * 全部为纯函数：名称校验、临时名生成、发布目标推导都需要在 JVM 上覆盖，
 * 因为这些字符串会直接进入 root 命令与文件系统路径。
 */
object DiskImageNaming {

    /** 临时文件前缀：扫描必须忽略它，避免把半成品当成可用镜像。 */
    const val TEMP_PREFIX = ".isodroid-"
    const val TEMP_SUFFIX = ".part"

    /**
     * 校验用户输入的镜像名。
     *
     * 只接受**单个文件名**：拒绝目录分隔符、路径穿越与控制字符，
     * 并且**不悄悄替换成另一个名称** —— 用户看到的就必须是最终落盘的名字。
     */
    fun validateName(raw: String): Result<String> {
        val name = raw.trim()
        if (name.isEmpty()) {
            return Result.failure(IllegalArgumentException("Error: Name is required"))
        }
        if (!LibraryTree.isSafeFileName(name)) {
            return Result.failure(IllegalArgumentException("Error: Name cannot contain separators or control characters"))
        }
        // 名字里再带扩展名会让最终文件变成 xxx.img.img；明确拒绝而不是猜。
        if (name.lowercase().endsWith(".img") || name.lowercase().endsWith(".iso")) {
            return Result.failure(IllegalArgumentException("Error: Omit the file extension"))
        }
        return Result.success(name)
    }

    /** 最终文件名：`<name>.img`。 */
    fun finalFileName(name: String): String = "$name.img"

    /**
     * 本次创建的临时文件名。
     *
     * 放在**同一目录**：跨文件系统的重命名不是原子操作，发布就可能在中途失败。
     */
    fun tempFileName(token: String): String = "$TEMP_PREFIX$token$TEMP_SUFFIX"

    /** 是否为本次流程产生的临时文件（扫描与清理都据此判断）。 */
    fun isTempFileName(name: String): Boolean =
        name.startsWith(TEMP_PREFIX) && name.endsWith(TEMP_SUFFIX)
}
