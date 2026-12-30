package io.github.pyjim520.isodroid.models

/**
 * 「暂停充电」开关的读写映射与状态判定。
 *
 * 抽成纯逻辑的原因有两个，都是真实踩过的坑：
 *
 * 1. 这个开关曾经把语义写反过（`checked = !isChargingSuspended`、
 *    写入 `!allowCharging`），界面看起来正常但行为相反。方向必须被测试钉住：
 *    **开关开启 = 暂停充电**，关闭 = 恢复允许充电；底层布尔仍是
 *    `isChargingSuspended`，这里只做映射，不改底层语义。
 * 2. 查询结果曾经被「只要不是 unsupported 就算支持」地解读：空输出、
 *    `Error: …` 都会被显示成「允许充电」—— 把失败当成了有效状态。协议解读
 *    同样必须被测试钉住：[parseQuery] 只认明确的 `0` / `1` / `unsupported`。
 */
object ChargingControl {

    /** 充电状态查询的进展。每次重新查询都会回到 [LOADING]。 */
    enum class Query {
        /** 本次查询还没有结论：界面不得显示上一次的结果。 */
        LOADING,

        /** 已得到结论（支持或不支持都能得出明确结论）。 */
        OK,

        /** 查询失败：输出不符合协议。必须区别于「不支持」，也不能当成已知状态。 */
        FAILED
    }

    /** 查询脚本状态行的解读结果。 */
    sealed interface QueryResult {
        /** 明确的结论。 */
        data class Known(val suspended: Boolean, val supported: Boolean) : QueryResult

        /** 输出不符合协议：空输出、`Error: …` 或任何意外文本。 */
        object Failed : QueryResult
    }

    /**
     * 解读 `get_charging_state.sh` 的状态行。
     *
     * 只接受脚本协议里的三个取值。其余一律 [QueryResult.Failed] —— 非零退出时
     * [io.github.pyjim520.isodroid.manager.ScriptResult.status] 会返回空串，这里必须把它
     * 当成失败，而不是「suspended=false 即允许充电」。
     */
    fun parseQuery(status: String): QueryResult = when (status.trim()) {
        "1" -> QueryResult.Known(suspended = true, supported = true)
        "0" -> QueryResult.Known(suspended = false, supported = true)
        "unsupported" -> QueryResult.Known(suspended = false, supported = false)
        else -> QueryResult.Failed
    }

    /** 充电控件的界面状态。 */
    enum class UiState {
        /** 本次查询还没有结论：必须显示加载态，不能把默认值当成实际状态。 */
        LOADING,

        /** 正在写入硬件。 */
        BUSY,

        /** 查询失败：状态未知，既不是「不支持」也不允许操作。 */
        FAILED,

        /** 内核不支持充电控制。 */
        UNSUPPORTED,

        /** 充电已暂停（开关应为开启）。 */
        PAUSED,

        /** 允许充电（开关应关闭）。 */
        RESUMED
    }

    /**
     * 计算界面状态。
     *
     * 顺序刻意固定：查询中 > 写入中 > 查询失败 > 不支持 > 暂停/允许。
     * 查询中时必须先返回 [UiState.LOADING]，否则默认的 `suspended=false` 会被
     * 误显示成「允许充电」。
     */
    fun uiState(
        query: Query,
        busy: Boolean,
        supported: Boolean,
        suspended: Boolean
    ): UiState = when {
        query == Query.LOADING -> UiState.LOADING
        busy -> UiState.BUSY
        query == Query.FAILED -> UiState.FAILED
        !supported -> UiState.UNSUPPORTED
        suspended -> UiState.PAUSED
        else -> UiState.RESUMED
    }

    /** 底层布尔 → 开关位置。开启表示暂停。 */
    fun switchChecked(suspended: Boolean): Boolean = suspended

    /** 开关位置 → 写入底层布尔的值。开启表示暂停。 */
    fun valueToWrite(switchChecked: Boolean): Boolean = switchChecked

    /** 开关是否可操作：状态未知、写入中、查询失败或不支持时都不可点。 */
    fun switchEnabled(rooted: Boolean, state: UiState): Boolean =
        rooted && state != UiState.LOADING && state != UiState.BUSY &&
                state != UiState.FAILED && state != UiState.UNSUPPORTED
}
