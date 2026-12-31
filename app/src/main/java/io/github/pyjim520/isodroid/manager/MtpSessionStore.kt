package io.github.pyjim520.isodroid.manager

import android.util.AtomicFile
import java.io.File
import java.io.IOException

/** 开启临时 MTP 基线共享时写入的恢复目标参数。 */
data class MtpBaseSpec(
    val origVendorConfig: String,
    val expectedVidPid: String
) {
    init {
        require(origVendorConfig.isEmpty() || origVendorConfig == "adb")
        require(Regex("0x[0-9a-fA-F]{4}:0x[0-9a-fA-F]{4}").matches(expectedVidPid))
    }
}

/** 关闭临时 MTP 会话时传给恢复脚本的固定目标（整个关闭操作内不可变）。 */
data class MtpRestoreSpec(
    val origVendorConfig: String,
    val expectedVidPid: String
) {
    init {
        require(origVendorConfig.isEmpty() || origVendorConfig == "adb")
        require(Regex("0x[0-9a-fA-F]{4}:0x[0-9a-fA-F]{4}").matches(expectedVidPid))
    }
}

data class StoredMtpSession(
    val bootId: String,
    val origVendorConfig: String,
    val expectedVidPid: String
) {
    fun toSpec(): MtpRestoreSpec = MtpRestoreSpec(origVendorConfig, expectedVidPid)
}

interface MtpSessionStore {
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
 * 绝不记录或回写手工 USB 字符串描述符。文件存在本身代表「本次会话恢复目标为 MTP」。
 */
class AtomicFileMtpSessionStore(private val file: File) : MtpSessionStore {
    private val atomicFile = AtomicFile(file)

    override fun read(): StoredMtpSession? {
        if (!file.exists()) return null
        val raw = try {
            atomicFile.openRead().use { it.readBytes().toString(Charsets.UTF_8) }
        } catch (_: Exception) {
            return null
        }
        return parse(raw)
    }

    override fun write(session: StoredMtpSession) {
        val tmp = atomicFile.startWrite()
        try {
            tmp.write(serialize(session).toByteArray(Charsets.UTF_8))
            tmp.flush()
            atomicFile.finishWrite(tmp)
        } catch (e: IOException) {
            atomicFile.failWrite(tmp)
            throw e
        }
    }

    override fun clear() {
        file.delete()
        File(file.parentFile, file.name + ".bak").delete()
    }

    companion object {
        fun parse(raw: String): StoredMtpSession? {
            var boot: String? = null
            var vc: String? = null
            var vp: String? = null
            for (line in raw.lineSequence()) {
                val idx = line.indexOf('=')
                if (idx <= 0) continue
                val k = line.substring(0, idx)
                val v = line.substring(idx + 1).trimEnd('\r')
                when (k) {
                    "BOOT_ID" -> boot = v
                    "ORIG_VENDOR_CONFIG" -> vc = v
                    "EXPECTED_VID_PID" -> vp = v
                }
            }
            val b = boot?.takeIf { it.isNotBlank() && '\n' !in it } ?: return null
            val v = vc?.takeIf { it.isEmpty() || it == "adb" } ?: return null
            val p = vp?.takeIf { Regex("0x[0-9a-fA-F]{4}:0x[0-9a-fA-F]{4}").matches(it) } ?: return null
            return StoredMtpSession(b, v, p)
        }

        fun serialize(session: StoredMtpSession): String = buildString {
            append("BOOT_ID=").append(session.bootId).append('\n')
            append("ORIG_VENDOR_CONFIG=").append(session.origVendorConfig).append('\n')
            append("EXPECTED_VID_PID=").append(session.expectedVidPid).append('\n')
        }
    }
}
