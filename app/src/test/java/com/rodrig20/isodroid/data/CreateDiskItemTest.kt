package com.rodrig20.isodroid.data

import com.rodrig20.isodroid.models.DiskItem
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.InternalSerializationApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(InternalSerializationApi::class)
class CreateDiskItemTest {
    private val disk = DiskItem(mode = "Disk", path = "/images", name = "demo", diskSizeGB = 1.0)

    @Test
    fun successStoresFixedImagePathAndKeepsFolder() = runBlocking {
        val saved = mutableListOf<DiskItem>()
        val error = createAndAddDiskItem(disk, { _, _, _, _ -> "Success" }, { saved += it })

        assertNull(error)
        assertEquals(listOf(disk.copy(imageName = "/images/demo.img")), saved)
    }

    @Test
    fun isoIsAddedWithoutCreatingAnImage() = runBlocking {
        val iso = DiskItem(mode = "ISO", path = "/images/demo.iso", name = "demo")
        val saved = mutableListOf<DiskItem>()
        val error = createAndAddDiskItem(
            iso, { _, _, _, _ -> error("ISO must not create an image") }, { saved += it }
        )

        assertNull(error)
        assertEquals(listOf(iso), saved)
    }

    @Test
    fun creationErrorsAreReturnedWithoutSaving() = runBlocking {
        val errors = listOf(
            "Error: Failed to create image with truncate",
            "Error: exFAT formatting needs a missing tool (mkfs.exfat)",
            "Error: mkfs.exfat failed",
            "Error: FAT32 formatting needs a missing tool (newfs_msdos/mkfs.vfat)",
            "Error: FAT32 formatting needs a free loop device",
            "Error: FAT32 formatting failed",
            "Error: ext4 formatting needs a missing tool (mkfs.ext4)",
            "Error: mkfs.ext4 failed",
            "Error: NTFS formatting needs a missing tool (mkfs.ntfs)",
            "Error: mkfs.ntfs failed",
            "Error: F2FS formatting needs a missing tool (mkfs.f2fs)",
            "Error: F2FS formatting needs a free loop device",
            "Error: mkfs.f2fs failed"
        )
        for (scriptError in errors) {
            val saved = mutableListOf<DiskItem>()
            val error = createAndAddDiskItem(disk, { _, _, _, _ -> scriptError }, { saved += it })

            assertEquals(scriptError, scriptError, error)
            assertTrue(scriptError, saved.isEmpty())
        }
    }

    @Test
    fun fat32TooSmallIsReturnedForTheFormatDialog() = runBlocking {
        val saved = mutableListOf<DiskItem>()
        val error = createAndAddDiskItem(
            disk, { _, _, _, _ -> "Error: FAT32_TOO_SMALL" }, { saved += it }
        )

        assertEquals("Error: FAT32_TOO_SMALL", error)
        assertTrue(saved.isEmpty())
    }

    @Test
    fun formatRetryUsesTheOverrideAndStoresOnlyAfterSuccess() = runBlocking {
        val saved = mutableListOf<DiskItem>()
        val error = createAndAddDiskItem(
            disk,
            { folder, name, size, format ->
                assertEquals("/images", folder)
                assertEquals("demo", name)
                assertEquals(1.0, size, 0.0)
                assertEquals("ext4", format)
                "Success"
            },
            { saved += it },
            "ext4"
        )

        assertNull(error)
        assertEquals(1, saved.size)
    }

    @Test
    fun failedFormatRetryDoesNotSaveAnItem() = runBlocking {
        val saved = mutableListOf<DiskItem>()
        val error = createAndAddDiskItem(
            disk, { _, _, _, _ -> "Error: mkfs.ext4 failed" }, { saved += it }, "ext4"
        )

        assertEquals("Error: mkfs.ext4 failed", error)
        assertTrue(saved.isEmpty())
    }

    @Test
    fun emptyOutputDoesNotSaveAnItem() = runBlocking {
        val saved = mutableListOf<DiskItem>()
        val error = createAndAddDiskItem(disk, { _, _, _, _ -> "" }, { saved += it })

        assertEquals("Error: Could not create disk image", error)
        assertTrue(saved.isEmpty())
    }
}
