package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.backend.ScopedBooleanEdit
import org.junit.Assert.*
import org.junit.Test

class ScopedBooleanSettingTest {
    @Test fun writesRequestOneRefreshWithoutInventingAnAcknowledgement() {
        for ((id, opcode) in listOf("adaptive_volume" to 0x26, "conversation" to 0x28)) {
            val f = SessionSettingsControllerTest.Fixture()
            f.report(opcode, 1)
            val edit = ScopedBooleanEdit(f.deviceAddress, f.sessionId, id, false)
            assertEquals(AirPodsResult.OK, f.controller.applyScopedBooleanEdit(edit))
            val prefix = "setting_${id}_"
            val sent = f.controller.settingStatusFields()
            assertEquals("remembered", sent[prefix + "state"])
            assertEquals("a", sent[prefix + "recalled"])
            assertEquals("false", sent[prefix + "confirmed"])
            assertNull(sent[prefix + "target"])
            assertNull(sent[prefix + "accepted_current"])
            assertFalse(f.controller.isSettingReported(id))
            assertEquals(1, f.wire.notifications)
            assertEquals(listOf(opcode to listOf(2)), f.wire.commands)
            // A contrary report wins over local history, without replaying the setting.
            f.report(opcode, 1)
            assertEquals("confirmed", f.controller.settingStatusFields()[prefix + "state"])
            assertEquals("true", f.controller.settingStatusFields()[prefix + "confirmed"])
            assertEquals(1, f.wire.commands.size)
            assertEquals(1, f.wire.notifications)
        }
    }

    @Test fun unsuccessfulOrSupersededWritesDoNotTriggerARefresh() {
        val f = SessionSettingsControllerTest.Fixture()
        f.wire.accepted = false
        assertEquals(AirPodsResult.ERR_PROTOCOL, f.controller.setAdaptiveVolume(false))
        assertEquals("failed", f.controller.settingStatusFields()["setting_adaptive_volume_state"])
        f.wire.accepted = true
        f.wire.duringSend = { f.sessionId++ }
        assertNotEquals(AirPodsResult.OK, f.controller.setConversational(true))
        assertEquals(0, f.wire.notifications)
        assertFalse(f.controller.isSettingReported("conversation"))
    }

    @Test fun delayedSwitchWritesCannotReachReplacementEarbuds() {
        val f = SessionSettingsControllerTest.Fixture()
        for (id in listOf("ear_detection", "hearing_aid", "in_case_tone", "hrm")) {
            val edit = ScopedBooleanEdit(f.deviceAddress, f.sessionId + 1, id, true)
            assertEquals(AirPodsResult.ERR_SUPERSEDED, f.controller.applyScopedBooleanEdit(edit))
        }
        assertTrue(f.wire.commands.isEmpty())
    }

    @Test fun bothSettingsRejectOldPhysicalTargetsAndPreserveNormalAndLegacyWrites() {
        for ((id, opcode) in listOf("adaptive_volume" to 0x26, "conversation" to 0x28)) {
            val f = SessionSettingsControllerTest.Fixture()
            val edit = ScopedBooleanEdit(f.deviceAddress, f.sessionId, id, true)
            f.sessionId++
            assertEquals(AirPodsResult.ERR_SUPERSEDED, f.controller.applyScopedBooleanEdit(edit))
            f.sessionId = edit.sessionId
            f.deviceAddress = "AA:BB:CC:DD:EE:01"
            assertEquals(AirPodsResult.ERR_SUPERSEDED, f.controller.applyScopedBooleanEdit(edit))
            assertTrue(f.wire.commands.isEmpty())
            f.deviceAddress = edit.address
            assertEquals(AirPodsResult.OK, f.controller.applyScopedBooleanEdit(edit))
            assertEquals(listOf(opcode to listOf(1)), f.wire.commands)
            val legacy = if (id == "adaptive_volume") f.controller.setAdaptiveVolume(false) else f.controller.setConversational(false)
            assertEquals(AirPodsResult.OK, legacy)
            assertEquals(opcode to listOf(2), f.wire.commands.last())
        }
    }
}
