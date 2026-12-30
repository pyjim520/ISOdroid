package io.github.pyjim520.isodroid.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import kotlinx.serialization.InternalSerializationApi
import org.junit.Test

/**
 * U01–U04 / U07：文件入口状态机。
 *
 * 这些断言直接调用状态机，覆盖「请求 → 消费 → 取消 → 授权回调」的每种转移，
 * 而不是只测一个布尔函数 —— 后者证明不了接续动作真的会被清除或重复。
 */
@OptIn(InternalSerializationApi::class)
class FileEntryStateTest {

    // ---------- U04：已配置则直接打开入口 ----------

    @Test
    fun readyLibraryOpensEntryWithoutAuthorization() {
        val state = FileEntryState()

        val request = state.request(FileAction.CREATE_DISK, libraryReady = true)

        assertEquals(FileAction.CREATE_DISK, request.action)
        assertFalse(request.needsLibrary)
        assertNull("无需授权时不得留下待执行动作", state.pendingAction)
    }

    @Test
    fun readyLibraryOpensImportEntryWithoutAuthorization() {
        val state = FileEntryState()

        val request = state.request(FileAction.IMPORT, libraryReady = true)

        assertEquals(FileAction.IMPORT, request.action)
        assertFalse(request.needsLibrary)
    }

    // ---------- U01 / U02：未就绪则先授权 ----------

    @Test
    fun notReadyLibraryRequiresAuthorizationAndRemembersTheAction() {
        for (action in listOf(FileAction.CREATE_DISK, FileAction.IMPORT)) {
            val state = FileEntryState()

            val request = state.request(action, libraryReady = false)

            assertEquals(action, request.action)
            assertTrue("必须先授权", request.needsLibrary)
            assertEquals("待执行动作必须被记住以便接续", action, state.pendingAction)
        }
    }

    @Test
    fun createAndImportAreKeptApartThroughTheAuthorizationFlow() {
        // 两条路径的输入不同，接续结果也必须不同 —— 不能证明「接续了哪个动作」的断言没有价值。
        val create = FileEntryState()
        create.request(FileAction.CREATE_DISK, libraryReady = false)
        val import = FileEntryState()
        import.request(FileAction.IMPORT, libraryReady = false)

        assertEquals(FileAction.CREATE_DISK, create.afterAuthorization(true, true)?.action)
        assertEquals(FileAction.IMPORT, import.afterAuthorization(true, true)?.action)
    }

    // ---------- U03：取消授权 ----------

    @Test
    fun cancelledAuthorizationClearsPendingAction() {
        val state = FileEntryState()
        state.request(FileAction.CREATE_DISK, libraryReady = false)

        state.cancelled()

        assertNull(state.pendingAction)
        assertNull("取消后授权回调不得继续任何动作", state.afterAuthorization(true, true))
    }

    // ---------- 目录管理入口不接续文件动作 ----------

    @Test
    fun libraryChangeNeverContinuesAFileAction() {
        val state = FileEntryState()

        val request = state.requestLibraryChange()

        assertNull(request.action)
        assertTrue(request.needsLibrary)
        assertNull("目录管理不得接续任何文件动作", state.afterAuthorization(true, true))
    }

    @Test
    fun libraryChangeDropsAPreviouslyPendingAction() {
        val state = FileEntryState()
        state.request(FileAction.CREATE_DISK, libraryReady = false)

        state.requestLibraryChange()

        assertNull(state.pendingAction)
    }

    // ---------- §4.3：授权后的接续条件 ----------

    @Test
    fun continuesOnlyWhenSavedAndScanned() {
        val state = FileEntryState()
        state.request(FileAction.CREATE_DISK, libraryReady = false)

        val continued = state.afterAuthorization(settingSaved = true, scanSucceeded = true)

        assertEquals(FileAction.CREATE_DISK, continued?.action)
        assertFalse("接续时不应再要求目录", continued?.needsLibrary == true)
    }

    @Test
    fun savedButScanFailedDoesNotContinue() {
        val state = FileEntryState()
        state.request(FileAction.CREATE_DISK, libraryReady = false)

        assertNull(state.afterAuthorization(settingSaved = true, scanSucceeded = false))
        assertNull("失败后必须清除待执行动作，避免下次授权时误接续", state.pendingAction)
    }

    @Test
    fun saveFailureDoesNotContinue() {
        val state = FileEntryState()
        state.request(FileAction.IMPORT, libraryReady = false)

        assertNull(state.afterAuthorization(settingSaved = false, scanSucceeded = false))
        assertNull(state.pendingAction)
    }

    @Test
    fun continuingConsumesThePendingActionExactlyOnce() {
        val state = FileEntryState()
        state.request(FileAction.CREATE_DISK, libraryReady = false)

        val first = state.afterAuthorization(true, true)
        val second = state.afterAuthorization(true, true)

        assertEquals(FileAction.CREATE_DISK, first?.action)
        assertNull("同一个待执行动作只能接续一次", second)
    }

    // ---------- 「重试」：结果必须绑定到发起重试时的那个动作 ----------

    @Test
    fun retryContinuesTheActionItWasStartedFor() {
        val state = FileEntryState()
        state.request(FileAction.CREATE_DISK, libraryReady = false)

        val continued = state.continueAfterReverification(true, expected = FileAction.CREATE_DISK)

        assertEquals(FileAction.CREATE_DISK, continued?.action)
        assertFalse("接续时不应再要求目录", continued?.needsLibrary == true)
    }

    @Test
    fun retryDoesNotContinueAnActionThatWasRequestedLater() {
        // 重试扫描期间用户又点了导入，待执行动作被改写。这次重试的结果属于新动作，
        // 不能替它继续 —— 否则新的导入会绕过它自己的引导确认。
        val state = FileEntryState()
        state.request(FileAction.CREATE_DISK, libraryReady = false)
        state.request(FileAction.IMPORT, libraryReady = false)

        val continued = state.continueAfterReverification(true, expected = FileAction.CREATE_DISK)

        assertNull("结果属于后来发起的动作，不得接续", continued)
        assertNull("不匹配时必须清除，避免下一次授权误接续", state.pendingAction)
    }

    @Test
    fun retryDoesNotContinueAfterAFailedReverification() {
        val state = FileEntryState()
        state.request(FileAction.IMPORT, libraryReady = false)

        assertNull(state.continueAfterReverification(false, expected = FileAction.IMPORT))
        assertNull(state.pendingAction)
    }

    @Test
    fun retryWithoutAPendingActionContinuesNothing() {
        // 目录管理（只换目录）也会走「重试」：没有待执行动作时不得凭空打开入口。
        val state = FileEntryState()
        state.requestLibraryChange()

        assertNull(state.continueAfterReverification(true, expected = null))
    }

    @Test
    fun retryContinuesAtMostOnce() {
        val state = FileEntryState()
        state.request(FileAction.CREATE_DISK, libraryReady = false)

        assertEquals(
            FileAction.CREATE_DISK,
            state.continueAfterReverification(true, expected = FileAction.CREATE_DISK)?.action
        )
        assertNull(
            "同一个待执行动作只能接续一次",
            state.continueAfterReverification(true, expected = FileAction.CREATE_DISK)
        )
    }
}
