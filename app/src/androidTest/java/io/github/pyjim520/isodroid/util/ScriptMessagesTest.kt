package io.github.pyjim520.isodroid.util

import android.content.res.Configuration
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

@RunWith(AndroidJUnit4::class)
class ScriptMessagesTest {
    @Test
    fun usbAdmissionReasonsLocalizeScreenLockDefaultFunctionsAndRootCapability() {
        val zh = localizedContext(Locale.SIMPLIFIED_CHINESE)
        assertEquals("请解锁后重试 USB 切换", ScriptMessages.display(zh, "Error: USB screen locked"))
        assertEquals("请将系统解锁后的默认 USB 模式设为「仅充电」", ScriptMessages.display(zh, "Error: USB default functions enabled"))
        assertEquals("当前 Root 环境不支持此 USB 切换方式", ScriptMessages.display(zh, "Error: USB root capability unavailable"))
    }

    @Test
    fun selectionLimitIsDisplayedInChinese() {
        val context = localizedContext(Locale.SIMPLIFIED_CHINESE)
        for (limit in listOf(1, 12)) {
            assertEquals(
                "最多可选择 $limit 个镜像，请先取消其他选择",
                ScriptMessages.display(context, "Error: Selection exceeds LUN limit ($limit)\n")
            )
        }
    }

    @Test
    fun selectionLimitIsDisplayedInEnglish() {
        val context = localizedContext(Locale.ENGLISH)
        assertEquals(
            "Select up to 2 image(s). Deselect another image first.",
            ScriptMessages.display(context, "Error: Selection exceeds LUN limit (2)")
        )
    }

    @Test
    fun lunMessagesKeepSlotNumberAndDistinguishFlagFailures() {
        val context = localizedContext(Locale.SIMPLIFIED_CHINESE)
        assertEquals(
            "槽位仍有介质占用（请关闭后重试）：LUN 5",
            ScriptMessages.display(context, "Error: LUN 5 still holds media (turn USB sharing off, then on)")
        )
        assertEquals("只读或光驱设置未生效", ScriptMessages.display(context, "Error: LUN 5 flags did not take effect"))
        assertEquals("USB 超时参数无效", ScriptMessages.display(context, "Error: Invalid USB budget"))
    }

    @Test
    fun startSharingErrorsAreLocalizedAndPreserveBothCounts() {
        val zh = localizedContext(Locale.SIMPLIFIED_CHINESE)
        assertEquals(
            "仍有介质占用槽位，请先关闭共享或清理残留介质",
            ScriptMessages.display(zh, "Error: A LUN still holds media (turn USB sharing off first)")
        )
        assertEquals(
            "开启共享后无法核验 USB 状态，请刷新重试",
            ScriptMessages.display(zh, "Error: Could not verify USB state after starting sharing")
        )
        val error = "Error: Could not confirm 2 of 12 images"
        assertEquals("所选 12 个镜像中，有 2 个无法确认是否已装载", ScriptMessages.display(zh, error))
        assertEquals(
            "Could not verify that 2 of the 12 selected images were loaded.",
            ScriptMessages.display(localizedContext(Locale.ENGLISH), error)
        )
    }

    private fun localizedContext(locale: Locale) =
        InstrumentationRegistry.getInstrumentation().targetContext.let { context ->
            context.createConfigurationContext(Configuration(context.resources.configuration).apply {
                setLocale(locale)
            })
        }
}
