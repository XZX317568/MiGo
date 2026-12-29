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
        assertEquals(AirPodsResult.ERR_NOT_READY, f.controller.applyScopedToneEdit(edit))
        assertTrue(f.wire.commands.isEmpty())
        f.report(0x1f, 40)
        f.prefs.saved.clear()
        f.wire.accepted = false
        assertEquals(AirPodsResult.ERR_PROTOCOL, f.controller.applyScopedToneEdit(edit))
        assertTrue(f.prefs.saved.isEmpty())
        f.wire.accepted = true
        assertEquals(AirPodsResult.OK, f.controller.setToneVolume(35))
        assertEquals(35, f.state.toneVolume)
    }

    @Test fun defaultHistoryAndUnchangedToneNeverWriteOrRefresh() {
        val f = SessionSettingsControllerTest.Fixture()
        fun apply(value: Int) = f.controller.applyScopedToneEdit(ScopedToneEdit(f.deviceAddress, f.sessionId, value))
        assertEquals(AirPodsResult.ERR_NOT_READY, apply(75))
        f.report(0x1f, 40)
        assertEquals(AirPodsResult.OK, apply(40))
        f.sessionId++
        val before = f.prefs.saved.toMap()
        assertEquals(AirPodsResult.ERR_NOT_READY, apply(75))
        assertTrue(f.wire.commands.isEmpty())
        assertEquals(before, f.prefs.saved)
    }

    @Test fun currentScopeWritesOnlyEarbudChimeAndWaitsForReadback() {
        val f = SessionSettingsControllerTest.Fixture()
        f.report(0x1f, 40)
        val edit = ScopedToneEdit(f.deviceAddress.lowercase(), f.sessionId, 80)
        assertEquals(AirPodsResult.OK, f.controller.applyScopedToneEdit(edit))
        assertEquals(listOf(0x1f to listOf(80)), f.wire.commands)
        assertEquals(80, f.state.toneVolume)
        assertEquals(80, f.prefs.saved[ProtocolSession.KEY_TONE_VOLUME])
        assertEquals("requested", f.controller.settingStatusFields()["setting_chime_volume_state"])
        assertEquals("40", f.controller.settingStatusFields()["setting_chime_volume_confirmed"])
        f.report(0x1f, 80)
        assertEquals("confirmed", f.controller.settingStatusFields()["setting_chime_volume_state"])
        assertEquals("80", f.controller.settingStatusFields()["setting_chime_volume_confirmed"])
    }
}
