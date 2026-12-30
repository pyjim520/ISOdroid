package io.github.pyjim520.isodroid.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U09 / U13：创建表单的容量校验。
 *
 * 断言对象是「哪些输入会被拒绝」：容量最终会进入 truncate 与 mkfs，
 * 一个 NaN 或负数换算出的字节数会变成 0 或负数，直接破坏创建流程。
 */
class DiskImageSizeTest {

    @Test
    fun typicalSizesConvertToPositiveBytes() {
        assertEquals(4_000_000_000L, DiskImageSize.toBytes(4.0).getOrThrow())
        assertEquals(1_000_000_000L, DiskImageSize.toBytes(1.0).getOrThrow())
        assertEquals(10_000_000_000L, DiskImageSize.toBytes(10.0).getOrThrow())
    }

    @Test
    fun nanIsRejected() {
        assertTrue(DiskImageSize.toBytes(Double.NaN).isFailure)
    }

    @Test
    fun infinityIsRejected() {
        assertTrue(DiskImageSize.toBytes(Double.POSITIVE_INFINITY).isFailure)
        assertTrue(DiskImageSize.toBytes(Double.NEGATIVE_INFINITY).isFailure)
    }

    @Test
    fun zeroAndNegativeAreRejected() {
        assertTrue(DiskImageSize.toBytes(0.0).isFailure)
        assertTrue(DiskImageSize.toBytes(-1.0).isFailure)
    }

    @Test
    fun tooSmallIsRejected() {
        assertTrue(DiskImageSize.toBytes(0.0001).isFailure)
        assertEquals(
            "Error: Disk size is too small",
            DiskImageSize.toBytes(0.0001).exceptionOrNull()?.message
        )
    }

    @Test
    fun tooLargeIsRejected() {
        assertTrue(DiskImageSize.toBytes(2048.0).isFailure)
        assertEquals(
            "Error: Disk size is too large",
            DiskImageSize.toBytes(2048.0).exceptionOrNull()?.message
        )
    }

    @Test
    fun boundaryValuesAreAccepted() {
        assertTrue(DiskImageSize.toBytes(DiskImageSize.MIN_GB).isSuccess)
        assertTrue(DiskImageSize.toBytes(DiskImageSize.MAX_GB).isSuccess)
    }

    @Test
    fun acceptableMatchesToBytes() {
        assertTrue(DiskImageSize.isAcceptable(4.0))
        assertFalse(DiskImageSize.isAcceptable(0.0))
        assertFalse(DiskImageSize.isAcceptable(Double.NaN))
    }

}
