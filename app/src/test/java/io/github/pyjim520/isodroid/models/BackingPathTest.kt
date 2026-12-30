package io.github.pyjim520.isodroid.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID
import kotlinx.serialization.InternalSerializationApi

/**
 * backing 路径解释与规范化（计划 §4.4）。
 *
 * 重点：身份匹配用的规范化不得破坏大小写与空格，也不得把不同文件判成同一个。
 */
@OptIn(InternalSerializationApi::class)
class BackingPathTest {
    @org.junit.Test
    fun libraryMembershipRequiresExactParentRatherThanCommonPrefix() {
        org.junit.Assert.assertTrue(BackingPath.isDirectChild("/sdcard/ISO/a.iso", "/storage/emulated/0/ISO"))
        org.junit.Assert.assertFalse(BackingPath.isDirectChild("/storage/emulated/0/ISO-old/a.iso", "/storage/emulated/0/ISO"))
        org.junit.Assert.assertFalse(BackingPath.isDirectChild("/storage/emulated/0/ISO/sub/a.iso", "/storage/emulated/0/ISO"))
        org.junit.Assert.assertTrue(BackingPath.isDirectChild("/a.iso", "/"))
    }

    private fun item(
        mode: String,
        path: String? = null,
        name: String = "demo",
        imageName: String? = null
    ) = DiskItem(id = UUID.randomUUID(), mode = mode, path = path, name = name, imageName = imageName)

    // ---- of()：ISO 用 path，Disk 优先 imageName ----

    @Test
    fun isoUsesFilePathDirectly() {
        val iso = item("ISO", path = "/storage/emulated/0/Images/windows.iso")

        assertEquals("/storage/emulated/0/Images/windows.iso", BackingPath.of(iso))
    }

    @Test
    fun diskPrefersImageNameOverFolderPath() {
        val disk = item(
            "Disk",
            path = "/storage/emulated/0/Images",
            name = "data",
            imageName = "/storage/emulated/0/Images/data.img"
        )

        assertEquals("/storage/emulated/0/Images/data.img", BackingPath.of(disk))
    }

    @Test
    fun legacyDiskWithoutImageNameFallsBackToFolderAndName() {
        // 基线解释：path/name.img。显示名改动不视为重命名，所以这里用 name 而不是别的字段。
        val legacy = item("Disk", path = "/storage/emulated/0/Images", name = "data")

        assertEquals("/storage/emulated/0/Images/data.img", BackingPath.of(legacy))
    }

    @Test
    fun diskModeIsCaseInsensitiveWhenReadingMode() {
        val lower = item("disk", path = "/images", name = "d", imageName = "/images/d.img")

        assertEquals("/images/d.img", BackingPath.of(lower))
    }

    @Test
    fun blankPathYieldsNull() {
        assertNull(BackingPath.of(item("ISO", path = null)))
        assertNull(BackingPath.of(item("ISO", path = "")))
        assertNull(BackingPath.of(item("ISO", path = "   ")))
        assertNull(BackingPath.of(item("Disk", path = null, name = "d")))
    }

    @Test
    fun diskWithBlankImageNameFallsBackToFolder() {
        val disk = item("Disk", path = "/images", name = "d", imageName = "   ")

        assertEquals("/images/d.img", BackingPath.of(disk))
    }

    // ---- normalize()：别名、斜杠、大小写、空格 ----

    @Test
    fun mapsSdcardAliasToCanonicalRoot() {
        assertEquals(
            "/storage/emulated/0/Images/x.iso",
            BackingPath.normalize("/sdcard/Images/x.iso")
        )
    }

    @Test
    fun mapsSelfPrimaryAliasToCanonicalRoot() {
        assertEquals(
            "/storage/emulated/0/Images/x.iso",
            BackingPath.normalize("/storage/self/primary/Images/x.iso")
        )
    }

    @Test
    fun mapsMntSdcardAliasToCanonicalRoot() {
        assertEquals(
            "/storage/emulated/0/Images/x.iso",
            BackingPath.normalize("/mnt/sdcard/Images/x.iso")
        )
    }

    @Test
    fun mapsKernelRenderedZeroPrefixToCanonicalStorageRoot() {
        assertEquals(
            "/storage/emulated/0/Download/x.iso",
            BackingPath.normalize("/0/Download/x.iso")
        )
        assertTrue(BackingPath.sameTarget("/0/Download/x.iso", "/storage/emulated/0/Download/x.iso"))
        // 相似前缀（如 /0x）不得被当作主用户存储别名改写
        assertEquals("/0x/Download/x.iso", BackingPath.normalize("/0x/Download/x.iso"))
    }

    @Test
    fun doesNotRewriteLookalikePrefix() {
        // /sdcardx 不是别名，必须原样保留。
        assertEquals("/sdcardx/Images/x.iso", BackingPath.normalize("/sdcardx/Images/x.iso"))
    }

    @Test
    fun aliasAloneBecomesCanonicalRoot() {
        assertEquals("/storage/emulated/0", BackingPath.normalize("/sdcard"))
    }

    @Test
    fun collapsesDuplicateSlashes() {
        assertEquals(
            "/storage/emulated/0/Images/x.iso",
            BackingPath.normalize("/storage//emulated///0/Images/x.iso")
        )
    }

    @Test
    fun stripsTrailingSlashButKeepsRoot() {
        assertEquals("/storage/emulated/0/Images", BackingPath.normalize("/storage/emulated/0/Images/"))
        assertEquals("/", BackingPath.normalize("/"))
    }

    @Test
    fun preservesCaseBecauseFilesystemsMayBeCaseSensitive() {
        // 不 lowercase：大小写不同的路径必须保持可区分。
        val a = BackingPath.normalize("/storage/emulated/0/Download/x.iso")
        val b = BackingPath.normalize("/storage/emulated/0/download/x.iso")

        assertEquals("/storage/emulated/0/Download/x.iso", a)
        assertEquals("/storage/emulated/0/download/x.iso", b)
        assertFalse("大小写不同的路径不能被判为同一目标", BackingPath.sameTarget(a, b))
    }

    @Test
    fun preservesInnerSpaces() {
        assertEquals(
            "/storage/emulated/0/My Images/My Disk.iso",
            BackingPath.normalize("/storage/emulated/0/My Images/My Disk.iso")
        )
    }

    @Test
    fun preservesQuotesAndBackslashInName() {
        val path = "/storage/emulated/0/Images/it's \"odd\" back\\slash.iso"

        assertEquals(path, BackingPath.normalize(path))
    }

    @Test
    fun preservesChineseCharacters() {
        assertEquals(
            "/storage/emulated/0/镜像/安装盘.iso",
            BackingPath.normalize("/storage/emulated/0/镜像/安装盘.iso")
        )
    }

    @Test
    fun normalizeRejectsBlankInput() {
        assertNull(BackingPath.normalize(null))
        assertNull(BackingPath.normalize(""))
        assertNull(BackingPath.normalize("   "))
    }

    @Test
    fun normalizeTrimsOuterWhitespaceOnly() {
        assertEquals("/a/b.iso", BackingPath.normalize("  /a/b.iso  "))
    }

    // ---- sameTarget() ----

    @Test
    fun sameTargetMatchesAcrossAliases() {
        assertTrue(
            BackingPath.sameTarget("/sdcard/Images/x.iso", "/storage/emulated/0/Images/x.iso")
        )
    }

    @Test
    fun sameTargetMatchesDespiteDuplicateSlashesAndTrailingSlash() {
        assertTrue(
            BackingPath.sameTarget("/storage//emulated/0/Images/", "/storage/emulated/0/Images")
        )
    }

    @Test
    fun sameTargetRejectsDifferentFiles() {
        assertFalse(BackingPath.sameTarget("/a/one.iso", "/a/two.iso"))
    }

    @Test
    fun sameTargetRejectsNullOnEitherSide() {
        assertFalse(BackingPath.sameTarget(null, "/a/x.iso"))
        assertFalse(BackingPath.sameTarget("/a/x.iso", null))
        assertFalse(BackingPath.sameTarget(null, null))
    }
}
