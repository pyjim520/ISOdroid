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
        assertTrue(snap.hostConfigured)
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
        val path = "/storage/emulated/0/Images/name with trailing space.iso"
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
        assertFalse(snap.hostConfigured)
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
}
