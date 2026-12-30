package io.github.pyjim520.isodroid

import io.github.pyjim520.isodroid.models.DiskItem
import io.github.pyjim520.isodroid.models.DiskItemRegistration
import io.github.pyjim520.isodroid.models.LibraryMerge
import kotlinx.serialization.InternalSerializationApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(InternalSerializationApi::class)
class LibraryStateTest {
    @Test
    fun rebuildingAliasHistoryClearsOnlyTheCreatedBackingsMissingMark() {
        val library = "/storage/emulated/0/Download/PE"
        val existing = DiskItem(
            mode = "Disk", name = "data", imageName = "/sdcard/Download/PE/data.img",
            isHidden = true, isSelected = true
        )
        val other = DiskItem(mode = "ISO", name = "other", path = "$library/other.iso")
        val current = listOf(existing, other)
        val state = LibraryState(
            configured = true, verified = true, localPath = library,
            missingBackings = LibraryMerge.missingBackings(current, emptyList(), library)
        )
        assertEquals(2, state.missingBackings.size)
        val created = DiskItem(mode = "Disk", name = "data", path = library, imageName = "$library/data.img")

        val plan = DiskItemRegistration.plan(current, created)
        val registered = plan.applyTo(current).first { it.id == existing.id }
        val updated = state.withAvailableBacking(requireNotNull(registered.imageName))

        assertEquals(existing.id, registered.id)
        assertFalse(registered.isHidden)
        assertFalse(registered.isSelected)
        assertEquals(setOf("$library/other.iso"), updated.missingBackings)
    }

    // ---------- 未知 ≠ 缺失 ----------

    @Test
    fun missingIsReportedOnlyFromASuccessfulScan() {
        val state = LibraryState(
            configured = true,
            verified = true,
            localPath = "/lib",
            missingBackings = setOf("/lib/a.img")
        )

        assertTrue("成功扫描后确认缺失", state.isMissing("/lib/a.img"))
        assertFalse("不在缺失集合里不代表已验证存在，但也不报缺失", state.isMissing("/lib/b.img"))
        assertFalse("没有 backing 时不报缺失", state.isMissing(null))
    }

    @Test
    fun permissionExpiryIsUnknownNotMissing() {
        val state = LibraryState(
            configured = true,
            verified = true,
            permissionExpired = true,
            missingBackings = setOf("/lib/a.img")
        )

        assertFalse("授权失效属于无法核验，不得报成缺失", state.isMissing("/lib/a.img"))
    }

    @Test
    fun scanFailureIsUnknownNotMissing() {
        val state = LibraryState(
            configured = true,
            verified = true,
            lastScanError = "Error: Library scan failed",
            missingBackings = setOf("/lib/a.img")
        )

        assertFalse("扫描失败属于无法核验，不得报成缺失", state.isMissing("/lib/a.img"))
    }

    @Test
    fun staleMissingMarksAreIgnoredWhileUnverifiable() {
        // 上一次成功扫描留下的标记，在授权失效/扫描失败期间不能继续展示。
        val marks = setOf("/lib/a.img")
        assertTrue(LibraryState(missingBackings = marks).isMissing("/lib/a.img"))
        assertFalse(LibraryState(missingBackings = marks, permissionExpired = true).isMissing("/lib/a.img"))
        assertFalse(
            LibraryState(missingBackings = marks, lastScanError = "boom").isMissing("/lib/a.img")
        )
    }
}
