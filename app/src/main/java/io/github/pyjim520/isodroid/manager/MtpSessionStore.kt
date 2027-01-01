package io.github.pyjim520.isodroid.manager

import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/**
 * 会话目标：带调试的临时 MTP、关闭调试的充电、关闭调试的临时 MTP、厂商组合（充电 + ADB）基线。
 *
 * `vendor_charging` 只用于记录「在已核验的仅充电 + USB 调试基线上开启了共享」这一恢复意图，
 * 让进程被杀后仍能把设备收回该基线；它**绝不**作为 baseKind 传给任何 Shell 脚本。
 */
enum class SessionBaseKind(val wire: String) {
    MTP("mtp"),
    NO_ADB("f000_charge"),
    MTP_NO_ADB("f000_mtp"),
    VENDOR_CHARGING("vendor_charging");

    companion object {
        fun fromWire(value: String): SessionBaseKind? = entries.firstOrNull { it.wire == value }
    }
}

/** 开启临时非默认充电基线共享时写入的恢复目标参数。 */
data class MtpBaseSpec(
    val origVendorConfig: String,
    val expectedVidPid: String,
    val baseKind: String = SessionBaseKind.MTP.wire,
    val origPersistSys: String = "",
    val origMtpLink: Boolean = false
) {
    init {
        require(origVendorConfig.isEmpty() || origVendorConfig == "adb")
        require(Regex("0x[0-9a-fA-F]{4}:0x[0-9a-fA-F]{4}").matches(expectedVidPid))
        when (requireNotNull(SessionBaseKind.fromWire(baseKind))) {
            SessionBaseKind.MTP -> require(origPersistSys.isEmpty() && !origMtpLink)
            SessionBaseKind.NO_ADB, SessionBaseKind.MTP_NO_ADB -> {
                require(origVendorConfig.isEmpty() && origPersistSys == "none" && origMtpLink && expectedVidPid == "0x2717:0xff40")
            }
            // 厂商组合基线：原持久偏好必须是 adb、原拓扑不是 F000 假 MTP 链接，
            // 且 VID/PID 必须落在「充电 + ADB」身份上（不能是 MTP / 纯存储 / 共享 PID）。
            SessionBaseKind.VENDOR_CHARGING -> {
                require(origPersistSys == "adb" && !origMtpLink)
                require(expectedVidPid.lowercase().substringAfter(':') !in VENDOR_CHARGING_FORBIDDEN_PIDS)
            }
        }
    }

    private companion object {
        /** 不允许作为厂商组合基线身份的 PID：MTP（ff40/ff48）、PTP（ff10/ff18）、共享（9015）。 */
        val VENDOR_CHARGING_FORBIDDEN_PIDS = setOf("0xff40", "0xff48", "0xff10", "0xff18", "0x9015")
    }
}

/** 关闭非默认充电基线会话时传给恢复脚本的固定目标（整个关闭操作内不可变）。 */
data class MtpRestoreSpec(
    val origVendorConfig: String,
    val expectedVidPid: String,
    val baseKind: String = SessionBaseKind.MTP.wire,
    val origPersistSys: String = "",
    val origMtpLink: Boolean = false
) {
    init {
        MtpBaseSpec(origVendorConfig, expectedVidPid, baseKind, origPersistSys, origMtpLink)
    }
}

data class StoredMtpSession(
    val bootId: String,
    val origVendorConfig: String,
    val expectedVidPid: String,
    val baseKind: String = SessionBaseKind.MTP.wire,
    val origPersistSys: String = "",
    val origMtpLink: Boolean = false
) {
    /** 是否 F000 无 ADB 基线会话：只认两种 F000 枚举值，`vendor_charging` 不是纯存储会话。 */
    val usesNoAdbBaseline: Boolean
        get() = baseKind == SessionBaseKind.NO_ADB.wire || baseKind == SessionBaseKind.MTP_NO_ADB.wire

    /** 是否厂商组合（充电 + ADB）基线会话；恢复目标是充电，不走 `pure_storage.sh`。 */
    val isVendorCharging: Boolean get() = baseKind == SessionBaseKind.VENDOR_CHARGING.wire

    val expectedFunction: String
        get() = when (baseKind) {
            SessionBaseKind.NO_ADB.wire, SessionBaseKind.VENDOR_CHARGING.wire -> "CHARGING"
            else -> "MTP"
        }

    fun toSpec(): MtpRestoreSpec = MtpRestoreSpec(origVendorConfig, expectedVidPid, baseKind, origPersistSys, origMtpLink)
}

interface MtpSessionStore {
    /** 仅不存在时返回 null；不可读或损坏不能当成充电会话。 */
    fun read(): StoredMtpSession?
    fun write(session: StoredMtpSession)
    fun clear()
}

/** 内存实现：供未显式注入持久化存储的测试或临时控制器使用。 */
class InMemoryMtpSessionStore : MtpSessionStore {
    private var value: StoredMtpSession? = null
    override fun read(): StoredMtpSession? = value
    override fun write(session: StoredMtpSession) { value = session }
    override fun clear() { value = null }
}

/**
 * 存于 App 私有 noBackupFilesDir 的原子会话记录。
 *
 * 只记录恢复意图（boot ID、原始厂商组合、用于核验的原始 VID/PID），
 * 绝不记录或回写手工 USB 字符串描述符。恢复目标以 BASE_KIND 为准，ff40 单独不能区分充电和文件传输。
 */
class AtomicFileMtpSessionStore(private val file: File) : MtpSessionStore {
    private val atomicFile = AtomicFile(file)

    override fun read(): StoredMtpSession? {
        val raw = try {
            atomicFile.openRead().bufferedReader().use { it.readText() }
        } catch (e: FileNotFoundException) {
            if (file.exists() || File(file.path + ".bak").exists()) throw e
            return null
        }
        return parse(raw) ?: throw IOException("Invalid MTP recovery session")
    }

    override fun write(session: StoredMtpSession) {
        val bytes = serialize(session).toByteArray(Charsets.UTF_8)
        val tmp = atomicFile.startWrite()
        try {
            tmp.write(bytes)
            tmp.flush()
            atomicFile.finishWrite(tmp)
        } catch (e: IOException) {
            atomicFile.failWrite(tmp)
            throw e
        }
    }

    override fun clear() {
        atomicFile.delete()
        if (read() != null) throw IOException("Could not clear MTP recovery session")
    }

    companion object {
        fun parse(raw: String): StoredMtpSession? {
            val lines = raw.trimEnd('\n', '\r').lines()
            if (lines.size != 6) return null
            if (!lines[0].startsWith("BOOT_ID=") ||
                !lines[1].startsWith("ORIG_VENDOR_CONFIG=") || !lines[2].startsWith("EXPECTED_VID_PID=")) return null
            val b = lines[0].substringAfter('=').takeIf { it.isNotBlank() } ?: return null
            val v = lines[1].substringAfter('=').takeIf { it.isEmpty() || it == "adb" } ?: return null
            val p = lines[2].substringAfter('=').takeIf { Regex("0x[0-9a-fA-F]{4}:0x[0-9a-fA-F]{4}").matches(it) } ?: return null

            if (!lines[3].startsWith("BASE_KIND=") ||
                !lines[4].startsWith("ORIG_SYS_PERSIST=") || !lines[5].startsWith("ORIG_MTP_LINK=")) return null
            val kind = lines[3].substringAfter('=')
            val origPersist = lines[4].substringAfter('=')
            val origMtp = when (lines[5].substringAfter('=')) {
                "1" -> true
                "0" -> false
                else -> return null
            }
            val session = StoredMtpSession(b, v, p, kind, origPersist, origMtp)
            return try {
                session.toSpec()
                session
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        fun serialize(session: StoredMtpSession): String {
            session.toSpec()
            return buildString {
                append("BOOT_ID=").append(session.bootId).append('\n')
                append("ORIG_VENDOR_CONFIG=").append(session.origVendorConfig).append('\n')
                append("EXPECTED_VID_PID=").append(session.expectedVidPid).append('\n')
                append("BASE_KIND=").append(session.baseKind).append('\n')
                append("ORIG_SYS_PERSIST=").append(session.origPersistSys).append('\n')
                append("ORIG_MTP_LINK=").append(if (session.origMtpLink) "1" else "0").append('\n')
            }
        }
    }
}
