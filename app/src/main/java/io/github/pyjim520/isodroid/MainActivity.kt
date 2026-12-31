package io.github.pyjim520.isodroid

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.google.accompanist.systemuicontroller.rememberSystemUiController
import io.github.pyjim520.isodroid.data.LibrarySetting
import io.github.pyjim520.isodroid.data.SettingsRepository
import io.github.pyjim520.isodroid.manager.UsbStorageState
import io.github.pyjim520.isodroid.models.FileAction
import io.github.pyjim520.isodroid.models.DiskImageNaming
import io.github.pyjim520.isodroid.models.DiskImageSize
import io.github.pyjim520.isodroid.models.DiskItem
import io.github.pyjim520.isodroid.models.DiskItemOrder
import io.github.pyjim520.isodroid.ui.theme.ISOdroidTheme
import io.github.pyjim520.isodroid.util.IsoLog
import io.github.pyjim520.isodroid.util.ScriptMessages
import kotlinx.coroutines.launch
import kotlinx.serialization.InternalSerializationApi


/**
 * Main activity for the ISOdroid application
 * Handles the initialization of the app and sets the content
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        IsoLog.init(applicationContext)

        // Make content appear under the status bar
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
        } else {
            WindowCompat.setDecorFitsSystemWindows(window, false)
        }

        // Stamp the environment before the first root prompt, so the very first
        // line of any bug report already says which build and kernel produced it.
        logEnvironment(this)

        setContent {
            ISOdroidTheme {
                App()
            }
        }
    }
}

/**
 * Logs the app version and the kernel/ROM details that decide whether the USB
 * gadget works at all. Everything here goes straight into a bug report, so a
 * user only has to send `adb logcat` instead of being asked for each value.
 *
 * Called before the first root prompt, so it must not touch `su`.
 */
private fun logEnvironment(context: Context) {
    val version = runCatching {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    }.getOrNull() ?: "unknown"
    IsoLog.i(
        "ISOdroid version=$version sdk=${Build.VERSION.SDK_INT} " +
                "release=${Build.VERSION.RELEASE} model=${Build.MODEL} " +
                "device=${Build.DEVICE} brand=${Build.BRAND}"
    )
    IsoLog.i("firmware=${Build.FINGERPRINT}")
}

/**
 * Localized display name for a DiskItem mode.
 *
 * IMPORTANT: [DiskItem.mode] stores the raw data values "ISO" / "Disk" and is
 * compared with them in logic; only the *display* goes through this helper.
 */
private fun modeLabel(context: Context, mode: String): String =
    context.getString(
        if (mode.equals("Disk", ignoreCase = true)) R.string.label_disk else R.string.label_iso
    )

// Screen navigation sealed class to handle different screens in the app
sealed class Screen {
    object Home : Screen()
    object Settings : Screen()
}

/**
 * Main App composable that handles the application lifecycle and navigation
 * Manages app state, root checks, and screen navigation
 */
@OptIn(InternalSerializationApi::class)
@Composable
fun App() {
    // State management for app navigation and state
    var currentScreen by remember { mutableStateOf<Screen>(Screen.Home) }
    // 运行时事实由控制器持有：共享是否开启、每个镜像实际装载在哪个 LUN。
    val usbViewModel: UsbStorageViewModel = viewModel()
    val usbState by usbViewModel.usbState.collectAsState()
    var isRooted by remember { mutableStateOf(false) }
    var isLoading by remember { mutableStateOf(true) }

    // System UI controller to manage status bar and navigation bar colors
    val systemUiController = rememberSystemUiController()
    val isDarkTheme = isSystemInDarkTheme()

    // Update status bar and navigation bar colors when theme changes
    LaunchedEffect(isDarkTheme) {
        // Get the current theme background color
        val backgroundColor = if (isDarkTheme) {
            io.github.pyjim520.isodroid.ui.theme.md_theme_dark_background
        } else {
            io.github.pyjim520.isodroid.ui.theme.md_theme_light_background
        }

        // Apply status bar color to match background
        systemUiController.setStatusBarColor(
            color = backgroundColor,
            darkIcons = !isDarkTheme // Use dark icons for light theme, light icons for dark theme
        )

        // Apply navigation bar color to match surface
        val surfaceColor = if (isDarkTheme) {
            io.github.pyjim520.isodroid.ui.theme.md_theme_dark_surface
        } else {
            io.github.pyjim520.isodroid.ui.theme.md_theme_light_surface
        }

        systemUiController.setNavigationBarColor(
            color = surfaceColor,
            darkIcons = !isDarkTheme // Use dark icons for light theme, light icons for dark theme
        )
    }

    // 只做初始化与一次只读核验：打开 App 不启动、停止或恢复任何挂载。
    LaunchedEffect(Unit) {
        usbViewModel.initialize {
            isRooted = usbViewModel.isRooted
            IsoLog.i("root check: isRooted=${usbViewModel.isRooted}")
            isLoading = false
            // 首次进入主页：已配置库时立即扫描一次。
            usbViewModel.scanLibrary()
        }
    }

    // 回前台重新核验：设备状态可能被外部工具、主机或系统改变，
    // 只靠启动时那一次读取会让界面一直沿用过期状态。
    // 首次注册 observer 时系统补发的 ON_RESUME 前没有 ON_PAUSE，直接跳过；
    // 首次核验与首次扫描由上方 initialize 负责，避免冷启动重复读取。
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        var wasPaused = false
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> wasPaused = true
                Lifecycle.Event.ON_RESUME -> {
                    if (wasPaused) {
                        wasPaused = false
                        usbViewModel.refresh()
                        // 回前台是固定的扫描触发点之一：外部可能刚把文件复制进来。
                        usbViewModel.scanLibrary()
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Handle app loading and root status
    if (isLoading) {
        // Show loading indicator while checking root status
        Box(modifier = Modifier.fillMaxSize())
    } else if (!isRooted) {
        // Show not rooted screen if device is not rooted
        NotRootedScreen()
    } else {
        // Render appropriate screen based on navigation state
        // Shared snackbar state so enable/disable errors surface in the UI instead of failing silently.
        val snackbarHostState = remember { SnackbarHostState() }
        val context = LocalContext.current
        val fileFailure by usbViewModel.fileFailure.collectAsState()
        // 全局文件/目录结果由稳定的 App 消费，两页共用 host，旋转取消展示时不提前清除。
        LaunchedEffect(fileFailure) {
            val failure = fileFailure ?: return@LaunchedEffect
            if (failure.retryItem == null) {
                snackbarHostState.showSnackbar(ScriptMessages.display(context, failure.message))
                usbViewModel.dismissFileFailure(failure)
            }
        }

        // 创建/导入的入口 launcher 注册在 App 这一稳定位置：
        // 首页与设置页都只提交请求，回调由当前 ViewModel 接收，不持有会随页面
        // 销毁而失效的局部状态。旋转时 launcher 自身会重放待处理结果。
        // rememberSaveable：Activity 重建后表单仍在，但不会自动重放文件操作。
        var showCreateDialog by rememberSaveable { mutableStateOf(false) }
        val importPicker = rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocument()
        ) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            usbViewModel.importImage(uri)
        }
        val treePicker = rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocumentTree()
        ) { uri ->
            if (uri == null) {
                // 取消授权：不创建、不登记、不继续打开后续选择器。
                usbViewModel.onLibraryPickCancelled()
                return@rememberLauncherForActivityResult
            }
            usbViewModel.onLibraryPicked(uri)
        }

        // 消费一次入口请求：需要目录就先打开目录选择器，否则直接打开原入口。
        // 先 consume 再 launch，重组/旋转不会重放同一个请求。
        val fileEntryRequest by usbViewModel.fileEntryRequest.collectAsState()
        LaunchedEffect(fileEntryRequest) {
            val request = fileEntryRequest ?: return@LaunchedEffect
            usbViewModel.consumeFileEntryRequest()
            if (request.needsLibrary) {
                // 首次配置可以直接在这里选择文件夹，不强制用户先找到设置页。
                treePicker.launch(null)
            } else {
                when (request.action) {
                    FileAction.CREATE_DISK -> showCreateDialog = true
                    FileAction.IMPORT -> importPicker.launch(arrayOf("application/octet-stream", "*/*"))
                    // 设置页主动换目录：授权完成即可，没有要接续的文件动作。
                    null -> Unit
                }
            }
        }

        // 授权/不可用的引导对话框：先解释，确认后才打开系统选择器。
        val libraryPrompt by usbViewModel.libraryPrompt.collectAsState()
        libraryPrompt?.let { prompt ->
            AlertDialog(
                onDismissRequest = { usbViewModel.dismissLibraryPrompt() },
                title = {
                    Text(
                        context.getString(
                            when (prompt.kind) {
                                LibraryPromptKind.FIRST_SETUP -> R.string.dlg_library_setup_title
                                LibraryPromptKind.REAUTHORIZE -> R.string.dlg_library_reauth_title
                                LibraryPromptKind.UNAVAILABLE -> R.string.dlg_library_unavailable_title
                            }
                        )
                    )
                },
                text = {
                    Text(
                        context.getString(
                            when (prompt.kind) {
                                LibraryPromptKind.FIRST_SETUP -> R.string.dlg_library_setup_msg
                                LibraryPromptKind.REAUTHORIZE -> R.string.dlg_library_reauth_msg
                                LibraryPromptKind.UNAVAILABLE -> R.string.dlg_library_unavailable_msg
                            }
                        )
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        // 目录不可用时优先给「重试」；其余情况直接去选目录。
                        if (prompt.kind == LibraryPromptKind.UNAVAILABLE) {
                            usbViewModel.retryLibraryPrompt()
                        } else {
                            usbViewModel.confirmLibraryPrompt()
                        }
                    }) {
                        Text(
                            context.getString(
                                if (prompt.kind == LibraryPromptKind.UNAVAILABLE) R.string.action_retry
                                else R.string.action_choose_folder
                            )
                        )
                    }
                },
                dismissButton = {
                    if (prompt.kind == LibraryPromptKind.UNAVAILABLE) {
                        TextButton(onClick = { usbViewModel.confirmLibraryPrompt() }) {
                            Text(context.getString(R.string.action_change_folder))
                        }
                    } else {
                        TextButton(onClick = { usbViewModel.dismissLibraryPrompt() }) {
                            Text(context.getString(R.string.action_cancel))
                        }
                    }
                }
            )
        }

        when (currentScreen) {
            is Screen.Home -> HomeScreen(
                usbState = usbState,
                usbViewModel = usbViewModel,
                snackbarHostState = snackbarHostState,
                showCreateDialog = showCreateDialog,
                onCreateDialogDismiss = { showCreateDialog = false },
                onNavigateToSettings = { currentScreen = Screen.Settings }
            )
            is Screen.Settings -> SettingsScreen(
                onNavigateBack = { currentScreen = Screen.Home },
                rootManager = usbViewModel.rootManagerForFileOps,
                usbViewModel = usbViewModel,
                snackbarHostState = snackbarHostState,
                usbConfigLocked = usbState.isSharing || !usbState.snapshotOk
            )
        }
    }
}

/**
 * Screen displayed when the device is not rooted
 * Shows a message indicating that root access is required
 */
@Composable
fun NotRootedScreen() {
    val context = LocalContext.current
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
                    Text(
                        text = context.getString(R.string.root_required_msg),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface, // Explicitly set color
                        modifier = Modifier.padding(16.dp)
                    )
        Button(onClick = { (context as? Activity)?.finish() }) {
            Text(context.getString(R.string.action_exit))
        }
    }
}

/**
 * Home screen of the application
 * Displays the app enabler card and list of disk items
 */
@OptIn(ExperimentalMaterial3Api::class, InternalSerializationApi::class)
@Composable
fun HomeScreen(
    usbState: UsbStorageState,
    usbViewModel: UsbStorageViewModel,
    onNavigateToSettings: () -> Unit, // Callback for navigating to settings
    showCreateDialog: Boolean,
    onCreateDialogDismiss: () -> Unit,
    snackbarHostState: SnackbarHostState = remember { SnackbarHostState() }
) {
    val context = LocalContext.current
    // 复用 ViewModel 的仓库实例，避免两个 DataStore 观察者各写一份。
    val diskItemRepository = usbViewModel.diskItemRepository
    // Observe disk items from the repository
    val itemList by diskItemRepository.diskItems.collectAsState(initial = emptyList())
    val fileFailure by usbViewModel.fileFailure.collectAsState()
    val formatFallbackItem = fileFailure?.retryItem
    // Item awaiting remove confirmation (null = no dialog).
    var itemPendingRemove by remember { mutableStateOf<DiskItem?>(null) }
    // Item with open per-LUN settings (null = no dialog).
    var itemPendingConfig by remember { mutableStateOf<DiskItem?>(null) }
    // Checked inside the dialog: also delete the file from storage.
    var deleteFileToo by remember(itemPendingRemove) { mutableStateOf(false) }
    val coroutineScope = rememberCoroutineScope()

    // 镜像库只读状态：首页不再承担长期目录管理，创建/导入的入口请求由 App 统一协调。
    val librarySetting by usbViewModel.libraryFlow.collectAsState(initial = LibrarySetting())
    val libraryState by usbViewModel.libraryState.collectAsState()
    // 文件任务忙碌：禁用重复创建/导入，并给出「正在处理」提示（计划 §5.4）。
    val isFileTaskBusy by usbViewModel.fileTaskBusy.collectAsState()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("ISOdroid") },
                actions = {
                    IconButton(enabled = !usbState.busy, onClick = {
                        usbViewModel.refresh()
                        usbViewModel.scanLibrary()
                    }) {
                        Icon(Icons.Default.Refresh, contentDescription = context.getString(R.string.action_refresh))
                    }
                    IconButton(onClick = onNavigateToSettings) {
                        Icon(Icons.Default.Settings, contentDescription = context.getString(R.string.action_settings))
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        floatingActionButton = {
            // 「+」只提供两个动作；是否需要先授权由 ViewModel 判断。
            var menuOpen by remember { mutableStateOf(false) }
            Box {
                FloatingActionButton(onClick = { menuOpen = true }) {
                    Icon(Icons.Default.Add, contentDescription = context.getString(R.string.action_add_item))
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text(context.getString(R.string.action_import_image)) },
                        enabled = !isFileTaskBusy,
                        onClick = {
                            menuOpen = false
                            usbViewModel.onFileActionClick(FileAction.IMPORT)
                        }
                    )
                    DropdownMenuItem(
                        text = { Text(context.getString(R.string.action_create_disk)) },
                        enabled = !isFileTaskBusy,
                        onClick = {
                            menuOpen = false
                            usbViewModel.onFileActionClick(FileAction.CREATE_DISK)
                        }
                    )
                }
            }
        }
    ) { paddingValues ->
        LazyColumn(modifier = Modifier.padding(paddingValues)) {
            // 文件任务进行中：只提示状态，不禁用停止共享（计划 §5.4）。
            if (isFileTaskBusy) {
                item {
                    PreferenceRow(
                        title = context.getString(R.string.status_file_task_busy),
                        enabled = false
                    )
                }
            }
            item { SectionHeader(context.getString(R.string.title_usb_gadget)) }
            item {
                // 总开关只控制实际共享的启停；关闭后选择保留。
                val busy = usbState.busy
                val sharing = usbState.isSharing
                val selectedCount = itemList.count { it.isSelected && !it.isHidden }
                PreferenceRow(
                    title = context.getString(R.string.title_enable_gadget),
                    summary = when {
                        busy -> context.getString(R.string.status_applying_usb)
                        !usbState.snapshotOk -> context.getString(R.string.status_usb_unverified)
                        usbState.usbModeConflict -> context.getString(R.string.status_usb_mode_conflict)
                        usbState.hasResidualMediaNotSharing -> context.getString(R.string.status_residual_media)
                        usbState.recoveryRequired -> context.getString(R.string.status_usb_recovery_required)
                        !sharing && usbState.unsupportedHalBaseline -> context.getString(R.string.status_usb_switch_charging)
                        sharing && usbState.waitingForHost -> context.getString(R.string.status_waiting_host)
                        sharing -> context.getString(R.string.desc_gadget_luns)
                        selectedCount == 0 -> context.getString(R.string.status_select_images_first)
                        else -> context.getString(R.string.status_selected_count, selectedCount)
                    },
                    enabled = usbViewModel.isRooted && !busy && usbState.snapshotOk &&
                        (sharing || selectedCount > 0 || usbState.anyLunHasMedia || usbState.recoveryRequired || usbState.usbModeConflict),
                    trailing = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            when {
                                !usbState.snapshotOk || usbState.usbModeConflict -> {
                                    TextButton(enabled = !busy, onClick = {
                                        usbViewModel.refresh()
                                    }) { Text(context.getString(R.string.action_refresh)) }
                                }
                                usbState.hasResidualMediaNotSharing -> {
                                    // Non-sharing with residual media: ONE unified button (eject + recover if needed).
                                    TextButton(enabled = !busy && usbViewModel.isRooted, onClick = {
                                        usbViewModel.cleanupResidualAndRecover { result ->
                                            if (result.startsWith("Error")) coroutineScope.launch {
                                                snackbarHostState.showSnackbar(ScriptMessages.display(context, result))
                                            }
                                        }
                                    }) { Text(context.getString(R.string.action_cleanup_residual_and_recover)) }
                                }
                                usbState.recoveryRequired -> {
                                    TextButton(enabled = !busy && usbViewModel.isRooted, onClick = {
                                        usbViewModel.recoverUsbMode { result ->
                                            if (result.startsWith("Error")) coroutineScope.launch {
                                                snackbarHostState.showSnackbar(ScriptMessages.display(context, result))
                                            }
                                        }
                                    }) { Text(context.getString(R.string.action_recover_usb_mode)) }
                                }
                                else -> {
                                    Switch(
                                        checked = sharing,
                                        enabled = usbViewModel.isRooted && !busy && usbState.snapshotOk &&
                                            (sharing || (selectedCount > 0 && !usbState.unsupportedHalBaseline)),
                                        onCheckedChange = { enabled ->
                                            if (busy) return@Switch
                                            if (enabled) {
                                                usbViewModel.startSharing { result ->
                                                    coroutineScope.launch {
                                                        if (result.startsWith("Error")) {
                                                            snackbarHostState.showSnackbar(ScriptMessages.display(context, result))
                                                        } else if (result.contains("waiting-host")) {
                                                            snackbarHostState.showSnackbar(context.getString(R.string.status_waiting_host))
                                                        }
                                                    }
                                                }
                                            } else {
                                                usbViewModel.stopSharing { result ->
                                                    coroutineScope.launch {
                                                        if (result.startsWith("Error")) {
                                                            snackbarHostState.showSnackbar(ScriptMessages.display(context, result))
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    )
                                }
                            }
                        }
                    }
                )
            }
            // 内核里被占用却无法关联到任何条目的介质：必须显示，否则界面说
            // 「未选中」而设备其实正占着一个（可能是坏的）文件。
            if (usbState.isSharing && !usbState.usbModeConflict && usbState.unassociatedLuns.isNotEmpty()) {
                item {
                    PreferenceRow(
                        title = context.getString(R.string.label_unassociated_title),
                        summary = context.getString(
                            R.string.label_unassociated_summary,
                            usbState.unassociatedLuns.size
                        ),
                        enabled = true,
                        trailing = {
                            TextButton(
                                enabled = !usbState.busy && usbState.snapshotOk,
                                onClick = {
                                    usbViewModel.ejectUnassociatedMedia { result ->
                                        if (result.startsWith("Error")) coroutineScope.launch {
                                            snackbarHostState.showSnackbar(ScriptMessages.display(context, result))
                                        }
                                    }
                                }
                            ) {
                                Text(context.getString(R.string.action_eject))
                            }
                        }
                    )
                }
            }
            item { SectionHeader(context.getString(R.string.title_disk_images)) }
            // 空态区分没有记录与全部隐藏；隐藏项可在设置中恢复显示。
            if (itemList.isEmpty()) {
                item {
                    PreferenceRow(
                        title = context.getString(R.string.empty_no_images),
                        summary = context.getString(R.string.empty_tap_add),
                        enabled = false
                    )
                }
            } else if (itemList.none { !it.isHidden }) {
                item {
                    PreferenceRow(
                        title = context.getString(R.string.empty_all_hidden),
                        summary = context.getString(R.string.empty_all_hidden_hint),
                        onClick = onNavigateToSettings
                    )
                }
            }
            // Display all disk items in the list
            items(items = itemList.filter { !it.isHidden }.sortedWith(DiskItemOrder), key = { it.id }) { item ->
                val lunId = usbViewModel.lunIdOf(item)
                val mounted = lunId != null
                // 共享关闭时勾选只保存选择；共享运行时勾选立即挂载/弹出。
                val onToggle = { checkedNow: Boolean ->
                    if (!usbState.isSharing) {
                        usbViewModel.setSelected(item, checkedNow) { result ->
                            if (result.startsWith("Error")) coroutineScope.launch {
                                snackbarHostState.showSnackbar(ScriptMessages.display(context, result))
                            }
                        }
                    } else if (checkedNow) {
                        usbViewModel.mountItem(item) { result ->
                            coroutineScope.launch {
                                if (result.startsWith("Error")) {
                                    snackbarHostState.showSnackbar(
                                        ScriptMessages.display(
                                            context,
                                            result.ifBlank { context.getString(R.string.err_mount_failed) }
                                        )
                                    )
                                }
                            }
                        }
                    } else {
                        usbViewModel.ejectItem(item) { result ->
                            if (result.startsWith("Error")) {
                                coroutineScope.launch {
                                    if (!result.startsWith("Error: Host locked this LUN")) {
                                        snackbarHostState.showSnackbar(ScriptMessages.display(context, result))
                                        return@launch
                                    }
                                    // 只有明确的主机锁定才允许用户确认强制弹出。
                                    IsoLog.w("eject blocked for ${item.name}, offering force")
                                    val action = snackbarHostState.showSnackbar(
                                        message = ScriptMessages.display(
                                            context,
                                            result.ifBlank { context.getString(R.string.err_eject_failed) }
                                        ),
                                        actionLabel = context.getString(R.string.action_force),
                                        duration = SnackbarDuration.Short
                                    )
                                    if (action == SnackbarResult.ActionPerformed) {
                                        usbViewModel.forceEjectItem(item) { forceResult ->
                                            if (forceResult.startsWith("Error")) {
                                                coroutineScope.launch {
                                                    snackbarHostState.showSnackbar(
                                                        ScriptMessages.display(
                                                            context,
                                                            forceResult.ifBlank { context.getString(R.string.err_force_eject_failed) }
                                                        )
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                PreferenceRow(
                    title = item.name.ifBlank { modeLabel(context, item.mode) },
                    summary = buildString {
                        append(modeLabel(context, item.mode))
                        item.path?.let { fullPath ->
                            val fileName = Uri.parse(fullPath).lastPathSegment?.split("/")?.last() ?: fullPath
                            append(" · $fileName")
                        }
                        if (item.cdrom) append(" · " + context.getString(R.string.label_cdrom))
                        else if (item.effectiveReadOnly()) append(" · " + context.getString(R.string.label_readonly))
                        // 旧目录或其他位置添加的条目：更换目录后原样保留，只标注位置。
                        val backing = io.github.pyjim520.isodroid.models.BackingPath.of(item)
                        if (librarySetting.isConfigured &&
                            backing != null &&
                            !io.github.pyjim520.isodroid.models.BackingPath.isDirectChild(backing, librarySetting.localPath)
                        ) {
                            append(" · " + context.getString(R.string.label_other_location))
                        }
                        // 文件缺失只依据**成功扫描**的结果：授权失效或扫描失败时
                        // missingBackings 为空，表示「无法核验」，不表示文件存在。
                        if (libraryState.isMissing(backing)) {
                            append(" · " + context.getString(R.string.label_file_missing))
                        }
                        // 已装载来自内核快照，待共享来自持久选择 —— 两者不混用。
                        val stateLabel = when {
                            mounted -> context.getString(R.string.label_mounted_lun, lunId ?: "")
                            item.isSelected -> context.getString(R.string.label_pending_share)
                            else -> null
                        }
                        stateLabel?.let { append(" · $it") }
                    },
                    trailing = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            // Per-LUN settings (display name, read-only, CD-ROM).
                            IconButton(
                                onClick = { itemPendingConfig = item },
                                enabled = usbState.snapshotOk && usbViewModel.canEdit(item) && !usbState.busy
                            ) {
                                Icon(Icons.Default.Edit, contentDescription = context.getString(R.string.action_edit))
                            }
                            // Remove opens a confirmation: list only, or list + file
                            IconButton(
                                onClick = { itemPendingRemove = item },
                                enabled = usbState.snapshotOk && usbViewModel.canRemove(item) && !usbState.busy
                            ) {
                                Icon(Icons.Default.Delete, contentDescription = context.getString(R.string.action_remove))
                            }
                            // 勾选用 Checkbox 表达选择；总开关用 Switch 表达共享。
                            Checkbox(
                                checked = item.isSelected,
                                onCheckedChange = { onToggle(it) },
                                enabled = !usbState.busy && usbState.snapshotOk && !usbState.usbModeConflict
                            )
                        }
                    }
                )
            }
            // Bottom spacer so the + button never covers the last row.
            item {
                Spacer(modifier = Modifier.height(88.dp))
            }
        }

        // Remove confirmation: list only, list + file, or cancel.
        itemPendingRemove?.let { pending ->
            // Disk items store the folder; the image itself is fixed at
            // creation time (display renames never touch the file).
            val targetFile = if (pending.mode.equals("Disk", ignoreCase = true) && pending.path != null) {
                pending.imageName ?: "${pending.path}/${pending.name}.img"
            } else {
                pending.path
            }
            AlertDialog(
                onDismissRequest = { itemPendingRemove = null },
                title = { Text(pending.name.ifBlank { pending.mode }) },
                text = {
                    Column {
                        Text(context.getString(R.string.dlg_remove_title))
                        // 显示「同时删除文件」的确切目标：删除只作用于这一个普通文件，
                        // 不递归、不用通配符（§6.3）。
                        targetFile?.let { file ->
                            Text(
                                text = file,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(top = 4.dp)
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(top = 8.dp)
                        ) {
                            Checkbox(
                                checked = deleteFileToo,
                                onCheckedChange = { deleteFileToo = it }
                            )
                            Text(
                                text = context.getString(R.string.dlg_delete_from_storage),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        itemPendingRemove = null
                        if (deleteFileToo) {
                            // 删文件：控制器在串行区内重新核验占用，成功后移除记录。
                            usbViewModel.deleteItem(pending, deleteFile = true) { result ->
                                if (!result.startsWith("Success")) {
                                    coroutineScope.launch {
                                        snackbarHostState.showSnackbar(ScriptMessages.display(context, result))
                                    }
                                }
                            }
                        } else {
                            // 只从列表移除 = 隐藏记录。直接删记录会让下一次扫描
                            // 把同一个文件重新加回来（§6.3）。
                            usbViewModel.hideItem(pending) { result ->
                                if (!result.startsWith("Success")) {
                                    coroutineScope.launch {
                                        snackbarHostState.showSnackbar(ScriptMessages.display(context, result))
                                    }
                                }
                            }
                        }
                    }) { Text(context.getString(R.string.action_remove)) }
                },
                dismissButton = {
                    TextButton(onClick = { itemPendingRemove = null }) { Text(context.getString(R.string.action_cancel)) }
                }
            )
        }

        // Per-LUN settings: read-only and CD-ROM flags.
        itemPendingConfig?.let { pending ->
            val live = itemList.find { it.id == pending.id } ?: pending
            val editable = usbState.snapshotOk && usbViewModel.canEdit(live)
            val onConfigResult: (String) -> Unit = { result ->
                if (result.startsWith("Error")) coroutineScope.launch {
                    snackbarHostState.showSnackbar(ScriptMessages.display(context, result))
                }
            }
            val roEffective = live.cdrom || live.effectiveReadOnly()
            // Display name draft: applied on Done. Renaming never touches
            // the file; legacy Disk items snapshot their image path first.
            var editedName by remember(pending.id) { mutableStateOf(live.name) }
            AlertDialog(
                onDismissRequest = { itemPendingConfig = null },
                title = { Text(live.name.ifBlank { live.mode }) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = editedName,
                            onValueChange = { editedName = it },
                            label = { Text(context.getString(R.string.label_display_name)) },
                            supportingText = {
                                Text(context.getString(R.string.desc_display_name))
                            },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            enabled = editable
                        )
                        // Actual file on storage (reference only, never editable here).
                        OutlinedTextField(
                            value = if (live.mode.equals("Disk", ignoreCase = true)) {
                                live.imageName
                                    ?: live.path?.let { "$it/${live.name}.img" }.orEmpty()
                            } else {
                                live.path.orEmpty()
                            },
                            onValueChange = {},
                            label = { Text(context.getString(R.string.label_file)) },
                            modifier = Modifier.fillMaxWidth(),
                            readOnly = true,
                            singleLine = true
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = context.getString(R.string.label_read_only),
                                    style = MaterialTheme.typography.bodyLarge
                                )
                                Text(
                                    text = if (live.cdrom) context.getString(R.string.desc_ro_forced_cdrom)
                                    else if (live.readOnly == null) context.getString(
                                        R.string.desc_ro_auto,
                                        context.getString(
                                            if (roEffective) R.string.desc_auto_readonly
                                            else R.string.desc_auto_writable
                                        )
                                    )
                                    else if (roEffective) context.getString(R.string.desc_writes_blocked)
                                    else context.getString(R.string.desc_writable),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = roEffective,
                                onCheckedChange = {
                                    val checked = it
                                    usbViewModel.editItem(live, { current -> current.copy(readOnly = checked) }, onConfigResult)
                                },
                                enabled = editable && !live.cdrom
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = context.getString(R.string.label_cdrom_emulation),
                                    style = MaterialTheme.typography.bodyLarge
                                )
                                Text(
                                    text = context.getString(R.string.desc_cdrom_for_boot),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = live.cdrom,
                                onCheckedChange = {
                                    val checked = it
                                    usbViewModel.editItem(live, { current -> current.copy(cdrom = checked) }, onConfigResult)
                                },
                                enabled = editable
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(enabled = editable && !usbState.busy, onClick = {
                        itemPendingConfig = null
                        val trimmed = editedName.trim()
                        if (trimmed.isNotEmpty() && trimmed != live.name) {
                            usbViewModel.editItem(live, { current ->
                                // 显示名变化不能改变历史 Disk 记录的真实 backing。
                                val image = if (current.mode.equals("Disk", ignoreCase = true)) {
                                    io.github.pyjim520.isodroid.models.BackingPath.of(current)
                                } else current.imageName
                                current.copy(name = trimmed, imageName = image)
                            }, onConfigResult)
                        }
                    }) { Text(context.getString(R.string.action_done)) }
                }
            )
        }

        // FAT32 fallback: image too small, offer other formats or cancel.
        formatFallbackItem?.let { pending ->
            AlertDialog(
                onDismissRequest = { fileFailure?.let(usbViewModel::dismissFileFailure) },
                title = { Text(context.getString(R.string.dlg_fat32_title)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(context.getString(R.string.dlg_fat32_msg, pending.diskSizeGB.toString()))
                        SettingsRepository.DISK_FORMATS.filter { it != "vfat32" }.forEach { format ->
                            OutlinedButton(
                                onClick = {
                                    fileFailure?.let(usbViewModel::dismissFileFailure)
                                    // 替代格式重试：仍走安全创建（临时 → 不覆盖发布）。
                                    usbViewModel.addItem(pending, formatOverride = format)
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(SettingsRepository.diskFormatLabel(context, format))
                            }
                        }
                    }
                },
                dismissButton = {
                    TextButton(onClick = { fileFailure?.let(usbViewModel::dismissFileFailure) }) { Text(context.getString(R.string.action_cancel)) }
                },
                confirmButton = { }
            )
        }

        // 纯磁盘创建表单；目标目录固定为当前镜像库。
        if (showCreateDialog) {
            CreateDiskImageDialog(
                libraryPath = librarySetting.localPath,
                initialName = formatFallbackItem?.name ?: "",
                initialSizeGB = formatFallbackItem?.diskSizeGB ?: 0.0,
                onDismiss = onCreateDialogDismiss,
                onItemAction = { newItem ->
                    usbViewModel.addItem(newItem, formatOverride = null)
                    onCreateDialogDismiss()
                }
            )
        }
    }
}

/**
 * 创建磁盘镜像表单。
 *
 * 只收集名称与容量：目标目录固定为当前镜像库，格式由设置页统一管理
 * （计划 §5.1）。库内 ISO 由扫描登记，不再提供手输路径或模式切换。
 */
@OptIn(InternalSerializationApi::class, ExperimentalMaterial3Api::class)
@Composable
fun CreateDiskImageDialog(
    libraryPath: String, // 当前镜像库目录；创建位置固定在此
    initialName: String = "",
    initialSizeGB: Double = 0.0,
    onDismiss: () -> Unit,
    onItemAction: (DiskItem) -> Unit
) {
    val context = LocalContext.current
    val settingsRepository = remember { SettingsRepository(context) }
    val diskFormat by settingsRepository.diskFormatFlow.collectAsState(
        initial = SettingsRepository.DISK_FORMAT_DEFAULT
    )

    // 旋转/重建后保留已填写的名称与容量：用户不该因为转屏丢掉输入。
    var name by rememberSaveable { mutableStateOf(initialName) }
    var sizeText by rememberSaveable {
        mutableStateOf(if (initialSizeGB > 0) initialSizeGB.toString() else "")
    }

    val nameError = remember(name) {
        if (name.isBlank()) null else DiskImageNaming.validateName(name).exceptionOrNull()?.message
    }
    val parsedSize = sizeText.toDoubleOrNull() ?: 0.0
    val sizeOk = DiskImageSize.isAcceptable(parsedSize)
    val canSubmit = libraryPath.isNotBlank() && name.isNotBlank() && nameError == null && sizeOk

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(context.getString(R.string.title_create_disk)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(context.getString(R.string.label_display_name_req)) },
                    placeholder = { Text(context.getString(R.string.hint_enter_display_name)) },
                    isError = name.isNotBlank() && nameError != null,
                    supportingText = {
                        if (nameError != null) {
                            Text(text = nameError, color = MaterialTheme.colorScheme.error)
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = sizeText,
                    onValueChange = { sizeText = it },
                    label = { Text(context.getString(R.string.label_disk_size)) },
                    placeholder = { Text(context.getString(R.string.hint_enter_disk_size)) },
                    isError = sizeText.isNotBlank() && !sizeOk,
                    supportingText = {
                        if (sizeText.isNotBlank() && !sizeOk) {
                            Text(
                                text = DiskImageSize.toBytes(parsedSize)
                                    .exceptionOrNull()?.message
                                    ?: context.getString(R.string.err_disk_size),
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
                // 明确说明写入位置与格式：云端/库外导入会占空间，创建同理。
                Text(
                    text = context.getString(R.string.label_create_target, libraryPath),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = context.getString(
                        R.string.label_format_summary,
                        SettingsRepository.diskFormatLabel(context, diskFormat)
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onItemAction(
                        DiskItem(
                            mode = "Disk",
                            path = libraryPath,
                            name = name.trim(),
                            diskSizeGB = parsedSize
                        )
                    )
                },
                enabled = canSubmit
            ) {
                Text(context.getString(R.string.action_create_disk))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(context.getString(R.string.action_cancel))
            }
        }
    )
}
