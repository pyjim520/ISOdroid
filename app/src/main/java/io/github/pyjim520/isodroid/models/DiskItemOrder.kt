package io.github.pyjim520.isodroid.models

import kotlinx.serialization.InternalSerializationApi

/** 首页、隐藏列表与批量启动共用名称顺序；同名项按 backing 和 UUID 稳定排列。 */
@OptIn(InternalSerializationApi::class)
object DiskItemOrder : Comparator<DiskItem> {
    private val parts = Regex("[0-9]+|[^0-9]+")

    override fun compare(a: DiskItem, b: DiskItem): Int =
        compareNames(a.name, b.name).takeIf { it != 0 }
            ?: compareValues(BackingPath.of(a), BackingPath.of(b)).takeIf { it != 0 }
            ?: a.id.compareTo(b.id)

    private fun compareNames(a: String, b: String): Int {
        val left = parts.findAll(a).iterator()
        val right = parts.findAll(b).iterator()
        while (left.hasNext() && right.hasNext()) {
            val x = left.next().value
            val y = right.next().value
            val order = if (x.first() in '0'..'9' && y.first() in '0'..'9') {
                // 按完整数字比较，支持长文件名；等值时前导零较少的排在前面。
                x.toBigInteger().compareTo(y.toBigInteger()).takeIf { it != 0 }
                    ?: x.length.compareTo(y.length)
            } else {
                x.compareTo(y, ignoreCase = true)
            }
            if (order != 0) return order
        }
        return when {
            left.hasNext() -> 1
            right.hasNext() -> -1
            else -> 0
        }
    }
}
