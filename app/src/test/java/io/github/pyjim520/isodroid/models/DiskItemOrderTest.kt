package io.github.pyjim520.isodroid.models

import kotlinx.serialization.InternalSerializationApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

@OptIn(InternalSerializationApi::class)
class DiskItemOrderTest {
    private fun image(name: String, path: String? = "/$name.iso", id: Long = 1) =
        DiskItem(id = UUID(0, id), mode = "ISO", path = path, name = name)

    private fun names(vararg names: String) =
        names.map { image(it) }.sortedWith(DiskItemOrder).map { it.name }

    @Test
    fun numbersSortByValueRatherThanTheirFirstDigit() {
        assertEquals(listOf("Disk 1", "Disk 2", "Disk 10"), names("Disk 10", "Disk 2", "Disk 1"))
    }

    @Test
    fun textSortingIgnoresCase() {
        assertEquals(listOf("alpha", "Beta", "gamma"), names("Beta", "gamma", "alpha"))
    }

    @Test
    fun equalNumbersWithFewerLeadingZerosSortFirst() {
        assertEquals(listOf("Disk 2", "Disk 02", "Disk 002"), names("Disk 002", "Disk 02", "Disk 2"))
    }

    @Test
    fun numbersCanExceedLongRangeAndAppearMoreThanOnce() {
        val smaller = "Disk 9999999999999999999999999"
        val larger = "Disk 10000000000000000000000000"
        assertEquals(listOf(smaller, larger), names(larger, smaller))
        assertEquals(listOf("v2.2", "v2.10", "v10.1"), names("v10.1", "v2.10", "v2.2"))
    }

    @Test
    fun chineseNamesAndFullWidthDigitsRemainValid() {
        assertEquals(listOf("镜像2", "镜像10", "镜像２"), names("镜像２", "镜像10", "镜像2"))
    }

    @Test
    fun namesWithEqualTextUseBackingThenUuidRegardlessOfInputOrder() {
        val first = image("same", "/a.iso", id = 1)
        val second = image("SAME", "/a.iso", id = 2)
        val third = image("Same", "/b.iso", id = 3)
        val expected = listOf(first, second, third)
        assertEquals(expected, listOf(third, second, first).sortedWith(DiskItemOrder))
        assertEquals(expected, listOf(second, first, third).sortedWith(DiskItemOrder))
    }

    @Test
    fun emptyNamesPrefixesAndMissingBackingsHaveADefinedOrder() {
        assertEquals(listOf("", "Disk", "Disk 2"), names("Disk 2", "", "Disk"))
        val missing = image("same", path = null)
        val present = image("same")
        assertEquals(listOf(missing, present), listOf(present, missing).sortedWith(DiskItemOrder))
    }

    @Test(timeout = 5000)
    fun mixedNamesHaveAnAntisymmetricAndTransitiveOrder() {
        val items = listOf("", "2", "02", "10", "/2", "A2", "a02", "镜像2", "镜像２")
            .map { image(it) }
        for (a in items) {
            assertEquals(0, DiskItemOrder.compare(a, a))
            for (b in items) {
                val ab = DiskItemOrder.compare(a, b)
                assertEquals(-Integer.signum(ab), Integer.signum(DiskItemOrder.compare(b, a)))
                for (c in items) {
                    if (ab <= 0 && DiskItemOrder.compare(b, c) <= 0) {
                        assertTrue(DiskItemOrder.compare(a, c) <= 0)
                    }
                }
            }
        }
    }
}
