package io.github.pyjim520.isodroid.models


/**
 * 创建表单的容量校验。
 *
 * 纯函数：容量来自用户输入，必须先排除 NaN/Infinity/负数/超出可用范围，
 * 再换算成字节。放在这里是为了能在 JVM 上覆盖每种拒绝分支，而不是只靠
 * 界面上的 `enabled` 判定。
 */
object DiskImageSize {

    /** 单个镜像的容量上限：1 TiB。超过它的值几乎总是输入错误。 */
    const val MAX_GB = 1024.0

    /** 最小容量：1 MB。低于它的镜像无法承载任何文件系统。 */
    const val MIN_GB = 0.001

    private const val BYTES_PER_GB = 1000.0 * 1000.0 * 1000.0

    /**
     * 把用户输入的 GB 值换算为字节数。
     *
     * @return 成功返回正字节数；失败返回可直接展示的错误
     */
    fun toBytes(sizeGB: Double): Result<Long> {
        if (sizeGB.isNaN() || sizeGB.isInfinite()) {
            return Result.failure(IllegalArgumentException("Error: Disk size must be a number"))
        }
        if (sizeGB <= 0.0) {
            return Result.failure(IllegalArgumentException("Error: Disk size must be greater than 0"))
        }
        if (sizeGB < MIN_GB) {
            return Result.failure(IllegalArgumentException("Error: Disk size is too small"))
        }
        if (sizeGB > MAX_GB) {
            return Result.failure(IllegalArgumentException("Error: Disk size is too large"))
        }
        // 上面的区间已经保证换算结果为正：MIN_GB 对应 1_000_000 字节。
        return Result.success((sizeGB * BYTES_PER_GB).toLong())
    }

    /** 表单里用于提示的等价校验，避免 UI 与提交路径各写一套判断。 */
    fun isAcceptable(sizeGB: Double): Boolean = toBytes(sizeGB).isSuccess

}
