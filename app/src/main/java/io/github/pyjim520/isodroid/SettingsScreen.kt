package io.github.pyjim520.isodroid

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Divider
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.pyjim520.isodroid.data.LibrarySetting
import io.github.pyjim520.isodroid.data.SettingsRepository
import io.github.pyjim520.isodroid.util.ScriptMessages
import io.github.pyjim520.isodroid.data.UsbIdentity
import io.github.pyjim520.isodroid.models.LibraryGate
import io.github.pyjim520.isodroid.models.DiskItemOrder
import kotlinx.coroutines.launch

/**
 * Settings screen in the conventional Preferences style: section headers
 * with tappable rows. Editing happens in dialogs; rows only display state.
 */
@OptIn(ExperimentalMaterial3Api::class, kotlinx.serialization.InternalSerializationApi::class)
@Composable
fun SettingsScreen(
    rootManager: io.github.pyjim520.isodroid.manager.RootManager,
    usbViewModel: UsbStorageViewModel,
    onNavigateBack: () -> Unit,
    snackbarHostState: SnackbarHostState,
    usbConfigLocked: Boolean = false // 共享中或 USB 快照未核验时锁定 LUN 上限与 USB 标识
) {
    val context = LocalContext.current
    val settingsRepository = remember { SettingsRepository(context) }

    // Observe the maximum number of devices from the settings repository
    val usbState by usbViewModel.usbState.collectAsState()
    val maxDevices by settingsRepository.maxDevicesFlow.collectAsState(initial = 1)
    // USB identity strings shown to the host (empty = Android default).
    val usbIdentity by settingsRepository.usbIdentityFlow.collectAsState(initial = UsbIdentity())
    // Disk image format for newly created images.
    val diskFormat by settingsRepository.diskFormatFlow.collectAsState(initial = SettingsRepository.DISK_FORMAT_DEFAULT)
    // Observe the charging suspension state from the root manager
    val isChargingSuspended by rootManager.isChargingSuspendedFlow.collectAsState()
    // False on kernels without a known charging-control node.
    val isChargingSupported by rootManager.isChargingSupportedFlow.collectAsState()
    // 查询进展：每次查询都会回到 LOADING，失败时是 FAILED（默认值不算结论）。
    val chargingQuery by rootManager.chargingQueryFlow.collectAsState()
    val coroutineScope = rememberCoroutineScope()
    // 写入所有权在 ViewModel：离开页面不复位忙碌，回来后不能再次发起反向操作。
    val isChargingBusy by usbViewModel.chargingBusy.collectAsState()

    // LUN limit dialog state (text is committed with Set, not per keystroke).
    var showLunDialog by remember { mutableStateOf(false) }
    var dialogText by remember { mutableStateOf("") }
    // USB identity dialog state (empty field = keep Android default).
    var showIdentityDialog by remember { mutableStateOf(false) }
    var dialogManufacturer by remember { mutableStateOf("") }
    var dialogProduct by remember { mutableStateOf("") }
    var dialogSerial by remember { mutableStateOf("") }
    // Disk format picker dialog state.
    var showFormatDialog by remember { mutableStateOf(false) }
    var dialogFormat by remember { mutableStateOf(SettingsRepository.DISK_FORMAT_DEFAULT) }
    // Probe result: format -> "" supported, else reason. Null = not probed yet.
    var fsSupport by remember { mutableStateOf<Map<String, String>?>(null) }
    // 镜像库目录（长期管理在设置页）。
    val librarySetting by usbViewModel.libraryFlow.collectAsState(initial = LibrarySetting())
    val libraryState by usbViewModel.libraryState.collectAsState()
    // 目录入口的门禁必须是**可观察**状态：只读一次普通 getter 时界面不会订阅
    // fileTaskBusy 与 USB 状态，忙碌结束后入口会一直停在旧的禁用状态。
    val libraryGate by usbViewModel.libraryDirectoryGate.collectAsState()
    val libraryActionEnabled = libraryGate == LibraryGate.DirectoryBlock.ALLOWED
    // 已隐藏的镜像：仅从列表移除，文件未改动（§6.3）。
    val allItems by usbViewModel.diskItemRepository.diskItems.collectAsState(initial = emptyList())
    val hiddenItems = allItems.filter { it.isHidden }.sortedWith(DiskItemOrder)
    var showHiddenDialog by remember { mutableStateOf(false) }
    var isExportingLog by remember { mutableStateOf(false) }
    var showLogDialog by remember { mutableStateOf(false) }
    var redactLogDirs by remember { mutableStateOf(true) }

    // Probe tool support whenever the format dialog opens (fast, read-only).
    LaunchedEffect(showFormatDialog) {
        if (!showFormatDialog) return@LaunchedEffect
        val result = rootManager.probeFsTools()
        if (!result.startsWith("Success:")) return@LaunchedEffect
        fsSupport = result.removePrefix("Success:").trim()
            .split(Regex("\\s+"))
            .mapNotNull { token ->
                val kv = token.split("=", limit = 2)
                if (kv.size != 2) null
                else {
                    val value = kv[1].split(":", limit = 2)
                    if (value.getOrNull(0) == "1") kv[0] to ""
                    else kv[0] to (value.getOrNull(1) ?: "unavailable")
                }
            }.toMap()
    }
    // Kernel LUN probe state.
    var isProbing by remember { mutableStateOf(false) }
    var probedMax by remember { mutableStateOf<Int?>(null) }

    // Initialize the charging state when the screen is created.
    // 走 ViewModel：查询属于 ViewModel 生命周期，离开页面不会把它取消在半途。
    LaunchedEffect(Unit) {
        usbViewModel.refreshChargingState()
    }

    // One-line summary of the USB identity (blank fields show defaults).
    val usbIdentitySummary = listOf(
        usbIdentity.manufacturer,
        usbIdentity.product,
        usbIdentity.serial
    ).filter { it.isNotBlank() }.joinToString(" · ").ifBlank { context.getString(R.string.summary_android_defaults) }

    // System back button/gesture returns to the home screen.
    BackHandler {
        onNavigateBack()
    }


    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(context.getString(R.string.title_settings), fontWeight = FontWeight.Medium) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.Default.ArrowBack, contentDescription = context.getString(R.string.action_back))
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
        ) {
            // ---- 镜像库组：目录管理 / 磁盘镜像格式 / 已隐藏镜像 ----
            SectionHeader(context.getString(R.string.title_library))
            PreferenceRow(
                icon = Icons.Default.Folder,
                title = if (librarySetting.isConfigured) {
                    librarySetting.localPath.substringAfterLast('/')
                        .ifBlank { context.getString(R.string.title_library) }
                } else {
                    context.getString(R.string.library_not_configured)
                },
                summary = when {
                    // 禁用时必须直接说明原因，否则用户只看到一个点不动的入口。
                    libraryGate == LibraryGate.DirectoryBlock.SHARING ->
                        context.getString(R.string.library_block_sharing)
                    libraryGate == LibraryGate.DirectoryBlock.MEDIA ->
                        context.getString(R.string.library_block_media)
                    libraryGate == LibraryGate.DirectoryBlock.BUSY ->
                        context.getString(R.string.library_block_busy)
                    libraryState.permissionExpired ->
                        context.getString(R.string.library_permission_expired)
                    libraryState.lastScanError != null ->
                        context.getString(R.string.library_scan_failed)
                    else -> context.getString(R.string.library_dir_summary)
                },
                enabled = libraryActionEnabled,
                onClick = {
                    // 只提交请求；门禁与保存在 ViewModel 的同一条流程里。
                    usbViewModel.requestLibraryChange()
                },
                trailing = {
                    TextButton(
                        enabled = libraryActionEnabled,
                        onClick = { usbViewModel.requestLibraryChange() }
                    ) {
                        Text(
                            context.getString(
                                when {
                                    !librarySetting.isConfigured -> R.string.library_setup
                                    libraryState.permissionExpired ||
                                        libraryState.lastScanError != null -> R.string.library_repair
                                    else -> R.string.library_change
                                }
                            )
                        )
                    }
                }
            )
            Divider()
            PreferenceRow(
                icon = Icons.Default.Storage,
                title = context.getString(R.string.title_disk_format),
                summary = SettingsRepository.diskFormatLabel(context, diskFormat),
                onClick = {
                    dialogFormat = diskFormat
                    showFormatDialog = true
                }
            )
            Divider()
            PreferenceRow(
                icon = Icons.Default.Visibility,
                title = context.getString(R.string.title_hidden_images),
                summary = if (hiddenItems.isEmpty()) {
                    context.getString(R.string.hidden_none)
                } else {
                    context.getString(R.string.hidden_count, hiddenItems.size)
                },
                enabled = hiddenItems.isNotEmpty(),
                onClick = { showHiddenDialog = true }
            )
            Divider()

            // ---- USB 组：LUN 上限 / USB 标识 / 充电控制 ----
            SectionHeader("USB")
            PreferenceRow(
                icon = Icons.Default.Storage,
                title = context.getString(R.string.title_lun_limit),
                summary = if (usbConfigLocked) context.getString(
                    if (usbState.isSharing) R.string.summary_disable_gadget_to_change
                    else R.string.summary_usb_unverified_to_change,
                    maxDevices
                )
                else {
                    val beyondHosts = maxDevices > 8
                    context.getString(
                        if (maxDevices != 1) R.string.summary_device_count_other
                        else R.string.summary_device_count_one,
                        maxDevices
                    ) + if (beyondHosts) " " + context.getString(R.string.summary_some_hosts_max8) else ""
                },
                enabled = !usbConfigLocked,
                onClick = {
                    dialogText = maxDevices.toString()
                    showLunDialog = true
                }
            )
            Divider()
            PreferenceRow(
                icon = Icons.Default.Usb,
                title = context.getString(R.string.title_usb_identity),
                summary = if (usbConfigLocked) context.getString(
                    if (usbState.isSharing) R.string.summary_disable_gadget_to_change
                    else R.string.summary_usb_unverified_to_change,
                    usbIdentitySummary
                )
                else usbIdentitySummary,
                enabled = !usbConfigLocked,
                onClick = {
                    dialogManufacturer = usbIdentity.manufacturer
                    dialogProduct = usbIdentity.product
                    dialogSerial = usbIdentity.serial
                    showIdentityDialog = true
                }
            )
            Divider()
            // 开关语义：**开启 = 暂停充电**，关闭 = 恢复允许充电。
            // 底层布尔仍是 isChargingSuspended，这里只调整 UI 读写映射。
            // 状态与映射全部来自 ChargingControl：方向被测试钉住，界面不再自行拼装。
            val chargingState = io.github.pyjim520.isodroid.models.ChargingControl.uiState(
                query = chargingQuery,
                busy = isChargingBusy,
                supported = isChargingSupported,
                suspended = isChargingSuspended
            )
            val chargingEnabled = io.github.pyjim520.isodroid.models.ChargingControl
                .switchEnabled(rootManager.isRooted, chargingState)
            PreferenceRow(
                icon = Icons.Default.BatteryChargingFull,
                title = context.getString(R.string.title_pause_charging),
                summary = context.getString(
                    when (chargingState) {
                        io.github.pyjim520.isodroid.models.ChargingControl.UiState.LOADING ->
                            R.string.status_charging_loading
                        io.github.pyjim520.isodroid.models.ChargingControl.UiState.BUSY ->
                            R.string.status_applying_change
                        io.github.pyjim520.isodroid.models.ChargingControl.UiState.UNSUPPORTED ->
                            R.string.status_charging_unsupported
                        io.github.pyjim520.isodroid.models.ChargingControl.UiState.FAILED ->
                            R.string.status_charging_failed
                        io.github.pyjim520.isodroid.models.ChargingControl.UiState.PAUSED ->
                            R.string.status_charging_paused
                        io.github.pyjim520.isodroid.models.ChargingControl.UiState.RESUMED ->
                            R.string.status_charging_resumed
                    }
                ),
                enabled = chargingEnabled,
                trailing = {
                    Switch(
                        checked = io.github.pyjim520.isodroid.models.ChargingControl
                            .switchChecked(isChargingSuspended),
                        onCheckedChange = { switchChecked ->
                            if (!chargingEnabled) return@Switch
                            // 写入所有权与忙碌状态都在 ViewModel：离开页面不会中断
                            // 底层写入，回来后也不会在忙碌中再次发起反向操作。
                            usbViewModel.setChargingSuspended(
                                io.github.pyjim520.isodroid.models.ChargingControl
                                    .valueToWrite(switchChecked)
                            ) { result ->
                                if (result.contains("Error")) {
                                    coroutineScope.launch {
                                        snackbarHostState.showSnackbar(
                                            ScriptMessages.display(context, result)
                                        )
                                    }
                                }
                            }
                        },
                        enabled = chargingEnabled,
                        colors = SwitchDefaults.colors(
                            checkedTrackColor = MaterialTheme.colorScheme.primary,
                            checkedThumbColor = MaterialTheme.colorScheme.onPrimary
                        )
                    )
                }
            )

        // ---- 关于与反馈 ----
        SectionHeader(context.getString(R.string.title_about))
        val packageInfo = remember {
            context.packageManager.getPackageInfo(context.packageName, 0)
        }
        val versionLabel = "${packageInfo.versionName} (${packageInfo.longVersionCode})"
        PreferenceRow(
            icon = Icons.Default.Info,
            title = context.getString(R.string.label_app_version),
            summary = versionLabel,
            onClick = {
                val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                    as android.content.ClipboardManager
                cm.setPrimaryClip(
                    android.content.ClipData.newPlainText(
                        "version",
                        "ISOdroid $versionLabel commit=${BuildConfig.GIT_SHA}"
                    )
                )
                coroutineScope.launch {
                    snackbarHostState.showSnackbar(
                        context.getString(R.string.status_copied_to_clipboard)
                    )
                }
            }
        )
        Divider()
        PreferenceRow(
            icon = Icons.Default.BugReport,
            title = context.getString(R.string.title_diagnostic_log),
            summary = context.getString(R.string.summary_diagnostic_log),
            enabled = !isExportingLog,
            onClick = { showLogDialog = true }
        )
        Divider()

        if (showLogDialog) {
            AlertDialog(
                onDismissRequest = { if (!isExportingLog) showLogDialog = false },
                title = { Text(context.getString(R.string.title_diagnostic_log)) },
                text = {
                    Column {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !isExportingLog) { redactLogDirs = !redactLogDirs }
                                .padding(vertical = 4.dp)
                        ) {
                            Text(
                                text = context.getString(R.string.label_redact_dirs),
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f)
                            )
                            Switch(
                                checked = redactLogDirs,
                                onCheckedChange = { redactLogDirs = it },
                                enabled = !isExportingLog
                            )
                        }
                        if (isExportingLog) {
                            Text(
                                text = context.getString(R.string.status_log_export_busy),
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(top = 8.dp)
                            )
                        }
                        TextButton(
                            enabled = !isExportingLog,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                isExportingLog = true
                                coroutineScope.launch {
                                    try {
                                        val rep = io.github.pyjim520.isodroid.util.BugReportGenerator.generate(
                                            context, rootManager, redactLogDirs
                                        )
                                        io.github.pyjim520.isodroid.util.BugReportActions.shareZip(context, rep.zipFile)
                                    } catch (e: Exception) {
                                        snackbarHostState.showSnackbar(
                                            context.getString(R.string.status_log_export_failed)
                                        )
                                    } finally {
                                        isExportingLog = false
                                    }
                                }
                            }
                        ) { Text(context.getString(R.string.action_share_report)) }
                        TextButton(
                            enabled = !isExportingLog,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                isExportingLog = true
                                coroutineScope.launch {
                                    try {
                                        val rep = io.github.pyjim520.isodroid.util.BugReportGenerator.generate(
                                            context, rootManager, redactLogDirs
                                        )
                                        val ok = io.github.pyjim520.isodroid.util.BugReportActions.saveZipToDownloads(context, rep.zipFile)
                                        if (!ok) throw IllegalStateException("save failed")
                                        snackbarHostState.showSnackbar(
                                            context.getString(R.string.status_log_saved_to_downloads)
                                        )
                                    } catch (e: Exception) {
                                        snackbarHostState.showSnackbar(
                                            context.getString(R.string.status_log_export_failed)
                                        )
                                    } finally {
                                        isExportingLog = false
                                    }
                                }
                            }
                        ) { Text(context.getString(R.string.action_save_report)) }
                        TextButton(
                            enabled = !isExportingLog,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                isExportingLog = true
                                coroutineScope.launch {
                                    try {
                                        val rep = io.github.pyjim520.isodroid.util.BugReportGenerator.generate(
                                            context, rootManager, redactLogDirs
                                        )
                                        val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                                            as android.content.ClipboardManager
                                        cm.setPrimaryClip(android.content.ClipData.newPlainText("report", rep.summary))
                                        snackbarHostState.showSnackbar(
                                            context.getString(R.string.status_copied_to_clipboard)
                                        )
                                    } catch (e: Exception) {
                                        snackbarHostState.showSnackbar(
                                            context.getString(R.string.status_log_export_failed)
                                        )
                                    } finally {
                                        isExportingLog = false
                                    }
                                }
                            }
                        ) { Text(context.getString(R.string.action_copy_summary)) }
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = !isExportingLog,
                        onClick = { showLogDialog = false }
                    ) { Text(context.getString(R.string.action_close)) }
                }
            )
        }
        }

        // LUN limit editor dialog.
        if (showLunDialog) {
            val parsed = dialogText.toIntOrNull()
            AlertDialog(
                onDismissRequest = { showLunDialog = false },
                title = { Text(context.getString(R.string.title_lun_limit)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = dialogText,
                            onValueChange = { dialogText = it },
                            label = { Text(context.getString(R.string.label_device_count)) },
                            supportingText = {
                                val limit = dialogText.toIntOrNull()
                                Text(
                                    if (limit != null && limit > 8) context.getString(R.string.desc_hosts_max8)
                                    else context.getString(R.string.desc_simultaneous)
                                )
                            },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true
                        )
                        OutlinedButton(
                            onClick = {
                                if (isProbing) return@OutlinedButton
                                isProbing = true
                                coroutineScope.launch {
                                    try {
                                        val result = rootManager.probeMaxLuns()
                                        if (result.startsWith("Success:")) {
                                            val probed = result.substring("Success:".length).trim().toIntOrNull()
                                            if (probed != null) {
                                                probedMax = probed
                                            } else {
                                                snackbarHostState.showSnackbar(ScriptMessages.display(context, result))
                                            }
                                        } else {
                                            snackbarHostState.showSnackbar(
                                                ScriptMessages.display(
                                                    context,
                                                    result.ifBlank { context.getString(R.string.err_probe_lun_failed) }
                                                )
                                            )
                                        }
                                    } finally {
                                        isProbing = false
                                    }
                                }
                            },
                            enabled = rootManager.isRooted && !isProbing,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(if (isProbing) context.getString(R.string.status_probing) else context.getString(R.string.action_detect_kernel_max))
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            val clamped = if (parsed != null && parsed >= 1) parsed else 1
                            showLunDialog = false
                            // 必须经控制器门禁：核验失败或仍在共享时拒绝写入，
                            // 不能只凭界面上的 usbConfigLocked 就改 USB 配置。
                            usbViewModel.setMaxDevices(clamped) { error ->
                                if (error != null) {
                                    coroutineScope.launch {
                                        snackbarHostState.showSnackbar(
                                            ScriptMessages.display(context, error)
                                        )
                                    }
                                }
                            }
                        },
                        enabled = parsed != null
                    ) { Text(context.getString(R.string.action_set)) }
                },
                dismissButton = {
                    TextButton(onClick = { showLunDialog = false }) { Text(context.getString(R.string.action_cancel)) }
                }
            )
        }

        // USB identity editor dialog: blank fields keep Android defaults; changes apply on next enable and a new serial appears as a new device to the PC.
        if (showIdentityDialog) {
            AlertDialog(
                onDismissRequest = { showIdentityDialog = false },
                title = { Text(context.getString(R.string.title_usb_identity)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = dialogManufacturer,
                            onValueChange = { dialogManufacturer = it },
                            label = { Text(context.getString(R.string.label_manufacturer)) },
                            placeholder = { Text(context.getString(R.string.hint_android_default)) },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true
                        )
                        OutlinedTextField(
                            value = dialogProduct,
                            onValueChange = { dialogProduct = it },
                            label = { Text(context.getString(R.string.label_product)) },
                            placeholder = { Text(context.getString(R.string.hint_android_default)) },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true
                        )
                        OutlinedTextField(
                            value = dialogSerial,
                            onValueChange = { dialogSerial = it },
                            label = { Text(context.getString(R.string.label_serial)) },
                            placeholder = { Text(context.getString(R.string.hint_android_default)) },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true
                        )
                        Text(
                            text = context.getString(R.string.desc_identity_applies),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        showIdentityDialog = false
                        usbViewModel.setUsbIdentity(dialogManufacturer, dialogProduct, dialogSerial) { error ->
                            if (error != null) coroutineScope.launch {
                                snackbarHostState.showSnackbar(ScriptMessages.display(context, error))
                            }
                        }
                    }) { Text(context.getString(R.string.action_set)) }
                },
                dismissButton = {
                    TextButton(onClick = { showIdentityDialog = false }) { Text(context.getString(R.string.action_cancel)) }
                }
            )
        }

        // Disk image format picker dialog.
        if (showFormatDialog) {
            AlertDialog(
                onDismissRequest = { showFormatDialog = false },
                title = { Text(context.getString(R.string.title_disk_format)) },
                text = {
                    Column {
                        SettingsRepository.DISK_FORMATS.forEach { format ->
                            // Null map = probe pending: rows stay enabled.
                            val reason = fsSupport?.get(format)
                            val supported = reason == null || reason.isEmpty()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .then(
                                        if (supported) Modifier.clickable { dialogFormat = format }
                                        else Modifier
                                    )
                                    .padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RadioButton(
                                    selected = dialogFormat == format,
                                    onClick = { dialogFormat = format },
                                    enabled = supported
                                )
                                Column(modifier = Modifier.padding(start = 8.dp)) {
                                    Text(
                                        text = SettingsRepository.diskFormatLabel(context, format),
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = if (supported) MaterialTheme.colorScheme.onSurface
                                        else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    if (!reason.isNullOrEmpty()) {
                                        Text(
                                            text = SettingsRepository.fsProbeReason(context, reason),
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.error
                                        )
                                    }
                                }
                            }
                        }
                        Text(
                            text = context.getString(R.string.desc_format_used_for_new),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp)
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        if (fsSupport?.get(dialogFormat)?.isNotEmpty() == true) {
                            coroutineScope.launch {
                                snackbarHostState.showSnackbar(
                                    context.getString(
                                        R.string.err_format_not_supported,
                                        SettingsRepository.diskFormatLabel(context, dialogFormat)
                                    )
                                )
                            }
                            return@TextButton
                        }
                        showFormatDialog = false
                        coroutineScope.launch {
                            settingsRepository.setDiskFormat(dialogFormat)
                        }
                    }) { Text(context.getString(R.string.action_set)) }
                },
                dismissButton = {
                    TextButton(onClick = { showFormatDialog = false }) { Text(context.getString(R.string.action_cancel)) }
                }
            )
        }

        // Kernel probe result dialog.
        probedMax?.let { max ->
            AlertDialog(
                onDismissRequest = { probedMax = null },
                title = { Text(context.getString(R.string.dlg_kernel_lun_title)) },
                text = {
                    Text(
                        if (max > 8) context.getString(R.string.dlg_kernel_lun_msg_rescan, max)
                        else context.getString(R.string.dlg_kernel_lun_msg, max)
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        probedMax = null
                        showLunDialog = false
                        usbViewModel.setMaxDevices(max) { error ->
                            if (error != null) {
                                coroutineScope.launch {
                                    snackbarHostState.showSnackbar(
                                        ScriptMessages.display(context, error)
                                    )
                                }
                            }
                        }
                    }) { Text(context.getString(R.string.action_apply)) }
                },
                dismissButton = {
                    TextButton(onClick = { probedMax = null }) { Text(context.getString(R.string.action_cancel)) }
                }
            )
        }

        // 已隐藏的镜像：恢复时保留 UUID 与配置，并保持未选中（§6.3）。
        if (showHiddenDialog) {
            AlertDialog(
                onDismissRequest = { showHiddenDialog = false },
                title = { Text(context.getString(R.string.title_hidden_images)) },
                text = {
                    if (hiddenItems.isEmpty()) {
                        Text(context.getString(R.string.hidden_none))
                    } else {
                        // 受约束的滚动容器：条目较多或屏幕较小时，底部条目的
                        // 「恢复」按钮必须仍可到达。
                        Column(
                            modifier = Modifier
                                .heightIn(max = 360.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = context.getString(R.string.hidden_summary),
                                style = MaterialTheme.typography.bodySmall
                            )
                            hiddenItems.forEach { hidden ->
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    // 未知 ≠ 缺失：授权失效或扫描失败时不显示该标记。
                                    val hiddenMissing = libraryState.isMissing(
                                        io.github.pyjim520.isodroid.models.BackingPath.of(hidden)
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = hidden.name.ifBlank { hidden.mode },
                                            style = MaterialTheme.typography.bodyMedium
                                        )
                                        // 缺失只依据成功扫描的结果；无法核验时不显示该标记。
                                        if (hiddenMissing) {
                                            Text(
                                                text = context.getString(R.string.label_file_missing),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.error
                                            )
                                        }
                                    }
                                    TextButton(onClick = {
                                        usbViewModel.restoreItem(hidden) { result ->
                                            if (!result.startsWith("Success")) {
                                                coroutineScope.launch {
                                                    snackbarHostState.showSnackbar(
                                                        ScriptMessages.display(context, result)
                                                    )
                                                }
                                            }
                                        }
                                    }) { Text(context.getString(R.string.action_restore)) }
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showHiddenDialog = false }) {
                        Text(context.getString(R.string.action_done))
                    }
                }
            )
        }
    }
}

/**
 * Small caps section header, as in system Settings.
 */
@Composable
fun SectionHeader(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.Medium,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp)
    )
}

/**
 * One conventional preference row: optional icon, title + summary, and an
 * optional trailing control. Tapping fires onClick when enabled.
 */
@Composable
fun PreferenceRow(
    title: String,
    summary: String? = null,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null
) {
    val contentAlpha = if (enabled) 1f else 0.38f
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onClick != null && enabled) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = contentAlpha),
                modifier = Modifier.padding(end = 16.dp)
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = contentAlpha)
            )
            if (summary != null) {
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = contentAlpha),
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
        }
        trailing?.invoke()
    }
}
