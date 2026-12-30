package io.github.pyjim520.isodroid.manager

import io.github.pyjim520.isodroid.models.LunFact
import io.github.pyjim520.isodroid.models.UsbGadgetSnapshot
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbStorageStateTest {
    @Test
    fun directoryEntryRequiresVerifiedIdleUsbWithoutResidualMedia() {
        val idle = UsbStorageState(
            snapshotOk = true,
            snapshot = UsbGadgetSnapshot(false, false, "", emptyList())
        )
        assertTrue(idle.canChangeConfig)
        assertFalse(UsbStorageState().canChangeConfig)
        assertFalse(idle.copy(snapshotOk = false).canChangeConfig)
        assertFalse(idle.copy(busy = true).canChangeConfig)
        assertFalse(idle.copy(snapshot = idle.snapshot!!.copy(udcBound = true, managedLinkPresent = true)).canChangeConfig)
        assertFalse(idle.copy(snapshot = idle.snapshot.copy(
            luns = listOf(LunFact("0", "/0/data.img", false, false))
        )).canChangeConfig)
        // Android 自己的 MTP/ADB 绑定不等于本应用正在共享。
        assertTrue(idle.copy(snapshot = idle.snapshot.copy(udcBound = true)).canChangeConfig)
    }
}
