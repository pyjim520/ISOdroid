package io.github.pyjim520.isodroid.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T24：目录树解析与路径构造。
 *
 * 这些断言保护的是「把错误的位置当成库目录」和「路径穿越进入 root 命令」两类故障。
 */
class LibraryTreeTest {

    private val base = "content://com.android.externalstorage.documents/tree/"

    @Test
    fun parsesPrimaryVolumeWithSubdirectory() {
        val r = LibraryTree.parse(base + "primary%3ADownload%2FPE")

        assertTrue(r.isSuccess)
        val loc = r.getOrThrow()
        assertEquals("primary", loc.volumeId)
        assertEquals("Download/PE", loc.relativePath)
        assertEquals("/storage/emulated/0/Download/PE", loc.localPath)
    }

    @Test
    fun parsesVolumeRootWhenRelativePathIsEmpty() {
        val r = LibraryTree.parse(base + "primary%3A")

        assertTrue(r.isSuccess)
        assertEquals("/storage/emulated/0", r.getOrThrow().localPath)
    }

    @Test
    fun splitsOnlyAtTheFirstColonSoColonsInDirectoryNamesSurvive() {
        // 目录名本身含冒号：从后面切会把路径截断到错误的位置。
        val r = LibraryTree.parse(base + "primary%3Aa%3Ab%2Fc%3Ad")

        assertTrue(r.isSuccess)
        val loc = r.getOrThrow()
        assertEquals("primary", loc.volumeId)
        assertEquals("a:b/c:d", loc.relativePath)
        assertEquals("/storage/emulated/0/a:b/c:d", loc.localPath)
    }

    @Test
    fun mapsSecondaryVolumeToItsOwnMountPoint() {
        val r = LibraryTree.parse(base + "1234-5678%3AImages")

        assertTrue(r.isSuccess)
        val loc = r.getOrThrow()
        assertEquals("1234-5678", loc.volumeId)
        assertEquals("/storage/1234-5678/Images", loc.localPath)
    }

    @Test
    fun rejectsForeignProviderInsteadOfGuessingAPath() {
        // provider 不可映射时必须失败，让调用方保留原库。
        val r = LibraryTree.parse("content://com.google.android.apps.docs.storage/tree/abc")

        assertTrue(r.isFailure)
    }

    @Test
    fun rejectsMalformedDocumentId() {
        assertTrue(LibraryTree.parse(base + "primary").isFailure)
        assertTrue(LibraryTree.parse(base + "%3ADownload").isFailure)
    }

    @Test
    fun rejectsPathTraversalInRelativePath() {
        assertTrue(LibraryTree.parse(base + "primary%3A..%2F..%2Fdata").isFailure)
        assertTrue(LibraryTree.parse(base + "primary%3ADownload%2F..%2F..%2Fsystem").isFailure)
    }

    @Test
    fun rejectsControlCharacters() {
        assertTrue(LibraryTree.parse(base + "primary%3ADown%0Aload").isFailure)
        assertTrue(LibraryTree.parse(base + "primary%3ADown%09load").isFailure)
    }

    @Test
    fun rejectsEmptyUri() {
        assertTrue(LibraryTree.parse(null).isFailure)
        assertTrue(LibraryTree.parse("").isFailure)
        assertTrue(LibraryTree.parse("   ").isFailure)
    }

    @Test
    fun resolveFileJoinsSingleSegmentName() {
        val loc = LibraryTree.parse(base + "primary%3ADownload").getOrThrow()

        val r = LibraryTree.resolveFile(loc, "WinPE 2026.iso")

        assertTrue(r.isSuccess)
        assertEquals("/storage/emulated/0/Download/WinPE 2026.iso", r.getOrThrow())
    }

    @Test
    fun resolveFileRejectsSeparatorsAndTraversal() {
        val loc = LibraryTree.parse(base + "primary%3ADownload").getOrThrow()

        assertTrue(LibraryTree.resolveFile(loc, "../evil.iso").isFailure)
        assertTrue(LibraryTree.resolveFile(loc, "sub/evil.iso").isFailure)
        assertTrue(LibraryTree.resolveFile(loc, "sub\\evil.iso").isFailure)
        assertTrue(LibraryTree.resolveFile(loc, "").isFailure)
        assertTrue(LibraryTree.resolveFile(loc, ".").isFailure)
        assertTrue(LibraryTree.resolveFile(loc, "..").isFailure)
    }

    @Test
    fun resolveFileRejectsControlCharacters() {
        val loc = LibraryTree.parse(base + "primary%3ADownload").getOrThrow()

        assertTrue(LibraryTree.resolveFile(loc, "a\nb.iso").isFailure)
        assertTrue(LibraryTree.resolveFile(loc, "a\tb.iso").isFailure)
        assertTrue(LibraryTree.resolveFile(loc, "a\u0000b.iso").isFailure)
    }

    @Test
    fun acceptsImageSuffixCaseInsensitively() {
        assertTrue(LibraryTree.isImageFileName("a.iso"))
        assertTrue(LibraryTree.isImageFileName("a.ISO"))
        assertTrue(LibraryTree.isImageFileName("a.Iso"))
        assertTrue(LibraryTree.isImageFileName("a.img"))
        assertTrue(LibraryTree.isImageFileName("a.IMG"))
        assertTrue(LibraryTree.isImageFileName("WinPE 2026.iso"))
    }

    @Test
    fun rejectsNonImageAndTemporaryFiles() {
        assertFalse(LibraryTree.isImageFileName("a.txt"))
        assertFalse(LibraryTree.isImageFileName("a.iso.part"))
        assertFalse(LibraryTree.isImageFileName(".isodroid-abc.part"))
        assertFalse(LibraryTree.isImageFileName("noextension"))
        assertFalse(LibraryTree.isImageFileName("a.iso.bak"))
    }

    // ---------- UTF-8 百分号解码（T24） ----------

    @Test
    fun decodesChineseDirectoryAsUtf8() {
        // 「镜像」的 UTF-8 字节是 E9 95 9C E5 83 8F。
        // 逐字节转字符会得到乱码，中文目录因此解析失败。
        val r = LibraryTree.parse(base + "primary%3ADownload%2F%E9%95%9C%E5%83%8F")

        val loc = r.getOrThrow()
        assertEquals("Download/镜像", loc.relativePath)
        assertEquals("/storage/emulated/0/Download/镜像", loc.localPath)
    }

    @Test
    fun decodesMixedAsciiAndChineseSegments() {
        val r = LibraryTree.parse(
            base + "primary%3ADownload%2FISO%20%E9%95%9C%E5%83%8F%2F%E5%AD%90"
        )

        val loc = r.getOrThrow()
        assertEquals("Download/ISO 镜像/子", loc.relativePath)
        assertEquals("/storage/emulated/0/Download/ISO 镜像/子", loc.localPath)
    }

    @Test
    fun decodesFourByteSequence() {
        // 🚀 = F0 9F 9A 80，四个字节必须整体解码。
        val r = LibraryTree.parse(base + "primary%3ADownload%2F%F0%9F%9A%80")

        assertEquals("Download/🚀", r.getOrThrow().relativePath)
    }

    @Test
    fun keepsLiteralPlusInsteadOfTurningItIntoSpace() {
        val r = LibraryTree.parse(base + "primary%3ADownload%2Fa%2Bb")

        assertEquals("Download/a+b", r.getOrThrow().relativePath)
    }

    @Test
    fun decodesPercentTwentyAsSpace() {
        val r = LibraryTree.parse(base + "primary%3ADownload%2Fa%20b")

        assertEquals("Download/a b", r.getOrThrow().relativePath)
    }

    @Test
    fun malformedByteSequenceIsKeptVerbatimInsteadOfGuessed() {
        // %E9 单独出现不构成合法 UTF-8。不能替换成 U+FFFD（那会变成一个
        // 看起来合法、实际不存在的目录名），而是保留原文让上层看到真实形态。
        val r = LibraryTree.parse(base + "primary%3ADownload%2Fbad%E9name")

        assertEquals("Download/bad%E9name", r.getOrThrow().relativePath)
    }

    @Test
    fun encodedSeparatorCannotEscapeTheLibrary() {
        // %2F 解码成 / 会产生额外分段；穿过 `..` 必须被拒绝。
        val r = LibraryTree.parse(base + "primary%3ADownload%2Fa%2F..%2F..%2Fetc")

        assertTrue("编码分隔符不得逃出库目录", r.isFailure)
    }

    @Test
    fun rejectsNonExternalStorageProvider() {
        val r = LibraryTree.parse("content://com.google.android.apps.docs/tree/primary%3ADownload")

        assertTrue("云端 provider 无法给出可靠本地路径", r.isFailure)
    }
}
