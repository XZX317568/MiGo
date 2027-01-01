package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.HoldActionSource
import me.hyperpods.bridge.backend.HoldActionValue
import me.hyperpods.bridge.backend.ScopedGestureEdit
import me.hyperpods.bridge.backend.SharedSettingUi
import org.junit.Assert.*
import org.junit.Test

class ScopedGestureEditTest {
    private fun snapshot(f: SessionSettingsControllerTest.Fixture) =
        ControlUiSnapshot(f.sessionId, 0, f.deviceAddress, f.connected, 0, f.controller.settingStatusFields())

    private fun side(f: SessionSettingsControllerTest.Fixture, left: Boolean, action: Int) =
        ScopedGestureEdit.Side(f.deviceAddress, f.sessionId, left, action,
            requireNotNull(HoldActionValue.from(snapshot(f), !left)))

    @Test fun sideEditPreservesTheDisplayedPhoneValueAndEnablesAssistantEvents() {
        for (left in listOf(true, false)) for (other in 0..1) {
            val f = SessionSettingsControllerTest.Fixture()
            f.prefs.saved[if (left) "press_hold_right" else "press_hold_left"] = other
            val edit = side(f, left, 1)
            assertEquals(HoldActionValue(other, HoldActionSource.LOCAL), edit.companion)
            assertEquals(AirPodsResult.OK, f.controller.applyScopedGestureEdit(edit))
            assertEquals(listOf(0x16 to if (left) listOf(if (other == 0) 5 else 1, 1)
                else listOf(1, if (other == 0) 5 else 1)), f.wire.commands)
            assertEquals(listOf(listOf(true, true, true, true)), f.wire.stem)
            assertEquals(other, if (left) f.state.pressHoldRight else f.state.pressHoldLeft)
            assertFalse(f.controller.isSettingReported("press_hold_left"))
        }
    }

    @Test fun shortPressPreservesSameSessionAssistantUntilReportOrPartialWrite() {
        val f = SessionSettingsControllerTest.Fixture()
        fun assistant() = f.controller.applyScopedGestureEdit(ScopedGestureEdit.Actions(f.deviceAddress, f.sessionId, 1, 0))
        assertEquals(AirPodsResult.OK, assistant())
        for (i in 0..2) {
            assertEquals(AirPodsResult.OK, f.controller.setStemPressAction(i, 2))
            assertEquals(listOf(true, true, true, true), f.wire.stem.last())
        }
        f.report(0x16, 5, 5)
        f.controller.setStemPressAction(0, 1)
        assertFalse(f.wire.stem.last().last())
        assertEquals(AirPodsResult.OK, assistant())
        f.wire.stemAccepted = false
        assertEquals(AirPodsResult.ERR_PROTOCOL, assistant())
        f.wire.stemAccepted = true
        f.controller.setStemPressAction(0, 2)
        assertFalse(f.wire.stem.last().last())
    }

    @Test fun expectedMaskAllowsOffUnlessExplicitlyDisabledOrPermissionWriteInFlight() {
        val f = SessionSettingsControllerTest.Fixture()
        f.report(0x1a, 6)
        fun edit(expected: Int, target: Int) = f.controller.applySharedListeningMaskEdit(
            me.hyperpods.bridge.backend.SharedListeningMaskEdit(f.deviceAddress, f.sessionId, expected, target))
        assertEquals(AirPodsResult.ERR_NOT_READY, edit(10, 14))
        assertEquals(AirPodsResult.OK, edit(6, 7))
        f.report(0x34, 2)
        assertEquals(AirPodsResult.ERR_NOT_READY, edit(7, 15))
        assertEquals(AirPodsResult.OK, edit(7, 14))
        f.report(0x1a, 14)
        assertEquals(AirPodsResult.OK, f.controller.setBoolFeature("allow_off", true))
        assertEquals(AirPodsResult.ERR_NOT_READY, edit(14, 6))
        assertEquals(listOf(0x1a to listOf(7), 0x1a to listOf(14), 0x34 to listOf(1)), f.wire.commands)
    }

    @Test fun explicitAssistantPairEnablesHoldEventsButReconnectDoesNotGuessFromPhoneHistory() {
        val f = SessionSettingsControllerTest.Fixture()
        f.prefs.saved["press_hold_right"] = 0
        assertEquals(AirPodsResult.OK, f.controller.applyScopedGestureEdit(side(f, true, 1)))
        val next = side(f, false, 1)
        assertEquals(HoldActionValue(1, HoldActionSource.APPLIED), next.companion)
        assertEquals(AirPodsResult.OK, f.controller.applyScopedGestureEdit(next))
        assertEquals(listOf(true, true, true, true), f.wire.stem.last())
        f.sessionId++
        assertTrue(f.controller.applyHoldAndStemToHeadset())
        assertEquals(listOf(true, true, true, false), f.wire.stem.last())
        assertEquals(2, f.wire.commands.size)
    }

    @Test fun changedCompanionValueOrSourceRequiresReopeningBeforeWriting() {
        val f = SessionSettingsControllerTest.Fixture()
        f.prefs.saved["press_hold_left"] = 1
        val opening = side(f, false, 0)
        f.prefs.saved["press_hold_left"] = 0
        assertEquals(AirPodsResult.ERR_NOT_READY, f.controller.applyScopedGestureEdit(opening))
        f.prefs.saved["press_hold_left"] = 1
        f.report(0x16, 5, 1)
        assertEquals(AirPodsResult.ERR_NOT_READY, f.controller.applyScopedGestureEdit(opening))
        assertEquals(HoldActionSource.CONFIRMED, side(f, false, 0).companion.source)
        f.sessionId++
        assertEquals(AirPodsResult.ERR_NOT_READY, f.controller.applyScopedGestureEdit(opening))
        assertTrue(f.wire.commands.isEmpty())
    }

    @Test fun recalledValueIsExplicitHistoryAndWrongDeviceOrInvalidInputCannotWrite() {
        val f = SessionSettingsControllerTest.Fixture()
        f.report(0x16, 1, 5)
        f.sessionId++
        val edit = side(f, true, 0)
        assertEquals(HoldActionValue(1, HoldActionSource.RECALLED), edit.companion)
        assertEquals(AirPodsResult.ERR_NOT_READY,
            f.controller.applyScopedGestureEdit(edit.copy(address = "11:22:33:44:55:66")))
        assertEquals(AirPodsResult.ERR_INVALID_ARG,
            f.controller.applyScopedGestureEdit(edit.copy(action = 2)))
        assertEquals(AirPodsResult.ERR_INVALID_ARG,
            f.controller.applyScopedGestureEdit(edit.copy(companion = edit.companion.copy(action = -1))))
        assertTrue(f.wire.commands.isEmpty())
        assertEquals(AirPodsResult.OK, f.controller.applyScopedGestureEdit(edit))
        assertEquals(listOf(0x16 to listOf(1, 5)), f.wire.commands)
    }

    @Test fun partialWriteCannotResurrectAnOlderAppliedCompanion() {
        val f = SessionSettingsControllerTest.Fixture()
        assertEquals(AirPodsResult.OK, f.controller.applyScopedGestureEdit(
            ScopedGestureEdit.Actions(f.deviceAddress, f.sessionId, 1, 0)))
        val opening = side(f, false, 1)
        f.wire.stemAccepted = false
        assertEquals(AirPodsResult.ERR_PROTOCOL, f.controller.applyScopedGestureEdit(
            ScopedGestureEdit.Actions(f.deviceAddress, f.sessionId, 0, 1)))
        assertNull(HoldActionValue.from(snapshot(f), true))
        assertNull(HoldActionValue.from(snapshot(f), false))
        val writes = f.wire.commands.size
        assertEquals(AirPodsResult.ERR_NOT_READY, f.controller.applyScopedGestureEdit(opening))
        assertEquals(writes, f.wire.commands.size)
        assertEquals(1, f.prefs.saved["press_hold_left"])
        assertEquals(0, f.prefs.saved["press_hold_right"])
        f.sessionId++
        assertNull(HoldActionValue.from(snapshot(f), true))
        assertNull(HoldActionValue.from(snapshot(f), false))
        f.wire.stemAccepted = true
        assertEquals(AirPodsResult.OK, f.controller.applyScopedGestureEdit(
            ScopedGestureEdit.Actions(f.deviceAddress, f.sessionId, 1, 0)))
        assertEquals(HoldActionValue(1, HoldActionSource.APPLIED), HoldActionValue.from(snapshot(f), true))
        assertEquals(AirPodsResult.OK, f.controller.applyScopedGestureEdit(side(f, false, 1)))
    }

    @Test fun holdValueDoesNotTurnMissingPendingInvalidOrDisconnectedStateIntoAChoice() {
        val f = SessionSettingsControllerTest.Fixture()
        val base = snapshot(f)
        for (fields in listOf(emptyMap(),
            mapOf("setting_press_hold_right_state" to "requested", "setting_press_hold_right_target" to "1"),
            mapOf("setting_press_hold_right_state" to "local", "setting_press_hold_right_local" to "8"),
            mapOf("setting_press_hold_right_state" to "failed", "setting_press_hold_right_confirmed" to "0"))) {
            assertNull(HoldActionValue.from(base.copy(textValues = fields), false))
        }
        f.prefs.saved["press_hold_right"] = 1
        val saved = snapshot(f)
        assertNull(HoldActionValue.from(saved.copy(connected = false), false))
        assertNull(HoldActionValue.from(saved.copy(deviceAddress = ""), false))
        assertNull(HoldActionValue.from(saved.copy(sessionId = 0), false))
        f.settingsAddress = "11:22:33:44:55:66"
        assertNull(HoldActionValue.from(snapshot(f), false))
    }

    @Test fun partialWriteFromPhoneValuesStaysUnusableAfterReconnectUntilACompleteReport() {
        val f = SessionSettingsControllerTest.Fixture()
        f.prefs.saved["press_hold_left"] = 1
        f.prefs.saved["press_hold_right"] = 0
        f.wire.stemAccepted = false
        assertEquals(AirPodsResult.ERR_PROTOCOL,
            f.controller.applyScopedGestureEdit(side(f, false, 1)))
        f.sessionId++
        val afterReconnect = snapshot(f)
        assertEquals("local", afterReconnect.textValues["setting_press_hold_left_state"])
        assertEquals("true", afterReconnect.textValues["setting_press_hold_left_write_failed"])
        for ((setting, savedValue) in listOf("press_hold_left" to 1, "press_hold_right" to 0)) {
            val decoded = SharedSettingUi.from(afterReconnect, setting)
            assertEquals(SharedSettingUi.Phase.LOCAL, decoded.phase)
            assertEquals(savedValue, decoded.intValue())
            assertEquals("setting_value_failed", decoded.statusKey)
            assertFalse(decoded.settled)
            assertFalse(SharedSettingUi.from(afterReconnect, setting,
                expectedAddress = "11:22:33:44:55:66").writeFailed)
        }
        assertNull(HoldActionValue.from(afterReconnect, true))
        assertNull(HoldActionValue.from(afterReconnect, false))
        f.report(0x16, 5, 1)
        assertFalse(SharedSettingUi.from(snapshot(f), "press_hold_left").writeFailed)
        assertEquals(HoldActionValue(1, HoldActionSource.CONFIRMED),
            HoldActionValue.from(snapshot(f), true))
        assertEquals(HoldActionValue(0, HoldActionSource.CONFIRMED),
            HoldActionValue.from(snapshot(f), false))
    }

    @Test fun partialWriteWithoutSavedActionsSurvivesReconnectAsFailureNotAReading() {
        val f = SessionSettingsControllerTest.Fixture()
        f.wire.stemAccepted = false
        assertEquals(AirPodsResult.ERR_PROTOCOL, f.controller.applyScopedGestureEdit(
            ScopedGestureEdit.Actions(f.deviceAddress, f.sessionId, 1, 0)))
        f.sessionId++
        val frame = snapshot(f)
        val setting = SharedSettingUi.from(frame, "press_hold_right")
        assertEquals(SharedSettingUi.Phase.UNKNOWN, setting.phase)
        assertEquals("setting_value_failed", setting.statusKey)
        assertNull(setting.display)
        assertFalse(setting.settled)
        assertFalse(SharedSettingUi.from(frame.copy(deviceAddress = ""), "press_hold_right").writeFailed)
        assertNull(HoldActionValue.from(frame, false))
    }

    @Test fun sessionChangingDuringSideWriteDoesNotSaveOrSendTheFollowup() {
        val f = SessionSettingsControllerTest.Fixture()
        f.prefs.saved["press_hold_left"] = 1
        val edit = side(f, false, 0)
        f.wire.duringSend = { f.sessionId++ }
        assertEquals(AirPodsResult.ERR_PROTOCOL, f.controller.applyScopedGestureEdit(edit))
        assertEquals(mapOf("press_hold_left" to 1, "press_hold_pair_uncertain" to true), f.prefs.saved)
        assertTrue(f.wire.stem.isEmpty())
        assertNull(HoldActionValue.from(snapshot(f), true))
    }

    @Test fun partialWriteStaysUnusableAcrossControllerRecreationAndCompleteRecoveryClearsIt() {
        val f = SessionSettingsControllerTest.Fixture()
        f.prefs.saved["press_hold_left"] = 1
        f.prefs.saved["press_hold_right"] = 0
        f.wire.stemAccepted = false
        assertEquals(AirPodsResult.ERR_PROTOCOL,
            f.controller.applyScopedGestureEdit(side(f, false, 1)))
        fun restart() = SessionSettingsController(f.state, { f.prefs.api }, f.wire, null, Any(), f)
        fun current(controller: SessionSettingsController) =
            snapshot(f).copy(textValues = controller.settingStatusFields())
        val restarted = restart()
        assertNull(HoldActionValue.from(current(restarted), true))
        assertNull(HoldActionValue.from(current(restarted), false))
        f.settingsAddress = "11:22:33:44:55:66"
        assertNull(restarted.settingStatusFields()["setting_press_hold_left_write_failed"])
        f.settingsAddress = f.deviceAddress
        f.wire.stemAccepted = true
        assertEquals(AirPodsResult.OK, restarted.applyScopedGestureEdit(
            ScopedGestureEdit.Actions(f.deviceAddress, f.sessionId, 1, 0)))
        assertFalse(f.prefs.saved.containsKey("press_hold_pair_uncertain"))
        assertEquals(HoldActionValue(1, HoldActionSource.LOCAL),
            HoldActionValue.from(current(restart()), true))
    }

    @Test fun aTargetChangeDuringSendingMarksOnlyTheCapturedDeviceProfile() {
        val f = SessionSettingsControllerTest.Fixture()
        f.prefs.saved["press_hold_left"] = 1
        f.prefs.saved["press_hold_right"] = 0
        val other = SessionSettingsControllerTest.Preferences()
        var selected = f.prefs
        val controller = SessionSettingsController(f.state, { selected.api }, f.wire, null, Any(), f)
        val opening = side(f, false, 1)
        val originalAddress = f.deviceAddress
        f.wire.duringSend = {
            f.deviceAddress = "11:22:33:44:55:66"
            f.settingsAddress = f.deviceAddress
            f.sessionId++
            selected = other
        }
        assertEquals(AirPodsResult.ERR_PROTOCOL, controller.applyScopedGestureEdit(opening))
        assertEquals(true, f.prefs.saved["press_hold_pair_uncertain"])
        assertTrue(other.saved.isEmpty())
        assertNull(controller.settingStatusFields()["setting_press_hold_left_write_failed"])
        f.wire.duringSend = null
        controller.onControlCommandReceived(byteArrayOf(0x09, 0, 0x16, 5, 5, 0, 0))
        assertEquals(true, f.prefs.saved["press_hold_pair_uncertain"])
        f.deviceAddress = originalAddress
        f.settingsAddress = originalAddress
        selected = f.prefs
        assertEquals("true", controller.settingStatusFields()["setting_press_hold_left_write_failed"])
        controller.onControlCommandReceived(byteArrayOf(0x09, 0, 0x16, 5, 1, 0, 0))
        assertFalse(f.prefs.saved.containsKey("press_hold_pair_uncertain"))
    }

    @Test fun unreadPairRequiresBothExplicitChoicesAndRetainsTheLegacySingleSideGuard() {
        val f = SessionSettingsControllerTest.Fixture()
        assertEquals(AirPodsResult.ERR_NOT_READY, f.controller.setPressHoldLeft(1))
        assertTrue(f.wire.commands.isEmpty())
        val edit = ScopedGestureEdit.Actions(f.deviceAddress, f.sessionId, 1, 0)
        assertEquals(AirPodsResult.OK, f.controller.applyScopedGestureEdit(edit))
        assertEquals(listOf(0x16 to listOf(5, 1)), f.wire.commands)
        assertEquals(1, f.state.pressHoldLeft)
        assertEquals(0, f.state.pressHoldRight)
        assertEquals("remembered", f.controller.settingStatusFields()["setting_press_hold_left_state"])
        assertEquals("1", f.controller.settingStatusFields()["setting_press_hold_left_confirmed"])
        assertFalse(f.controller.isSettingReported("press_hold_left"))
        assertEquals(AirPodsResult.ERR_NOT_READY, f.controller.setPressHoldRight(1))
        assertEquals(1, f.wire.commands.size)
    }

    @Test fun staleDisconnectedAndInvalidSelectionsDoNotWrite() {
        val f = SessionSettingsControllerTest.Fixture()
        val edit = ScopedGestureEdit.Actions(f.deviceAddress, f.sessionId, 1, 0)
        assertEquals(AirPodsResult.ERR_INVALID_ARG, f.controller.applyScopedGestureEdit(edit.copy(left = 3)))
        assertEquals(AirPodsResult.ERR_NOT_READY,
            f.controller.applyScopedGestureEdit(edit.copy(address = "11:22:33:44:55:66")))
        f.sessionId++
        assertEquals(AirPodsResult.ERR_NOT_READY, f.controller.applyScopedGestureEdit(edit))
        f.connected = false
        assertEquals(AirPodsResult.ERR_NOT_CONNECTED, f.controller.applyScopedGestureEdit(edit))
        assertTrue(f.wire.commands.isEmpty())
        assertTrue(f.prefs.saved.isEmpty())
    }

    @Test fun aPartialPairWriteDoesNotPersistOrConfirmEitherNewChoice() {
        val f = SessionSettingsControllerTest.Fixture()
        f.prepareCompositeReadbacks()
        f.wire.stemAccepted = false
        assertEquals(AirPodsResult.ERR_PROTOCOL, f.controller.applyScopedGestureEdit(
            ScopedGestureEdit.Actions(f.deviceAddress, f.sessionId, 1, 1)))
        assertEquals(mapOf("press_hold_pair_uncertain" to true), f.prefs.saved)
        assertFalse(f.controller.isSettingReported("press_hold_left"))
        assertFalse(f.controller.isSettingReported("press_hold_right"))
        assertNull(f.controller.settingStatusFields()["setting_press_hold_left_confirmed"])
    }

    @Test fun explicitModesWithoutOffNeedNoUnknownPermissionAndDoNotChangeActions() {
        val f = SessionSettingsControllerTest.Fixture()
        assertEquals(AirPodsResult.OK, f.controller.applyScopedGestureEdit(
            ScopedGestureEdit.Modes(f.deviceAddress, f.sessionId, 6)))
        assertEquals(listOf(0x1a to listOf(6)), f.wire.commands)
        assertTrue(f.wire.stem.isEmpty())
        assertEquals(mapOf("long_press_noise_modes" to 6), f.prefs.saved)
        assertEquals("remembered", f.controller.settingStatusFields()["setting_long_press_modes_state"])
    }

    @Test fun offDefaultsAllowedWhenUnreadAndRejectsExplicitDisallowOrUnsupportedBit() {
        val f = SessionSettingsControllerTest.Fixture()
        fun edit(mask: Int) = ScopedGestureEdit.Modes(f.deviceAddress, f.sessionId, mask)
        assertEquals(AirPodsResult.ERR_INVALID_ARG, f.controller.applyScopedGestureEdit(edit(2)))
        assertEquals(AirPodsResult.ERR_INVALID_ARG, f.controller.applyScopedGestureEdit(edit(16)))
        assertTrue(f.wire.commands.isEmpty())
        assertEquals(AirPodsResult.OK, f.controller.applyScopedGestureEdit(edit(7)))
        f.report(0x34, 2)
        assertEquals(AirPodsResult.ERR_NOT_READY, f.controller.applyScopedGestureEdit(edit(7)))
        assertEquals(AirPodsResult.OK, f.controller.setBoolFeature("allow_off", true))
        assertEquals(AirPodsResult.OK, f.controller.applyScopedGestureEdit(edit(7)))
        assertEquals(3, f.wire.commands.size)
    }
}
