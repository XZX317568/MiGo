package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.AirPodsResult
import org.junit.Assert.*
import org.junit.Test

class HoldConfigurationWriterTest {
    @Test fun rightByteAlwaysComesBeforeLeft() {
        assertArrayEquals(byteArrayOf(5, 1), HoldActionEncoding.encode(1, 0))
        assertArrayEquals(byteArrayOf(1, 5), HoldActionEncoding.encode(0, 1))
        assertArrayEquals(byteArrayOf(5, 5), HoldActionEncoding.encode(0, 0))
        assertArrayEquals(byteArrayOf(1, 1), HoldActionEncoding.encode(1, 1))
    }
    @Test fun readbackUsesTheSameActionMeaning() {
        assertEquals(0, HoldActionEncoding.decode(0x05))
        assertEquals(1, HoldActionEncoding.decode(0x01))
        for (left in 0..1) for (right in 0..1) {
            val wire = HoldActionEncoding.encode(left, right)
            assertEquals(right, HoldActionEncoding.decode(wire[0].toInt()))
            assertEquals(left, HoldActionEncoding.decode(wire[1].toInt()))
        }
    }
    @Test fun unknownWireValuesDoNotBecomeListeningMode() {
        for (raw in -1..256) if (raw != 1 && raw != 5) {
            assertNull("raw=$raw", HoldActionEncoding.decode(raw))
        }
    }
    @Test fun recordsOnlyAfterBothWrites() {
        val events = mutableListOf<String>()
        val writer = HoldConfigurationWriter(
            { l, r -> events.add("hold:$l:$r"); true },
            { l, r -> events.add("stem:$l:$r"); true },
            { l, r -> events.add("save:$l:$r") }
        )
        assertEquals(AirPodsResult.OK, writer.write(1, 0, true))
        assertEquals(listOf("hold:1:0", "stem:1:0", "save:1:0"), events)
    }
    @Test fun eitherFailureNeverRecordsAndDoesNotRetry() {
        for (failFirst in listOf(false, true)) {
            var hold = 0; var stem = 0; var saved = 0
            val writer = HoldConfigurationWriter({ _, _ -> hold++; !failFirst }, { _, _ -> stem++; false }, { _, _ -> saved++ })
            assertEquals(AirPodsResult.ERR_PROTOCOL, writer.write(0, 1, true))
            assertEquals(1, hold)
            assertEquals(if (failFirst) 0 else 1, stem)
            assertEquals(0, saved)
        }
    }
    @Test fun exceptionDoesNotRecord() {
        val writer = HoldConfigurationWriter({ _, _ -> error("lost socket") }, { _, _ -> fail("stem after failure"); false }, { _, _ -> fail("save after failure") })
        assertEquals(AirPodsResult.ERR_PROTOCOL, writer.write(0, 1, true))
    }
    @Test fun disconnectedOrInvalidDoesNotSend() {
        val writer = HoldConfigurationWriter({ _, _ -> fail("must not send"); false }, { _, _ -> fail("must not send"); false }, { _, _ -> fail("must not save") })
        assertEquals(AirPodsResult.ERR_NOT_CONNECTED, writer.write(0, 1, false))
        assertEquals(AirPodsResult.ERR_INVALID_ARG, writer.write(2, 1, true))
        assertEquals(AirPodsResult.ERR_INVALID_ARG, writer.write(1, -1, true))
    }
}
