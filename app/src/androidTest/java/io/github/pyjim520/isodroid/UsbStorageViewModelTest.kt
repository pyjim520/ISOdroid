package io.github.pyjim520.isodroid

import android.app.Application
import android.net.Uri
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UsbStorageViewModelTest {
    private fun provider(store: ViewModelStore): ViewModelProvider {
        val application = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        return ViewModelProvider(
            object : ViewModelStoreOwner { override val viewModelStore = store },
            ViewModelProvider.AndroidViewModelFactory.getInstance(application)
        )
    }

    @Test
    fun fileFailureIsAvailableToARecreatedConsumerUntilAcknowledged() = runBlocking {
        val store = ViewModelStore()
        try {
            val original = withContext(Dispatchers.Main) { provider(store)[UsbStorageViewModel::class.java] }
            // 不支持的来源在复制/格式化前失败：本用例不操作用户文件或 USB。
            original.importImage(Uri.parse("unsupported://source/image.iso"))
            val failure = withTimeout(5000) { original.fileFailure.filterNotNull().first() }
            val recreated = withContext(Dispatchers.Main) { provider(store)[UsbStorageViewModel::class.java] }
            assertSame(original, recreated)
            assertSame(failure, recreated.fileFailure.value)
            recreated.dismissFileFailure(failure)
            assertNull(recreated.fileFailure.value)
        } finally {
            withContext(Dispatchers.Main) { store.clear() }
        }
    }

    @Test
    fun directoryFailureIsRetainedWithoutAUiCallback() = runBlocking {
        val store = ViewModelStore()
        try {
            val original = withContext(Dispatchers.Main) { provider(store)[UsbStorageViewModel::class.java] }
            // 该 URI 在目录解析阶段就失败（早于任何 SAF 枚举、DataStore 写入或
            // USB 串行区），因此用例不操作用户文件、也不动 USB 配置。
            original.onLibraryPicked(Uri.parse("unsupported://tree"))
            val failure = withTimeout(5000) { original.fileFailure.filterNotNull().first() }
            val recreated = withContext(Dispatchers.Main) { provider(store)[UsbStorageViewModel::class.java] }

            assertSame(failure, recreated.fileFailure.value)
            // 精确断言：必须已经走到目录 URI 校验并报告真实原因。只排除一个 BUSY
            // 文本太弱 —— 任何更早的失败（例如被自身的忙碌状态拦下、或 USB 门禁
            // 拒绝）都能满足那种写法，反而掩盖 P1 回归。
            assertEquals("Error: Unsupported library provider", failure.message)
            assertFalse(recreated.fileTaskBusy.value)
            assertNull(recreated.fileEntryRequest.value)
            recreated.dismissFileFailure(failure)
            assertNull(recreated.fileFailure.value)
        } finally {
            withContext(Dispatchers.Main) { store.clear() }
        }
    }
}
