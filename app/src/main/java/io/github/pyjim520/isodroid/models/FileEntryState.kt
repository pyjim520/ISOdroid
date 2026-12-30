package io.github.pyjim520.isodroid.models

/** 首页 `+` 菜单的动作。 */
enum class FileAction { CREATE_DISK, IMPORT }

/**
 * UI 需要执行的一次性入口请求。
 *
 * @param action 授权完成后要接续的文件动作；设置页或首页只做目录管理时为 null
 * @param needsLibrary true 表示 UI 应先打开目录选择器；false 表示直接打开原入口
 */
data class FileEntryRequest(val action: FileAction?, val needsLibrary: Boolean)

/**
 * 文件入口的待执行状态机。
 *
 * 抽成纯类而不是把字段散在 ViewModel 里：请求 → 消费 → 取消 → 授权回调这条
 * 路径的每种转移都必须能被 JVM 测试直接覆盖，而不是靠真机点击推断。
 *
 * 状态只有「待执行动作」一项 —— 计划明确不引入通用任务框架或可排队系统。
 */
class FileEntryState {

    /** 授权成功后要接续的动作；null 表示只做目录管理。 */
    var pendingAction: FileAction? = null
        private set

    /**
     * 用户点击创建/导入。
     *
     * @param libraryReady 库已配置且可用
     */
    fun request(action: FileAction, libraryReady: Boolean): FileEntryRequest {
        if (libraryReady) {
            pendingAction = null
            return FileEntryRequest(action, needsLibrary = false)
        }
        pendingAction = action
        return FileEntryRequest(action, needsLibrary = true)
    }

    /** 设置页或首页只做目录管理：不接续任何文件动作。 */
    fun requestLibraryChange(): FileEntryRequest {
        pendingAction = null
        return FileEntryRequest(action = null, needsLibrary = true)
    }

    /** 用户取消了目录选择：清除待执行动作，不继续打开后续入口。 */
    fun cancelled() {
        pendingAction = null
    }

    /**
     * 授权流程结束。
     *
     * 只有「设置已保存 **且** 扫描成功 **且** 有待执行动作」才返回继续请求；
     * 其余情况（取消、保存失败、保存成功但首次扫描失败）都返回 null，
     * 并清除待执行动作。
     */
    fun afterAuthorization(settingSaved: Boolean, scanSucceeded: Boolean): FileEntryRequest? {
        val action = pendingAction
        pendingAction = null
        if (!LibraryGate.shouldContinueAfterAuthorization(settingSaved, scanSucceeded, action != null)) {
            return null
        }
        return FileEntryRequest(action, needsLibrary = false)
    }

    /**
     * 重新核验（例如目录不可用后点「重试」）成功时接续原动作。
     *
     * 与 [afterAuthorization] 一样只接续一次。`expected` 是**发起重试时锁定的
     * 那个动作**（来自当时的引导请求）：重试期间若又有别的入口被点击并改写了
     * 待执行动作，这里的结论属于那次新点击，不能提前替它继续 —— 否则新动作会
     * 绕过它自己的引导确认。不一致时清除待执行动作并返回 null。
     */
    fun continueAfterReverification(succeeded: Boolean, expected: FileAction?): FileEntryRequest? {
        val action = pendingAction
        pendingAction = null
        if (!succeeded || action == null || action != expected) return null
        return FileEntryRequest(action, needsLibrary = false)
    }
}
