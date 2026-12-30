package io.github.pyjim520.isodroid.data

import io.github.pyjim520.isodroid.models.DiskItem
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.InternalSerializationApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.UUID

/**
 * T14 / T15：旧 JSON 兼容与新字段默认值。
 *
 * 这些测试保护已安装用户的数据：升级后原 UUID、配置、路径解释必须保留，
 * 旧字段不能被当成新的「已挂载」事实，也不能因为解码失败而清空整个列表。
 */
@OptIn(InternalSerializationApi::class)
class DiskItemSerializationTest {

    private fun read(json: String): List<DiskItem> = runBlocking {
        DiskItemSerializer.readFrom(ByteArrayInputStream(json.toByteArray()))
    }

    private fun write(items: List<DiskItem>): String = runBlocking {
        val out = ByteArrayOutputStream()
        DiskItemSerializer.writeTo(items, out)
        out.toString(Charsets.UTF_8.name())
    }

    // ---- T14：旧数据保留 ----

    @Test
    fun legacyArrayWithOldStateFieldsStillLoads() {
        // 旧版本写入的 isActive/lunId 必须被忽略，而不是让解码失败。
        val legacy = """
            [{"id":"322acb58-38c1-43dd-9aab-e5c5da90aacf","mode":"ISO",
              "path":"/storage/emulated/0/Download/PE/WinPE 2026.iso",
              "isActive":true,"lunId":"0",
              "name":"WinPE 2026.iso","readOnly":true,"cdrom":true}]
        """.trimIndent()

        val items = read(legacy)

        assertEquals(1, items.size)
        val item = items[0]
        assertEquals(UUID.fromString("322acb58-38c1-43dd-9aab-e5c5da90aacf"), item.id)
        assertEquals("ISO", item.mode)
        assertEquals("/storage/emulated/0/Download/PE/WinPE 2026.iso", item.path)
        assertEquals("WinPE 2026.iso", item.name)
        assertEquals(true, item.readOnly)
        assertTrue(item.cdrom)
    }

    @Test
    fun legacyDiskWithoutImageNameKeepsFolderAndName() {
        // 旧 Disk 条目没有 imageName，必须保留 path/name 供基线解释使用。
        val legacy = """
            [{"id":"a41148e1-8e76-4d96-8e7e-16888321735e","mode":"Disk",
              "path":"/storage/emulated/0/Images","name":"old",
              "diskSizeGB":4.0,"readOnly":false,"cdrom":false}]
        """.trimIndent()

        val item = read(legacy).single()

        assertEquals("Disk", item.mode)
        assertEquals("/storage/emulated/0/Images", item.path)
        assertNull("旧条目没有 imageName 时应保持 null，由基线解释补全", item.imageName)
    }

    @Test
    fun unknownFieldsFromFutureVersionsAreIgnored() {
        val json = """
            [{"id":"11111111-2222-3333-4444-555555555555","mode":"ISO",
              "path":"/a.iso","name":"a","somethingNew":123,"nested":{"x":1}}]
        """.trimIndent()

        val item = read(json).single()

        assertEquals("a", item.name)
    }

    @Test
    fun emptyArrayLoadsAsEmptyList() {
        assertTrue(read("[]").isEmpty())
    }

    @Test
    fun emptyFileUsesDefaultValueInsteadOfFailing() {
        // 首次启动时文件为空；必须得到空列表而不是异常。
        assertTrue(read("").isEmpty())
        assertTrue(read("  \n").isEmpty())
    }

    // ---- T15：新字段默认值，不覆盖旧显式值 ----

    @Test
    fun newItemsDefaultToUnselectedAndVisible() {
        val item = DiskItem(mode = "ISO", path = "/a.iso", name = "a")

        assertFalse("新条目默认未选中", item.isSelected)
        assertFalse("新条目默认可见", item.isHidden)
    }

    @Test
    fun legacyItemWithoutSelectionFieldsIsUnselected() {
        val json = """[{"id":"11111111-2222-3333-4444-555555555555","mode":"ISO","path":"/a.iso","name":"a"}]"""

        val item = read(json).single()

        assertFalse(item.isSelected)
        assertFalse(item.isHidden)
    }

    @Test
    fun legacyIsoWithCdromFalseIsNotRewrittenByNewDefaults() {
        // 新导入的 ISO 才显式设置 cdrom=true/readOnly=true；
        // 旧条目的 false 必须原样保留，不能被新默认值改写。
        val json = """[{"id":"11111111-2222-3333-4444-555555555555","mode":"ISO","path":"/a.iso","name":"a","cdrom":false,"readOnly":false}]"""

        val item = read(json).single()

        assertFalse(item.cdrom)
        assertEquals(false, item.readOnly)
        assertFalse("cdrom=false 时有效只读应尊重显式 false", item.effectiveReadOnly())
    }

    @Test
    fun legacyIsoWithNullReadOnlyDerivesReadOnlyFromMode() {
        val json = """[{"id":"11111111-2222-3333-4444-555555555555","mode":"ISO","path":"/a.iso","name":"a"}]"""

        val item = read(json).single()

        assertNull(item.readOnly)
        assertTrue("ISO 未显式设置时按模式推导为只读", item.effectiveReadOnly())
    }

    @Test
    fun diskWithoutExplicitReadOnlyDerivesWritable() {
        val item = DiskItem(mode = "Disk", path = "/images", name = "d")

        assertFalse("Disk 未显式设置时按模式推导为可写", item.effectiveReadOnly())
    }

    // ---- 往返 ----

    @Test
    fun selectionAndHiddenSurviveRoundTrip() {
        val original = DiskItem(
            id = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"),
            mode = "ISO",
            path = "/a.iso",
            name = "a",
            isSelected = true,
            isHidden = true
        )

        val restored = read(write(listOf(original))).single()

        assertEquals(original, restored)
        assertTrue(restored.isSelected)
        assertTrue(restored.isHidden)
    }

    @Test
    fun writtenJsonIsStillAnArray() {
        // DataStore 的根结构必须保持 JSON 数组，否则旧版本与外部工具无法读取。
        val json = write(listOf(DiskItem(mode = "ISO", path = "/a.iso", name = "a")))

        assertTrue("根结构必须是数组", json.trimStart().startsWith("["))
        assertTrue(json.trimEnd().endsWith("]"))
    }

    @Test
    fun mixedLegacyAndNewItemsCoexist() {
        val json = """
            [{"id":"11111111-2222-3333-4444-555555555555","mode":"ISO","path":"/old.iso","name":"old","isActive":true,"lunId":"0"},
             {"id":"66666666-7777-8888-9999-000000000000","mode":"Disk","path":"/images","name":"new","imageName":"/images/new.img","isSelected":true}]
        """.trimIndent()

        val items = read(json)

        assertEquals(2, items.size)
        assertFalse("旧条目无选择字段 → 未选中", items[0].isSelected)
        assertTrue(items[1].isSelected)
        assertEquals("/images/new.img", items[1].imageName)
    }
}
