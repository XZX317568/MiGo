package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.NoiseMode
import org.junit.Assert.*
import org.junit.Test

/** Replay the same request/report state used by ProtocolSession, without Bluetooth or a phone. */
class ListeningModeFailureReplayTest {
    private fun confirmedAnc() = NoiseModeStateMachine().also {
        it.setInitial(NoiseMode.NOISE_CANCELLATION)
        it.onReport(NoiseMode.NOISE_CANCELLATION, 0)
    }

    @Test fun failedChoiceCannotBecomeTheModeDisplayedDuringConversation() {
        for (throws in listOf(false, true)) {
            val state = confirmedAnc()
            state.onConversationDetection(true)
            state.onReport(NoiseMode.TRANSPARENCY, 10)
            val writes = mutableListOf<Int>()
            val writer = ListeningModeWriter(state) { raw ->
                writes += raw
                if (throws) throw IllegalStateException("send failed")
                false
            }

            assertEquals(AirPodsResult.ERR_PROTOCOL, writer.request(NoiseMode.OFF, true, true, 20))
            // A real subsequent CA report, not an acknowledgement of the failed Off command.
            state.onReport(NoiseMode.TRANSPARENCY, 30)

            assertEquals(NoiseMode.TRANSPARENCY, state.confirmedMode)
            assertEquals("failed Off must not be displayed as the retained CA mode",
                NoiseMode.NOISE_CANCELLATION, state.displayMode())
            assertEquals(NoiseMode.NOISE_CANCELLATION, state.desiredMode)
            assertNull(state.pending)
            assertEquals(listOf(NoiseMode.OFF + 1), writes)
            assertEquals(1L, state.generation)
        }
    }

    @Test fun failedChoiceRestoresTheConversationDisplayWithoutWaitingForAnotherPacket() {
        val state = confirmedAnc()
        state.onConversationDetection(true)
        state.onReport(NoiseMode.TRANSPARENCY, 10)

        assertEquals(AirPodsResult.ERR_PROTOCOL,
            ListeningModeWriter(state) { false }.request(NoiseMode.OFF, true, true, 20))

        assertTrue(state.temporaryTransparency)
        assertEquals(NoiseMode.NOISE_CANCELLATION, state.displayMode())
        assertEquals(NoiseMode.TRANSPARENCY, state.confirmedMode)
    }

    @Test fun failedSecondChoicePreservesTheEarlierSentRequestAndItsFixedDeadline() {
        val state = confirmedAnc()
        val writes = mutableListOf<Int>()
        val writer = ListeningModeWriter(state) { raw -> writes += raw; writes.size == 1 }
        assertEquals(AirPodsResult.OK, writer.request(NoiseMode.OFF, true, true, 100))
        val first = state.pending

        assertEquals(AirPodsResult.ERR_PROTOCOL, writer.request(NoiseMode.ADAPTIVE, true, true, 200))

        assertEquals("the failed replacement must not discard the accepted request", first, state.pending)
        assertEquals(NoiseMode.OFF, state.desiredMode)
        assertEquals(2L, state.generation)
        assertEquals(NoiseModeStateMachine.Report.STALE, state.onReport(NoiseMode.TRANSPARENCY, 300))
        assertEquals(first, state.pending)
        assertEquals(NoiseModeStateMachine.Report.CONFIRMED, state.onReport(NoiseMode.OFF, 350))
        assertNull(state.pending)
        assertEquals(listOf(NoiseMode.OFF + 1, NoiseMode.ADAPTIVE + 1), writes)
    }

    @Test fun restoredEarlierRequestStillExpiresAtItsOriginalDeadline() {
        val state = confirmedAnc()
        var writes = 0
        val writer = ListeningModeWriter(state) { ++writes == 1 }
        writer.request(NoiseMode.OFF, true, true, 100)
        writer.request(NoiseMode.ADAPTIVE, true, true, 200)

        assertFalse(state.expirePending(4099))
        assertNotNull(state.pending)
        assertTrue(state.expirePending(4100))
        assertNull(state.pending)
        assertEquals(2, writes)
    }

    @Test fun failedChoiceDoesNotTurnAStoredPreferenceIntoAReadback() {
        val state = NoiseModeStateMachine()
        state.setInitial(NoiseMode.NOISE_CANCELLATION)
        ListeningModeWriter(state) { false }.request(NoiseMode.OFF, true, true, 10)

        assertEquals(NoiseMode.NOISE_CANCELLATION, state.desiredMode)
        assertEquals(-1, state.confirmedMode)
        assertEquals(-1, state.displayMode())
        assertNull(state.pending)
    }

    @Test fun successfulReplacementStillWinsAndOldReportsNeverCauseAnotherWrite() {
        val state = confirmedAnc()
        val writes = mutableListOf<Int>()
        val writer = ListeningModeWriter(state) { writes += it; true }
        writer.request(NoiseMode.OFF, true, true, 100)
        writer.request(NoiseMode.ADAPTIVE, true, true, 200)

        assertEquals(NoiseModeStateMachine.Report.STALE, state.onReport(NoiseMode.OFF, 300))
        assertEquals(NoiseMode.ADAPTIVE, state.desiredMode)
        assertEquals(NoiseModeStateMachine.Report.CONFIRMED, state.onReport(NoiseMode.ADAPTIVE, 350))
        assertNull(state.pending)
        assertEquals(NoiseMode.ADAPTIVE, state.displayMode())
        assertEquals(listOf(NoiseMode.OFF + 1, NoiseMode.ADAPTIVE + 1), writes)
    }

    @Test fun physicalConfirmationInsideTheWriteIsNotUndoneByTheSendResult() {
        val state = confirmedAnc()
        val writer = ListeningModeWriter(state) {
            state.onReport(NoiseMode.OFF, 110)
            false
        }
        assertEquals(AirPodsResult.ERR_PROTOCOL, writer.request(NoiseMode.OFF, true, true, 100))

        assertEquals(NoiseMode.OFF, state.confirmedMode)
        assertEquals(NoiseMode.OFF, state.desiredMode)
        assertNull(state.pending)
    }
}
