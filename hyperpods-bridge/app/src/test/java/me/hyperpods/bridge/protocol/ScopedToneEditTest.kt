package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.backend.ScopedToneEdit
import org.junit.Assert.*
import org.junit.Test

class ScopedToneEditTest {
    @Test fun stalePhysicalSessionCannotSendOrSaveTone() {
        val f = SessionSettingsControllerTest.Fixture()
        val opening = ScopedToneEdit(f.deviceAddress, f.sessionId, 80)
        f.sessionId++
        assertEquals(AirPodsResult.ERR_NOT_READY, f.controller.applyScopedToneEdit(opening))
        assertTrue(f.wire.commands.isEmpty())
        assertTrue(f.prefs.saved.isEmpty())
        assertEquals(0, f.starts)
    }

    @Test fun staleAddressAndInvalidValueCannotSendOrSaveTone() {
        val f = SessionSettingsControllerTest.Fixture()
        val opening = ScopedToneEdit(f.deviceAddress, f.sessionId, 80)
        assertEquals(AirPodsResult.ERR_NOT_READY,
            f.controller.applyScopedToneEdit(opening.copy(address = "00:11:22:33:44:55")))
        assertEquals(AirPodsResult.ERR_INVALID_ARG,
            f.controller.applyScopedToneEdit(opening.copy(target = 101)))
        assertTrue(f.wire.commands.isEmpty())
        assertTrue(f.prefs.saved.isEmpty())
    }

    @Test fun scopedToneKeepsReadinessFailureAndLegacySetterContracts() {
        val f = SessionSettingsControllerTest.Fixture()
        val edit = ScopedToneEdit(f.deviceAddress, f.sessionId, 80)
        f.controlReady = false
        assertEquals(AirPodsResult.ERR_NOT_READY, f.controller.applyScopedToneEdit(edit))
        f.connected = false
        assertEquals(AirPodsResult.ERR_NOT_CONNECTED, f.controller.applyScopedToneEdit(edit))
        assertTrue(f.wire.commands.isEmpty())
        f.connected = true
        f.controlReady = true
        f.wire.accepted = false
        assertEquals(AirPodsResult.ERR_PROTOCOL, f.controller.applyScopedToneEdit(edit))
        assertTrue(f.prefs.saved.isEmpty())
        f.wire.accepted = true
        assertEquals(AirPodsResult.OK, f.controller.setToneVolume(35))
        assertEquals(35, f.state.toneVolume)
    }

    @Test fun currentScopeWritesOnlyEarbudChimeAndWaitsForReadback() {
        val f = SessionSettingsControllerTest.Fixture()
        val edit = ScopedToneEdit(f.deviceAddress.lowercase(), f.sessionId, 80)
        assertEquals(AirPodsResult.OK, f.controller.applyScopedToneEdit(edit))
        assertEquals(listOf(0x1f to listOf(80)), f.wire.commands)
        assertEquals(80, f.state.toneVolume)
        assertEquals(80, f.prefs.saved[ProtocolSession.KEY_TONE_VOLUME])
        assertEquals("requested", f.controller.settingStatusFields()["setting_chime_volume_state"])
        assertNull(f.controller.settingStatusFields()["setting_chime_volume_confirmed"])
        f.report(0x1f, 80)
        assertEquals("confirmed", f.controller.settingStatusFields()["setting_chime_volume_state"])
        assertEquals("80", f.controller.settingStatusFields()["setting_chime_volume_confirmed"])
    }
}
