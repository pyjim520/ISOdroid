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

    private fun localizedContext(locale: Locale) =
        InstrumentationRegistry.getInstrumentation().targetContext.let { context ->
            context.createConfigurationContext(Configuration(context.resources.configuration).apply {
                setLocale(locale)
            })
        }
}
