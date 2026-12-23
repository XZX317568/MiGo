package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.NoiseMode
import org.junit.Assert.*
import org.junit.Test

class ScopedAdaptiveStrengthControlTest {
    private class Fixture {
        val writes = mutableListOf<Int>()
        var result = AirPodsResult.OK
        fun write(strength: Int = 75, requestedSession: Long = 17L,
            requestedAddress: String = "AA:BB:CC:DD:EE:FF", currentSession: Long = 17L,
            currentAddress: String = "AA:BB:CC:DD:EE:FF", ready: Boolean = true,
            supported: Boolean = true,
            mode: ListeningModeReadback = ListeningModeReadback(17L, 1L, 100L, 4, NoiseMode.ADAPTIVE),
            requireAdaptiveMode: Boolean = true) =
            ScopedAdaptiveStrengthControl.write(strength, requestedSession, requestedAddress,
                currentSession, currentAddress, ready, supported, mode, requireAdaptiveMode) { writes += it; result }
    }

    @Test fun reconnectToSameEarphonesRejectsDelayedClickWithoutWriting() {
        val f = Fixture()
        assertEquals(AirPodsResult.ERR_NOT_READY, f.write(currentSession = 18L,
            mode = ListeningModeReadback(18L, 2L, 200L, 4, NoiseMode.ADAPTIVE)))
        assertTrue(f.writes.isEmpty())
    }

    @Test fun replacedEarphonesAndMissingScopeNeverReachWriter() {
        val f = Fixture()
        assertEquals(AirPodsResult.ERR_NOT_READY, f.write(currentAddress = "11:22:33:44:55:66"))
        assertEquals(AirPodsResult.ERR_NOT_READY, f.write(requestedAddress = ""))
        assertEquals(AirPodsResult.ERR_NOT_READY, f.write(requestedSession = 0L))
        assertEquals(AirPodsResult.ERR_NOT_READY, f.write(ready = false))
        assertTrue(f.writes.isEmpty())
    }

    @Test fun physicalAdaptiveReportMustBelongToCurrentSession() {
        val f = Fixture()
        assertEquals(AirPodsResult.ERR_NOT_READY, f.write(mode = ListeningModeReadback()))
        assertEquals(AirPodsResult.ERR_NOT_READY, f.write(
            mode = ListeningModeReadback(16L, 7L, 100L, 4, NoiseMode.ADAPTIVE)))
        assertEquals(AirPodsResult.ERR_NOT_READY, f.write(
            mode = ListeningModeReadback(17L, 0L, 100L, 4, NoiseMode.ADAPTIVE)))
        assertEquals(AirPodsResult.ERR_NOT_READY, f.write(
            mode = ListeningModeReadback(17L, 2L, 100L, 2, NoiseMode.NOISE_CANCELLATION)))
        assertTrue(f.writes.isEmpty())
    }

    @Test fun unsupportedHardwareAndInvalidStopsNeverWrite() {
        val f = Fixture()
        assertEquals(AirPodsResult.ERR_UNSUPPORTED, f.write(supported = false))
        assertEquals(AirPodsResult.ERR_INVALID_ARG, f.write(strength = -1))
        assertEquals(AirPodsResult.ERR_INVALID_ARG, f.write(strength = 101))
        assertTrue(f.writes.isEmpty())
    }

    @Test fun editorPreservesAcceptedModeBehaviorButStillRejectsEveryStaleTarget() {
        val f = Fixture()
        assertEquals(AirPodsResult.OK, f.write(mode = ListeningModeReadback(), requireAdaptiveMode = false))
        assertEquals(AirPodsResult.ERR_NOT_READY, f.write(currentSession = 18L,
            mode = ListeningModeReadback(), requireAdaptiveMode = false))
        assertEquals(AirPodsResult.ERR_NOT_READY, f.write(currentAddress = "11:22:33:44:55:66",
            requireAdaptiveMode = false))
        assertEquals(AirPodsResult.ERR_NOT_READY, f.write(ready = false, requireAdaptiveMode = false))
        assertEquals(listOf(75), f.writes)
    }

    @Test fun acceptedStopsKeepTheirDirectionAndReturnActualWriterResult() {
        val f = Fixture()
        for (strength in listOf(0, 25, 50, 75, 100)) {
            assertEquals(AirPodsResult.OK, f.write(strength, requestedAddress = "aa:bb:cc:dd:ee:ff"))
        }
        assertEquals(listOf(0, 25, 50, 75, 100), f.writes)
        f.result = AirPodsResult.ERR_NOT_CONNECTED
        assertEquals(AirPodsResult.ERR_NOT_CONNECTED, f.write(25))
        assertEquals(6, f.writes.size)
    }
}
