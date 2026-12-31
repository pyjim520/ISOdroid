package io.github.pyjim520.isodroid.manager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Test

class MtpSessionStoreTest {

    @Test
    fun serializeAndParseRoundTrip() {
        val session = StoredMtpSession("boot-123", "", "0x2717:0xff48")
        val text = AtomicFileMtpSessionStore.serialize(session)
        assertEquals(session, AtomicFileMtpSessionStore.parse(text))
        assertFalse(text.contains("BASE_MODE"))
        assertNull(AtomicFileMtpSessionStore.parse(text + "ORIG_VENDOR_CONFIG=adb\n"))
    }

    @Test
    fun parseRejectsInvalidVendorOrIdentity() {
        assertNull(AtomicFileMtpSessionStore.parse("BOOT_ID=b1\nORIG_VENDOR_CONFIG=mass_storage\nEXPECTED_VID_PID=0x2717:0xff48\n"))
        assertNull(AtomicFileMtpSessionStore.parse("BOOT_ID=b1\nORIG_VENDOR_CONFIG=\nEXPECTED_VID_PID=not-a-pid\n"))
        assertNull(AtomicFileMtpSessionStore.parse("ORIG_VENDOR_CONFIG=adb\nEXPECTED_VID_PID=0x2717:0xff48\n"))
    }

    @Test
    fun acceptsAdbOriginalVendorValue() {
        val s = StoredMtpSession("b2", "adb", "0x2717:0xff48")
        assertEquals(s, AtomicFileMtpSessionStore.parse(AtomicFileMtpSessionStore.serialize(s)))
    }
}
