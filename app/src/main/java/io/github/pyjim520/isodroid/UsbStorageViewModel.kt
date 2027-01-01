package io.github.pyjim520.isodroid

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.pyjim520.isodroid.data.createDiskImageSafely
import io.github.pyjim520.isodroid.manager.RootManagerDiskImageIo
import io.github.pyjim520.isodroid.data.ContentImportIo
import io.github.pyjim520.isodroid.data.importImageSafely
import io.github.pyjim520.isodroid.data.DiskItemRepository
import io.github.pyjim520.isodroid.data.FileTaskGate
import io.github.pyjim520.isodroid.data.LibraryManager
import io.github.pyjim520.isodroid.data.MountAssociationRepository
import io.github.pyjim520.isodroid.data.SettingsRepository
import io.github.pyjim520.isodroid.manager.RootManager
import io.github.pyjim520.isodroid.manager.RootManagerBackend
import io.github.pyjim520.isodroid.manager.UsbStorageController
import io.github.pyjim520.isodroid.manager.UsbStorageState
import io.github.pyjim520.isodroid.models.FileAction
import io.github.pyjim520.isodroid.models.FileEntryRequest
import io.github.pyjim520.isodroid.models.DiskItem
import io.github.pyjim520.isodroid.models.BackingPath
import io.github.pyjim520.isodroid.models.LibraryGate
import io.github.pyjim520.isodroid.models.LibraryMerge
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.InternalSerializationApi

/**
 * 镜像库的运行状态。
 *
 * 刻意区分「尚未核验」「未配置」「扫描失败」「文件缺失」四种情况：
 * 冷启动时设置还没读完，把「尚未核验」当成「未配置」会让已有授权的用户
 * 被要求重新选目录；把失败当成空目录会让用户看到列表被清空。
 */
data class LibraryState(
    val configured: Boolean = false,
    /** 是否已用真实设置核验过一次；false 表示冷启动初期还没读过设置。 */
    val verified: Boolean = false,
    /** 最近一次扫描/授权失败的明确原因；null 表示最近一次成功。 */
    val lastScanError: String? = null,
    /** 授权已失效：需要用户重新选择目录，界面据此给出可操作提示。 */
    val permissionExpired: Boolean = false,
    /** 已登记但本次枚举未出现的 backing 路径（只标记不可用，不删记录）。 */
    val missingBackings: Set<String> = emptySet()
) {
    /** 创建成功后按文件身份清除缺失，兼容旧记录保存的 /sdcard 等路径别名。 */
    fun withAvailableBacking(backing: String): LibraryState = copy(
        missingBackings = missingBackings.filterNot { BackingPath.sameTarget(it, backing) }.toSet()
    )

    /**
     * 这个文件是否**已确认缺失**。
     *
     * 只有成功扫描的结论才算数：授权失效或扫描失败属于「无法核验」，不能报成缺失；
     * 反过来，不在缺失集合里也**不代表已验证文件存在**（旧目录条目就是这种情况）。
     */
    fun isMissing(backing: String?): Boolean {
        if (backing == null) return false
        if (permissionExpired || lastScanError != null) return false
        return missingBackings.any { BackingPath.sameTarget(it, backing) }
    }
}

/** 文件任务与结果同属 ViewModel 生命周期，页面离开后仍保留错误和 FAT32 重试参数。 */
@OptIn(InternalSerializationApi::class)
data class FileActionFailure(val message: String, val retryItem: DiskItem? = null)

/** 需要解释时先弹出的引导类型。 */
enum class LibraryPromptKind {
    /** 还没配过目录：说明目录用途后再选择。 */
    FIRST_SETUP,

    /** 授权已失效：提供重新授权。 */
    REAUTHORIZE,

    /** 临时扫描失败或目录不可用：优先提供重试，其次更换目录。 */
    UNAVAILABLE
}

/**
 * 一次性引导请求。
 *
 * 用对话框而不是 snackbar 承接解释：系统目录选择器会立刻盖住 snackbar，
 * 用户还没读完说明就被选择器挡在后面。
 *
 * @param action 确认后要接续的文件动作；目录管理请求为 null
 */
data class LibraryPrompt(val kind: LibraryPromptKind, val request: FileEntryRequest)

/**
 * Activity 级 ViewModel：持有唯一的 USB 控制器。
 *
 * 放在 ViewModel 而不是 Composable 里，是为了让旋转屏幕不会取消进行到一半的
 * USB 操作，也避免同时存在两个控制器各自操作同一个 ConfigFS。
 */
@OptIn(InternalSerializationApi::class)
class UsbStorageViewModel(application: Application) : AndroidViewModel(application) {

    private val rootManager = RootManager(application)

    /** 文件与路径类操作仍由 RootManager 承担；USB 编排归控制器。 */
    val rootManagerForFileOps: RootManager get() = rootManager

    val diskItemRepository = DiskItemRepository(application)
    private val settingsRepository = SettingsRepository(application)
    private val associationRepository = MountAssociationRepository(application)

    /**
     * LUN 上限的**实时**取值。
     *
     * 不能把首次读到的值固化进 provider：设置页改完上限后，
     * 控制器的校验和脚本参数会继续用旧值，导致「校验通过但脚本装不下」。
     */
    private val maxDevicesState = MutableStateFlow(1)

    /** 设备启动标识；启动时读取一次，供关联核对使用。 */
    private val bootIdState = MutableStateFlow("")

    private val backend = RootManagerBackend(rootManager)

    /**
     * 文件任务共享此锁。
     *
     * 锁序约定：控制器内部先 USB、再文件时**只用 [Mutex.tryLock]**
     * （`deleteItem`），拿不到就报忙，因此不会形成等待环。反过来
     * 「先文件、再 USB」只有目录提交路径（`onLibraryPicked` 的串行区）会出现，
     * 它是唯一一处，且 USB 侧只做一次 DataStore 写入。
     */
    private val fileOpsMutex = Mutex()

    private val mtpSessionStore = io.github.pyjim520.isodroid.manager.AtomicFileMtpSessionStore(
        java.io.File(application.noBackupFilesDir, "usb_mtp_session")
    )

    private val controller = UsbStorageController(
        backend = backend,
        store = diskItemRepository,
        associations = associationRepository,
        fileOps = backend,
        maxDevices = { maxDevicesState.value },
        bootId = { bootIdState.value },
        fileOpsMutex = fileOpsMutex,
        mtpSessionStore = mtpSessionStore
    )

    val usbState: StateFlow<UsbStorageState> = controller.state

    val isRooted: Boolean get() = rootManager.isRooted

    // ---- 镜像库 ----

    private val libraryManager = LibraryManager(application)

    /** 当前库设置（树授权 + 本地路径）。 */
    val libraryFlow = settingsRepository.libraryFlow

    /**
     * 库状态：是否已配置、扫描是否失败、哪些登记文件的底层文件缺失。
     *
     * 扫描失败与「目录确实为空」必须可区分 —— 失败时不清库、不删记录。
     */
    private val _libraryState = MutableStateFlow(LibraryState())
    val libraryState: StateFlow<LibraryState> = _libraryState.asStateFlow()

    private val _fileFailure = MutableStateFlow<FileActionFailure?>(null)
    val fileFailure: StateFlow<FileActionFailure?> = _fileFailure.asStateFlow()

    fun dismissFileFailure(failure: FileActionFailure) {
        _fileFailure.compareAndSet(failure, null)
    }

    // ---- 文件入口与目录授权接续 ----

    /**
     * UI 需要执行的一次性入口请求。
     *
     * 放在 ViewModel 而不是 Composable 里：目录选择器打开期间发生旋转或页面
     * 切换时，接续动作不能丢，也不能因此重复弹出选择器。UI 在真正打开
     * 选择器/弹窗**之前**调用 [consumeFileEntryRequest]，这样重组不会重放。
     */
    private val _fileEntryRequest = MutableStateFlow<FileEntryRequest?>(null)
    val fileEntryRequest: StateFlow<FileEntryRequest?> = _fileEntryRequest.asStateFlow()

    /**
     * 需要解释时先弹出的引导。
     *
     * 用对话框而不是 snackbar：系统目录选择器会立刻盖住 snackbar，用户还没读完
     * 说明就被挡在后面。确认后才打开选择器。
     */
    private val _libraryPrompt = MutableStateFlow<LibraryPrompt?>(null)
    val libraryPrompt: StateFlow<LibraryPrompt?> = _libraryPrompt.asStateFlow()

    /** 当前库需要哪种解释；null 表示库可用、无需引导。 */
    private fun libraryPromptKind(): LibraryPromptKind? {
        val state = _libraryState.value
        return when {
            !state.configured -> LibraryPromptKind.FIRST_SETUP
            state.permissionExpired -> LibraryPromptKind.REAUTHORIZE
            state.lastScanError != null -> LibraryPromptKind.UNAVAILABLE
            else -> null
        }
    }

    /**
     * 引导确认：打开系统选择器，返回后接续原动作。
     *
     * 对话框停留期间设备状态可能已经变了（用户在另一个页面开了共享、插入了
     * 介质），所以打开选择器前必须**再核验一次**同一条门禁，而不是相信弹出
     * 引导时的结论。
     */
    fun confirmLibraryPrompt() {
        val prompt = _libraryPrompt.value ?: return
        val block = libraryDirectoryBlock()
        _libraryPrompt.value = null
        if (block != LibraryGate.DirectoryBlock.ALLOWED) {
            entryState.cancelled()
            directoryBlockMessage(block)?.let { _fileFailure.value = FileActionFailure(it) }
            return
        }
        _fileEntryRequest.value = prompt.request
    }

    /** 引导取消：不打开选择器、不接续任何动作。 */
    fun dismissLibraryPrompt() {
        _libraryPrompt.value = null
        entryState.cancelled()
    }

    /**
     * 文件任务忙碌：创建、导入、换目录期间为 true。
     *
     * 只用于禁重复动作与显示「正在处理文件…」，不提供假进度百分比。
     * 扫描不置位：它很轻，禁掉界面反而妨碍用户。
     */
    private val fileTaskGate = FileTaskGate(fileOpsMutex)
    val fileTaskBusy: StateFlow<Boolean> = fileTaskGate.busy

    /**
     * 在文件任务忙碌状态下执行。
     *
     * 成功、失败、异常、协程取消都必须复位 —— 早前版本只在正常路径复位，
     * 中途抛异常会让界面永久停在「忙碌」，用户再也无法创建或导入。
     */
    private suspend fun withFileTaskBusy(block: suspend () -> Unit) {
        if (!fileTaskGate.run(block)) {
            _fileFailure.value = FileActionFailure("Error: Image library is busy")
        }
    }

    /** 待执行的原动作。只在同一 ViewModel 生命周期内有效（计划 §4.2）。 */
    private val entryState = io.github.pyjim520.isodroid.models.FileEntryState()

    fun consumeFileEntryRequest() {
        _fileEntryRequest.value = null
    }

    /**
     * 确保库状态已用真实设置核验过一次。
     *
     * 冷启动时 `_libraryState` 还是默认值；此时 `configured=false` 只表示
     * **尚未核验**，不代表用户没配过目录。直接据此弹选择器，会让已有授权的
     * 用户（枚举较慢时）被要求重新选目录。
     */
    private suspend fun ensureLibraryVerified() {
        if (_libraryState.value.verified) return
        // 首次扫描可能正在另一个协程里进行：拿同一把文件锁等它结束。
        fileOpsMutex.withLock {
            if (!_libraryState.value.verified) scanLibraryLocked()
        }
    }

    /** 当前库是否已核验、已配置且可用。 */
    private fun libraryReady(): Boolean {
        val state = _libraryState.value
        return state.verified && !io.github.pyjim520.isodroid.models.LibraryGate.needsAuthorization(
            configured = state.configured,
            permissionExpired = state.permissionExpired,
            lastScanError = state.lastScanError
        )
    }

    /**
     * 目录管理的阻止原因（首页、设置页、入口与选择器返回路径共用）。
     *
     * 不再借用要求快照成功的 USB 配置门禁：更换目录只写 DataStore，不改任何
     * USB 配置，也不动已挂载 LUN 的 configfs `file`。
     */
    private fun libraryDirectoryBlock(): LibraryGate.DirectoryBlock {
        val usb = usbState.value
        return LibraryGate.directoryChangeBlock(
            fileTaskBusy = fileTaskBusy.value,
            usbBusy = usb.busy,
            snapshotOk = usb.snapshotOk,
            isSharing = usb.isSharing,
            anyLunHasMedia = usb.anyLunHasMedia
        )
    }

    /** 把阻止原因转成可操作的提示；允许时返回 null。 */
    private fun directoryBlockMessage(block: LibraryGate.DirectoryBlock): String? = when (block) {
        LibraryGate.DirectoryBlock.ALLOWED -> null
        LibraryGate.DirectoryBlock.BUSY -> "Error: Wait for the current operation to finish"
        LibraryGate.DirectoryBlock.SHARING ->
            "Error: Turn USB sharing off before changing the image library"
        LibraryGate.DirectoryBlock.MEDIA ->
            "Error: Eject the mounted image before changing the image library"
    }

    /**
     * 目录管理的可观察门禁状态（首页、设置页共用）。
     *
     * 必须是可观察的：界面若只读一次普通 getter，就不会订阅 `fileTaskBusy`
     * 与 USB 状态，忙碌结束而其他数据没变时入口会一直停在旧的禁用状态。
     *
     * 初始值取 [LibraryGate.DirectoryBlock.ALLOWED]：状态尚未核验时不得当作
     * 「已确认占用」。真正的写入路径（[requestLibraryChange] / [onLibraryPicked]）
     * 每次都用实时状态重新判定，不依赖这里发布的中间值。
     */
    val libraryDirectoryGate: StateFlow<LibraryGate.DirectoryBlock> =
        combine(fileTaskBusy, usbState) { busy, usb ->
            LibraryGate.directoryChangeBlock(
                fileTaskBusy = busy,
                usbBusy = usb.busy,
                snapshotOk = usb.snapshotOk,
                isSharing = usb.isSharing,
                anyLunHasMedia = usb.anyLunHasMedia
            )
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = LibraryGate.DirectoryBlock.ALLOWED
        )

    /**
     * 用户点击「创建磁盘镜像」或「导入镜像」。
     *
     * 先等首次核验完成，再决定直接打开入口还是先要求目录授权；授权成功且
     * 扫描通过后接续一次。取消或失败都会清除待执行动作。
     *
     * **库可用时不施加目录门禁**：创建/导入不改变库设置，只是往当前库写一个新文件，
     * 计划 §5.4 也明确允许共享期间创建（新文件不重绑、不自动加入当前共享）。
     *
     * **库不可用时必须过门禁**：那条分支要走的就是「换目录」，与设置页的目录
     * 管理是同一次操作。共享中或存在残留介质时不能靠创建/导入绕进去。
     */
    fun onFileActionClick(action: FileAction) {
        viewModelScope.launch {
            if (fileTaskBusy.value) return@launch
            ensureLibraryVerified()
            if (fileTaskBusy.value) return@launch
            if (libraryReady()) {
                _fileEntryRequest.value = entryState.request(action, libraryReady = true)
                return@launch
            }
            val block = libraryDirectoryBlock()
            if (block != LibraryGate.DirectoryBlock.ALLOWED) {
                entryState.cancelled()
                directoryBlockMessage(block)?.let { _fileFailure.value = FileActionFailure(it) }
                return@launch
            }
            // 需要先授权：先解释用途/原因，确认后才打开系统选择器
            // —— 直接把 snackbar 和选择器一起弹出会被选择器立刻盖住。
            val kind = libraryPromptKind() ?: LibraryPromptKind.UNAVAILABLE
            _libraryPrompt.value = LibraryPrompt(kind, entryState.request(action, libraryReady = false))
        }
    }

    /**
     * 目录管理入口（首页修复、设置页更换目录）：只授权，不接续文件动作。
     *
     * 与创建/导入共用同一条授权流程与同一个 launcher，避免两处各维护一套保存逻辑。
     * 被门禁阻止时给出具体原因，而不是静默失败。
     */
    fun requestLibraryChange() {
        val block = libraryDirectoryBlock()
        if (block != LibraryGate.DirectoryBlock.ALLOWED) {
            directoryBlockMessage(block)?.let { _fileFailure.value = FileActionFailure(it) }
            return
        }
        val request = entryState.requestLibraryChange()
        // 已配置且可用时这是用户主动的更换目录，无需解释；否则先说明目录用途或失效原因。
        val kind = libraryPromptKind()
        if (kind == null) {
            _fileEntryRequest.value = request
        } else {
            _libraryPrompt.value = LibraryPrompt(kind, request)
        }
    }

    /**
     * 引导里的「重试」：重新扫描当前目录。
     *
     * 扫描成功才接续原动作；失败则保持原状，不自动打开选择器。
     *
     * 两处必须独占：一是走文件任务串行区，扫描期间 `fileTaskBusy` 为 true，
     * 期间再点创建/导入会被入口直接拒绝，不会改写待执行动作；二是接续时把结果
     * **绑定到发起重试时的那个动作**（[FileEntryState.continueAfterReverification]），
     * 即使待执行动作真的被换掉，也不会拿这次的结果替新动作继续。
     */
    fun retryLibraryPrompt() {
        val prompt = _libraryPrompt.value ?: return
        _libraryPrompt.value = null
        viewModelScope.launch {
            var ok = false
            val ran = fileTaskGate.runScan {
                ok = scanLibraryLocked().isSuccess
            }
            if (!ran) {
                // 已有文件任务在跑：既不能插队，也不能消费它的待执行动作。
                entryState.cancelled()
                _fileFailure.value = FileActionFailure("Error: Image library is busy")
                return@launch
            }
            if (ok) {
                entryState.continueAfterReverification(true, prompt.request.action)
                    ?.let { _fileEntryRequest.value = it }
            } else {
                entryState.cancelled()
                if (prompt.request.needsLibrary) {
                    _fileFailure.value = FileActionFailure("Error: Image library is unavailable")
                }
            }
        }
    }

    /** 用户取消了目录选择：回原页面，不创建、不登记、不继续打开后续选择器。 */
    fun onLibraryPickCancelled() {
        entryState.cancelled()
    }

    /**
     * 目录选择器返回了一个树。
     *
     * 顺序固定为：验证 → **同一串行区内**的门禁判定与设置提交 → 扫描；
     * 只有扫描也成功才接续原动作。「设置已保存」不等于「库已就绪」：保存成功但
     * 首次扫描失败时保留设置与旧列表、展示错误，不自动继续。
     *
     * 慢速 SAF 校验（目录枚举）刻意放在 USB 串行区**外面**：它可能
     * 持续数秒，占着 USB 锁会挡住共享启停。代价是校验期间用户可能启动共享，所以
     * 最终门禁判定必须基于**串行区内重新读到的实时状态**，且与提交在同一个区内 ——
     * 判定与提交分开就会留下「判定时空闲、提交时已共享」的窗口。
     */
    fun onLibraryPicked(uri: android.net.Uri) {
        viewModelScope.launch {
            var saved = false
            var scanOk = false
            var failure: String? = null

            try {
                withFileTaskBusy {
                    if (!fileOpsMutex.tryLock()) {
                        failure = "Error: Image library is busy"
                        return@withFileTaskBusy
                    }
                    try {
                        // 1) 慢速校验：不占 USB 锁，也不占 USB 串行区。
                        val setting = libraryManager.validateTree(uri).getOrElse { error ->
                            failure = error.message ?: "Error: Could not configure image library"
                            null
                        }
                        if (setting != null) {
                            // 2) 门禁判定 + 提交：同一个短 USB 串行区。
                            val block = controller.withUsbSerialOccupancy { occupancy ->
                                val reason = LibraryGate.usbDirectoryBlock(
                                    // 占用事实里不含 busy —— 已持有串行区，此刻的 busy
                                    // 只代表本次调用自己，不能算成「别的操作在跑」。
                                    usbBusy = false,
                                    snapshotOk = occupancy.snapshotOk,
                                    isSharing = occupancy.isSharing,
                                    anyLunHasMedia = occupancy.anyLunHasMedia
                                )
                                if (reason == LibraryGate.DirectoryBlock.ALLOWED) {
                                    libraryManager.persistTree(setting) {
                                        settingsRepository.setLibrary(setting.treeUri, setting.localPath)
                                        saved = true
                                    }
                                }
                                reason
                            }
                            if (block == LibraryGate.DirectoryBlock.ALLOWED) {
                                // 3) 扫描仍在串行区外：枚举可能很慢。
                                scanOk = scanLibraryLocked().isSuccess
                                if (!scanOk) failure = _libraryState.value.lastScanError
                            } else {
                                failure = directoryBlockMessage(block)
                            }
                        }
                    } finally {
                        fileOpsMutex.unlock()
                    }
                }
            } catch (cancelled: CancellationException) {
                entryState.cancelled()
                throw cancelled
            } catch (error: Exception) {
                failure = error.message ?: "Error: Could not configure image library"
            }

            // 只有「保存成功 + 扫描成功 + 有待执行动作」才接续；其余都清除待执行动作。
            entryState.afterAuthorization(saved, scanOk)?.let { _fileEntryRequest.value = it }
            // 结果属于 ViewModel，设置页和旋转后的页面也必须能看到并确认消费。
            failure?.let { _fileFailure.value = FileActionFailure(it) }
        }
    }

    init {
        // 持续跟踪设置变化，确保 provider 始终反映最新值。
        viewModelScope.launch {
            settingsRepository.maxDevicesFlow.collect { maxDevicesState.value = it }
        }
    }

    /**
     * 扫描库目录并把结果原子合并进记录。
     *
     * 触发点由调用方控制（首次进入主页、回前台、手动刷新、创建/导入完成），
     * 不在这里常驻监听。目录授权走 [onLibraryPicked]，它需要知道扫描是否成功。
     */
    fun scanLibrary() {
        viewModelScope.launch { fileTaskGate.scan { scanLibraryLocked() } }
    }

    /**
     * 扫描实现；调用方必须已持有 [fileOpsMutex]。
     *
     * 返回明确的成败：调用方需要区分「设置已保存」与「库已就绪」，
     * 不能靠多个布尔值拼出第三套就绪状态（计划 §4.3）。
     */
    private suspend fun scanLibraryLocked(): Result<Unit> {
        val setting = settingsRepository.libraryFlow.first()
        if (!setting.isConfigured) {
            _libraryState.value = LibraryState(configured = false, verified = true)
            return Result.failure(IllegalStateException("Error: No image library configured"))
        }
        if (!libraryManager.hasPersistedAccess(setting)) {
            _libraryState.value = LibraryState(
                configured = true,
                verified = true,
                lastScanError = "Error: Library permission expired",
                permissionExpired = true
            )
            return Result.failure(IllegalStateException("Error: Library permission expired"))
        }

        val scanned = libraryManager.scan(setting)
        return scanned.fold(
            onSuccess = { images ->
                // 必须在 DataStore 原子区、基于当时的记录合并：
                // 先读一份列表再整体覆盖会丢掉用户同时进行的重命名/勾选。
                val items = diskItemRepository.mutateItems { current ->
                    val merged = LibraryMerge.merge(current, images, setting.localPath)
                    if (merged == current) null else merged
                }
                _libraryState.value = LibraryState(
                    configured = true,
                    verified = true,
                    lastScanError = null,
                    missingBackings = LibraryMerge.missingBackings(items, images, setting.localPath)
                )
                Result.success(Unit)
            },
            onFailure = { error ->
                // 枚举失败是明确失败：不清库、不删记录。
                _libraryState.value = LibraryState(
                    configured = true,
                    verified = true,
                    lastScanError = error.message ?: "Error: Library scan failed"
                )
                Result.failure(error)
            }
        )
    }

    /**
     * 首次进入时初始化：检查 root、读取启动标识、读取真实状态。
     *
     * 只读取 —— 打开 App 不启动、停止或恢复任何挂载。
     */
    fun initialize(onReady: () -> Unit) {
        viewModelScope.launch {
            rootManager.checkRoot()
            // 让 RootManager 自己构造脚本参数时也拿到最新上限。
            rootManager.setMaxDevicesProvider { maxDevicesState.value }
            maxDevicesState.value = settingsRepository.maxDevicesFlow.first()
            bootIdState.value = rootManager.readBootId()
            controller.refresh()
            onReady()
        }
    }

    /**
     * 充电状态查询与写入。
     *
     * 所有权放在 ViewModel 而不是 Composable 的局部 `remember`：一次写入要跑真实
     * root 脚本并按效果等待，可能持续数秒。若忙碌状态随页面销毁复位，用户离开再
     * 回到设置页就能再次发起反向操作，两个写入会同时落到同一个内核节点上。
     *
     * 忙碌状态也用 compareAndSet 串行化，保证同一时刻只有一个充电写入。
     */
    private val _chargingBusy = MutableStateFlow(false)
    val chargingBusy: StateFlow<Boolean> = _chargingBusy.asStateFlow()

    /**
     * 充电查询与写入的串行区。
     *
     * 查询与写入必须互斥：写入要按效果等待数秒，期间若重新进入设置页触发一次
     * 查询，查询读到的可能是写入生效**之前**的值，随后覆盖掉已提交的新状态，
     * 界面就会显示与实际相反的位置。
     */
    private val chargingMutex = Mutex()

    /** 重新查询充电状态；每次查询都会先回到加载态（见 RootManager）。 */
    fun refreshChargingState() {
        viewModelScope.launch {
            chargingMutex.withLock { rootManager.getChargingState() }
        }
    }

    /**
     * 写入「暂停充电」开关。
     *
     * @param suspend true = 暂停充电，false = 恢复允许充电
     * @param onResult 脚本结果原文；写入被拒时给出明确的忙碌错误
     */
    fun setChargingSuspended(suspend: Boolean, onResult: (String) -> Unit) {
        if (!chargingMutex.tryLock()) {
            onResult("Error: Charging change already in progress")
            return
        }
        _chargingBusy.value = true
        viewModelScope.launch {
            try {
                onResult(rootManager.setChargingState(suspend))
            } finally {
                _chargingBusy.value = false
                chargingMutex.unlock()
            }
        }
    }

    /**
     * 在 USB 串行区内修改 LUN 上限。
     *
     * 不能直接写仓库：必须先确认未共享且状态可核验，否则会在未知状态下改变
     * 下次启动会发布哪些槽位。
     *
     * @param onError null 表示已保存
     */
    fun setMaxDevices(value: Int, onError: (String?) -> Unit) {
        viewModelScope.launch {
            val error = controller.withUsbConfigWritable {
                settingsRepository.setMaxDevices(value)
            }
            onError(error)
        }
    }

    fun setUsbIdentity(manufacturer: String, product: String, serial: String, onError: (String?) -> Unit) {
        viewModelScope.launch {
            onError(controller.withUsbConfigWritable {
                settingsRepository.setUsbIdentity(manufacturer, product, serial)
            })
        }
    }

    fun editItem(item: DiskItem, transform: (DiskItem) -> DiskItem, onResult: (String) -> Unit) =
        viewModelScope.launch { onResult(controller.editItem(item, transform)) }

    /** 重新核验真实状态（回前台、用户主动刷新）。只读，不写设备。 */
    fun refresh() = viewModelScope.launch { controller.refresh() }

    fun setSelected(item: DiskItem, selected: Boolean, onResult: (String) -> Unit) =
        viewModelScope.launch { onResult(controller.setSelected(item, selected)) }

    fun canEdit(item: DiskItem): Boolean = controller.canEdit(item)
    fun canRemove(item: DiskItem): Boolean = controller.canRemove(item)
    fun lunIdOf(item: DiskItem): String? = controller.lunIdOf(item)

    fun startSharing(onResult: (String) -> Unit) = viewModelScope.launch {
        onResult(controller.startSharing())
    }

    fun stopSharing(onResult: (String) -> Unit) = viewModelScope.launch {
        onResult(controller.stopSharing())
    }

    /** 用户显式确认的非共享待恢复入口；不改变默认自动恢复与开启准入。 */
    fun recoverUsbMode(onResult: (String) -> Unit) =
        viewModelScope.launch { onResult(controller.recoverUsbMode()) }

    fun mountItem(item: DiskItem, onResult: (String) -> Unit) =
        viewModelScope.launch { onResult(controller.mountSelected(item)) }

    fun ejectItem(item: DiskItem, onResult: (String) -> Unit) =
        viewModelScope.launch { onResult(controller.ejectSelected(item)) }

    fun forceEjectItem(item: DiskItem, onResult: (String) -> Unit) =
        viewModelScope.launch { onResult(controller.forceEjectSelected(item)) }

    fun ejectUnassociatedMedia(onResult: (String) -> Unit) =
        viewModelScope.launch { onResult(controller.ejectUnassociatedMedia()) }

    fun clearResidualMedia(onResult: (String) -> Unit) =
        viewModelScope.launch { onResult(controller.clearResidualMedia()) }

    /** 用户确认后的会话记录自愈入口：只清损坏本地记录并纯弹出残留介质，不改 USB 模式。 */
    fun resetSessionRecordAndCleanMedia(onResult: (String) -> Unit) =
        viewModelScope.launch { onResult(controller.resetSessionRecordAndCleanMedia()) }

    /** 只从列表移除（隐藏），不删除文件。 */
    fun hideItem(item: DiskItem, onResult: (String) -> Unit) =
        viewModelScope.launch { onResult(controller.hideItem(item)) }

    /** 恢复隐藏项，保留 UUID 与配置。 */
    fun restoreItem(item: DiskItem, onResult: (String) -> Unit) =
        viewModelScope.launch { onResult(controller.restoreItem(item)) }

    /** 删除条目；是否同时删文件由调用方在确认弹窗里选择。 */
    fun deleteItem(item: DiskItem, deleteFile: Boolean, onResult: (String) -> Unit) =
        viewModelScope.launch { onResult(controller.deleteItem(item, deleteFile)) }

    // ---- 安全创建 ----

    /**
     * 创建磁盘镜像：安全创建（临时 → 不覆盖发布）成功后按 backing 原子登记。
     *
     * 创建入口只产生 Disk 条目。ISO 只能由扫描或导入进入列表，绝不经过这里
     * —— 创建路径会 truncate/格式化目标，任何 ISO 走到这里都可能毁掉已有文件。
     *
     * @param formatOverride 仅用于 FAT32 过小后的替代格式重试
     */
    fun addItem(item: DiskItem, formatOverride: String? = null) =
        viewModelScope.launch {
            // 长时间格式化期间必须置忙：否则创建/导入入口仍可提交，后续操作持续排队。
            withFileTaskBusy {
                fileOpsMutex.withLock {
                    val error = try {
                        createDiskImageFor(item, formatOverride).fold(
                            onSuccess = { created ->
                                // 按重建语义登记：同 backing 有历史记录时保留 UUID，
                                // 但恢复显示并取消选择（外部删除后重建的场景）。
                                val registered = diskItemRepository.registerCreatedDiskImage(created)
                                // 文件已存在：立刻把该 backing 从「缺失」标记里移除，
                                // 不必等下一次扫描才消失。
                                _libraryState.value = _libraryState.value.withAvailableBacking(
                                    requireNotNull(BackingPath.of(registered))
                                )
                                null
                            },
                            onFailure = { it.message ?: "Error: Could not create disk image" }
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        failure.message ?: "Error: Could not create disk image"
                    }
                    if (error != null) _fileFailure.value = FileActionFailure(
                        message = error,
                        retryItem = item.takeIf { error == "Error: FAT32_TOO_SMALL" }
                    )
                }
            }
        }

    /** 组装一次安全创建所需的全部参数；库未配置时明确失败。 */
    private suspend fun createDiskImageFor(
        item: DiskItem,
        formatOverride: String?
    ): Result<DiskItem> {
        val setting = settingsRepository.libraryFlow.first()
        if (!setting.isConfigured) {
            return Result.failure(IllegalStateException("Error: Select an image folder first"))
        }
        val format = formatOverride ?: settingsRepository.diskFormatFlow.first()
        // 复用同一个容量换算：UI 与提交路径不能各写一套判断。
        val sizeBytes = io.github.pyjim520.isodroid.models.DiskImageSize.toBytes(item.diskSizeGB)
            .getOrElse { return Result.failure(it) }
        return createDiskImageSafely(
            io = RootManagerDiskImageIo(
                getApplication(), rootManager, setting.treeUri, setting.localPath
            ),
            libraryPath = setting.localPath,
            rawName = item.name,
            sizeBytes = sizeBytes,
            format = format,
            token = java.util.UUID.randomUUID().toString()
        )
    }

    // ---- 导入 ----

    /**
     * 从任意来源导入镜像到当前库。
     *
     * 源可能是云 provider：只经 `ContentResolver` 读取，复制到库内临时文件后
     * 按与创建相同的不覆盖规则发布。
     *
     */
    fun importImage(sourceUri: android.net.Uri) {
        viewModelScope.launch {
            withFileTaskBusy {
            fileOpsMutex.withLock {
                try {
                    val setting = settingsRepository.libraryFlow.first()
                    if (!setting.isConfigured) {
                        _fileFailure.value = FileActionFailure("Error: Select an image folder first")
                        return@withLock
                    }

                    val io = ContentImportIo(
                        getApplication(), rootManager, setting.treeUri, setting.localPath
                    )
                    val result = importImageSafely(
                        io = io,
                        libraryPath = setting.localPath,
                        sourceUri = sourceUri.toString(),
                        token = java.util.UUID.randomUUID().toString()
                    )

                    result.fold(
                        onSuccess = { outcome ->
                            // 按 backing 原子登记，保留已有 UUID 与配置。
                            val registered = diskItemRepository.addDiskItemIfAbsent(outcome.item)
                            if (registered.isHidden) {
                                // 此处已持文件锁，只做原子字段更新，不反向等待 USB 锁。
                                diskItemRepository.mutateItems { current ->
                                    current.map {
                                        if (it.id == registered.id && it.isHidden) it.copy(isHidden = false, isSelected = false)
                                        else it
                                    }
                                }
                            }
                            scanLibraryLocked()
                        },
                        onFailure = { _fileFailure.value = FileActionFailure(it.message ?: "Error: Could not import image") }
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    _fileFailure.value = FileActionFailure(failure.message ?: "Error: Could not import image")
                }
            }
            }
        }
    }
}
