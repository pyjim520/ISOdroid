package io.github.pyjim520.isodroid.manager

import io.github.pyjim520.isodroid.util.IsoLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Runs a command with a hard wall-clock timeout and without leaking pipe-reader threads
 * when grandchildren outlive the parent shell.
 *
 * Contract: [argv] is expected to redirect the inner script's stdout/stderr into the two
 * [streamFiles] itself (e.g. `su -c "<script> > out 2> err"`). Only the outer shell's own
 * pipe handles belong to [Process]; its children/grandchildren write to [streamFiles].
 * Therefore outer streams reach EOF as soon as the outer process exits, and draining them
 * on two short-lived daemon threads never blocks on grandchildren. After exit (or timeout)
 * we read the result from [streamFiles], which never blocks even if a grandchild still has
 * the file open.
 */
internal object ScriptProcessRunner {

    private fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\"'\"'") + "'"

    /** Helper to wrap a shell command string with file redirection using only API-1 POSIX syntax. */
    fun wrapWithFileRedirect(shellCmd: String, outFile: File, errFile: File): String =
        "($shellCmd) > ${shellQuote(outFile.absolutePath)} 2> ${shellQuote(errFile.absolutePath)}"

    suspend fun run(
        argv: Array<String>,
        timeoutMs: Long? = null,
        label: String = argv.lastOrNull().orEmpty(),
        supportsForcibleDestroy: Boolean = false,
        outFile: File,
        errFile: File,
        logger: (level: String, message: String, error: Throwable?) -> Unit = { level, message, error ->
            when (level) {
                "d" -> IsoLog.d(message)
                "e" -> IsoLog.e(message, error)
            }
        }
    ): ScriptResult {
        val startedNs = System.nanoTime()
        var process: Process? = null
        val outText = AtomicReference("")
        val errText = AtomicReference("")
        try {
            // timeoutMs contract: null = unlimited; <= 0 = budget already exhausted, never start a process.
            if (timeoutMs != null && timeoutMs <= 0L) {
                logger("e", "script $label: budget exhausted before start (${timeoutMs}ms)", null)
                return ScriptResult(
                    stdout = "Error: Script timed out after ${timeoutMs}ms",
                    stderr = "timeout",
                    exitCode = 124
                )
            }
            val pb = ProcessBuilder(*argv)
            val proc = pb.start()
            process = proc

            // Drain ONLY outer process pipes on dedicated daemon threads. Because inner
            // script output was redirected to files in argv, grandchildren do NOT inherit
            // these pipes, so EOF follows the outer process termination.
            Thread({
                runCatching { proc.inputStream.bufferedReader().use { outText.set(it.readText()) } }
            }, "isodroid-outer-out").apply { isDaemon = true; start() }
            Thread({
                runCatching { proc.errorStream.bufferedReader().use { errText.set(it.readText()) } }
            }, "isodroid-outer-err").apply { isDaemon = true; start() }

            suspend fun awaitExit(): Int? {
                val deadlineNs = if (timeoutMs != null && timeoutMs > 0) {
                    startedNs + timeoutMs * 1_000_000L
                } else {
                    Long.MAX_VALUE
                }
                while (true) {
                    try {
                        return proc.exitValue() // API 1
                    } catch (_: IllegalThreadStateException) {
                        // still running
                    }
                    if (System.nanoTime() >= deadlineNs) return null
                    val remNs = deadlineNs - System.nanoTime()
                    val sleepMs = minOf(25L, maxOf(1L, remNs / 1_000_000L))
                    delay(sleepMs)
                }
            }

            val rc = awaitExit()

            if (rc == null) {
                destroyProcessBestEffort(proc, supportsForcibleDestroy)
                logger("e", "script $label: timed out after ${timeoutMs}ms", null)
                return ScriptResult(
                    stdout = "Error: Script timed out after ${timeoutMs}ms",
                    stderr = "timeout",
                    exitCode = 124
                )
            }

            val finalOut = runCatching { outFile.readText(Charsets.UTF_8) }.getOrDefault(outText.get())
            val finalErr = runCatching { errFile.readText(Charsets.UTF_8) }.getOrDefault(errText.get())
            val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
            logger("d", "script $label: end exit=$rc tookMs=$elapsedMs", null)
            return ScriptResult(stdout = finalOut, stderr = finalErr, exitCode = rc)
        } catch (cancelled: CancellationException) {
            process?.let { destroyProcessBestEffort(it, supportsForcibleDestroy) }
            throw cancelled
        } catch (e: Exception) {
            process?.let { destroyProcessBestEffort(it, supportsForcibleDestroy) }
            logger("e", "script $label: threw after ${(System.nanoTime() - startedNs) / 1_000_000L}ms", e)
            return ScriptResult(
                stdout = "Error: Could not execute script - ${e.message}",
                stderr = "",
                exitCode = -1
            )
        } finally {
            deleteOrSchedule(outFile)
            deleteOrSchedule(errFile)
        }
    }

    private val cleanupExecutor by lazy {
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "isodroid-log-cleanup").apply { isDaemon = true }
        }
    }

    private fun deleteOrSchedule(f: File) {
        if (runCatching { f.delete() }.getOrDefault(false) || !f.exists()) return
        scheduleRetry(f, attempt = 1)
    }

    private fun scheduleRetry(f: File, attempt: Int) {
        if (attempt > 10 || !f.exists()) return
        runCatching {
            cleanupExecutor.schedule({
                val gone = runCatching { f.delete() }.getOrDefault(false) || !f.exists()
                if (!gone) scheduleRetry(f, attempt + 1)
            }, 3L, TimeUnit.SECONDS)
        }
    }

    private fun destroyProcessBestEffort(proc: Process, supportsForcibleDestroy: Boolean) {
        runCatching { proc.outputStream.close() }
        val osName = System.getProperty("os.name").orEmpty().lowercase()
        if (osName.contains("win")) {
            // Kill the whole tree BEFORE destroying the root process (otherwise taskkill cannot find the tree).
            runCatching {
                val handle = Process::class.java.getMethod("toHandle").invoke(proc)
                val pid = Class.forName("java.lang.ProcessHandle").getMethod("pid").invoke(handle) as Long
                val p = Runtime.getRuntime().exec(arrayOf("taskkill", "/F", "/T", "/PID", pid.toString()))
                // Drain taskkill's own output until it exits naturally (no API-26 waitFor overload).
                runCatching { p.inputStream.readBytes() }
                runCatching { p.errorStream.readBytes() }
                p.waitFor()
            }
        }
        runCatching { proc.destroy() }
        if (supportsForcibleDestroy) {
            runCatching {
                // Guard SDK_INT >= 26 inside try/catch so older Android never executes it:
                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    @Suppress("NewApi")
                    proc.destroyForcibly()
                }
            }
        }
    }
}
