package io.github.pyjim520.isodroid.models

import kotlinx.serialization.Serializable
import java.util.UUID

/**
 * 一条「经回读确认」的挂载关联记录。
 *
 * 定性（重要）：这只证明**过去发生过一次成功的写入并被内核接受**，
 * **不能证明当前文件身份**。内核通过 FUSE 视图回报的路径会丢失挂载根
 * （实测 `/storage/emulated/0/...` 被回报为 `/0/...`）且大小写会变化，
 * 因此无法用它做文件身份核验。本记录的作用是恢复日常体验，
 * **不是内核文件身份核验的等价替代**。
 *
 * 因此涉及介质占用的删除、隐藏等操作仍需经控制器占用门禁核验（见控制器里的文件安全规则）。
 */
@Serializable
data class MountAssociation(
    /** 镜像记录 UUID。 */
    @Serializable(with = UUIDSerializer::class)
    val itemId: UUID,
    /** 当时请求的路径；参与同 backing 重复挂载检查，并保留作诊断参考。 */
    val requestPath: String,
    /** 目标 gadget 名。 */
    val gadget: String,
    /** 目标 function 名。 */
    val function: String,
    /** 装载到的 LUN。 */
    val lunId: String,
    /**
     * **写入成功后实际观测到的内核原文**（一到多个）。
     *
     * 刻意不要求它等于 requestPath —— 那正是本方案要解决的问题。
     *
     * 为什么是多个：内核在「主机尚未打开 LUN」时返回写入的原始字符串，
     * 主机打开后改由 `d_path()` 渲染，而 `d_path()` 的结果取决于读取进程的
     * 挂载命名空间（实测同一文件可被回报为
     * `/storage/emulated/0/Download/x.iso` 与 `/0/Download/x.iso`）。
     * 这些形态都是同一文件的**真实观测**，所以全部记录；
     * 判定时只接受与观测形态指向同一目标（含已知主用户存储别名等价）的回报，
     * **不按前缀猜测未观测过的目录映射**。
     */
    val observedBackings: List<String>,
    val readOnly: Boolean,
    val cdrom: Boolean,
    /** 建立关联时的设备启动标识；不同则整份关联作废。 */
    val bootId: String
)

/** 关联集合，按设备启动标识整份管理。 */
@Serializable
data class MountAssociationSet(
    val bootId: String = "",
    val associations: List<MountAssociation> = emptyList()
)
