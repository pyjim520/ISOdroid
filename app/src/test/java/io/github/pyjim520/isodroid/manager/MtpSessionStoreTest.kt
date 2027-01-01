package io.github.pyjim520.isodroid.manager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会话记录模型的单测：6 行 `AtomicFileMtpSessionStore` 序列化/parse 往返、
 * `MtpBaseSpec` / `MtpRestoreSpec` 校验，以及 B1 的 `vendor_charging` 新枚举值。
 */
class MtpSessionStoreTest {

    @Test
    fun serializeAndParseRoundTrip() {
        val session = StoredMtpSession("boot-123", "", "0x2717:0xff48")
        val text = AtomicFileMtpSessionStore.serialize(session)
        assertEquals(session, AtomicFileMtpSessionStore.parse(text))
        assertFalse(text.contains("BASE_MODE"))
        assertNull(AtomicFileMtpSessionStore.parse(text + "ORIG_VENDOR_CONFIG=adb\n"))
    }

    @Test
    fun parseRejectsInvalidVendorOrIdentity() {
        assertNull(AtomicFileMtpSessionStore.parse("BOOT_ID=b1\nORIG_VENDOR_CONFIG=mass_storage\nEXPECTED_VID_PID=0x2717:0xff48\n"))
        assertNull(AtomicFileMtpSessionStore.parse("BOOT_ID=b1\nORIG_VENDOR_CONFIG=\nEXPECTED_VID_PID=not-a-pid\n"))
        assertNull(AtomicFileMtpSessionStore.parse("ORIG_VENDOR_CONFIG=adb\nEXPECTED_VID_PID=0x2717:0xff48\n"))
    }

    @Test
    fun acceptsAdbOriginalVendorValue() {
        val s = StoredMtpSession("b2", "adb", "0x2717:0xff48")
        assertEquals(s, AtomicFileMtpSessionStore.parse(AtomicFileMtpSessionStore.serialize(s)))
    }

    // ---------- B1：vendor_charging 会话记录 ----------

    @Test
    fun vendorChargingRoundTripsAndKeepsSixLineFormat() {
        val session = StoredMtpSession(
            "b1", "", "0x2717:0x4e11", SessionBaseKind.VENDOR_CHARGING.wire, "adb", false
        )
        val text = AtomicFileMtpSessionStore.serialize(session)

        assertEquals("B1 不改 6 行格式", 6, text.trimEnd('\n').lines().size)
        assertTrue("BASE_KIND 必须写新 wire 值", text.contains("BASE_KIND=vendor_charging\n"))
        assertEquals(session, AtomicFileMtpSessionStore.parse(text))

        val withVendorAdb = StoredMtpSession(
            "b2", "adb", "0x18d1:0x4e11", SessionBaseKind.VENDOR_CHARGING.wire, "adb", false
        )
        assertEquals(
            "origVendorConfig 允许 adb",
            withVendorAdb,
            AtomicFileMtpSessionStore.parse(AtomicFileMtpSessionStore.serialize(withVendorAdb))
        )
    }

    @Test
    fun oldBaseKindsStillParseAfterB1() {
        val mtp = StoredMtpSession("b1", "adb", "0x2717:0xff48")
        assertEquals(mtp, AtomicFileMtpSessionStore.parse(AtomicFileMtpSessionStore.serialize(mtp)))
        val charge = StoredMtpSession("b1", "", "0x2717:0xff40", SessionBaseKind.NO_ADB.wire, "none", true)
        assertEquals(charge, AtomicFileMtpSessionStore.parse(AtomicFileMtpSessionStore.serialize(charge)))
        val noAdbMtp = StoredMtpSession("b1", "", "0x2717:0xff40", SessionBaseKind.MTP_NO_ADB.wire, "none", true)
        assertEquals(noAdbMtp, AtomicFileMtpSessionStore.parse(AtomicFileMtpSessionStore.serialize(noAdbMtp)))
    }

    @Test
    fun vendorChargingRequiresAdbPersistFalseMtpLinkAndChargingIdentity() {
        // 合法样例：充电 + ADB 身份，原组合为基础值或 adb，原持久偏好 adb，原拓扑不是假 MTP 链接。
        MtpBaseSpec("", "0x2717:0x4e11", SessionBaseKind.VENDOR_CHARGING.wire, "adb", false)
        MtpBaseSpec("adb", "0x18d1:0x4e11", SessionBaseKind.VENDOR_CHARGING.wire, "adb", false)
        // PID 比较忽略大小写：0x4E11 与 0x4e11 同一身份，不在禁用集合里。
        MtpBaseSpec("", "0x2717:0x4E11", SessionBaseKind.VENDOR_CHARGING.wire, "adb", false)

        // 非法样例在断言内现场构造，确保 IllegalArgumentException 来自构造函数本身。
        val invalid: List<Pair<String, () -> Any?>> = listOf(
            "origPersistSys 不是 adb" to {
                MtpBaseSpec("", "0x2717:0x4e11", SessionBaseKind.VENDOR_CHARGING.wire, "none", false)
            },
            "origPersistSys 为空" to {
                MtpBaseSpec("", "0x2717:0x4e11", SessionBaseKind.VENDOR_CHARGING.wire, "", false)
            },
            "origMtpLink 为 true" to {
                MtpBaseSpec("", "0x2717:0x4e11", SessionBaseKind.VENDOR_CHARGING.wire, "adb", true)
            },
            "origVendorConfig 厂商覆盖值" to {
                MtpBaseSpec("mass_storage", "0x2717:0x4e11", SessionBaseKind.VENDOR_CHARGING.wire, "adb", false)
            },
            "PID ff40" to {
                MtpBaseSpec("", "0x2717:0xff40", SessionBaseKind.VENDOR_CHARGING.wire, "adb", false)
            },
            "PID ff48" to {
                MtpBaseSpec("", "0x2717:0xff48", SessionBaseKind.VENDOR_CHARGING.wire, "adb", false)
            },
            "PID ff10" to {
                MtpBaseSpec("", "0x2717:0xff10", SessionBaseKind.VENDOR_CHARGING.wire, "adb", false)
            },
            "PID ff18" to {
                MtpBaseSpec("", "0x2717:0xff18", SessionBaseKind.VENDOR_CHARGING.wire, "adb", false)
            },
            "PID 9015" to {
                MtpBaseSpec("", "0x05c6:0x9015", SessionBaseKind.VENDOR_CHARGING.wire, "adb", false)
            },
            "PID 大写 ff40" to {
                MtpBaseSpec("", "0x2717:0xFF40", SessionBaseKind.VENDOR_CHARGING.wire, "adb", false)
            }
        )
        for ((label, build) in invalid) {
            expectIllegalArgument("vendor_charging 必须拒绝 $label") { build() }
        }

        // MtpRestoreSpec 复用同一套校验：非法 vendor_charging 恢复参数同样被拒绝。
        expectIllegalArgument("MtpRestoreSpec 同样校验 vendor_charging") {
            MtpRestoreSpec("", "0x2717:0xff40", SessionBaseKind.VENDOR_CHARGING.wire, "adb", false)
        }
    }

    @Test
    fun parseRejectsMalformedOrIllegalVendorChargingRecords() {
        val good = AtomicFileMtpSessionStore.serialize(
            StoredMtpSession("b1", "", "0x2717:0x4e11", SessionBaseKind.VENDOR_CHARGING.wire, "adb", false)
        )

        assertNull(
            "6 行缺 ORIG_SYS_PERSIST 行必须拒绝",
            AtomicFileMtpSessionStore.parse(good.lines().filterNot { it.startsWith("ORIG_SYS_PERSIST=") }.joinToString("\n"))
        )
        assertNull(
            "6 行缺 ORIG_MTP_LINK 行必须拒绝",
            AtomicFileMtpSessionStore.parse(good.lines().filterNot { it.startsWith("ORIG_MTP_LINK=") }.joinToString("\n"))
        )
        assertNull(
            "vendor_charging 持久偏好 none 必须拒绝",
            AtomicFileMtpSessionStore.parse(good.replace("ORIG_SYS_PERSIST=adb", "ORIG_SYS_PERSIST=none"))
        )
        assertNull(
            "vendor_charging 原拓扑为假 MTP 链接必须拒绝",
            AtomicFileMtpSessionStore.parse(good.replace("ORIG_MTP_LINK=0", "ORIG_MTP_LINK=1"))
        )
        assertNull(
            "vendor_charging 使用 ff40 身份必须拒绝",
            AtomicFileMtpSessionStore.parse(good.replace("0x2717:0x4e11", "0x2717:0xff40"))
        )
        assertNull(
            "vendor_charging 使用 9015 共享 PID 必须拒绝",
            AtomicFileMtpSessionStore.parse(good.replace("0x2717:0x4e11", "0x05c6:0x9015"))
        )
        assertNull(
            "冒充 vendor_charging 的未知 baseKind 必须拒绝",
            AtomicFileMtpSessionStore.parse(good.replace("BASE_KIND=vendor_charging", "BASE_KIND=vendor_charge"))
        )
        assertNull(
            "vendor_charging 的 ORIG_MTP_LINK 非 0/1 必须拒绝",
            AtomicFileMtpSessionStore.parse(good.replace("ORIG_MTP_LINK=0", "ORIG_MTP_LINK=true"))
        )
    }

    @Test
    fun baseKindDerivedFlagsMatchB1Contract() {
        assertEquals("vendor_charging", SessionBaseKind.VENDOR_CHARGING.wire)
        assertEquals(4, SessionBaseKind.entries.size)
        assertEquals(SessionBaseKind.VENDOR_CHARGING, SessionBaseKind.fromWire("vendor_charging"))
        assertEquals(SessionBaseKind.MTP, SessionBaseKind.fromWire("mtp"))
        assertEquals(SessionBaseKind.NO_ADB, SessionBaseKind.fromWire("f000_charge"))
        assertEquals(SessionBaseKind.MTP_NO_ADB, SessionBaseKind.fromWire("f000_mtp"))

        val mtp = StoredMtpSession("b", "adb", "0x2717:0xff48")
        assertFalse("mtp 不是无 ADB 基线", mtp.usesNoAdbBaseline)
        assertFalse(mtp.isVendorCharging)
        assertEquals("MTP", mtp.expectedFunction)

        val charge = StoredMtpSession("b", "", "0x2717:0xff40", SessionBaseKind.NO_ADB.wire, "none", true)
        assertTrue("f000_charge 是无 ADB 基线", charge.usesNoAdbBaseline)
        assertFalse(charge.isVendorCharging)
        assertEquals("CHARGING", charge.expectedFunction)

        val noAdbMtp = StoredMtpSession("b", "", "0x2717:0xff40", SessionBaseKind.MTP_NO_ADB.wire, "none", true)
        assertTrue("f000_mtp 是无 ADB 基线", noAdbMtp.usesNoAdbBaseline)
        assertFalse(noAdbMtp.isVendorCharging)
        assertEquals("MTP", noAdbMtp.expectedFunction)

        val vendor = StoredMtpSession(
            "b", "", "0x2717:0x4e11", SessionBaseKind.VENDOR_CHARGING.wire, "adb", false
        )
        assertFalse("vendor_charging 不是 F000 纯存储会话", vendor.usesNoAdbBaseline)
        assertTrue("vendor_charging 必须被识别为厂商充电会话", vendor.isVendorCharging)
        assertEquals("vendor_charging 的功能目标是充电", "CHARGING", vendor.expectedFunction)
        assertEquals(
            "toSpec 必须原样保留新 baseKind",
            "vendor_charging",
            vendor.toSpec().baseKind
        )
    }

    // ---------- 测试内小工具 ----------

    private fun expectIllegalArgument(message: String, block: () -> Any?) {
        try {
            block()
        } catch (_: IllegalArgumentException) {
            return
        } catch (e: Throwable) {
            throw AssertionError("$message：实际抛出 ${e::class.java.simpleName} 而不是 IllegalArgumentException", e)
        }
        throw AssertionError("$message：未抛出 IllegalArgumentException")
    }
}
