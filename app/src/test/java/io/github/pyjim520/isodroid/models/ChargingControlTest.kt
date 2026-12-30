package io.github.pyjim520.isodroid.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「暂停充电」开关的映射方向与协议解读。
 *
 * 这个开关曾经把语义写反（`checked = !isChargingSuspended` + 写入 `!allowCharging`）：
 * 界面看起来正常、行为却相反。查询解读也曾经把失败当成有效状态（空输出、
 * `Error: …` 都显示成「允许充电」）。下面的断言把这两件事都钉死。
 */
class ChargingControlTest {

    // ---------- 开关方向 ----------

    @Test
    fun switchIsOnWhenChargingIsSuspended() {
        assertTrue("暂停时开关应为开启", ChargingControl.switchChecked(suspended = true))
        assertFalse("允许充电时开关应为关闭", ChargingControl.switchChecked(suspended = false))
    }

    @Test
    fun turningTheSwitchOnWritesSuspendTrue() {
        assertTrue("开启开关 = 暂停充电", ChargingControl.valueToWrite(switchChecked = true))
        assertFalse("关闭开关 = 恢复允许充电", ChargingControl.valueToWrite(switchChecked = false))
    }

    @Test
    fun switchRoundTripsWithoutInversion() {
        // 读出来再写回去必须得到同一个底层值 —— 反了就会自相矛盾。
        for (suspended in listOf(true, false)) {
            assertEquals(
                suspended,
                ChargingControl.valueToWrite(ChargingControl.switchChecked(suspended))
            )
        }
    }

    // ---------- 查询协议：只有明确的 0/1/unsupported 才算结论 ----------

    @Test
    fun protocolValuesAreDecodedExactly() {
        assertEquals(
            ChargingControl.QueryResult.Known(suspended = true, supported = true),
            ChargingControl.parseQuery("1")
        )
        assertEquals(
            ChargingControl.QueryResult.Known(suspended = false, supported = true),
            ChargingControl.parseQuery("0")
        )
        assertEquals(
            ChargingControl.QueryResult.Known(suspended = false, supported = false),
            ChargingControl.parseQuery("unsupported")
        )
    }

    @Test
    fun protocolToleratesSurroundingWhitespace() {
        // 脚本用 echo 输出，末尾必然带换行；解析前统一 trim。
        assertEquals(
            ChargingControl.QueryResult.Known(suspended = true, supported = true),
            ChargingControl.parseQuery("1\n")
        )
        assertEquals(
            ChargingControl.QueryResult.Known(suspended = false, supported = false),
            ChargingControl.parseQuery("  unsupported  ")
        )
    }

    @Test
    fun emptyAndErrorOutputAreFailuresNotAllowedCharging() {
        // 非零退出时 ScriptResult.status() 返回空串；这是本次修复的核心：
        // 空输出与 Error: … 都必须解读为失败，绝不能变成「允许充电」。
        for (unexpected in listOf("", "   ", "\n", "Error: Could not read charging state", "Error", "2", "true")) {
            assertEquals(
                "意外输出必须按失败处理：\"$unexpected\"",
                ChargingControl.QueryResult.Failed,
                ChargingControl.parseQuery(unexpected)
            )
        }
    }

    // ---------- 界面状态优先级 ----------

    @Test
    fun loadingQueryShowsLoadingInsteadOfTheDefaultValue() {
        // 默认 suspended=false 只是占位；本次查询没有结论时必须显示加载态。
        for (suspended in listOf(true, false)) {
            assertEquals(
                ChargingControl.UiState.LOADING,
                ChargingControl.uiState(
                    query = ChargingControl.Query.LOADING,
                    busy = false,
                    supported = true,
                    suspended = suspended
                )
            )
        }
    }

    @Test
    fun loadingWinsOverBusyAndUnsupported() {
        assertEquals(
            ChargingControl.UiState.LOADING,
            ChargingControl.uiState(
                query = ChargingControl.Query.LOADING,
                busy = true,
                supported = false,
                suspended = false
            )
        )
    }

    @Test
    fun busyWinsOverSupportedAndSuspended() {
        assertEquals(
            ChargingControl.UiState.BUSY,
            ChargingControl.uiState(
                query = ChargingControl.Query.OK,
                busy = true,
                supported = true,
                suspended = true
            )
        )
    }

    @Test
    fun failedQueryIsReportedAsFailedNotAsAllowedCharging() {
        // 查询失败既不是「允许充电」也不是「不支持」：状态未知必须单独呈现。
        assertEquals(
            ChargingControl.UiState.FAILED,
            ChargingControl.uiState(
                query = ChargingControl.Query.FAILED,
                busy = false,
                supported = false,
                suspended = false
            )
        )
        // 即使残留了上一次的 supported=true，失败态也必须优先。
        assertEquals(
            ChargingControl.UiState.FAILED,
            ChargingControl.uiState(
                query = ChargingControl.Query.FAILED,
                busy = false,
                supported = true,
                suspended = false
            )
        )
    }

    @Test
    fun unsupportedIsReportedRatherThanResumed() {
        assertEquals(
            ChargingControl.UiState.UNSUPPORTED,
            ChargingControl.uiState(
                query = ChargingControl.Query.OK,
                busy = false,
                supported = false,
                suspended = false
            )
        )
    }

    @Test
    fun pausedAndResumedFollowTheUnderlyingFlag() {
        assertEquals(
            ChargingControl.UiState.PAUSED,
            ChargingControl.uiState(
                query = ChargingControl.Query.OK,
                busy = false,
                supported = true,
                suspended = true
            )
        )
        assertEquals(
            ChargingControl.UiState.RESUMED,
            ChargingControl.uiState(
                query = ChargingControl.Query.OK,
                busy = false,
                supported = true,
                suspended = false
            )
        )
    }

    // ---------- 可操作性 ----------

    @Test
    fun switchIsDisabledUntilTheStateIsKnown() {
        assertFalse(ChargingControl.switchEnabled(true, ChargingControl.UiState.LOADING))
        assertFalse(ChargingControl.switchEnabled(true, ChargingControl.UiState.BUSY))
        assertFalse(ChargingControl.switchEnabled(true, ChargingControl.UiState.FAILED))
        assertFalse(ChargingControl.switchEnabled(true, ChargingControl.UiState.UNSUPPORTED))
        assertTrue(ChargingControl.switchEnabled(true, ChargingControl.UiState.PAUSED))
        assertTrue(ChargingControl.switchEnabled(true, ChargingControl.UiState.RESUMED))
    }

    @Test
    fun switchIsDisabledWithoutRoot() {
        assertFalse(ChargingControl.switchEnabled(false, ChargingControl.UiState.RESUMED))
    }
}
