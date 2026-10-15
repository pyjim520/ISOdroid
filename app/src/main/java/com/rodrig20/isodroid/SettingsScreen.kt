package com.rodrig20.isodroid

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import com.rodrig20.isodroid.data.SettingsRepository
import com.rodrig20.isodroid.util.ScriptMessages
import com.rodrig20.isodroid.data.UsbIdentity
import kotlinx.coroutines.launch

/**
 * Settings screen in the conventional Preferences style: section headers
 * with tappable rows. Editing happens in dialogs; rows only display state.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    rootManager: com.rodrig20.isodroid.manager.RootManager,
    onNavigateBack: () -> Unit,
    isAppEnabled: Boolean = false // LUN limit is locked while the gadget is on
) {
    val context = LocalContext.current
    val settingsRepository = remember { SettingsRepository(context) }

    // Observe the maximum number of devices from the settings repository
    val maxDevices by settingsRepository.maxDevicesFlow.collectAsState(initial = 1)
    // USB identity strings shown to the host (empty = Android default).
    val usbIdentity by settingsRepository.usbIdentityFlow.collectAsState(initial = UsbIdentity())
    // Disk image format for newly created images.
    val diskFormat by settingsRepository.diskFormatFlow.collectAsState(initial = SettingsRepository.DISK_FORMAT_DEFAULT)
    // Observe the charging suspension state from the root manager
    val isChargingSuspended by rootManager.isChargingSuspendedFlow.collectAsState()
    // False on kernels without a known charging-control node.
    val isChargingSupported by rootManager.isChargingSupportedFlow.collectAsState()
    val coroutineScope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    // Effect verification can take seconds; lock the switch meanwhile.
    var isChargingBusy by remember { mutableStateOf(false) }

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

    // Initialize the charging state when the screen is created
    LaunchedEffect(Unit) {
        rootManager.getChargingState()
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
            SectionHeader("USB")
            PreferenceRow(
                icon = Icons.Default.Storage,
                title = context.getString(R.string.title_lun_limit),
                summary = if (isAppEnabled) context.getString(R.string.summary_disable_gadget_to_change, maxDevices)
                else {
                    val beyondHosts = maxDevices > 8
                    context.getString(
                        if (maxDevices != 1) R.string.summary_device_count_other
                        else R.string.summary_device_count_one,
                        maxDevices
                    ) + if (beyondHosts) " " + context.getString(R.string.summary_some_hosts_max8) else ""
                },
                enabled = !isAppEnabled,
                onClick = {
                    dialogText = maxDevices.toString()
                    showLunDialog = true
                }
            )
            Divider()
            PreferenceRow(
                icon = Icons.Default.Usb,
                title = context.getString(R.string.title_usb_identity),
                summary = if (isAppEnabled) context.getString(R.string.summary_disable_gadget_to_change, usbIdentitySummary)
                else usbIdentitySummary,
                enabled = !isAppEnabled,
                onClick = {
                    dialogManufacturer = usbIdentity.manufacturer
                    dialogProduct = usbIdentity.product
                    dialogSerial = usbIdentity.serial
                    showIdentityDialog = true
                }
            )
            Divider()
            PreferenceRow(
                title = context.getString(R.string.title_disk_format),
                summary = SettingsRepository.diskFormatLabel(context, diskFormat),
                onClick = {
                    dialogFormat = diskFormat
                    showFormatDialog = true
                }
            )
            Divider()
            PreferenceRow(
                icon = Icons.Default.BatteryChargingFull,
                title = context.getString(R.string.title_allow_charging),
                summary = if (isChargingBusy) context.getString(R.string.status_applying_change)
                else if (!isChargingSupported) context.getString(R.string.status_charging_unsupported)
                else if (!isChargingSuspended) context.getString(R.string.status_charging_enabled)
                else context.getString(R.string.status_charging_suspended),
                enabled = rootManager.isRooted && isChargingSupported && !isChargingBusy,
                trailing = {
                    Switch(
                        checked = !isChargingSuspended, // Switch is ON when charging is NOT suspended
                        onCheckedChange = { allowCharging ->
                            if (isChargingBusy) return@Switch
                            isChargingBusy = true
                            coroutineScope.launch {
                                try {
                                    val result = rootManager.setChargingState(!allowCharging)
                                    if (result.contains("Error")) {
                                        snackbarHostState.showSnackbar(ScriptMessages.display(context, result))
                                    }
                                } finally {
                                    isChargingBusy = false
                                }
                            }
                        },
                        enabled = rootManager.isRooted && isChargingSupported && !isChargingBusy,
                        colors = SwitchDefaults.colors(
                            checkedTrackColor = MaterialTheme.colorScheme.primary,
                            checkedThumbColor = MaterialTheme.colorScheme.onPrimary
                        )
                    )
                }
            )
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
                            coroutineScope.launch {
                                settingsRepository.setMaxDevices(clamped)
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
                        coroutineScope.launch {
                            settingsRepository.setUsbIdentity(
                                dialogManufacturer,
                                dialogProduct,
                                dialogSerial
                            )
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
                        coroutineScope.launch {
                            settingsRepository.setMaxDevices(max)
                        }
                    }) { Text(context.getString(R.string.action_apply)) }
                },
                dismissButton = {
                    TextButton(onClick = { probedMax = null }) { Text(context.getString(R.string.action_cancel)) }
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
