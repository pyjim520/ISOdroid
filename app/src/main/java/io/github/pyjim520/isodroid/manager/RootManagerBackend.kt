package io.github.pyjim520.isodroid.manager

import io.github.pyjim520.isodroid.models.DiskItem
import io.github.pyjim520.isodroid.models.UsbGadgetSnapshot
import kotlinx.serialization.InternalSerializationApi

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

    override suspend fun turnOnGadget(
        selected: List<DiskItem>,
        timeoutMs: Long?,
        budgetCs: Long?,
        mtpBase: MtpBaseSpec?
    ): String = rootManager.turnOnApp(
        selected = selected,
        timeoutMs = timeoutMs ?: RootManager.USB_LEGACY_TURN_TIMEOUT_MS,
        budgetCs = budgetCs,
        mtpBase = mtpBase
    )

    override suspend fun turnOffGadget(
        recover: Boolean,
        timeoutMs: Long?,
        budgetCs: Long?,
        mtpRestore: MtpRestoreSpec?
    ): String = rootManager.turnOffApp(
        recover = recover,
        timeoutMs = timeoutMs ?: RootManager.USB_LEGACY_TURN_TIMEOUT_MS,
        budgetCs = budgetCs,
        mtpRestore = mtpRestore
    )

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
