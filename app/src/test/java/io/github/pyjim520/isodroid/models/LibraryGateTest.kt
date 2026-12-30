package io.github.pyjim520.isodroid.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U01–U04：文件入口与目录授权的接续判定。
 *
 * 这些断言保护的是「把不可用的目录当成可用」和「授权失败却继续原动作」
 * 两类故障 —— 它们都会让用户在一个必然失败的路径上操作。
 */
class LibraryGateTest {

    // ---------- U01 / U02：首次未配置必须先授权 ----------

    @Test
    fun firstUseAlwaysNeedsAuthorization() {
        // 未配置是唯一条件：即使权限标记与扫描错误都为空，也必须先授权。
        assertTrue(
            LibraryGate.needsAuthorization(
                configured = false, permissionExpired = false, lastScanError = null
            )
        )
        // 未核验（冷启动）时 UI 不应直接判定为「未配置」；这里断言的是
        // 一旦确认为未配置，判定结果就必须是「先授权」。
        assertTrue(
            "未配置时其它状态如何都不改变结论",
            LibraryGate.needsAuthorization(
                configured = false, permissionExpired = true, lastScanError = "Error: Library scan failed"
            )
        )
    }

    // ---------- U04：已配置且可用则直接打开入口 ----------

    @Test
    fun configuredAndHealthyOpensTheEntryDirectly() {
        assertFalse(
            "已配置目录点创建/导入：不再请求目标目录",
            LibraryGate.needsAuthorization(configured = true, permissionExpired = false, lastScanError = null)
        )
    }

    // ---------- U06：授权失效与目录不可用 ----------

    @Test
    fun expiredPermissionNeedsReauthorization() {
        assertTrue(
            LibraryGate.needsAuthorization(configured = true, permissionExpired = true, lastScanError = null)
        )
    }

    @Test
    fun unavailableDirectoryNeedsReauthorization() {
        assertTrue(
            "拔卡/目录不可用：先修复，不跳过前置检查",
            LibraryGate.needsAuthorization(
                configured = true,
                permissionExpired = false,
                lastScanError = "Error: Library scan failed"
            )
        )
    }

    // ---------- U03 / §4.3：授权后的接续 ----------

    @Test
    fun continuesOnlyWhenSavedAndScanSucceeded() {
        assertTrue(
            LibraryGate.shouldContinueAfterAuthorization(
                settingSaved = true, scanSucceeded = true, hasPendingAction = true
            )
        )
    }

    @Test
    fun savedButScanFailedDoesNotContinue() {
        assertFalse(
            "设置已保存 ≠ 库已就绪：首次扫描失败不得自动继续原动作",
            LibraryGate.shouldContinueAfterAuthorization(
                settingSaved = true, scanSucceeded = false, hasPendingAction = true
            )
        )
    }

    @Test
    fun cancelledAuthorizationDoesNotContinue() {
        assertFalse(
            "取消授权：不新建、不登记、不打开后续选择器",
            LibraryGate.shouldContinueAfterAuthorization(
                settingSaved = false, scanSucceeded = false, hasPendingAction = true
            )
        )
        assertFalse(
            "没有待执行动作时不得凭空继续",
            LibraryGate.shouldContinueAfterAuthorization(
                settingSaved = true, scanSucceeded = true, hasPendingAction = false
            )
        )
    }

    // ---------- 目录管理门禁矩阵（首页/设置页/入口/选择器返回共用） ----------

    private fun block(
        fileTaskBusy: Boolean = false,
        usbBusy: Boolean = false,
        snapshotOk: Boolean = true,
        isSharing: Boolean = false,
        anyLunHasMedia: Boolean = false
    ) = LibraryGate.directoryChangeBlock(
        fileTaskBusy, usbBusy, snapshotOk, isSharing, anyLunHasMedia
    )

    @Test
    fun busyFileTaskBlocksDirectoryChange() {
        assertEquals(LibraryGate.DirectoryBlock.BUSY, block(fileTaskBusy = true))
    }

    @Test
    fun busyUsbStartStopBlocksDirectoryChange() {
        assertEquals(LibraryGate.DirectoryBlock.BUSY, block(usbBusy = true))
    }

    @Test
    fun verifiedSharingBlocksWithSharingReason() {
        assertEquals(LibraryGate.DirectoryBlock.SHARING, block(isSharing = true))
    }

    @Test
    fun verifiedResidualMediaBlocksWithMediaReason() {
        assertEquals(LibraryGate.DirectoryBlock.MEDIA, block(anyLunHasMedia = true))
    }

    @Test
    fun verifiedIdleAllowsDirectoryChange() {
        assertEquals(LibraryGate.DirectoryBlock.ALLOWED, block())
    }

    @Test
    fun unverifiedUsbAllowsDirectoryChangeEvenWithStaleOccupancy() {
        // 状态未知时不得把上一次成功快照里的占用信息当作当前已确认事实。
        assertEquals(
            LibraryGate.DirectoryBlock.ALLOWED,
            block(snapshotOk = false, isSharing = true, anyLunHasMedia = true)
        )
    }

    @Test
    fun busyWinsOverUnverifiedUsb() {
        // 启停进行中仍然禁止，即使快照不可用。
        assertEquals(LibraryGate.DirectoryBlock.BUSY, block(usbBusy = true, snapshotOk = false))
    }

    // ---------- 选择器返回后的提交路径：自身占用必须排除 ----------

    @Test
    fun submissionIsNotBlockedByItsOwnFileTaskOwnership() {
        // 提交路径先取得文件任务所有权，此时 fileTaskBusy 表示的是这次提交自己。
        // 走完整门禁会得到 BUSY 并把自己挡死（保存分支不可达），所以提交路径用
        // usbDirectoryBlock：不读 fileTaskBusy，但 USB 侧条件一个都不放过。
        assertEquals(
            LibraryGate.DirectoryBlock.ALLOWED,
            LibraryGate.usbDirectoryBlock(
                usbBusy = false, snapshotOk = true, isSharing = false, anyLunHasMedia = false
            )
        )
        // 对照：同一次提交若误用完整门禁，就会被自己的忙碌状态拦住。
        assertEquals(LibraryGate.DirectoryBlock.BUSY, block(fileTaskBusy = true))
    }

    @Test
    fun submissionStillHonoursUsbSideConditions() {
        // 校验期间启动了共享：提交必须基于串行区内的实时状态拒绝（本次收尾项）。
        assertEquals(
            LibraryGate.DirectoryBlock.BUSY,
            LibraryGate.usbDirectoryBlock(
                usbBusy = true, snapshotOk = true, isSharing = false, anyLunHasMedia = false
            )
        )
        assertEquals(
            LibraryGate.DirectoryBlock.SHARING,
            LibraryGate.usbDirectoryBlock(
                usbBusy = false, snapshotOk = true, isSharing = true, anyLunHasMedia = false
            )
        )
        assertEquals(
            LibraryGate.DirectoryBlock.MEDIA,
            LibraryGate.usbDirectoryBlock(
                usbBusy = false, snapshotOk = true, isSharing = false, anyLunHasMedia = true
            )
        )
        // 选择器打开期间 USB 状态变成无法核验：仍然放行（未知 ≠ 已确认占用）。
        assertEquals(
            LibraryGate.DirectoryBlock.ALLOWED,
            LibraryGate.usbDirectoryBlock(
                usbBusy = false, snapshotOk = false, isSharing = true, anyLunHasMedia = true
            )
        )
    }

}
