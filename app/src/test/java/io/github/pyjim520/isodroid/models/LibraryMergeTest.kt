package io.github.pyjim520.isodroid.models

import kotlinx.serialization.InternalSerializationApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/**
 * T16 / T17 / T19：扫描合并的纯函数行为。
 *
 * 合并是「扫描」唯一会改动用户记录的地方，所以这里覆盖的是**不能覆盖用户更新**
 * 和**不能把隐藏项重新加回来**两类故障。
 */
@OptIn(InternalSerializationApi::class)
class LibraryMergeTest {

    private val lib = "/storage/emulated/0/Download/PE"

    @Test
    fun availabilityUsesAliasesAndExactLibraryParent() {
        val alias = DiskItem(mode = "ISO", path = "/sdcard/Download/PE/a.iso", name = "a")
        val missing = DiskItem(mode = "ISO", path = "$lib/missing.iso", name = "missing")
        val outside = DiskItem(mode = "ISO", path = "${lib}-old/a.iso", name = "outside")
        val nested = DiskItem(mode = "ISO", path = "$lib/sub/a.iso", name = "nested")
        assertEquals(
            setOf("$lib/missing.iso"),
            LibraryMerge.missingBackings(listOf(alias, missing, outside, nested), scanned("a.iso"), lib)
        )
    }

    private fun scanned(vararg names: String) =
        names.map { ScannedImage(it, "$lib/$it") }

    private fun iso(name: String, selected: Boolean = false, hidden: Boolean = false) = DiskItem(
        id = UUID.randomUUID(), mode = "ISO", path = "$lib/$name", name = name,
        cdrom = true, readOnly = true, isSelected = selected, isHidden = hidden
    )

    private fun disk(name: String, selected: Boolean = false) = DiskItem(
        id = UUID.randomUUID(), mode = "Disk", path = lib, imageName = "$lib/$name",
        name = name, isSelected = selected
    )

    // ---------- T16：只新增合法未登记文件 ----------

    @Test
    fun addsOnlyUnregisteredImageFiles() {
        val merged = LibraryMerge.merge(
            existing = emptyList(),
            scanned = scanned("a.iso", "b.img", "notes.txt", "c.ISO"),
            libraryPath = lib
        )

        assertEquals(listOf("a.iso", "b.img", "c.ISO"), merged.map { it.name })
    }

    @Test
    fun ignoresTemporaryPartFiles() {
        val merged = LibraryMerge.merge(
            existing = emptyList(),
            scanned = scanned("a.iso", ".isodroid-abc.part", "b.iso.part"),
            libraryPath = lib
        )

        assertEquals(listOf("a.iso"), merged.map { it.name })
    }

    @Test
    fun doesNotAddDuplicateScannedEntriesTwice() {
        val merged = LibraryMerge.merge(
            existing = emptyList(),
            scanned = scanned("a.iso", "a.iso"),
            libraryPath = lib
        )

        assertEquals(1, merged.size)
    }

    @Test
    fun sameNameDifferentExtensionAreTwoDistinctItems() {
        val merged = LibraryMerge.merge(
            existing = emptyList(),
            scanned = scanned("a.iso", "a.img"),
            libraryPath = lib
        )

        assertEquals(2, merged.size)
        assertEquals(setOf("ISO", "Disk"), merged.map { it.mode }.toSet())
    }

    @Test
    fun rejectsFilesOutsideTheLibraryDirectory() {
        // 枚举结果里混进子目录或越界路径时必须丢弃。
        val merged = LibraryMerge.merge(
            existing = emptyList(),
            scanned = listOf(
                ScannedImage("ok.iso", "$lib/ok.iso"),
                ScannedImage("sub.iso", "$lib/sub/sub.iso"),
                ScannedImage("up.iso", "/storage/emulated/0/Download/up.iso")
            ),
            libraryPath = lib
        )

        assertEquals(listOf("ok.iso"), merged.map { it.name })
    }

    @Test
    fun newIsoDefaultsToCdromReadOnlyUnselected() {
        val merged = LibraryMerge.merge(emptyList(), scanned("a.iso"), lib)
        val item = merged.single()

        assertEquals("ISO", item.mode)
        assertEquals("$lib/a.iso", item.path)
        assertTrue("新 ISO 默认光盘", item.cdrom)
        assertEquals(true, item.readOnly)
        assertFalse("扫描不得自动选中", item.isSelected)
        assertFalse(item.isHidden)
    }

    @Test
    fun newImgRegistersAsWritableDiskPointingAtFinalFile() {
        val merged = LibraryMerge.merge(emptyList(), scanned("a.img"), lib)
        val item = merged.single()

        assertEquals("Disk", item.mode)
        assertEquals("库路径是父目录", lib, item.path)
        assertEquals("imageName 必须指向最终文件", "$lib/a.img", item.imageName)
        assertFalse(item.cdrom)
        assertNull("Disk 默认可写（readOnly=null 表示按模式推导）", item.readOnly)
        assertFalse(item.isSelected)
    }

    @Test
    fun scanningAnExistingImgNeverUsesTheCreatingPath() {
        // 只登记：不能带上 diskSizeGB 之类的创建参数，避免被当成新建请求。
        val merged = LibraryMerge.merge(emptyList(), scanned("existing.img"), lib)

        assertEquals(0.0, merged.single().diskSizeGB, 0.0)
    }

    // ---------- T17：不覆盖用户更新 ----------

    @Test
    fun mergePreservesUserRenameSelectionAndFlags() {
        val original = DiskItem(
            id = UUID.randomUUID(), mode = "ISO", path = "$lib/a.iso", name = "我的启动盘",
            cdrom = false, readOnly = false, isSelected = true
        )

        val merged = LibraryMerge.merge(listOf(original), scanned("a.iso"), lib)

        assertEquals("不得新增重复条目", 1, merged.size)
        val kept = merged.single()
        assertEquals(original.id, kept.id)
        assertEquals("用户改的显示名必须保留", "我的启动盘", kept.name)
        assertTrue("用户的选择必须保留", kept.isSelected)
        assertFalse("已有设置不得被扫描重置", kept.cdrom)
        assertEquals(false, kept.readOnly)
    }

    @Test
    fun mergeKeepsExistingItemsThatAreNoLongerScanned() {
        // 一次成功枚举后发现文件缺失：只标记不可用，不能自动删记录。
        val gone = iso("gone.iso")

        val merged = LibraryMerge.merge(listOf(gone), scanned("other.iso"), lib)

        assertEquals(2, merged.size)
        assertTrue(merged.any { it.id == gone.id })
    }

    @Test
    fun mergeIsAdditiveAndStableInOrder() {
        val first = iso("a.iso")
        val second = iso("b.iso")

        val merged = LibraryMerge.merge(listOf(first, second), scanned("c.iso"), lib)

        assertEquals(listOf(first.id, second.id), merged.take(2).map { it.id })
        assertEquals("c.iso", merged.last().name)
    }

    @Test
    fun mergeDoesNotTouchDiskItemIdentityOfExistingDiskEntry() {
        val existing = disk("data.img", selected = true)

        val merged = LibraryMerge.merge(listOf(existing), scanned("data.img"), lib)

        assertEquals(1, merged.size)
        assertEquals(existing.id, merged.single().id)
        assertEquals("$lib/data.img", merged.single().imageName)
        assertTrue(merged.single().isSelected)
    }

    // ---------- T19：隐藏与去重 ----------

    @Test
    fun hiddenRecordIsNotReAddedByScan() {
        val hidden = iso("hidden.iso", hidden = true)

        val merged = LibraryMerge.merge(listOf(hidden), scanned("hidden.iso"), lib)

        assertEquals("隐藏项不得被重新加回来", 1, merged.size)
        assertTrue(merged.single().isHidden)
    }

    @Test
    fun hiddenRecordStillBlocksDuplicateForDiskMode() {
        val hiddenDisk = DiskItem(
            id = UUID.randomUUID(), mode = "Disk", path = lib,
            imageName = "$lib/hidden.img", name = "hidden.img", isHidden = true
        )

        val merged = LibraryMerge.merge(listOf(hiddenDisk), scanned("hidden.img"), lib)

        assertEquals(1, merged.size)
    }

    @Test
    fun visibleAndHiddenRecordsWithSameBackingDoNotProduceAThirdEntry() {
        // 同 backing 同时存在可见与隐藏旧记录：扫描不能再制造第三条。
        val visible = iso("dup.iso")
        val hidden = iso("dup.iso", hidden = true)

        val merged = LibraryMerge.merge(listOf(visible, hidden), scanned("dup.iso"), lib)

        assertEquals(2, merged.size)
        assertNotNull(merged.firstOrNull { it.id == visible.id })
        assertNotNull(merged.firstOrNull { it.id == hidden.id })
    }

    @Test
    fun restoredHiddenItemKeepsItsUuid() {
        // 恢复由显式操作完成：把 isHidden 置回 false，UUID 与配置不变。
        val hidden = iso("restore.iso", hidden = true)
        val restored = hidden.copy(isHidden = false, isSelected = false)

        val merged = LibraryMerge.merge(listOf(restored), scanned("restore.iso"), lib)

        assertEquals(1, merged.size)
        assertEquals(hidden.id, merged.single().id)
        assertFalse(merged.single().isSelected)
    }

    // ---------- T18：真实空目录与失败必须区别对待 ----------

    @Test
    fun emptyScanNeverClearsExistingRecords() {
        // 一次成功的空枚举（目录确实为空）只能「不新增」，不能删记录。
        // 枚举失败根本不会走到合并，所以记录同样保留。
        val a = iso("a.iso")
        val b = disk("b.img")

        val merged = LibraryMerge.merge(listOf(a, b), emptyList(), lib)

        assertEquals(2, merged.size)
        assertEquals(listOf(a.id, b.id), merged.map { it.id })
    }

    @Test
    fun emptyScanPreservesSelectionAndHiddenState() {
        val selected = iso("sel.iso", selected = true)
        val hidden = iso("hid.iso", hidden = true)

        val merged = LibraryMerge.merge(listOf(selected, hidden), emptyList(), lib)

        assertTrue("空扫描不得取消选择", merged.first { it.id == selected.id }.isSelected)
        assertTrue("空扫描不得恢复隐藏项", merged.first { it.id == hidden.id }.isHidden)
    }

    // ---------- T20：更换目录后旧条目保留 ----------

    @Test
    fun itemsOutsideTheNewLibraryAreKeptUntouchedAndUnselected() {
        // 换到新目录后，旧目录的条目原样保留：不搬移、不删除、不自动共享。
        val oldDir = "/storage/emulated/0/OldLibrary"
        val legacy = DiskItem(
            id = UUID.randomUUID(), mode = "ISO", path = "$oldDir/legacy.iso",
            name = "legacy.iso", cdrom = true, readOnly = true
        )

        val merged = LibraryMerge.merge(listOf(legacy), scanned("new.iso"), lib)

        val kept = merged.first { it.id == legacy.id }
        assertEquals("旧条目路径不得被改写", "$oldDir/legacy.iso", kept.path)
        assertFalse("换目录不得自动共享", kept.isSelected)
        assertTrue("新目录只负责新增扫描", merged.any { it.name == "new.iso" })
    }

    @Test
    fun changingTheLibraryWhileSharingKeepsRecordsAndMountIntent() {
        // 共享中更换目录：已有记录必须逐字段保持，特别是「选择」代表的挂载意图。
        val oldDir = "/storage/emulated/0/Download/PE"
        val newDir = "/storage/emulated/0/Download/ISOdroid测试库"
        val shared = DiskItem(
            id = UUID.randomUUID(), mode = "Disk", path = oldDir,
            imageName = "$oldDir/data.img", name = "data",
            diskSizeGB = 4.0, readOnly = true, isSelected = true
        )

        // 新目录里恰好有一个同名文件：它必须成为**另一条**记录，不能顶替旧记录。
        val merged = LibraryMerge.merge(
            listOf(shared),
            listOf(ScannedImage("data.img", "$newDir/data.img")),
            newDir
        )

        val kept = merged.first { it.id == shared.id }
        assertEquals("UUID 不变", shared.id, kept.id)
        assertEquals("旧记录保持绝对路径", "$oldDir/data.img", kept.imageName)
        assertEquals("挂载意图（选择）不变", true, kept.isSelected)
        assertEquals("只读配置不变", true, kept.readOnly)
        assertEquals("旧记录没有被隐藏", false, kept.isHidden)
        assertEquals("新目录同名文件是独立记录", 2, merged.size)
    }

    @Test
    fun changingTheLibraryDoesNotMoveFilesOrClearSelection() {
        val oldDir = "/storage/emulated/0/OldLibrary"
        val newDir = "/storage/emulated/0/NewLibrary"
        val selected = DiskItem(
            id = UUID.randomUUID(), mode = "Disk", path = oldDir,
            imageName = "$oldDir/keep.img", name = "keep", isSelected = true
        )

        val merged = LibraryMerge.merge(listOf(selected), emptyList(), newDir)

        assertEquals("记录数不变", 1, merged.size)
        assertEquals("路径不被搬移", "$oldDir/keep.img", merged.single().imageName)
        assertTrue("选择不被清除", merged.single().isSelected)
    }
}
