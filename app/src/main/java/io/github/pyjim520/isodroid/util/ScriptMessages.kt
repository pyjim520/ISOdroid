package io.github.pyjim520.isodroid.util

import android.content.Context
import io.github.pyjim520.isodroid.R

/**
 * 仅在展示时翻译 root 操作的错误；原始状态仍供 RootManager 和界面判断。
 * 成功状态由调用者处理，不在此显示；未知错误保留原文主体，便于诊断。
 */
object ScriptMessages {

    private val selectionLimit = Regex("Error: Selection exceeds LUN limit \\(([0-9]+)\\)")
    private val occupiedLun = Regex("""Error: LUN ([0-9]+) still holds media \(turn USB sharing off, then on\)""")
    private val lunFlagFailure = Regex("Error: LUN [0-9]+ flags did not take effect")
    private val scriptTimeout = Regex("Error: Script timed out after ([0-9]+)ms")
    private val unconfirmedImages = Regex("Error: Could not confirm ([0-9]+) of ([0-9]+) images")
    /** A message that carries a value after a fixed prefix. */
    private class Prefixed(val prefix: String, val res: Int)

    /**
     * 动态参数随调用变化；固定消息先按 [exact] 匹配，再检查这些前缀。
     */
    private val prefixed = listOf(
        Prefixed("Error: Backing file not found: ", R.string.msg_err_backing_not_found),
        Prefixed("Error: Could not execute script - ", R.string.msg_err_exec_failed),
        Prefixed("Error: Could not install ", R.string.msg_err_install_failed),
        Prefixed("Error: Could not set read-only flag on LUN ", R.string.msg_err_ro_flag),
        Prefixed("Error: Could not set cdrom flag on LUN ", R.string.msg_err_cdrom_flag),
        Prefixed("Error: Cannot bind UDC ", R.string.msg_err_udc_busy)
    )

    /** Fixed messages produced verbatim by the scripts. */
    private val exact: Map<String, Int> = mapOf(
        // Generic / RootManager
        "Error: Device is not rooted" to R.string.msg_err_not_rooted,
        "Error: Empty path" to R.string.msg_err_empty_path,
        "Error: Could not delete file" to R.string.msg_err_delete_failed,
        "Error: Could not enable USB gadget" to R.string.msg_err_enable_gadget_failed,
        "Error: Could not set charging state" to R.string.msg_err_set_charging_failed,

        // turn_on_gadget.sh
        "Error: Missing backing path in selection" to R.string.msg_err_missing_backing,
        "Error: Invalid read-only flag in selection" to R.string.msg_err_invalid_ro_flag,
        "Error: Invalid cdrom flag in selection" to R.string.msg_err_invalid_cdrom_flag,
        "Error: Selection argument count mismatch" to R.string.msg_err_selection_args,
        "Error: Could not set up mass_storage (toggle off and retry)" to R.string.msg_err_setup_mass_storage,
        "Error: Bind did not stick (unplug cable, enable, replug)" to R.string.msg_err_bind_not_stick,
        "Error: Could not enable USB sharing through system USB service" to R.string.msg_err_enable_usb_service,
        "Error: Could not enable USB sharing through vendor USB HAL" to R.string.msg_err_enable_usb_service,
        "Error: USB mode did not restore cleanly" to R.string.msg_err_usb_restore,
        "Error: USB screen locked" to R.string.usb_screen_locked,
        "Error: USB default functions enabled" to R.string.usb_default_functions,
        "Error: USB root capability unavailable" to R.string.usb_root_unavailable,
        "Error: Unsupported USB baseline" to R.string.usb_mode_unsupported,
        "Error: Pure storage requires one ISO" to R.string.usb_pure_single_iso,
        "Error: Unsupported vendor USB composition override" to R.string.msg_err_vendor_override,
        "Error: Recover USB mode before enabling sharing" to R.string.msg_err_recover_first,
        "Error: USB sharing is already active with different media" to R.string.msg_err_already_sharing,
        "Error: Another USB operation is still in progress" to R.string.msg_err_usb_busy_other,
        "Error: Could not verify USB state" to R.string.status_usb_unverified,
        "Error: Could not clear USB session record" to R.string.msg_err_session_clear,
        "Error: A LUN still holds media (turn USB sharing off first)" to R.string.msg_err_media_occupied,
        "Error: Could not verify USB state after starting sharing" to R.string.msg_err_start_unverified,
        "Error: USB mode conflict" to R.string.status_usb_mode_conflict,
        "Error: Invalid USB budget" to R.string.msg_err_invalid_usb_budget,
        "Error: Could not confirm USB sharing has stopped" to R.string.msg_err_usb_restore,
        "Error: LUN flags did not match the requested values" to R.string.msg_err_lun_flags,
        "Error: Media is now mounted; eject it before recovery" to R.string.msg_err_lun_eject_first,
        "Error: USB operation timed out; refresh to verify state" to R.string.msg_err_usb_budget,
        "Error: USB operation timed out before enabling sharing" to R.string.msg_err_usb_budget,
        "Error: Not enough budget left to enable USB sharing safely" to R.string.msg_err_usb_budget,
        "Error: USB mode changed during preparation; aborted without overriding" to R.string.msg_err_usb_changed,
        "Error: Could not set vendor USB composition" to R.string.msg_err_enable_usb_service,
        "Error: Monotonic clock unavailable" to R.string.msg_err_usb_clock,
        "Error: Could not enable USB sharing on legacy USB stack" to R.string.msg_err_enable_legacy_stack,

        // turn_off_gadget.sh
        "Error: Could not read LUN media before stopping" to R.string.msg_err_read_lun,
        "Error: A LUN still holds media (eject it before stopping)" to R.string.msg_err_lun_eject_first,
        "Error: USB config did not restore cleanly" to R.string.msg_err_usb_restore,

        // gadget_common.sh
        "Error: ConfigFS usb_gadget not found" to R.string.msg_err_no_configfs,
        "Error: No USB gadget found" to R.string.msg_err_no_gadget,
        "Error: Cannot set up mass_storage (unbind first)" to R.string.msg_err_setup_mass_storage,
        "Error: No UDC controller found" to R.string.msg_err_no_udc,

        // mount_item.sh / eject_item.sh / force_eject_item.sh
        "Error: Gadget is not bound, toggle USB gadget off and on again" to R.string.msg_err_gadget_not_bound,
        "Error: Gadget is off, enable USB gadget first" to R.string.msg_err_gadget_off,
        "Error: No free slots" to R.string.msg_err_no_free_slots,
        "Error: Host locked this LUN (eject/unmount on the PC first, then retry)" to R.string.msg_err_host_locked,
        "Error: Host locked this LUN and this kernel has no forced_eject (eject/unmount on the PC first)" to R.string.msg_err_host_locked_no_force,
        "Error: Invalid LUN id" to R.string.msg_err_invalid_lun,
        "Error: LUN not found" to R.string.msg_err_lun_not_found,
        "Error: Force eject failed" to R.string.msg_err_force_eject_failed,
        "Error: Could not set read-only flag" to R.string.msg_err_set_ro_flag,
        "Error: Could not set CD-ROM flag" to R.string.msg_err_set_cdrom_flag,

        // probe_max_luns.sh
        "Error: Cannot probe (disable the USB gadget and retry)" to R.string.msg_err_probe_disable_first,
        "Error: Could not probe LUN limit" to R.string.msg_err_probe_failed,

        // create_disk_image.sh
        "Error: Could not create disk image" to R.string.msg_err_create_failed,
        "Error: Failed to create image with truncate" to R.string.msg_err_truncate_failed,
        "Error: exFAT formatting needs a missing tool (mkfs.exfat)" to R.string.msg_err_no_mkfs_exfat,
        "Error: mkfs.exfat failed" to R.string.msg_err_mkfs_exfat_failed,
        "Error: FAT32 formatting needs a missing tool (newfs_msdos/mkfs.vfat)" to R.string.msg_err_no_mkfs_fat32,
        "Error: FAT32 formatting needs a free loop device" to R.string.msg_err_fat32_no_loop,
        "Error: FAT32 formatting failed" to R.string.msg_err_fat32_failed,
        "Error: ext4 formatting needs a missing tool (mkfs.ext4)" to R.string.msg_err_no_mkfs_ext4,
        "Error: mkfs.ext4 failed" to R.string.msg_err_mkfs_ext4_failed,
        "Error: NTFS formatting needs a missing tool (mkfs.ntfs)" to R.string.msg_err_no_mkfs_ntfs,
        "Error: mkfs.ntfs failed" to R.string.msg_err_mkfs_ntfs_failed,
        "Error: F2FS formatting needs a missing tool (mkfs.f2fs)" to R.string.msg_err_no_mkfs_f2fs,
        "Error: F2FS formatting needs a free loop device" to R.string.msg_err_f2fs_no_loop,
        "Error: mkfs.f2fs failed" to R.string.msg_err_mkfs_f2fs_failed,
        "Error: Could not detach loop device" to R.string.msg_err_loop_detach_failed,

        // set_charging_state.sh
        "Error: Charging control did not take effect (no usable input_suspend/charging_enabled node)" to R.string.msg_err_charging_failed,

        // 镜像库：目录管理门禁（与设置页禁用态显示的原因共用同一条文案）
        "Error: Wait for the current operation to finish" to R.string.library_block_busy,
        "Error: Turn USB sharing off before changing the image library" to R.string.library_block_sharing,
        "Error: Eject the mounted image before changing the image library" to R.string.library_block_media,

        // 镜像库：创建与导入
        "Error: Select an image folder first" to R.string.err_no_library,
        "Error: Target already exists" to R.string.msg_err_target_exists,
        "Error: Only .iso and .img files can be imported" to R.string.msg_err_import_only_images,
        "Error: Could not import image" to R.string.msg_err_import_failed,
        "Error: Could not publish disk image" to R.string.msg_err_create_failed
    )

    /**
     * Localized text for a raw script/RootManager result.
     *
     * Only this display copy is translated: callers must keep matching on the
     * original string (e.g. `startsWith("Error")`, `contains("FAT32_TOO_SMALL")`).
     */
    fun display(context: Context, raw: String): String {
        val msg = raw.trim()
        if (msg.isEmpty()) return msg

        exact[msg]?.let { return context.getString(it) }

        selectionLimit.matchEntire(msg)?.let {
            return context.getString(R.string.msg_err_selection_limit, it.groupValues[1])
        }
        occupiedLun.matchEntire(msg)?.let {
            return context.getString(R.string.msg_err_lun_still_holds, it.groupValues[1])
        }
        unconfirmedImages.matchEntire(msg)?.let {
            return context.getString(R.string.msg_err_unconfirmed_images, it.groupValues[1], it.groupValues[2])
        }
        if (lunFlagFailure.matches(msg)) return context.getString(R.string.msg_err_lun_flags)
        scriptTimeout.matchEntire(msg)?.let {
            return context.getString(R.string.msg_err_script_timeout, it.groupValues[1])
        }

        for (rule in prefixed) {
            if (msg.startsWith(rule.prefix)) {
                return context.getString(rule.res, msg.removePrefix(rule.prefix))
            }
        }

        // Fallbacks so an unmapped message still reads naturally.
        return when {
            msg.startsWith("Error: ") ->
                context.getString(R.string.msg_error_prefix) + "：" + msg.removePrefix("Error: ")
            msg == "Error" -> context.getString(R.string.msg_error_prefix)
            else -> msg
        }
    }
}
