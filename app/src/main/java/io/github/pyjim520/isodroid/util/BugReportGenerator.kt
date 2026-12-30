package io.github.pyjim520.isodroid.util

import android.content.Context
import android.os.Build
import io.github.pyjim520.isodroid.BuildConfig
import io.github.pyjim520.isodroid.manager.RootManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Builds the summary text and zip archive used for in-app bug reports. */
object BugReportGenerator {

    data class Report(val zipFile: File, val summary: String)

    suspend fun generate(
        context: Context,
        rootManager: RootManager,
        redactStorageDirs: Boolean = true
    ): Report = withContext(Dispatchers.IO) {
        IsoLog.i("bug report: generating (redactStorageDirs=$redactStorageDirs)")
        IsoLog.flushPersisted()

        val pi = context.packageManager.getPackageInfo(context.packageName, 0)
        val versionName = pi.versionName ?: "unknown"
        val versionCode = pi.longVersionCode
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())

        val snapshot = rootManager.collectBugReportSnapshot()
        val rawLogs = IsoLog.readStoredLogs()

        val cleanSnapshot = LogSanitizer.sanitize(snapshot, redactStorageDirs)
        val cleanLogs = LogSanitizer.sanitize(rawLogs, redactStorageDirs)

        val lastError = rawLogs.lineSequence()
            .filter { it.contains(" E: ") || it.contains("Error:") }
            .toList()
            .takeLast(5)
            .joinToString("\n") { LogSanitizer.sanitizeLine(it, redactStorageDirs) }
            .ifBlank { "(none in captured window)" }

        val summary = buildString {
            appendLine("ISOdroid version: $versionName ($versionCode), commit=${BuildConfig.GIT_SHA}")
            appendLine("Package: ${context.packageName}")
            appendLine("Device: ${Build.BRAND} ${Build.MODEL} (${Build.DEVICE})")
            appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("ROM build: ${Build.VERSION.INCREMENTAL}")
            appendLine("Fingerprint: ${Build.FINGERPRINT}")
            appendLine("Generated: ${Date()}")
            appendLine()
            appendLine("Recent error lines:")
            appendLine(lastError)
        }

        val outDir = File(context.cacheDir, "bug_reports").apply { mkdirs() }
        outDir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(3)?.forEach { it.delete() }

        val zipFile = File(outDir, "ISOdroid-bugreport-$versionName-$stamp.zip")
        ZipOutputStream(zipFile.outputStream().buffered()).use { zip ->
            zip.putNextEntry(ZipEntry("summary.txt"))
            zip.write(summary.toByteArray(Charsets.UTF_8))
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("app.log"))
            zip.write(cleanLogs.toByteArray(Charsets.UTF_8))
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("device_snapshot.txt"))
            zip.write(cleanSnapshot.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        IsoLog.i("bug report: saved ${zipFile.name} (${zipFile.length()} bytes)")
        Report(zipFile = zipFile, summary = summary)
    }
}
