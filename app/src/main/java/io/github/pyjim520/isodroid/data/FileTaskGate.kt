package io.github.pyjim520.isodroid.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 文件任务与自动扫描共用串行区；等待扫描时不能占着 USB 锁。 */
internal class FileTaskGate(private val fileOpsMutex: Mutex) {
    private val _busy = MutableStateFlow(false)
    val busy = _busy.asStateFlow()

    suspend fun run(block: suspend () -> Unit): Boolean {
        // 重复请求直接拒绝，不能让后一个短任务提前清除前一个长任务的忙碌状态。
        if (!_busy.compareAndSet(false, true)) return false
        try {
            // 排空已经开始的扫描，再进入可能获取 USB 锁的目录授权流程。
            // busy 期间 scan 不再进入，因此不会把选择器返回时的扫描误判为文件任务。
            fileOpsMutex.withLock { }
            block()
            return true
        } finally {
            _busy.value = false
        }
    }

    suspend fun scan(block: suspend () -> Unit) {
        if (_busy.value) return
        fileOpsMutex.withLock {
            if (!_busy.value) block()
        }
    }

    /**
     * 需要独占的扫描：置忙并在文件锁内执行。
     *
     * 与 [scan] 的区别是它会占住文件任务所有权 —— 用于「重试」这类必须与入口
     * 互斥、不能被打断的扫描：期间入口点击会被拒绝（`busy` 为 true），不会改写
     * 待执行动作，结果也就不会被算到别的动作头上。
     *
     * 锁的获取放在内部而不是让调用方自己包一层：调用方（如
     * `scanLibraryLocked`）依赖「块内已持有 [fileOpsMutex]」这一约定。
     *
     * @return false 表示已有文件任务在运行，本次没有执行
     */
    suspend fun runScan(block: suspend () -> Unit): Boolean {
        if (!_busy.compareAndSet(false, true)) return false
        try {
            fileOpsMutex.withLock { block() }
            return true
        } finally {
            _busy.value = false
        }
    }
}
