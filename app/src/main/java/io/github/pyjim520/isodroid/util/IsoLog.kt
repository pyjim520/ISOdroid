package io.github.pyjim520.isodroid.util

import android.content.Context
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Single logging entry point for the whole app.
 *
 * Root operations shell out to scripts and throw away everything except the
 * trailing status line, so logs are the primary source for bug reports. Entries
 * go both to logcat (tag ISOdroid) and to a bounded on-device log file inside
 * the app-private directory so logs can be exported without a PC or ADB.
 *
 * Release builds emit unconditionally: kernel-specific failures only happen on
 * user devices. Volume is bounded by [RollingLogStore] (two 1 MB files plus a
 * 2000-line in-memory ring).
 */
object IsoLog {

    /** Logcat tag. Kept short so `adb logcat -s ISOdroid` is all a user needs. */
    const val TAG = "ISOdroid"

    /** Cap on lines emitted per [block] call, so a runaway script cannot flood logcat. */
    private const val MAX_BLOCK_LINES = 200

    @Volatile
    private var store: RollingLogStore? = null

    private val timestampFormat = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    }

    /** Initializes on-device log storage. Safe to call repeatedly. */
    fun init(context: Context) {
        if (store == null) {
            synchronized(this) {
                if (store == null) {
                    store = RollingLogStore(java.io.File(context.applicationContext.filesDir, "logs"))
                }
            }
        }
    }

    /** Appends a preformatted or raw line to the on-device store. */
    fun recordRaw(line: String) {
        store?.append(line)
    }

    /** Returns merged persistent logs (or recent in-memory lines before init completes). */
    fun readStoredLogs(): String = store?.readAll() ?: ""

    /** Waits briefly for pending log writes so an immediately exported report is complete. */
    fun flushPersisted() {
        store?.flush(3000)
    }

    private fun emit(level: String, message: String) {
        val ts = timestampFormat.get()?.format(Date()) ?: ""
        store?.append("$ts $level: $message")
    }

    fun d(message: String) {
        emit("D", message)
        Log.d(TAG, message)
    }

    fun i(message: String) {
        emit("I", message)
        Log.i(TAG, message)
    }

    fun w(message: String, error: Throwable? = null) {
        emit("W", if (error != null) "$message (${error.javaClass.simpleName}: ${error.message})" else message)
        Log.w(TAG, message, error)
    }

    fun e(message: String, error: Throwable? = null) {
        emit("E", if (error != null) "$message (${error.javaClass.simpleName}: ${error.message})" else message)
        Log.e(TAG, message, error)
    }

    /**
     * Logs a block of text (typically merged stdout+stderr from a root script)
     * one line per entry.
     *
     * A single multi-line message is awkward in logcat: it is hard to read,
     * hard to grep and only the first line is obvious in most viewers. Emitting
     * each line separately keeps the structure intact and stays greppable.
     */
    fun block(prefix: String, text: String) {
        val lines = text.lines()
        if (lines.size > MAX_BLOCK_LINES) {
            lines.take(MAX_BLOCK_LINES).forEach { line ->
                emit("D", "$prefix | $line")
                Log.d(TAG, "$prefix | $line")
            }
            emit("W", "$prefix | ... truncated, ${lines.size - MAX_BLOCK_LINES} more line(s)")
            Log.w(TAG, "$prefix | ... truncated, ${lines.size - MAX_BLOCK_LINES} more line(s)")
        } else {
            lines.forEach { line ->
                emit("D", "$prefix | $line")
                Log.d(TAG, "$prefix | $line")
            }
        }
    }
}
