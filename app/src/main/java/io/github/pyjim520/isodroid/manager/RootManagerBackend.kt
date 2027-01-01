package io.github.pyjim520.isodroid.manager

import io.github.pyjim520.isodroid.models.DiskItem
import io.github.pyjim520.isodroid.models.UsbGadgetSnapshot
import kotlinx.serialization.InternalSerializationApi

/** 预算不合法（外层超时不为正，或 HAL 的 cs 预算不为正）时不启动新拓扑写入。 */
private const val INVALID_USB_BUDGET = "Error: Invalid USB budget"

/**
 * 把 [RootManager] 适配成控制器需要的后端。
 *
 * 只做转发，不在这里拼装业务规则 —— 校验、顺序和选择写入都属于控制器，
 * 这样单测可以用 fake 覆盖真实 I/O 边界之外的全部逻辑。
 */
@OptIn(InternalSerializationApi::class)
class RootManagerBackend(private val rootManager: RootManager) : UsbBackend, FileOps {

    override suspend fun readSnapshot(timeoutMs: Long?): Result<UsbGadgetSnapshot> =
        rootManager.readGadgetSnapshot(timeoutMs ?: RootManager.USB_SNAPSHOT_TIMEOUT_MS)

    /**
     * 按请求对象里固定的计划开启：计划、介质列表、进程超时与 Shell 预算原样转发给 [RootManager]。
     *
     * 预算在这里再校验一次（F03/F04 安全契约）：超时不为正，或 HAL 的 cs 预算不为正时
     * **不启动任何拓扑写入**，直接返回稳定原因码 —— 0 不能被 Shell 解释成「不限时」。
     * Legacy 的 cs 预算恒为 null（由 Shell 自己的 60s 上限兜底），不受该限制影响。
     */
    override suspend fun turnOnGadget(request: UsbPlanRequest): String {
        if (!usableBudget(request.timeoutMs, request.budgetCs)) return INVALID_USB_BUDGET
        return rootManager.turnOnApp(
            selected = request.selected,
            timeoutMs = request.timeoutMs,
            budgetCs = request.budgetCs,
            mtpBase = request.mtpBase
        )
    }

    /** 按请求对象里固定的恢复目标关闭；预算校验与 [turnOnGadget] 同一规则。 */
    override suspend fun turnOffGadget(request: UsbStopRequest): String {
        if (!usableBudget(request.timeoutMs, request.budgetCs)) return INVALID_USB_BUDGET
        return rootManager.turnOffApp(
            recover = request.recover,
            timeoutMs = request.timeoutMs,
            budgetCs = request.budgetCs,
            mtpRestore = request.mtpRestore
        )
    }

    /** 外层进程超时必须为正；cs 预算要么不适用（Legacy 为 null），要么必须为正。 */
    private fun usableBudget(timeoutMs: Long, budgetCs: Long?): Boolean =
        timeoutMs > 0L && (budgetCs == null || budgetCs > 0L)

    override suspend fun supportsSilentProp(): Boolean = rootManager.supportsSilentProp()

    override suspend fun mountItem(item: DiskItem, timeoutMs: Long?): String = rootManager.mountItem(
        filePath = item.path ?: "",
        displayName = item.name,
        mode = item.mode,
        readOnly = item.readOnly,
        cdrom = item.cdrom,
        imagePath = item.imageName,
        timeoutMs = timeoutMs ?: RootManager.USB_LUN_SCRIPT_TIMEOUT_MS
    )

    override suspend fun ejectItem(lunId: String, timeoutMs: Long?): String =
        rootManager.ejectItem(lunId, timeoutMs ?: RootManager.USB_LUN_SCRIPT_TIMEOUT_MS)

    override suspend fun forceEjectItem(lunId: String, timeoutMs: Long?): String =
        rootManager.forceEjectItem(lunId, timeoutMs ?: RootManager.USB_LUN_SCRIPT_TIMEOUT_MS)

    // ---- FileOps ----

    /**
     * 删除底层镜像文件。
     *
     * 只允许控制器在串行区内、重新核验占用之后调用。
     */
    override suspend fun deleteFile(path: String): String = rootManager.deleteFile(path)
}
