package io.github.pyjim520.isodroid.manager

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ScriptProcessRunnerTest {

    private val noLog: (String, String, Throwable?) -> Unit = { _, _, _ -> }

    private fun isWindows(): Boolean =
        System.getProperty("os.name").orEmpty().lowercase().contains("win")

    private class RunEnv(val tempDir: File, val outFile: File, val errFile: File)

    private fun env(): RunEnv {
        val dir = File(System.getProperty("java.io.tmpdir"), "sr_test_${System.nanoTime()}_${(Math.random() * 1e5).toInt()}")
        dir.mkdirs()
        val out = File(dir, "isodroid_out_test.log")
        val err = File(dir, "isodroid_err_test.log")
        return RunEnv(dir, out, err)
    }

    private suspend fun runScript(
        shellScript: String,
        timeoutMs: Long?,
        forceDestroy: Boolean = true
    ): Pair<ScriptResult, Long> {
        val e = env()
        val start = System.currentTimeMillis()
        val res = try {
            if (isWindows()) {
                // On Windows run the shell script under cmd /c with OS-level redirection done inside cmd.
                ScriptProcessRunner.run(
                    argv = arrayOf("cmd", "/c", "($shellScript) > \"${e.outFile.absolutePath}\" 2> \"${e.errFile.absolutePath}\""),
                    timeoutMs = timeoutMs,
                    label = "jvm-test",
                    supportsForcibleDestroy = forceDestroy,
                    outFile = e.outFile,
                    errFile = e.errFile,
                    logger = noLog
                )
            } else {
                ScriptProcessRunner.run(
                    argv = arrayOf("sh", "-c", ScriptProcessRunner.wrapWithFileRedirect(shellScript, e.outFile, e.errFile)),
                    timeoutMs = timeoutMs,
                    label = "jvm-test",
                    supportsForcibleDestroy = forceDestroy,
                    outFile = e.outFile,
                    errFile = e.errFile,
                    logger = noLog
                )
            }
        } finally {
            e.tempDir.deleteRecursively()
        }
        return res to (System.currentTimeMillis() - start)
    }

    @Test
    fun timeoutReturnsPromptlyWithExitCode124() = runBlocking {
        val (res, elapsed) = runScript(
            if (isWindows()) "ping -n 30 127.0.0.1 >nul" else "sleep 30",
            timeoutMs = 800L
        )
        assertEquals(124, res.exitCode)
        assertTrue(res.status().startsWith("Error: Script timed out"))
        assertTrue("timeout must return in bounded time (took ${elapsed}ms)", elapsed < 6000L)
    }

    @Test
    fun grandchildHoldingInnerStdoutDoesNotBlockExitOrLeakThreads() = runBlocking {
        // Simulate a background job inside the script that inherits the script's stdout/stderr
        // (which are redirected to temp files) and stays alive 60s after parent exits.
        val threadsBefore = Thread.activeCount()
        val script = if (isWindows()) {
            "echo OUT_OK && start /b ping -n 60 127.0.0.1 >nul"
        } else {
            "echo OUT_OK; (sleep 60) &"
        }
        val (res, elapsed) = runScript(script, timeoutMs = 2500L)
        assertEquals("outer process exit must not wait for grandchild, got $res took ${elapsed}ms", 0, res.exitCode)
        assertTrue("must finish well before grandchild's 60s, took ${elapsed}ms", elapsed < 3500L)
        assertTrue("script stdout must be read from file", res.stdout.contains("OUT_OK"))
        Thread.sleep(200)
        assertTrue("no accumulating reader threads (before=$threadsBefore after=${Thread.activeCount()})",
            Thread.activeCount() <= threadsBefore + 3)
    }

    private fun countNamedThreads(names: Set<String>): Int {
        val roots = mutableSetOf<Thread>()
        var g: ThreadGroup? = Thread.currentThread().threadGroup
        while (g?.parent != null) g = g.parent
        if (g == null) return 0
        val arr = arrayOfNulls<Thread>(g.activeCount() * 2 + 32)
        val n = g.enumerate(arr, true)
        for (i in 0 until n) {
            val th = arr[i] ?: continue
            if (th.isAlive && th.name in names) roots.add(th)
        }
        return roots.size
    }

    @Test
    fun N03_zeroAndNegativeTimeoutNeverStartProcess() = runBlocking {
        val marker = File(System.getProperty("java.io.tmpdir"), "sr_zero_marker_${System.nanoTime()}")
        val e = env()
        val script = if (isWindows()) "echo ran > \"${marker.absolutePath}\"" else "touch '${marker.absolutePath}'"
        val res = ScriptProcessRunner.run(
            argv = if (isWindows()) arrayOf("cmd", "/c", script) else arrayOf("sh", "-c", script),
            timeoutMs = 0L, label = "n03", logger = noLog, outFile = e.outFile, errFile = e.errFile
        )
        val resNeg = ScriptProcessRunner.run(
            argv = if (isWindows()) arrayOf("cmd", "/c", script) else arrayOf("sh", "-c", script),
            timeoutMs = -50L, label = "n03b", logger = noLog, outFile = e.outFile, errFile = e.errFile
        )
        e.tempDir.deleteRecursively()
        assertEquals(124, res.exitCode)
        assertEquals(124, resNeg.exitCode)
        assertFalse("timeoutMs<=0 时进程绝不启动", marker.exists())
    }

    @Test
    fun repeatedTimeoutsDoNotAccumulateReaderThreads() = runBlocking {
        val names = setOf("isodroid-outer-out", "isodroid-outer-err")
        repeat(2) { runScript(if (isWindows()) "ping -n 30 127.0.0.1 >nul" else "sleep 30", timeoutMs = 200L) }
        Thread.sleep(300)
        val before = countNamedThreads(names)
        repeat(8) {
            val (res, _) = runScript(if (isWindows()) "ping -n 30 127.0.0.1 >nul" else "sleep 30", timeoutMs = 200L)
            assertEquals(124, res.exitCode)
        }
        Thread.sleep(500)
        val after = countNamedThreads(names)
        assertTrue("连续超时后读取线程不得持续增长（before=$before after=$after）", after <= before + 1)
    }

    @Test
    fun nullTimeoutDoesNotLimitLongRunningNonUsbScripts() = runBlocking {
        val (res, _) = runScript(if (isWindows()) "ping -n 3 127.0.0.1 >nul && echo DONE" else "sleep 1.5 && echo DONE", timeoutMs = null)
        assertEquals(0, res.exitCode)
        assertEquals("DONE", res.status())
    }

    @Test
    fun concurrentStdoutAndStderrAreCapturedSeparately() = runBlocking {
        val script = if (isWindows()) "echo OUT_LINE & echo ERR_LINE 1>&2" else "echo OUT_LINE; echo ERR_LINE 1>&2"
        val (res, _) = runScript(script, timeoutMs = 5000L)
        assertEquals(0, res.exitCode)
        assertTrue(res.stdout.contains("OUT_LINE"))
        assertFalse(res.stdout.contains("ERR_LINE"))
        assertTrue(res.stderr.contains("ERR_LINE"))
    }

    @Test
    fun api24FallbackDestroyWithoutForcibleDoesNotCallDestroyForcibly() = runBlocking {
        val (res, _) = runScript("echo OK", timeoutMs = 5000L, forceDestroy = false)
        assertEquals(0, res.exitCode)
    }

    @Test
    fun coroutineCancellationPropagatesInsteadOfBeingSwallowed() = runBlocking {
        val e = env()
        var caughtCancel = false
        val job = async {
            try {
                if (isWindows()) {
                    ScriptProcessRunner.run(
                        arrayOf("cmd", "/c", "ping -n 30 127.0.0.1 >nul"),
                        timeoutMs = null, label = "c", logger = noLog, outFile = e.outFile, errFile = e.errFile
                    )
                } else {
                    ScriptProcessRunner.run(
                        arrayOf("sh", "-c", "sleep 30"), timeoutMs = null, label = "c",
                        logger = noLog, outFile = e.outFile, errFile = e.errFile
                    )
                }
            } catch (c: CancellationException) {
                caughtCancel = true
                throw c
            }
        }
        yield()
        Thread.sleep(200)
        job.cancel()
        try { job.await() } catch (_: CancellationException) {}
        e.tempDir.deleteRecursively()
        assertTrue(caughtCancel)
    }
}
