package io.github.pyjim520.isodroid.util

import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 有界持久化日志存储：内存环形缓冲 + 双文件滚动。
 *
 * - 内存最多保留 [maxMemoryLines] 行，保证最近发生的日志立即可读（即使尚未落盘）。
 * - 磁盘写满 [maxFileBytes] 时滚动到 [prevFileName]（旧的 prev 文件被丢弃），
 *   磁盘总占用上限约为 2 倍单文件大小。
 * - 所有磁盘写操作投递到单线程队列执行，不阻塞调用方线程；队列积压时丢弃旧行。
 * - 纯 JVM 实现，可在 JVM 单元测试中直接驱动。
 */
class RollingLogStore(
    private val dir: File,
    private val maxFileBytes: Long = 1024L * 1024L,
    private val maxMemoryLines: Int = 2000,
    private val maxPendingWrites: Int = 2000
) {
    private val lock = Any()
    private val memory = ArrayDeque<String>(maxMemoryLines)
    private val pendingLines = ArrayDeque<String>()

    private var executor: ExecutorService? = null
    private var workerRunning = false

    val currentFile: File get() = File(dir, "app.log")
    val prevFile: File get() = File(dir, "app-prev.log")

    init {
        dir.mkdirs()
    }

    fun append(line: String) {
        val clean = line.replace('\n', ' ').replace('\r', ' ').take(MAX_LINE_LENGTH)
        synchronized(lock) {
            if (memory.size >= maxMemoryLines) memory.removeFirst()
            memory.addLast(clean)

            while (pendingLines.size >= maxPendingWrites) pendingLines.removeFirst()
            pendingLines.addLast(clean)

            if (!workerRunning && executor == null) {
                executor = Executors.newSingleThreadExecutor { r ->
                    Thread(r, "isodroid-log-writer").apply { isDaemon = true }
                }
            }
            if (!workerRunning) {
                workerRunning = true
                executor?.execute { drainLoop() }
            }
        }
    }

    private fun drainLoop() {
        while (true) {
            val batch: List<String> = synchronized(lock) {
                if (pendingLines.isEmpty()) {
                    workerRunning = false
                    return
                }
                val copy = pendingLines.toList()
                pendingLines.clear()
                copy
            }
            try {
                writeBatch(batch)
            } catch (_: Exception) {
                // 日志写入失败（如存储空间不足）不影响主业务流程。
            }
        }
    }

    private fun writeBatch(lines: List<String>) {
        synchronized(lock) {
            val cur = currentFile
            if (cur.length() > maxFileBytes) {
                prevFile.delete()
                cur.renameTo(prevFile)
            }
            cur.appendText(lines.joinToString(separator = "\n", postfix = "\n"))
        }
    }

    /** 阻塞直到已提交任务写盘完毕（超时后返回，保证 UI 导出不会无限挂起）。 */
    fun flush(timeoutMs: Long = 5000): Boolean {
        val latch = CountDownLatch(1)
        synchronized(lock) {
            val exec = executor ?: return true
            exec.execute { latch.countDown() }
        }
        return latch.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    /**
     * 返回合并后的全部已持久化日志（先 prev 后 current）。
     * 若磁盘文件不存在或为空，回退返回内存缓冲内容。
     */
    fun readAll(): String {
        flush()
        val sb = StringBuilder()
        synchronized(lock) {
            for (f in listOf(prevFile, currentFile)) {
                if (f.isFile) {
                    try {
                        val t = f.readText()
                        if (t.isNotEmpty()) {
                            sb.append(t)
                            if (!t.endsWith("\n")) sb.append('\n')
                        }
                    } catch (_: Exception) {
                    }
                }
            }
            if (sb.isEmpty() && memory.isNotEmpty()) {
                for (line in memory) sb.append(line).append('\n')
            }
        }
        return sb.toString()
    }

    fun close() {
        flush(2000)
        synchronized(lock) {
            executor?.shutdownNow()
            executor = null
        }
    }

    private companion object {
        const val MAX_LINE_LENGTH = 2000
    }
}
