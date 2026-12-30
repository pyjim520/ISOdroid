package io.github.pyjim520.isodroid.manager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T13：状态只来自 stdout，stderr 不得覆盖，退出码不能被忽略。
 *
 * 这些断言保护的是「诊断把状态挤掉」和「非零退出却报成功」两类真实故障。
 */
class ScriptResultTest {

    @Test
    fun statusComesFromStdoutLastNonBlankLine() {
        val r = ScriptResult(stdout = "noise\nSuccess\n", stderr = "", exitCode = 0)

        assertEquals("Success", r.status())
        assertTrue(r.isSuccess())
    }

    @Test
    fun stderrDiagnosticsDoNotOverrideStatus() {
        // 脚本正常成功，同时往 stderr 打了诊断。
        val r = ScriptResult(
            stdout = "Success\n",
            stderr = "[isodroid] probing udc\ndmesg noise\n",
            exitCode = 0
        )

        assertEquals("诊断不得覆盖状态", "Success", r.status())
        assertTrue(r.isSuccess())
        assertFalse(r.isFailure())
        assertEquals("[isodroid] probing udc\ndmesg noise", r.diagnostics())
    }

    @Test
    fun stderrOnlyOutputIsNotAStatus() {
        // stdout 为空：没有可依据的状态，不能算成功。
        val r = ScriptResult(stdout = "", stderr = "something went wrong\n", exitCode = 0)

        assertEquals("", r.status())
        assertFalse(r.isSuccess())
    }

    @Test
    fun nonZeroExitWithSuccessTextIsNotSuccess() {
        // 关键：脚本中途失败退出，但之前打印过 Success。
        val r = ScriptResult(stdout = "Success\n", stderr = "", exitCode = 1)

        assertEquals("非零退出时不能采信 Success", "", r.status())
        assertFalse(r.isSuccess())
        assertTrue(r.isFailure())
    }

    @Test
    fun nonZeroExitWithErrorLineKeepsTheError() {
        // 这是 create_disk_image.sh 的常见形态：exit 1 + stdout 的错误行。
        val r = ScriptResult(
            stdout = "Error: Failed to create image with truncate\n",
            stderr = "",
            exitCode = 1
        )

        assertEquals("Error: Failed to create image with truncate", r.status())
        assertTrue(r.isFailure())
        assertFalse(r.isSuccess())
    }

    @Test
    fun waitingHostIsPreservedAsSuccessStatus() {
        val r = ScriptResult(stdout = "Success:waiting-host\n", stderr = "", exitCode = 0)

        assertEquals("Success:waiting-host", r.status())
        assertTrue(r.isSuccess())
    }

    @Test
    fun nonStatusProtocolValuesArePreserved() {
        // 路径校验、充电状态、格式探测各有自己的协议值，不能被当成状态被吞掉。
        val cases = mapOf(
            "VALID_FILE" to "VALID_FILE",
            "unsupported" to "unsupported",
            "true" to "true",
            "Success: exfat=1 vfat32=1" to "Success: exfat=1 vfat32=1"
        )
        cases.forEach { (stdout, expected) ->
            val r = ScriptResult(stdout = "$stdout\n", stderr = "", exitCode = 0)
            assertEquals(expected, r.status())
        }
    }

    @Test
    fun emptyOutputHasNoStatus() {
        val r = ScriptResult(stdout = "", stderr = "", exitCode = 0)

        assertEquals("", r.status())
        assertFalse(r.isSuccess())
    }

    @Test
    fun blankLinesAroundStatusAreIgnored() {
        val r = ScriptResult(stdout = "\n\nSuccess\n\n", stderr = "", exitCode = 0)

        assertEquals("Success", r.status())
    }

    @Test
    fun exitZeroWithErrorLineIsFailure() {
        val r = ScriptResult(stdout = "Error: Host locked this LUN\n", stderr = "", exitCode = 0)

        assertTrue(r.isFailure())
        assertFalse(r.isSuccess())
    }

    @Test
    fun diagnosticsAreEmptyWhenStderrIsBlank() {
        val r = ScriptResult(stdout = "Success\n", stderr = "  \n", exitCode = 0)

        assertEquals("", r.diagnostics())
    }

    @Test
    fun stdoutIsNotTrimmedSoSnapshotProtocolSurvives() {
        // 快照是定长多行协议，空行有意义；status() 之外必须能拿到完整原文。
        val raw = "STATE\n1\n1\n\n1\nLUN\n0\n/a.iso\n1\n1\nSuccess\n"
        val r = ScriptResult(stdout = raw, stderr = "", exitCode = 0)

        assertEquals(raw, r.stdout)
        assertEquals("Success", r.status())
    }
}
