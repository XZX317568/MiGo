package me.hyperpods.bridge.ui

import me.hyperpods.bridge.backend.ControlUiSnapshot
import org.junit.Assert.*
import org.junit.Test

class PeerAudioPresentationTest {
    private val address = "AA:BB:CC:DD:EE:FF"
    private fun snapshot(
        occupancy: String = "remote_media",
        phase: String = "idle",
        flags: Map<String, Boolean> = emptyMap(),
        text: Map<String, String> = emptyMap()
    ) = ControlUiSnapshot(7, 100, address, true, 0,
        mapOf("peer_occupancy" to occupancy, "peer_phase" to phase,
            "peer_generation" to "9") + text,
        mapOf("peer_can_return" to true, "enhancement_entitled" to true,
            "enhancements_paused" to false, "automatic_audio_return" to false) + flags)

    @Test fun localUseAndUnknownOrDisconnectedSessionsDoNotOccupyTheHomePage() {
        for (value in listOf(null, snapshot("local"), snapshot("unknown"),
            snapshot().copy(connected = false), snapshot().copy(sessionId = 0),
            snapshot().copy(deviceAddress = ""))) {
            assertEquals(PeerAudioPresentation.State.HIDDEN, PeerAudioPresentation.from(value).state)
        }
    }

    @Test fun currentAccessOverridesLegacyFlagsAndPauseAlwaysWins() {
        val current = mapOf("system_enhancements_active" to true, "enhancement_entitled" to false)
        assertEquals(PeerAudioPresentation.Action.RETURN, PeerAudioPresentation.from(snapshot(flags = current)).action)
        for (flags in listOf(mapOf("system_enhancements_active" to false),
            current + ("system_enhancements_paused" to true), current + ("enhancements_paused" to true))) {
            assertEquals(PeerAudioPresentation.Action.SETUP, PeerAudioPresentation.from(snapshot(flags = flags)).action)
        }
    }

    @Test fun manualReturnWorksWhenAutomaticReturnIsOff() {
        val current = snapshot(text = mapOf("peer_name" to "客厅 iPad"))
        val view = PeerAudioPresentation.from(current)
        assertEquals(PeerAudioPresentation.State.REMOTE_MEDIA, view.state)
        assertEquals("客厅 iPad", view.peerName)
        assertEquals(PeerAudioPresentation.Action.RETURN, view.action)
        assertTrue(PeerAudioPresentation.canSubmit(view.target!!, current))
        assertEquals("", PeerAudioPresentation.from(snapshot()).peerName)
    }

    @Test fun accessAndPauseRemainDistinctFromAnUnsupportedEarphone() {
        for (current in listOf(
            snapshot(flags = mapOf("enhancement_entitled" to false)),
            snapshot(flags = mapOf("enhancements_paused" to true)),
            snapshot().let { it.copy(booleanValues = it.booleanValues - "enhancement_entitled") }
        )) {
            val view = PeerAudioPresentation.from(current)
            assertEquals(PeerAudioPresentation.State.REMOTE_MEDIA, view.state)
            assertEquals(PeerAudioPresentation.Action.SETUP, view.action)
            assertFalse(PeerAudioPresentation.canSubmit(view.target!!, current))
        }
    }

    @Test fun acceptedRequestAndCallStatesNeverBecomeConfirmedSuccess() {
        val requesting = PeerAudioPresentation.from(snapshot(phase = "requesting"))
        assertEquals(PeerAudioPresentation.State.REQUESTING, requesting.state)
        assertEquals(PeerAudioPresentation.Action.NONE, requesting.action)
        val remoteCall = PeerAudioPresentation.from(snapshot(occupancy = "remote_call", phase = "confirmed"))
        assertEquals(PeerAudioPresentation.State.REMOTE_CALL, remoteCall.state)
        assertEquals(PeerAudioPresentation.Action.NONE, remoteCall.action)
        val localCall = PeerAudioPresentation.from(snapshot(phase = "requesting",
            flags = mapOf("peer_local_call" to true)))
        assertEquals(PeerAudioPresentation.State.LOCAL_CALL, localCall.state)
        assertEquals(PeerAudioPresentation.Action.NONE, localCall.action)
    }

    @Test fun onlyTheProtocolConfirmedPhaseCanPresentSuccess() {
        assertEquals(PeerAudioPresentation.State.CONFIRMED,
            PeerAudioPresentation.from(snapshot("local", "confirmed")).state)
        val failed = PeerAudioPresentation.from(snapshot(phase = "failed"))
        assertEquals(PeerAudioPresentation.State.FAILED, failed.state)
        assertEquals(PeerAudioPresentation.Action.RETURN, failed.action)
        assertEquals(PeerAudioPresentation.Action.NONE,
            PeerAudioPresentation.from(snapshot(phase = "failed",
                flags = mapOf("peer_can_return" to false))).action)
    }

    @Test fun unavailableLocalAudioHasNoReturnOrSuccessAndDoesNotPretendToBeACall() {
        for (phase in listOf("idle", "requesting", "confirmed", "failed")) {
            val current = snapshot(phase = phase, flags = mapOf("peer_local_audio_unavailable" to true))
            val display = PeerAudioPresentation.from(current)
            assertEquals("UNAVAILABLE", display.state.name)
            assertEquals(PeerAudioPresentation.Action.NONE, display.action)
            assertFalse(PeerAudioPresentation.canSubmit(display.target!!, current))
        }
        for (occupancy in listOf("unknown", "local"))
            assertEquals(PeerAudioPresentation.State.HIDDEN, PeerAudioPresentation.from(snapshot(
                occupancy, flags = mapOf("peer_local_audio_unavailable" to true))).state)
        assertEquals(PeerAudioPresentation.State.LOCAL_CALL, PeerAudioPresentation.from(snapshot(
            flags = mapOf("peer_local_audio_unavailable" to true, "peer_local_call" to true))).state)
        assertEquals(PeerAudioPresentation.State.REMOTE_CALL, PeerAudioPresentation.from(snapshot(
            "remote_call", flags = mapOf("peer_local_audio_unavailable" to true))).state)
        assertEquals("old snapshots without the added flag keep their meaning",
            PeerAudioPresentation.Action.RETURN, PeerAudioPresentation.from(snapshot()).action)
    }

    @Test fun renderedCommandsCannotCrossAddressSessionGenerationOrCallBoundaries() {
        val current = snapshot()
        val target = PeerAudioPresentation.from(current).target!!
        assertTrue(PeerAudioPresentation.canSubmit(target.copy(address = address.lowercase()), current))
        val changed = listOf(
            current.copy(deviceAddress = "11:22:33:44:55:66"),
            current.copy(sessionId = 8),
            current.copy(textValues = current.textValues + ("peer_generation" to "10")),
            current.copy(booleanValues = current.booleanValues + ("peer_local_call" to true)),
            current.copy(connected = false),
            current.copy(textValues = current.textValues - "peer_generation"),
            current.copy(textValues = current.textValues + ("peer_generation" to "-1")),
            current.copy(textValues = current.textValues + ("peer_occupancy" to "remote_call"))
        )
        changed.forEach { assertFalse(PeerAudioPresentation.canSubmit(target, it)) }
    }
}
