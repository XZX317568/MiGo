package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.NoiseMode
import org.junit.Assert.*
import org.junit.Test

class NoiseModeStateMachineTest {
    @Test fun idleReportsObserveTheDeviceWithoutChangingIntent() {
        val state = NoiseModeStateMachine()
        state.setInitial(NoiseMode.TRANSPARENCY)
        assertEquals(NoiseModeStateMachine.Report.STALE,
            state.onReport(NoiseMode.NOISE_CANCELLATION, 10L, adoptIntent = false))
        assertEquals(NoiseMode.TRANSPARENCY, state.desiredMode)
        assertEquals(NoiseMode.NOISE_CANCELLATION, state.confirmedMode)
        assertEquals(NoiseMode.NOISE_CANCELLATION, state.displayMode())
    }

    @Test fun aUserRequestCanStillBeConfirmedWhileNothingIsWorn() {
        val state = NoiseModeStateMachine()
        state.setInitial(NoiseMode.OFF)
        state.request(NoiseMode.TRANSPARENCY, 10L)
        assertEquals(NoiseModeStateMachine.Report.CONFIRMED,
            state.onReport(NoiseMode.TRANSPARENCY, 20L, adoptIntent = false))
        assertEquals(NoiseMode.TRANSPARENCY, state.desiredMode)
        assertNull(state.pending)
    }
    @Test fun newestRequestRejectsOldTransparency() {
        val s = NoiseModeStateMachine()
        s.setInitial(NoiseMode.NOISE_CANCELLATION)
        s.observe(NoiseMode.NOISE_CANCELLATION, 0)
        s.request(NoiseMode.OFF, 100)
        assertFalse(s.observe(NoiseMode.TRANSPARENCY, 200))
        assertEquals(NoiseMode.OFF, s.desiredMode)
        assertEquals("a mode packet alone is not proof of speech", NoiseMode.TRANSPARENCY, s.displayMode())
        assertNotNull(s.pending)
    }

    @Test fun matchingReportConfirmsAndClearsPending() {
        val s = NoiseModeStateMachine()
        s.request(NoiseMode.OFF, 0)
        assertTrue(s.observe(NoiseMode.OFF, 10))
        assertNull(s.pending)
        assertEquals(NoiseMode.OFF, s.displayMode())
    }

    @Test fun temporaryTransparencyDoesNotChangeDesiredMode() {
        val s = NoiseModeStateMachine()
        s.setInitial(NoiseMode.OFF)
        s.onConversationDetection(true)
        assertTrue(s.observe(NoiseMode.TRANSPARENCY, 10))
        assertTrue(s.temporaryTransparency)
        assertEquals(NoiseMode.OFF, s.desiredMode)
        assertEquals(NoiseMode.OFF, s.displayMode())
    }

    @Test fun userTapCancelsTemporaryTransparency() {
        val s = NoiseModeStateMachine()
        s.setInitial(NoiseMode.OFF)
        s.observe(NoiseMode.TRANSPARENCY, 10)
        s.request(NoiseMode.OFF, 20)
        assertFalse(s.temporaryTransparency)
        assertEquals(NoiseMode.OFF, s.desiredMode)
    }

    @Test fun fixedDeadlineNeverCreatesARetry() {
        val s = NoiseModeStateMachine(pendingTimeoutMs = 40)
        val first = s.request(NoiseMode.OFF, 0)
        s.markSent(1)
        assertFalse(s.expirePending(20))
        assertEquals(first.generation, s.pending?.generation)
        assertTrue(s.expirePending(40))
        assertNull(s.pending)
        assertEquals(first.generation, s.generation)
    }

    @Test fun rememberedPreferenceIsNotADeviceReadback() {
        val s = NoiseModeStateMachine()
        s.setInitial(NoiseMode.NOISE_CANCELLATION)
        assertEquals(NoiseMode.NOISE_CANCELLATION, s.desiredMode)
        assertEquals(-1, s.confirmedMode)
        assertEquals(-1, s.displayMode())
    }

    @Test fun peerTransparencyWithoutSpeechIsNotHiddenAsTemporary() {
        val s = NoiseModeStateMachine()
        s.setInitial(NoiseMode.OFF)
        assertEquals(NoiseModeStateMachine.Report.ADOPTED, s.onReport(NoiseMode.TRANSPARENCY, 10))
        assertFalse(s.temporaryTransparency)
        assertEquals(NoiseMode.TRANSPARENCY, s.desiredMode)
        assertEquals(NoiseMode.TRANSPARENCY, s.displayMode())
    }

    @Test fun speechEndDoesNotInventAnOffReadbackOrRequest() {
        val s = NoiseModeStateMachine()
        s.setInitial(NoiseMode.OFF)
        s.onReport(NoiseMode.OFF, 0)
        s.onConversationDetection(true)
        s.onReport(NoiseMode.TRANSPARENCY, 10)
        assertEquals(NoiseMode.OFF, s.displayMode())
        s.onConversationDetection(false)
        assertEquals(NoiseMode.TRANSPARENCY, s.confirmedMode)
        assertEquals(NoiseMode.TRANSPARENCY, s.displayMode())
        assertNull(s.pending)
        assertEquals(0L, s.generation)
    }

    @Test fun disconnectionInvalidatesConfirmationWithoutChangingPreference() {
        val s = NoiseModeStateMachine()
        s.setInitial(NoiseMode.OFF)
        s.onReport(NoiseMode.OFF, 0)
        s.request(NoiseMode.ADAPTIVE, 10)
        s.disconnect()
        assertNull(s.pending)
        assertEquals(-1, s.confirmedMode)
        assertEquals(NoiseMode.ADAPTIVE, s.desiredMode)
    }
}
