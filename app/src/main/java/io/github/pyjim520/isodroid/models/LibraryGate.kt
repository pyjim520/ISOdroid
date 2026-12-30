package io.github.pyjim520.isodroid.models

/**
 * 文件入口（创建/导入）与镜像库授权之间的接续判定。
 *
 * 抽成纯函数的原因：这是「先授权再继续原动作」的核心分支，必须在 JVM 上
 * 覆盖每种组合，而不是靠真机点击验证。UI 只负责把状态传进来并执行结论。
 */
object LibraryGate {

    /**
     * 点击创建/导入时：是否需要先走目录授权。
     *
     * @param configured 是否保存过库设置
     * @param permissionExpired 已保存的树授权是否失效
     * @param lastScanError 最近一次扫描是否失败（目录不可用/拔卡等）
     * @return true = 先授权，成功后接续原动作；false = 直接打开原入口
     */
    fun needsAuthorization(
        configured: Boolean,
        permissionExpired: Boolean,
        lastScanError: String?
    ): Boolean {
        // 完全没有配置、授权失效、或目录当前不可用，都必须先修复目录。
        // 把「不可用」当成「可以用」会让创建/导入直接失败在更晚、更难理解的位置。
        if (!configured) return true
        if (permissionExpired) return true
        if (lastScanError != null) return true
        return false
    }

    /**
     * 授权流程结束后是否继续原动作。
     *
     * 「设置已保存」不等于「库已就绪」：新目录可能保存成功但首次扫描失败
     * （例如枚举被拒）。那种情况下要保留设置和旧列表、展示错误，
     * **不自动继续**原动作，让用户看到原因后自己重试。
     */
    fun shouldContinueAfterAuthorization(
        settingSaved: Boolean,
        scanSucceeded: Boolean,
        hasPendingAction: Boolean
    ): Boolean = settingSaved && scanSucceeded && hasPendingAction

    /**
     * 目录管理被阻止的原因。
     *
     * 分成具体原因是为了给出可操作的提示：共享中要「停止共享」，有残留介质要
     * 「弹出介质」，两者不能混成一句笼统的失败。
     */
    enum class DirectoryBlock {
        /** 允许管理目录。 */
        ALLOWED,
        /** 文件任务或 USB 启停进行中。 */
        BUSY,
        /** 快照有效且正在共享：需先停止共享。 */
        SHARING,
        /** 快照有效且存在残留介质：需先弹出。 */
        MEDIA
    }

    /**
     * 目录管理门禁的唯一判定。
     *
     * 首页、设置页、入口与选择器返回后的提交路径**共用这一条关系**：
     *
     * ```
     * !fileTaskBusy && !usbBusy &&
     *     (!snapshotOk || (!isSharing && !anyLunHasMedia))
     * ```
     *
     * 关键取舍：**不要求快照成功**。更换目录只写 DataStore，不改任何 USB 配置，
     * 也不动已挂载 LUN 的 configfs `file`。要求快照成功会让核验异常的设备连库
     * 都修不了 —— 而「USB 状态无法核验」本身不是「正在占用」的证据。
     *
     * 反过来，快照**有效**时必须尊重它：正在共享或还有残留介质时不允许更换，
     * 否则用户会在误以为空闲的情况下把库换掉。
     *
     * 快照无效时不得把上一次成功快照里的占用信息当作当前已确认事实，因此这里
     * 在 `!snapshotOk` 分支直接放行，不读 [isSharing] / [anyLunHasMedia]。
     */
    fun directoryChangeBlock(
        fileTaskBusy: Boolean,
        usbBusy: Boolean,
        snapshotOk: Boolean,
        isSharing: Boolean,
        anyLunHasMedia: Boolean
    ): DirectoryBlock = when {
        fileTaskBusy || usbBusy -> DirectoryBlock.BUSY
        !snapshotOk -> DirectoryBlock.ALLOWED
        isSharing -> DirectoryBlock.SHARING
        anyLunHasMedia -> DirectoryBlock.MEDIA
        else -> DirectoryBlock.ALLOWED
    }

    /**
     * 已经取得文件任务所有权后，USB 侧的阻止原因。
     *
     * 选择器返回的提交路径先进入文件任务串行区，此时 `fileTaskBusy` 必然是
     * true —— 它表示的是**这次提交自己**。若在区内再走一遍完整门禁，就会得到
     * [DirectoryBlock.BUSY] 并把自己挡死，保存分支永远不可达。
     *
     * 所以这里只判 USB 侧条件：其他文件任务占用由串行区的 compareAndSet 保证
     * （抢不到所有权根本不会进入本方法），USB 启停、共享与残留介质仍然要判。
     */
    fun usbDirectoryBlock(
        usbBusy: Boolean,
        snapshotOk: Boolean,
        isSharing: Boolean,
        anyLunHasMedia: Boolean
    ): DirectoryBlock = directoryChangeBlock(
        fileTaskBusy = false,
        usbBusy = usbBusy,
        snapshotOk = snapshotOk,
        isSharing = isSharing,
        anyLunHasMedia = anyLunHasMedia
    )
}
