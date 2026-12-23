package me.hyperpods.bridge.protocol

import org.junit.Assert.*
import org.junit.Test

class LidIdentityTest {
    @Test fun identityHexRoundTripCarriesEveryByte() {
        val key = ByteArray(16) { (it * 17 - 8).toByte() }
        val text = LidIdentity.hex(key)
        assertEquals(32, text.length)
        assertArrayEquals(key, LidIdentity.key(text))
        assertArrayEquals(key, LidIdentity.key(text.uppercase()))
    }

    @Test fun malformedIdentityValuesAreRejected() {
        val text = LidIdentity.hex(ByteArray(16) { it.toByte() })
        assertNull(LidIdentity.key(null))
        assertNull(LidIdentity.key(""))
        assertNull(LidIdentity.key(text.dropLast(1)))
        assertNull(LidIdentity.key(text + "0"))
        assertNull(LidIdentity.key("z" + text.drop(1)))
    }
}
