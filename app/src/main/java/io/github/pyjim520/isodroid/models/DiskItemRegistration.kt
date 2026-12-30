package io.github.pyjim520.isodroid.models

/**
 * 登记新镜像时的决策：新插入，还是按**重建**语义更新既有记录。
 *
 * 抽成纯函数的原因：同 backing 的历史记录可能仍带着 `isHidden` / `isSelected`
 * 以及上一次扫描留下的「文件缺失」标记。外部删除文件后重新创建同名镜像时，
 * 如果只是原样返回旧记录，用户会看到「文件已重建，但仍显示隐藏/已选中/缺失」。
 *
 * 重建必须**保留 UUID**（关联、选择、隐藏都以 UUID 为键），同时把记录恢复成
 * 一条刚创建好的新文件：取消隐藏、取消选择。
 */
@OptIn(kotlinx.serialization.InternalSerializationApi::class)
object DiskItemRegistration {

    /** 一次登记的最终动作。 */
    sealed interface Plan {
        val item: DiskItem

        /** 库里还没有同 backing 的记录：直接插入。 */
        data class Insert(override val item: DiskItem) : Plan

        /** 同 backing 已有记录：保留身份和配置，更新文件信息并重置隐藏、选择状态。 */
        data class Rebuild(override val item: DiskItem) : Plan

        /** DataStore 与回归测试执行同一份列表更新逻辑。 */
        fun applyTo(current: List<DiskItem>): List<DiskItem> = when (this) {
            is Insert -> current + item
            is Rebuild -> current.map { if (it.id == item.id) item else it }
        }
    }

    /**
     * 决定如何登记 [incoming]。
     *
     * @param current 当前记录（调用方必须传 DataStore 原子区内的最新列表）
     */
    fun plan(current: List<DiskItem>, incoming: DiskItem): Plan {
        val backing = BackingPath.normalize(BackingPath.of(incoming))

        val existing = current.firstOrNull {
            BackingPath.normalize(BackingPath.of(it)) == backing
        } ?: return Plan.Insert(incoming)

        // 文件重建不等于重置 USB 配置，特别不能把用户的只读镜像悄悄变成可写。
        return Plan.Rebuild(
            existing.copy(
                mode = incoming.mode,
                path = incoming.path,
                imageName = incoming.imageName,
                diskSizeGB = incoming.diskSizeGB,
                readOnly = existing.effectiveReadOnly(),
                isHidden = false,
                isSelected = false
            )
        )
    }
}
