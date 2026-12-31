package io.github.pyjim520.isodroid.manager

import android.content.Context
import io.github.pyjim520.isodroid.BuildConfig
import io.github.pyjim520.isodroid.data.SettingsRepository
import io.github.pyjim520.isodroid.models.DiskItem
import io.github.pyjim520.isodroid.models.BackingPath
import io.github.pyjim520.isodroid.models.ChargingControl
import io.github.pyjim520.isodroid.util.IsoLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.InternalSerializationApi
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.InputStreamReader
import java.util.zip.CRC32

/** Escape a value so it stays one literal shell argument. */
private fun shellQuote(value: String): String =
    "'" + value.replace("'", "'\"'\"'") + "'"

/** 批量与单项挂载共用模式默认值：Disk 可写、ISO 只读，光盘始终只读。 */
@OptIn(InternalSerializationApi::class)
internal fun backingTuple(item: DiskItem): String = listOf(
    BackingPath.of(item).orEmpty(),
    item.name,
    if (item.cdrom || item.effectiveReadOnly()) "1" else "0",
    if (item.cdrom) "1" else "0"
).joinToString("\t")

/**
 * Root manager class that handles all operations requiring root access
 * Manages USB gadget configuration, mounting/ejecting items, and checking root status
 */
@OptIn(InternalSerializationApi::class)
class RootManager(context: Context) {
    private val appContext = context.applicationContext

    /** 首次执行脚本时惰性读取并缓存共享 shell 辅助库；读取失败不缓存空值以便下次重试。 */
    @Volatile
    private var cachedGadgetCommonScript: String? = null

    @Volatile
    private var cachedSilentPropSupport: Boolean? = null

    /** 只读检查 resetprop 声明的选项；实际写入效果由启停脚本核验。 */
    suspend fun supportsSilentProp(): Boolean {
        cachedSilentPropSupport?.let { return it }
        if (!isRooted) return false
        val ok = try {
            val r = runScriptAsRoot("probe_silent_prop.sh", timeoutMs = 5_000L)
            r.exitCode == 0 && r.isSuccess()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        cachedSilentPropSupport = ok
        return ok
    }

    // The F000 script and app_process entry point are packaged only in Debug.
    private suspend fun pureStorage(args: List<String>, timeoutMs: Long): String {
        if (!BuildConfig.DEBUG || !isRooted) return "Error: Unsupported USB baseline"
        val result = runScriptAsRoot(
            "pure_storage.sh", args, timeoutMs,
            commandPrefix = "ISO_GADGET_APK=${shellQuote(appContext.applicationInfo.sourceDir)} "
        ).status()
        return result.ifBlank { "Error: Could not verify USB state" }
    }

    private fun gadgetCommonScript(): String {
        cachedGadgetCommonScript?.let { return it }
        return try {
            val content = appContext.assets.open("scripts/gadget_common.sh").bufferedReader().use { it.readText() }
            cachedGadgetCommonScript = content
            content
        } catch (_: Exception) {
            ""
        }
    }

    // Tracks whether the device has root access
    var isRooted: Boolean = false
        private set


    private val _isChargingSuspended = MutableStateFlow(false)
    val isChargingSuspendedFlow: StateFlow<Boolean> = _isChargingSuspended

    // False when the kernel exposes no known charging-control node.
    private val _isChargingSupported = MutableStateFlow(true)
    val isChargingSupportedFlow: StateFlow<Boolean> = _isChargingSupported

    /**
     * 最近一次充电状态查询的进展。
     *
     * `_isChargingSuspended` 的默认值是 false，但那只是占位，不代表「充电已允许」。
     * 界面在查询得出**本次**结论前必须显示加载状态；查询失败则显示失败态，
     * 绝不把默认值或上一次的结果当成现状。
     */
    private val _chargingQuery = MutableStateFlow(ChargingControl.Query.LOADING)
    val chargingQueryFlow: StateFlow<ChargingControl.Query> = _chargingQuery

    // Default value for maximum number of devices
    private var maxDevicesValue: Int = 1
    // Provider function to get the current maximum devices setting
    private var maxDevicesProvider: (() -> Int)? = null

    /**
     * Sets a provider function for getting the maximum devices value
     * @param provider Function that returns the current maximum devices setting
     */
    fun setMaxDevicesProvider(provider: () -> Int) {
        maxDevicesProvider = provider
    }

    /**
     * Gets the current maximum devices value
     * Uses the provider function if available, otherwise returns the default value
     * @return Current maximum devices value
     */
    private fun getMaxDevices(): Int {
        return maxDevicesProvider?.invoke() ?: maxDevicesValue
    }

    /**
     * Checks if the device has root access and updates the isRooted property
     */
    suspend fun checkRoot() {
        isRooted = isRooted()
    }

    /**
     * 创建配置、**在绑定前预装选中的镜像**，然后只绑定一次。
     *
     * 一次绑定让主机首次枚举就得到完整设备；逐个挂载会让主机先看到一个空驱动器，
     * 随后介质逐个出现，导致盘符跳动。
     *
     * @param selected 要预装的条目（按顺序占 LUN 0..n-1）
     * @return "Success" / "Success:waiting-host" / "Error: ..."
     */
    suspend fun turnOnApp(
        selected: List<DiskItem> = emptyList(),
        timeoutMs: Long? = USB_LEGACY_TURN_TIMEOUT_MS,
        budgetCs: Long? = null,
        mtpBase: MtpBaseSpec? = null
    ): String {
        if (!isRooted) return "Error: Device is not rooted"
        if (mtpBase != null && mtpBase.baseKind != SessionBaseKind.MTP.wire) {
            val disc = selected.singleOrNull()?.takeIf { !it.isHidden && it.mode == "ISO" && it.cdrom }
                ?: return "Error: Pure storage requires one ISO"
            val path = BackingPath.of(disc) ?: return "Error: Missing backing path in selection"
            val budget = budgetCs ?: return "Error: Invalid USB budget"
            return pureStorage(listOf("on", mtpBase.baseKind, budget.toString(), path),
                timeoutMs ?: USB_HAL_TURN_TIMEOUT_MS)
        }
        val maxDevices = getMaxDevices()
        // USB identity shown to the host (empty fields keep Android defaults).
        val identity = SettingsRepository(appContext).usbIdentityFlow.first()

        val visible = selected.filter { !it.isHidden }
        val tuples = visible.map { backingTuple(it) }

        // 最终状态只从 stdout 的最后非空行解析；stderr 是诊断，不参与状态。
        val mtpPrefix = if (mtpBase != null) {
            "ISO_USB_BASE_KIND='${mtpBase.baseKind}' ISO_USB_ORIG_VENDOR='${mtpBase.origVendorConfig}' " +
                "ISO_USB_EXPECTED_VIDPID='${mtpBase.expectedVidPid}' " +
                "ISO_USB_ORIG_PERSIST='${mtpBase.origPersistSys}' ISO_USB_ORIG_MTP='${if (mtpBase.origMtpLink) "1" else "0"}' "
        } else {
            ""
        }
        val envPrefix = (if (budgetCs != null) "ISO_USB_BUDGET_CS='${budgetCs.coerceAtLeast(0L)}' " else "") + mtpPrefix
        val result = runScriptAsRoot(
            "turn_on_gadget.sh",
            listOf(
                maxDevices.toString(),
                identity.manufacturer,
                identity.product,
                identity.serial,
                tuples.size.toString()
            ) + tuples,
            timeoutMs = timeoutMs,
            commandPrefix = envPrefix
        ).status()
        if (result.startsWith("Success")) {
            // "Success" or "Success:waiting-host" (bound, host not enumerated yet).
            IsoLog.i("turnOnApp: preinstalled=${tuples.size} -> $result")
            return result
        }
        // 不再依据「bound + link 存在」把整批失败改判为成功：那只证明 UDC 被绑定，
        // 不能证明本次请求的每个镜像都真的装载了。整体状态由控制器读取只读快照核验，
        // 这里只记录现场并如实返回脚本错误。
        IsoLog.e("turnOnApp: failed -> ${result.ifBlank { "Error: Could not enable USB gadget" }}")
        return result.ifBlank { "Error: Could not enable USB gadget" }
    }

    /**
     * Turns off the USB gadget app by disabling the USB gadget system
     * Cleans up the configuration and resets to default USB mode
     * @return "Success" or "Error: ..." for UI feedback
     */
    @OptIn(InternalSerializationApi::class)
    suspend fun turnOffApp(
        recover: Boolean = false,
        timeoutMs: Long? = USB_LEGACY_TURN_TIMEOUT_MS,
        budgetCs: Long? = null,
        mtpRestore: MtpRestoreSpec? = null
    ): String {
        if (!isRooted) return "Error: Device is not rooted"
        if (mtpRestore != null && mtpRestore.baseKind != SessionBaseKind.MTP.wire) {
            val budget = budgetCs ?: return "Error: Invalid USB budget"
            return pureStorage(listOf("off", mtpRestore.baseKind, budget.toString()),
                timeoutMs ?: USB_HAL_TURN_TIMEOUT_MS)
        }
        val args = mutableListOf(if (recover) "recover" else "normal")
        if (budgetCs != null) args.add(budgetCs.coerceAtLeast(0L).toString())
        val mtpPrefix = if (mtpRestore != null) {
            "ISO_USB_RESTORE_KIND='${mtpRestore.baseKind}' ISO_USB_ORIG_VENDOR='${mtpRestore.origVendorConfig}' " +
                "ISO_USB_EXPECTED_VIDPID='${mtpRestore.expectedVidPid}' " +
                "ISO_USB_ORIG_PERSIST='${mtpRestore.origPersistSys}' ISO_USB_ORIG_MTP='${if (mtpRestore.origMtpLink) "1" else "0"}' "
        } else {
            ""
        }
        val result = runScriptAsRoot(
            "turn_off_gadget.sh",
            args,
            timeoutMs = timeoutMs,
            commandPrefix = mtpPrefix
        ).status()
        // 不能把空状态兜成成功：status() 在「非零退出却打印 Success」时故意返回空，
        // 把它当成功会让界面显示已关闭，而设备可能仍在共享。
        val status = result.ifBlank { "Error: Could not disable USB gadget" }
        IsoLog.i("turnOffApp: -> $status")
        return status
    }


    /**
     * 在**显式临时路径**上创建并格式化镜像。
     *
     * 只操作 `.part` 临时文件：truncate 与 mkfs 会破坏目标内容，直接在最终文件上做
     * 会留下看起来正常的半成品。脚本自身也会拒绝非 `.part` 目标。
     *
     * @return "Success" / "Error: FAT32_TOO_SMALL" / "Error: ..."
     */
    suspend fun createDiskImageToTemp(tempPath: String, sizeBytes: Long, format: String): String {
        if (!isRooted) return "Error: Device is not rooted"
        val result = runScriptAsRoot(
            "create_disk_image.sh",
            listOf(tempPath, sizeBytes.toString(), format)
        ).status()
        IsoLog.i("createTemp: format=$format size=$sizeBytes -> $result")
        return result
    }

    /**
     * 同目录**不覆盖**发布并核验结果。
     *
     * 不能只看 `mv -n` 的退出码：`mv -n` 在目标已存在而跳过时也可能返回 0，必须额外核验目标文件存在。
     */
    suspend fun publishFile(src: String, dst: String): String {
        if (!isRooted) return "Error: Device is not rooted"
        val result = runScriptAsRoot("publish_file.sh", listOf(src, dst)).status()
        IsoLog.i("publishFile: -> $result")
        return result
    }

    /**
     * Mounts a file (ISO or disk image) to a LUN for USB mass storage
     * @param filePath Path to the file to mount
     * @param displayName Display name for the mounted device (defaults to empty string)
     * @param mode Mode of the item - either "ISO" or "Disk" (defaults to "ISO")
     * @return Result string indicating success or error
     */
    suspend fun mountItem(
        filePath: String,
        displayName: String = "",
        mode: String = "ISO",
        readOnly: Boolean? = null, // Null = derive from mode (Disk rw, else ro)
        cdrom: Boolean = false,
        imagePath: String? = null, // Fixed Disk image path (display renames never touch the file)
        timeoutMs: Long? = USB_LUN_SCRIPT_TIMEOUT_MS
    ): String {
        if (!isRooted) return "Error: Device is not rooted"

        // Display names are quoted by shellQuote inside runScriptAsRoot;
        // escaping here too would double-quote any apostrophe.
        // Disk images live at a fixed path from creation time; display
        // renames must not move them, so prefer the stored path.
        val actualFilePath = if (mode.equals("Disk", ignoreCase = true)) {
            imagePath?.takeIf { it.isNotBlank() } ?: "$filePath/$displayName.img"
        } else {
            filePath
        }
        val maxDevices = getMaxDevices()
        val roArg = when (readOnly) {
            true -> "1"
            false -> "0"
            null -> ""
        }
        val cdromArg = if (cdrom) "1" else "0"

        val result = runScriptAsRoot(
            "mount_item.sh",
            listOf(filePath, displayName, mode, actualFilePath, (maxDevices - 1).toString(), roArg, cdromArg),
            timeoutMs = timeoutMs
        ).status()
        IsoLog.i("mount: mode=$mode cdrom=$cdrom ro=${roArg.ifEmpty { "auto" }} -> $result")
        return result
    }

    /**
     * Ejects a mounted item by clearing its file path from the LUN
     * @param lunId ID of the LUN to eject
     * @return Result string indicating success or error
     */
    suspend fun ejectItem(lunId: String, timeoutMs: Long? = USB_LUN_SCRIPT_TIMEOUT_MS): String {
        if (!isRooted) return "Error: Device is not rooted"
        val cleanLunId = lunId.trim()

        val result = runScriptAsRoot("eject_item.sh", listOf(cleanLunId), timeoutMs = timeoutMs).status()
        IsoLog.i("eject: lun=$cleanLunId -> $result")
        return result
    }

    /**
     * Force-ejects one LUN via the kernel's forced_eject node, bypassing the
     * host's PREVENT-ALLOW MEDIUM REMOVAL lock. Per-LUN: other LUNs keep
     * serving. Like yanking a pen without safe-remove, host-cached writes
     * for THIS lun may be lost.
     * @param lunId ID of the LUN to force-eject
     * @return Result string indicating success or error
     */
    suspend fun forceEjectItem(lunId: String, timeoutMs: Long? = USB_LUN_SCRIPT_TIMEOUT_MS): String {
        if (!isRooted) return "Error: Device is not rooted"
        val cleanLunId = lunId.trim()

        val result = runScriptAsRoot("force_eject_item.sh", listOf(cleanLunId), timeoutMs = timeoutMs).status()
        IsoLog.i("forceEject: lun=$cleanLunId -> $result")
        return result
    }

    /**
     * Probes the kernel's max LUN count via a throwaway unbound function
     * instance. Leaves the existing UDC binding and media untouched; kernels
     * may refuse creating the probe instance while gadget functions are active,
     * in which case it returns "Error: Cannot probe (disable the USB gadget and retry)".
     * @return "Success:<max>" or "Error: ..." for UI feedback
     */
    suspend fun probeMaxLuns(): String {
        if (!isRooted) return "Error: Device is not rooted"

        val result = runScriptAsRoot("probe_max_luns.sh").status()
        IsoLog.i("probeMaxLuns: -> $result")
        return result
    }

    /**
     * Deletes a file or image from storage as root.
     * For Disk-mode items pass the full image path (folder/name.img);
     * only the file is removed, never its parent folder.
     * @param path Absolute path of the file to delete
     * @return "Success" or "Error: ..." for UI feedback
     */
    suspend fun deleteFile(path: String): String {
        if (!isRooted) return "Error: Device is not rooted"
        if (path.isBlank()) return "Error: Empty path"
        val quoted = shellQuote(path)
        val result = runAsRootForChecking(
            listOf(
                "rm -f $quoted",
                "if [ -e $quoted ]; then echo FAILED; else echo DELETED; fi"
            )
        )
        return if (result.trim() == "DELETED") {
            IsoLog.i("deleteFile: $path -> deleted")
            "Success"
        } else {
            IsoLog.w("deleteFile: $path -> failed (raw=$result)")
            "Error: Could not delete file"
        }
    }

    /**
     * 只读探测格式化工具与所需 loop 设备的可用性，不执行格式化。
     * @return "Success:<fmt>=<0|1>[:reason] ..." or "Error: ..." for UI feedback
     */
    suspend fun probeFsTools(): String {
        if (!isRooted) return "Error: Device is not rooted"

        val result = runScriptAsRoot("probe_fs_tools.sh").status()
        IsoLog.i("probeFsTools: -> $result")
        return result
    }

    /**
     * Checks if the device has root access by running a simple command with su
     * @return True if the device is rooted, false otherwise
     */
    private suspend fun isRooted(): Boolean = withContext(Dispatchers.IO) {
        return@withContext try {
            val process = Runtime.getRuntime().exec(arrayOf("su", "-c", "id"))
            val exitCode = process.waitFor()
            exitCode == 0
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Executes shell commands as root user for checking purposes
     * Used to validate file paths and other checks
     * @param commands List of commands to execute
     * @return 标准输出的最后一行（若最后一行为空行也会原样返回），命令失败时返回已读到的最后一行
     */
    private suspend fun runAsRootForChecking(commands: List<String>): String = withContext(Dispatchers.IO) {
        var lastLine = ""
        try {
            val process = Runtime.getRuntime().exec("su")
            val os = DataOutputStream(process.outputStream)
            val reader = BufferedReader(InputStreamReader(process.inputStream))

            for (command in commands) {
                // 命令包含真实文件路径，必须用 UTF-8；writeBytes 会截断中文字符。
                os.write("$command\n".toByteArray(Charsets.UTF_8))
            }
            os.writeBytes("exit\n")
            os.flush()
            os.close()

            var line: String?
            while (reader.readLine().also { line = it } != null) {
                lastLine = line!!
            }
            process.waitFor()
        } catch (e: Exception) {
            e.printStackTrace()
        }
        lastLine
    }

    /**
     * Gets the current charging suspension state
     * Probes known kernel backends (input_suspend, charging_enabled, ...);
     * marks control unsupported when none exists.
     * Updates the isChargingSuspendedFlow/isChargingSupportedFlow values.
     * @return True if charging is suspended, false otherwise
     */
    suspend fun getChargingState(): Boolean {
        // 每次查询都重新进入加载态：上一次的结论不能当作本次的现状，否则重新进入
        // 设置页会在查询完成前显示旧值，并按旧值允许操作。
        _chargingQuery.value = ChargingControl.Query.LOADING
        if (!isRooted) {
            _isChargingSuspended.value = false
            _isChargingSupported.value = false
            _chargingQuery.value = ChargingControl.Query.OK
            return false
        }
        return try {
            when (val parsed = ChargingControl.parseQuery(runScriptAsRoot("get_charging_state.sh").status())) {
                is ChargingControl.QueryResult.Known -> {
                    _isChargingSupported.value = parsed.supported
                    _isChargingSuspended.value = parsed.suspended
                    _chargingQuery.value = ChargingControl.Query.OK
                    parsed.suspended
                }

                ChargingControl.QueryResult.Failed -> {
                    // 空输出（非零退出会吞掉 Success）或 Error: … 都不是结论。
                    _isChargingSuspended.value = false
                    _isChargingSupported.value = false
                    _chargingQuery.value = ChargingControl.Query.FAILED
                    false
                }
            }
        } catch (cancelled: CancellationException) {
            // 取消不产生结论：保持加载态，界面不会把默认值当成实际状态。
            throw cancelled
        } catch (_: Exception) {
            _isChargingSuspended.value = false
            _isChargingSupported.value = false
            _chargingQuery.value = ChargingControl.Query.FAILED
            false
        }
    }

    /**
     * Sets the charging suspension state
     * @param suspend True to suspend charging, false to allow charging
     * @return "Success" or "Error: ..." for UI feedback
     */
    suspend fun setChargingState(suspend: Boolean): String {
        if (!isRooted) return "Error: Device is not rooted"

        val value = if (suspend) "1" else "0"
        val result = runScriptAsRoot("set_charging_state.sh", listOf(value))
        if (!result.isSuccess()) {
            // 只有退出码为 0 且状态行明确 Success 才算写入生效（脚本自身已按效果
            // 等待并回读）。失败时**不提交**请求值：空输出或 Error 都不是结论，
            // 重新核验实际状态，让开关显示真实值而不是我们期望的值。
            getChargingState()
            return result.status().ifBlank { "Error: Could not set charging state" }
        }

        _isChargingSupported.value = true
        _isChargingSuspended.value = suspend
        _chargingQuery.value = ChargingControl.Query.OK
        return result.status()
    }

    /**
     * Stable short fingerprint of a script's body.
     *
     * Bug reports arrive with the app version but not with the script version,
     * and the scripts are the part that actually differs between builds and
     * devices. Logging this lets a report be matched to the exact script that
     * ran without shipping the whole body to logcat.
     */
    private fun scriptFingerprint(content: String): String {
        val crc = CRC32()
        crc.update(content.toByteArray())
        return "%08x(%d bytes)".format(crc.value, content.length)
    }

    /**
     * 读取严格只读的 USB 共享快照。
     *
     * 与其它脚本不同，这里解析完整 stdout 而不是最后一行：快照本身是多行协议，
     * 经过 `ScriptResult.status()` 的 trim/过滤空行会破坏定长结构（路径与 udcState 都可以是空行）。
     *
     * 读取失败返回 Result.failure，调用者必须与「没有共享」区分处理。
     */
    suspend fun readGadgetSnapshot(
        timeoutMs: Long? = USB_SNAPSHOT_TIMEOUT_MS
    ): Result<io.github.pyjim520.isodroid.models.UsbGadgetSnapshot> {
        if (!isRooted) {
            return Result.failure(IllegalStateException("Error: Device is not rooted"))
        }
        val result = runScriptAsRoot("read_gadget_state.sh", timeoutMs = timeoutMs)
        // 退出码非零说明脚本主动判定无法核验。此时 stdout 可能仍是部分合法文本，
        // 不能拿去解析 —— 半个快照会被当成真实状态，进而把「读不到」显示成「没有介质」。
        if (result.exitCode != 0) {
            val reason = result.stderr.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() }
                ?: "Error: Snapshot script failed (exit ${result.exitCode})"
            IsoLog.w("readGadgetSnapshot: exit=${result.exitCode} reason=$reason")
            return Result.failure(IllegalStateException(reason))
        }
        return io.github.pyjim520.isodroid.models.GadgetStateParser.parse(result.stdout)
    }

    /**
     * 读取设备启动标识。
     *
     * 用于让挂载关联在设备重启后整份失效：内核 boot_id 每次启动都不同，
     * 且不依赖任何 App 权限。取不到时返回空串，调用方按「关联全部作废」处理。
     */
    suspend fun readBootId(): String {
        if (!isRooted) return ""
        return try {
            runAsRootForChecking(listOf("cat /proc/sys/kernel/random/boot_id")).trim()
        } catch (e: Exception) {
            IsoLog.w("readBootId failed: ${e.message}")
            ""
        }
    }

    /**
     * Runs the read-only diagnostic snapshot script and returns its full stdout.
     * Does not modify USB state, properties, or configfs entries.
     */
    suspend fun collectBugReportSnapshot(): String {
        if (!isRooted) return "(root not available)"
        return try {
            val r = runScriptAsRoot("collect_bug_report.sh")
            r.stdout.ifBlank { "Error: empty snapshot (exit=${r.exitCode})" }
        } catch (e: Exception) {
            "Error: snapshot threw ${e.message}"
        }
    }

    /**
     * 以 root 执行 assets/scripts 下的脚本，返回结构化结果。
     *
     * 两个输出流必须并发消费：串行读取时，未被读取的那一路写满管道缓冲区后
     * 子进程会阻塞在 write 上，脚本永远不返回（大输出时必然发生）。
     *
     * stdout 保留完整原文（快照是定长多行协议，不能 trim 或过滤空行）；
     * 状态解析由调用方通过 [ScriptResult.status] 完成。
     */
    private suspend fun runScriptAsRoot(
        scriptName: String,
        args: List<String> = emptyList(),
        timeoutMs: Long? = null,
        commandPrefix: String = ""
    ): ScriptResult = withContext(Dispatchers.IO) {
        var tempScript: java.io.File? = null
        try {
            // Read the script content from assets
            val scriptContent = appContext.assets.open("scripts/$scriptName").bufferedReader().use { it.readText() }

            // Inject shared gadget helpers to avoid duplicated shell logic.
            val fullContent = gadgetCommonScript() + "\n" + scriptContent

            // Create a temporary file for the script
            val file = java.io.File.createTempFile("temp_script_", ".sh", appContext.cacheDir)
            tempScript = file
            file.writeText(fullContent)
            file.setExecutable(true)

            // Keep the script path as its own argv[0]; joining it with a
            // pre-quoted arg string would glue them together into one token.
            val fullCommand = commandPrefix + (listOf(file.absolutePath) + args)
                .joinToString(" ") { shellQuote(it) }

            IsoLog.d(
                "script $scriptName: start ${scriptFingerprint(fullContent)} " +
                        "args=${args.joinToString(prefix = "[", postfix = "]")} " +
                        "rooted=$isRooted maxDevices=${getMaxDevices()}"
            )

            // Pre-create output files as the App user (0600 App-owned). The root shell only
            // truncates/writes them, so strict root umask can never leave unreadable root files.
            val outFile = java.io.File.createTempFile("isodroid_out_", ".log", appContext.cacheDir)
            val errFile = try {
                java.io.File.createTempFile("isodroid_err_", ".log", appContext.cacheDir)
            } catch (e: Exception) {
                outFile.delete()
                throw e
            }
            val redirectCmd = ScriptProcessRunner.wrapWithFileRedirect(fullCommand, outFile, errFile)
            val result = ScriptProcessRunner.run(
                argv = arrayOf("su", "-c", redirectCmd),
                timeoutMs = timeoutMs,
                label = scriptName,
                supportsForcibleDestroy = supportsForcibleDestroy(),
                outFile = outFile,
                errFile = errFile
            )
            if (result.exitCode != 124) {
                IsoLog.block("script $scriptName", result.stdout)
                if (result.stderr.isNotBlank()) {
                    IsoLog.block("script $scriptName (stderr)", result.stderr)
                }
            }
            result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            ScriptResult(
                stdout = "Error: Could not execute script - ${e.message}",
                stderr = "",
                exitCode = -1
            )
        } finally {
            tempScript?.delete()
        }
    }

    companion object {
        // HAL shares this budget with the preflight and final snapshots.
        const val USB_HAL_TURN_TIMEOUT_MS = 15_000L
        // Legacy restore can legitimately run two rounds of svc + polling (~36s+) -> never cut at 15s.
        const val USB_LEGACY_TURN_TIMEOUT_MS = 60_000L
        const val USB_LUN_SCRIPT_TIMEOUT_MS = 15_000L
        const val USB_SNAPSHOT_TIMEOUT_MS = 15_000L

        private fun supportsForcibleDestroy(): Boolean =
            android.os.Build.VERSION.SDK_INT >= 26
    }
}
