package me.hyperpods.bridge.protocol

import org.junit.Assert.*
import org.junit.Test

class PacketPrivacyTest {
    @Test fun identityOpcodesAreRedactedEvenWithCorruptHeaders() {
        val name = "SYNTHETIC-PRIVATE-NAME"
        for (opcode in listOf(0x0c, 0x0e, 0x10, 0x11, 0x14, 0x1a, 0x1d, 0x2e, 0x31)) {
            for (header in listOf(byteArrayOf(4, 0, 4, 0), byteArrayOf(0, 0, 0, 0))) {
                val text = PacketPrivacy.diagnostic(header + opcode.toByte() + name.toByteArray())
                assertTrue(text, text.contains("redacted"))
                assertFalse(text.contains("53 59 4E"))
                assertFalse(text.contains(name))
            }
        }
        assertEquals("04 00 04 00 09 00 0D 02", PacketPrivacy.diagnostic(byteArrayOf(4, 0, 4, 0, 9, 0, 13, 2)))
    }
}
