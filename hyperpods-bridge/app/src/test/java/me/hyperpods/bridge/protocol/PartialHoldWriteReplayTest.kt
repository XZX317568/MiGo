package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.AirPodsResult
import org.junit.Assert.*
import org.junit.Test

/** Exercise the real settings owner across two accepted/failed protocol writes. */
class PartialHoldWriteReplayTest {
    private fun fixture() = SessionSettingsControllerTest.Fixture().also {
        it.prepareCompositeReadbacks()
    }

    @Test fun acceptedHoldThenFailedStemCannotSupplyCompanionForOppositeEar() {
        val f = fixture()
        f.wire.stemAccepted = false
        assertEquals(AirPodsResult.ERR_PROTOCOL, f.controller.setPressHoldLeft(1))
        assertEquals(listOf(0x16 to listOf(5, 1)), f.wire.commands)
        assertEquals(mapOf("press_hold_pair_uncertain" to true), f.prefs.saved)
        assertEquals(1, f.prefs.commits)
        assertEquals(0, f.state.pressHoldLeft)
        assertEquals(0, f.state.pressHoldRight)
        val statuses = f.controller.settingStatusFields()
        assertEquals("failed", statuses["setting_press_hold_left_state"])
        assertEquals("failed", statuses["setting_press_hold_right_state"])
        assertFalse(f.controller.isSettingReported("press_hold_left"))
        assertFalse(f.controller.isSettingReported("press_hold_right"))
        assertNull(statuses["setting_press_hold_left_confirmed"])
        assertNull(statuses["setting_press_hold_right_confirmed"])

        f.wire.stemAccepted = true
        assertEquals(AirPodsResult.ERR_NOT_READY, f.controller.setPressHoldRight(1))
        assertEquals(listOf(0x16 to listOf(5, 1)), f.wire.commands)

        // The legacy single-side entry needs a fresh device report as its baseline.
        f.report(0x16, 5, 1)
        assertEquals(AirPodsResult.OK, f.controller.setPressHoldRight(1))
        assertEquals(0x16 to listOf(1, 1), f.wire.commands.last())
        assertEquals(1, f.state.pressHoldLeft)
        assertEquals(1, f.state.pressHoldRight)
    }

    @Test fun acceptedRightThenFailedStemCannotSilentlyResetRightWhenEditingLeft() {
        val f = fixture()
        f.wire.stemAccepted = false
        assertEquals(AirPodsResult.ERR_PROTOCOL, f.controller.setPressHoldRight(1))
        assertEquals(0x16 to listOf(1, 5), f.wire.commands.single())
        f.wire.stemAccepted = true
        assertEquals(AirPodsResult.ERR_NOT_READY, f.controller.setPressHoldLeft(1))
        assertEquals(1, f.wire.commands.size)
        f.report(0x16, 1, 5)
        assertEquals(AirPodsResult.OK, f.controller.setPressHoldLeft(1))
        assertEquals(0x16 to listOf(1, 1), f.wire.commands.last())
    }

    @Test fun rejectedFirstWriteRetainsKnownCompanionAndSkipsStem() {
        val f = fixture()
        f.report(0x16, 1, 5)
        f.wire.accepted = false
        assertEquals(AirPodsResult.ERR_PROTOCOL, f.controller.setPressHoldLeft(1))
        assertTrue(f.wire.stem.isEmpty())
        assertTrue(f.controller.isSettingReported("press_hold_left"))
        assertTrue(f.controller.isSettingReported("press_hold_right"))
        f.wire.accepted = true
        assertEquals(AirPodsResult.OK, f.controller.setPressHoldRight(0))
        assertEquals(0x16 to listOf(5, 5), f.wire.commands.last())
    }

    @Test fun partialFailureCannotChangeIndependentSharedSettingsOrPersistAChoice() {
        val f = fixture()
        f.report(0x01, 2)
        f.report(0x1f, 37)
        val saved = f.prefs.saved.toMap()
        val committed = f.prefs.commits
        f.wire.stemAccepted = false
        assertEquals(AirPodsResult.ERR_PROTOCOL, f.controller.setPressHoldLeft(1))
        assertEquals(saved + ("press_hold_pair_uncertain" to true), f.prefs.saved)
        assertEquals(committed + 1, f.prefs.commits)
        assertEquals(0, f.state.pressHoldLeft)
        assertEquals(0, f.state.pressHoldRight)
        assertEquals(2, f.state.micMode)
        assertEquals(37, f.state.toneVolume)
        assertTrue(f.controller.isSettingReported("mic_mode"))
        assertTrue(f.controller.isSettingReported("chime_volume"))
        assertTrue(f.controller.isSettingReported("eq_mid"))
        assertTrue(f.wire.eq.isEmpty())
    }
}
