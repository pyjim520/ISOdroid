package io.github.pyjim520.isodroid.manager

import io.github.pyjim520.isodroid.models.DiskItem
import kotlinx.serialization.InternalSerializationApi
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(InternalSerializationApi::class)
class BackingTupleTest {
    @Test
    fun batchFlagsFollowTheSameDefaultsAsSingleMount() {
        for (mode in listOf("ISO", "Disk")) {
            for (readOnly in listOf(null, false, true)) {
                for (cdrom in listOf(false, true)) {
                    val item = DiskItem(mode = mode, path = "/images", name = "data", readOnly = readOnly, cdrom = cdrom)
                    val fields = backingTuple(item).split('\t')
                    assertEquals(if (cdrom || item.effectiveReadOnly()) "1" else "0", fields[2])
                    assertEquals(if (cdrom) "1" else "0", fields[3])
                }
            }
        }
    }
}
