package io.github.pyjim520.isodroid.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T12：快照协议的解析边界。
 *
 * 这些测试固定字段数、空 backing、路径内空格/引号/反斜杠/中文、截断和无效响应，
 * 确保「读取失败」与「没有介质」不会被混为一谈。
 */
class GadgetStateParserTest {

    private fun snapshot(vararg lunBlocks: String, udcBound: String = "1", link: String = "1", state: String = "configured"): String {
        val count = lunBlocks.size
        return buildString {
            appendLine("STATE")
            appendLine(udcBound)
            appendLine(link)
            appendLine(state)
            appendLine(count)
            lunBlocks.forEach { append(it) }
            appendLine("Success")
        }
    }

    private fun lun(id: String, backing: String, ro: String = "0", cdrom: String = "0"): String =
        "LUN\n$id\n$backing\n$ro\n$cdrom\n"

    @Test
    fun parsesSingleLunWithMedia() {
        val result = GadgetStateParser.parse(
            snapshot(lun("0", "/storage/emulated/0/Images/windows.iso", ro = "1", cdrom = "1"))
        )

        val snap = result.getOrThrow()
        assertTrue(snap.udcBound)
        assertTrue(snap.managedLinkPresent)
        assertEquals("configured", snap.udcState)
        assertTrue(snap.isSharing)
        assertEquals(1, snap.luns.size)
        assertEquals("0", snap.luns[0].lunId)
        assertEquals("/storage/emulated/0/Images/windows.iso", snap.luns[0].backingPath)
        assertTrue(snap.luns[0].readOnly)
        assertTrue(snap.luns[0].cdrom)
        assertTrue(snap.luns[0].hasMedia)
    }

    @Test
    fun emptyBackingMeansNoMediaNotReadFailure() {
        val snap = GadgetStateParser.parse(snapshot(lun("0", ""))).getOrThrow()

        assertEquals(1, snap.luns.size)
        assertEquals("", snap.luns[0].backingPath)
        assertFalse(snap.luns[0].hasMedia)
    }

    @Test
    fun preservesPathsWithSpacesQuotesBackslashAndChinese() {
        val paths = listOf(
            "/storage/emulated/0/Images/My Disk.iso",
            "/storage/emulated/0/Images/it's here.img",
            "/storage/emulated/0/Images/say \"hi\".iso",
            "/storage/emulated/0/Images/back\\slash.iso",
            "/storage/emulated/0/镜像/Windows 安装盘.iso"
        )
        paths.forEach { path ->
            val snap = GadgetStateParser.parse(snapshot(lun("0", path))).getOrThrow()
            assertEquals(path, snap.luns[0].backingPath)
        }
    }

    @Test
    fun keepsTrailingSpacesInPathBecauseTrimWouldCorruptIt() {
        val path = "/storage/emulated/0/Images/name with trailing space "
        val snap = GadgetStateParser.parse(snapshot(lun("0", path))).getOrThrow()

        assertEquals(path, snap.luns[0].backingPath)
    }

    @Test
    fun parsesMultipleLunsInOrder() {
        val snap = GadgetStateParser.parse(
            snapshot(
                lun("0", "/a/one.iso", ro = "1", cdrom = "1"),
                lun("1", "/a/two.img", ro = "0", cdrom = "0"),
                lun("2", "")
            )
        ).getOrThrow()

        assertEquals(listOf("0", "1", "2"), snap.luns.map { it.lunId })
        // 前两项有介质，第三项空 backing 表示无介质。
        assertEquals(listOf(true, true, false), snap.luns.map { it.hasMedia })
        assertEquals(
            listOf("/a/one.iso", "/a/two.img", ""),
            snap.luns.map { it.backingPath }
        )
    }

    @Test
    fun unbindBoundIsNotSharingEvenWhenUdcIsBound() {
        // Android 自己绑定 MTP/ADB 时 UDC 非空，但没有本应用的链接。
        val snap = GadgetStateParser.parse(
            snapshot(udcBound = "1", link = "0")
        ).getOrThrow()

        assertTrue(snap.udcBound)
        assertFalse(snap.luns.any { it.hasMedia })
        assertFalse("无受管链接不能算正在共享", snap.isSharing)
    }

    @Test
    fun emptyUdcStateIsReportedNotConfigured() {
        val snap = GadgetStateParser.parse(
            snapshot(state = "")
        ).getOrThrow()

        assertEquals("", snap.udcState)
    }

    @Test
    fun rejectsMissingHeader() {
        val result = GadgetStateParser.parse("1\n1\nconfigured\n0\nSuccess\n")

        assertTrue(result.isFailure)
        assertEquals("Error: Snapshot header missing", result.exceptionOrNull()?.message)
    }

    @Test
    fun rejectsTruncatedLunBlock() {
        val raw = "STATE\n1\n1\nconfigured\n1\nLUN\n0\n/a/x.iso\n"
        val result = GadgetStateParser.parse(raw)

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message!!.startsWith("Error: LUN block truncated"))
    }

    @Test
    fun rejectsInvalidFlag() {
        val result = GadgetStateParser.parse(snapshot(lun("0", "/a/x.iso", ro = "yes")))

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message!!.startsWith("Error: Invalid ro="))
    }

    @Test
    fun rejectsInvalidUdcBound() {
        val result = GadgetStateParser.parse(snapshot(udcBound = "true"))

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message!!.startsWith("Error: Invalid udcBound="))
    }

    @Test
    fun rejectsLunCountMismatch() {
        // 声明 2 个 LUN，实际只给 1 个。
        val raw = "STATE\n1\n1\nconfigured\n2\nLUN\n0\n/a/x.iso\n1\n1\nSuccess\n"
        val result = GadgetStateParser.parse(raw)

        assertTrue(result.isFailure)
    }

    @Test
    fun rejectsMissingTrailer() {
        val raw = "STATE\n1\n1\nconfigured\n0\n"
        val result = GadgetStateParser.parse(raw)

        assertTrue(result.isFailure)
        assertEquals("Error: Snapshot trailer missing", result.exceptionOrNull()?.message)
    }

    @Test
    fun surfacesScriptErrorAsFailureReason() {
        val raw = "STATE\n1\n1\nconfigured\n0\nError: Ambiguous mass_storage link\n"
        val result = GadgetStateParser.parse(raw)

        assertTrue(result.isFailure)
        assertEquals("Error: Ambiguous mass_storage link", result.exceptionOrNull()?.message)
    }

    @Test
    fun ignoresDiagnosticsPrintedBeforeHeader() {
        val raw = "[isodroid] probing\n" + snapshot(lun("0", "/a/x.iso"))
        val snap = GadgetStateParser.parse(raw).getOrThrow()

        assertEquals(1, snap.luns.size)
        assertEquals("/a/x.iso", snap.luns[0].backingPath)
    }

    @Test
    fun toleratesCrlfLineEndingsFromSomeShells() {
        val raw = "STATE\r\n1\r\n1\r\nconfigured\r\n1\r\nLUN\r\n0\r\n/a/x.iso\r\n1\r\n1\r\nSuccess\r\n"
        val snap = GadgetStateParser.parse(raw).getOrThrow()

        assertEquals("configured", snap.udcState)
        assertEquals("/a/x.iso", snap.luns[0].backingPath)
        assertTrue(snap.luns[0].readOnly)
    }

    @Test
    fun parsesSixLineHalMetadataBlock() {
        val raw = buildString {
            appendLine("STATE")
            appendLine("1")
            appendLine("1")
            appendLine("configured")
            appendLine("1")
            append(lun("0", "/storage/emulated/0/a.iso", ro = "1", cdrom = "1"))
            appendLine("mass_storage")
            appendLine("")
            appendLine("1")
            appendLine("1")
            appendLine("0")
            appendLine("0x05c6:0x9015")
            appendLine("Success")
        }
        val snap = GadgetStateParser.parse(raw).getOrThrow()
        assertEquals("mass_storage", snap.vendorUsbConfig)
        assertEquals("", snap.persistVendorUsbConfig)
        assertTrue(snap.halManaged)
        assertTrue(snap.adbLinkPresent)
        assertFalse(snap.transferLinkPresent)
        assertEquals("0x05c6:0x9015", snap.vidPid)
        assertEquals("9015", snap.idProduct)
        assertEquals("mass_storage", snap.effectiveVendorConfig)
    }

    @Test
    fun parsesEmptyBaseVendorConfigAndFallsBackToPersistVendor() {
        val raw = "STATE\n1\n0\nconfigured\n0\n\npersist_diag\n1\n1\n0\n0x2717:0xff48\nSuccess\n"
        val snap = GadgetStateParser.parse(raw).getOrThrow()
        assertEquals("", snap.vendorUsbConfig)
        assertEquals("persist_diag", snap.persistVendorUsbConfig)
        assertEquals("persist_diag", snap.effectiveVendorConfig)
        assertEquals("ff48", snap.idProduct)
    }

    @Test
    fun additionalFunctionPreventsAdbOnlyAcceptance() {
        val raw = "STATE\n1\n0\nconfigured\n0\n\n\n1\n1\n0\n0x18d1:0x4e11\n1\nSuccess\n"
        val s = GadgetStateParser.parse(raw).getOrThrow()
        assertTrue(s.systemModeActive)
        assertFalse(s.halBaseTopologyOk)
        assertTrue(GadgetStateParser.parse(raw.replace("1\nSuccess", "x\nSuccess")).isFailure)
    }

    @Test
    fun rejectsInvalidMetadataFlags() {
        val raw = "STATE\n1\n1\nconfigured\n0\n\n\nyes\n1\n0\n0x1:0x2\nSuccess\n"
        val result = GadgetStateParser.parse(raw)
        assertTrue(result.isFailure)
    }

    private fun rawWithExt(
        extLines: List<String>,
        vendor: String = "",
        adbLink: String = "1",
        transferLink: String = "1",
        vidPid: String = "0x2717:0xff48",
        other: String = "0"
    ): String = buildString {
        appendLine("STATE")
        appendLine("1")
        appendLine("0")
        appendLine("configured")
        appendLine("0")
        appendLine(vendor)
        appendLine("")
        appendLine("1")
        appendLine(adbLink)
        appendLine(transferLink)
        appendLine(vidPid)
        appendLine(other)
        appendLine("Success")
        appendLine("EXT")
        extLines.forEach { appendLine(it) }
        appendLine("EndEXT")
        appendLine("Success")
    }

    @Test
    fun parsesExtBlockWithConfirmedZeroUnlockedMode() {
        val ext = listOf("1", "0", "adb", "1", "MTP", "1", "NONE", "false", "1")
        val s = GadgetStateParser.parse(rawWithExt(ext)).getOrThrow()
        assertEquals(1, s.mtpLinkCount)
        assertFalse(s.ptpLinkPresent)
        assertEquals("adb", s.persistSysUsbConfig)
        assertEquals(UnlockedUsbMode.NONE, s.unlockedMode)
        assertEquals("MTP", s.fwCurrentFunctions)
        assertEquals(true, s.fwCurrentApplied)
        assertEquals(false, s.fwScreenLocked)
        assertEquals(true, s.fwAdbEnabled)
        assertTrue(s.isHalTemporaryMtpBaseline)
        assertTrue(s.halMtpBaselineRestored("0x2717:0xff48"))
        assertFalse("纯 ADB 链接不等于 MTP 恢复", s.halMtpBaselineRestored("0x2717:0x4e11"))
    }

    @Test
    fun mtpBaselineRejectsNonZeroOrUnknownUnlockedMode() {
        val nonZero = listOf("1", "0", "adb", "1", "MTP", "1", "NON_ZERO", "false", "1")
        val s1 = GadgetStateParser.parse(rawWithExt(nonZero)).getOrThrow()
        assertEquals(UnlockedUsbMode.NON_ZERO, s1.unlockedMode)
        assertFalse(s1.isHalTemporaryMtpBaseline)

        val unknown = listOf("1", "0", "adb", "0", "", "", "UNKNOWN", "", "")
        val s2 = GadgetStateParser.parse(rawWithExt(unknown)).getOrThrow()
        assertEquals(UnlockedUsbMode.UNKNOWN, s2.unlockedMode)
        assertFalse(s2.isHalTemporaryMtpBaseline)
        // dumpsys 失败不影响普通 HAL 快照解析与充电判据
        assertTrue(s2.halManaged)
    }

    @Test
    fun everyTruncatedExtKeepsTheBaseSnapshotButCannotAuthorizeMtp() {
        val raw = rawWithExt(listOf("1", "0", "adb", "1", "MTP", "1", "NONE", "false", "1"))
        val prefix = raw.substringBefore("EXT\n") + "EXT\n"
        val tail = raw.removePrefix(prefix).trimEnd()
        for (n in tail.indices) {
            val s = GadgetStateParser.parse(prefix + tail.take(n)).getOrThrow()
            assertTrue(s.halManaged)
            assertFalse(s.isHalTemporaryMtpBaseline)
            assertFalse(s.halMtpBaselineRestored("0x2717:0xff48"))
        }
    }

    @Test
    fun corruptedOrMissingExtNeverFailsSnapshot() {
        // EXT 12 行结构齐全但内部布尔值非法 -> 扩展降级 UNKNOWN，主快照仍成功
        val corruptFields = "STATE\n1\n0\nconfigured\n0\n\n\n1\n1\n1\n0x2717:0xff48\n0\nSuccess\nEXT\n1\n0\nadb\nyes\nMTP\n1\nNONE\nfalse\n1\nEndEXT\nSuccess\n"
        val s1 = GadgetStateParser.parse(corruptFields).getOrThrow()
        assertEquals(UnlockedUsbMode.UNKNOWN, s1.unlockedMode)
        assertFalse(s1.isHalTemporaryMtpBaseline)

        // 整个 EXT 块缺失（旧版本快照）-> 正常读取原 7 行尾部
        val legacyTail = "STATE\n1\n0\nconfigured\n0\n\n\n1\n1\n1\n0x2717:0xff48\n0\nSuccess\n"
        assertTrue(GadgetStateParser.parse(legacyTail).isSuccess)

        // Legacy / 旧快照（无 EXT）正常解析，充电拓扑判据不变
        val noExt = "STATE\n1\n0\nconfigured\n0\n\n\n1\n1\n0\n0x18d1:0x4e11\n0\nSuccess\n"
        val s2 = GadgetStateParser.parse(noExt).getOrThrow()
        assertTrue(s2.halBaseTopologyOk)
        assertFalse(s2.isHalTemporaryMtpBaseline)
    }

    @Test
    fun halMtpBaselineRestoredChecksTopologyPidAndFrameworkApplied() {
        val ext = listOf("1", "0", "adb", "1", "MTP", "1", "NONE", "false", "1")
        val base = GadgetStateParser.parse(rawWithExt(ext)).getOrThrow()
        assertTrue(base.halMtpBaselineRestored("0x2717:0xff48"))

        val wrongPid = GadgetStateParser.parse(rawWithExt(ext, vidPid = "0x2717:0xff40")).getOrThrow()
        assertFalse(wrongPid.halMtpBaselineRestored("0x2717:0xff48"))

        val pureAdb = GadgetStateParser.parse(rawWithExt(ext, transferLink = "0", vidPid = "0x18d1:0x4e11")).getOrThrow()
        assertFalse("纯 ADB（PID 4e11）绝不能被当作 MTP 已恢复", pureAdb.halMtpBaselineRestored("0x2717:0xff48"))

        val notAppliedExt = listOf("1", "0", "adb", "1", "MTP", "0", "NONE", "false", "1")
        val notApplied = GadgetStateParser.parse(rawWithExt(notAppliedExt)).getOrThrow()
        assertFalse(notApplied.halMtpBaselineRestored("0x2717:0xff48"))
    }
}
