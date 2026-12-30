package io.github.pyjim520.isodroid.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import kotlinx.serialization.InternalSerializationApi
import org.junit.Test
import java.util.UUID

/**
 * 登记决策：新插入 vs 按重建语义更新既有记录。
 *
 * 复现场景：外部删除已有 data.img，扫描标记为缺失，用户重新创建同名镜像。
 * 只原样返回旧记录会让用户看到「文件已重建，但仍显示隐藏/已选中/缺失」。
 */
@OptIn(InternalSerializationApi::class)
class DiskItemRegistrationTest {

    private val lib = "/storage/emulated/0/Download/PE"

    private fun disk(
        id: UUID = UUID.randomUUID(),
        name: String = "data",
        hidden: Boolean = false,
        selected: Boolean = false
    ) = DiskItem(
        id = id,
        mode = "Disk",
        path = lib,
        imageName = "$lib/$name.img",
        name = name,
        diskSizeGB = 4.0,
        isHidden = hidden,
        isSelected = selected
    )

    @Test
    fun firstTimeRegistrationInserts() {
        val incoming = disk()

        val plan = DiskItemRegistration.plan(emptyList(), incoming)

        assertTrue(plan is DiskItemRegistration.Plan.Insert)
        assertEquals(incoming.id, (plan as DiskItemRegistration.Plan.Insert).item.id)
        assertEquals(listOf(incoming), plan.applyTo(emptyList()))
    }

    @Test
    fun unrelatedBackingInsertsInsteadOfRebuilding() {
        val other = disk(name = "other")
        val incoming = disk(name = "data")

        val plan = DiskItemRegistration.plan(listOf(other), incoming)

        assertTrue(plan is DiskItemRegistration.Plan.Insert)
        assertEquals(listOf(other, incoming), plan.applyTo(listOf(other)))
    }

    @Test
    fun rebuildKeepsUuidButRestoresVisibilityAndClearsSelection() {
        val existing = disk(name = "data", hidden = true, selected = true)
        val incoming = disk(name = "data")

        val plan = DiskItemRegistration.plan(listOf(existing), incoming)

        assertTrue("同 backing 必须走重建而不是插入", plan is DiskItemRegistration.Plan.Rebuild)
        val rebuilt = (plan as DiskItemRegistration.Plan.Rebuild).item
        assertEquals("重建必须保留原 UUID", existing.id, rebuilt.id)
        assertFalse("重建后必须恢复显示", rebuilt.isHidden)
        assertFalse("重建后必须取消选择", rebuilt.isSelected)
        assertEquals("backing 不变", existing.imageName, rebuilt.imageName)
    }

    @Test
    fun rebuildAdoptsTheNewFilesFields() {
        val existing = disk(name = "data")
        val incoming = disk(name = "data").copy(diskSizeGB = 10.0)

        val plan = DiskItemRegistration.plan(listOf(existing), incoming)

        val rebuilt = (plan as DiskItemRegistration.Plan.Rebuild).item
        assertEquals(10.0, rebuilt.diskSizeGB, 0.0)
    }

    @Test
    fun rebuildDoesNotChangeTheRecordCount() {
        val existing = disk(name = "data", hidden = true)
        val other = disk(name = "other")
        val incoming = disk(name = "data")

        val current = listOf(other, existing)
        val plan = DiskItemRegistration.plan(current, incoming)
        val updated = plan.applyTo(current)

        assertEquals(2, updated.size)
        assertEquals(other, updated[0])
        assertEquals(existing.id, updated[1].id)
        assertFalse(updated[1].isHidden)
    }

    @Test
    fun unrelatedBrokenHistoryIsKeptWhenInserting() {
        val broken = DiskItem(id = UUID.randomUUID(), mode = "Disk", name = "x")
        val incoming = disk()

        val plan = DiskItemRegistration.plan(listOf(broken), incoming)

        assertTrue(plan is DiskItemRegistration.Plan.Insert)
        assertEquals(listOf(broken, incoming), plan.applyTo(listOf(broken)))
    }

    @Test
    fun rebuildingAnAliasPreservesTheUsersDisplayNameAndUsbFlags() {
        val existing = disk(hidden = true, selected = true).copy(
            imageName = "/sdcard/Download/PE/data.img",
            name = "Recovery disk",
            readOnly = true,
            cdrom = true
        )
        val incoming = disk().copy(diskSizeGB = 10.0)

        val updated = DiskItemRegistration.plan(listOf(existing), incoming).applyTo(listOf(existing)).single()

        assertEquals(existing.id, updated.id)
        assertEquals(existing.name, updated.name)
        assertEquals(true, updated.readOnly)
        assertTrue(updated.cdrom)
        assertEquals(incoming.imageName, updated.imageName)
        assertEquals(10.0, updated.diskSizeGB, 0.0)
        assertFalse(updated.isSelected)
        assertFalse(updated.isHidden)
    }

    @Test
    fun rebuildingLegacyIsoRecordPreservesItsDefaultReadOnlyBehavior() {
        val existing = DiskItem(mode = "ISO", path = "$lib/data.img", name = "Legacy image")
        val incoming = disk()

        val updated = DiskItemRegistration.plan(listOf(existing), incoming).applyTo(listOf(existing)).single()

        assertEquals(existing.id, updated.id)
        assertEquals("Disk", updated.mode)
        assertTrue(updated.effectiveReadOnly())
    }
}
