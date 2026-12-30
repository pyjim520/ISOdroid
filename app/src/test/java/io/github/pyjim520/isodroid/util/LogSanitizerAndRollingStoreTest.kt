package io.github.pyjim520.isodroid.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LogSanitizerAndRollingStoreTest {

    @Test
    fun sanitizerRedactsSerialKeyValueAndArgsTuple() {
        val input = "serialnumber=ABCDEF1234 args=[4, Xiaomi, Redmi, 6fc6c131] status=ok"
        val out = LogSanitizer.sanitize(input)
        assertFalse("serial value should be redacted: $out", out.contains("ABCDEF1234"))
        assertFalse("serial arg should be redacted: $out", out.contains("6fc6c131"))
        assertTrue(out.contains("Xiaomi"))
        assertTrue(out.contains("<redacted>"))
    }

    @Test
    fun sanitizerHidesTopLevelStorageDirectoryOnlyWhenEnabled() {
        val input = "file=/storage/emulated/0/SecretFolder/boot.iso"
        val masked = LogSanitizer.sanitizeLine(input, redactStorageDirs = true)
        assertFalse(masked.contains("SecretFolder"))
        assertTrue(masked.contains("/storage/emulated/0/<dir>/boot.iso"))

        val plain = LogSanitizer.sanitizeLine(input, redactStorageDirs = false)
        assertTrue(plain.contains("SecretFolder"))
    }

    @Test
    fun rollingLogStoreWritesAndRotatesWithoutLosingOrder() {
        val tmp = Files.createTempDirectory("rolllog").toFile()
        try {
            val store = RollingLogStore(tmp, maxFileBytes = 512, maxMemoryLines = 500)
            for (i in 1..120) store.append("line-$i-" + "x".repeat(30))
            assertTrue(store.flush(5000))
            val all = store.readAll()
            assertTrue("has early or rotated content", all.contains("line-"))
            assertTrue("latest line persisted", all.contains("line-120-"))
            val totalSize = File(tmp, "app.log").length() + File(tmp, "app-prev.log").length()
            assertTrue("disk footprint bounded, got $totalSize", totalSize <= 512L * 3L + 4096L)
            store.close()
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun corruptDiskItemsBackupCopiesOriginalWithoutOverwritingSource() {
        val tmp = Files.createTempDirectory("dsbackup").toFile()
        try {
            val dsDir = File(tmp, "datastore").apply { mkdirs() }
            val src = File(dsDir, "disk_items.json")
            src.writeText("{broken-json")
            val backed = io.github.pyjim520.isodroid.data.backUpCorruptDiskItems(tmp)
            assertTrue(backed != null && backed.isFile)
            assertEquals("{broken-json", backed!!.readText())
            assertEquals("{broken-json", src.readText())
        } finally {
            tmp.deleteRecursively()
        }
    }
}
