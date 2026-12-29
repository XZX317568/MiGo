package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.backend.SharedListeningMaskEdit
import org.junit.Assert.*
import org.junit.Test

class SharedListeningMaskReplayTest {
    private fun fixture() = SessionSettingsControllerTest.Fixture().also {
        it.prepareCompositeReadbacks()
        it.report(0x1a, 7)
        it.prefs.saved.clear()
        it.prefs.commits = 0
    }
    private fun SessionSettingsControllerTest.Fixture.edit(expected: Int = 7, target: Int = 15) =
        SharedListeningMaskEdit(deviceAddress, sessionId, expected, target)

    @Test fun sameSessionInterveningReportRejectsStaleFullMaskWithoutAnyWrite() {
        val f = fixture()
        val edit = f.edit()
        f.report(0x1a, 6)
        val saved = f.prefs.saved.toMap()
        assertEquals(AirPodsResult.ERR_NOT_READY, f.controller.applySharedListeningMaskEdit(edit))
        assertTrue(f.wire.commands.isEmpty())
        assertEquals(saved, f.prefs.saved)
        assertEquals(6, f.state.longPressNoiseModes)
    }

    @Test fun removingOffNeedsNoPermissionReadbackAndDoesNotChangePermission() {
        val f = SessionSettingsControllerTest.Fixture()
        f.report(0x1a, 15)
        assertEquals("unknown", f.controller.settingStatusFields()["setting_allow_off_state"])

        assertEquals(AirPodsResult.OK, f.controller.applySharedListeningMaskEdit(f.edit(15, 14)))

        assertEquals(listOf(0x1a to listOf(14)), f.wire.commands)
        assertEquals("unknown", f.controller.settingStatusFields()["setting_allow_off_state"])
    }

    @Test fun confirmedDisallowNeverSilentlyWritesASmallerMask() {
        val f = fixture()
        f.report(0x34, 2)
        val before = f.prefs.saved.toMap()
        assertEquals(AirPodsResult.ERR_NOT_READY, f.controller.applySharedListeningMaskEdit(f.edit(7, 15)))
        assertTrue(f.wire.commands.isEmpty())
        assertEquals(before, f.prefs.saved)
        f.report(0x34, 1)
        assertEquals(AirPodsResult.OK, f.controller.applySharedListeningMaskEdit(f.edit(7, 15)))
        assertEquals(listOf(0x1a to listOf(15)), f.wire.commands)
    }

    @Test fun matchingReportPreservesUntouchedModesAndAcceptedWriteStaysEditable() {
        val f = fixture()
        assertEquals(AirPodsResult.OK, f.controller.applySharedListeningMaskEdit(f.edit()))
        assertEquals(listOf(0x1a to listOf(15)), f.wire.commands)
        // Write-only firmware keeps the accepted mask editable so 3 or 4 modes can be toggled seamlessly.
        assertEquals(AirPodsResult.OK, f.controller.applySharedListeningMaskEdit(f.edit(15, 14)))
        assertEquals(2, f.wire.commands.size)
        assertEquals(0x1a to listOf(14), f.wire.commands.last())
        assertEquals(0, f.state.pressHoldLeft)
        assertEquals(0, f.state.pressHoldRight)
        assertTrue(f.wire.stem.isEmpty())
        assertTrue(f.wire.eq.isEmpty())
    }

    @Test fun unknownWrongTargetAndInvalidMasksNeverWriteWhileLegacyFullMaskContractStays() {
        val f = fixture()
        val edit = f.edit()
        assertEquals(AirPodsResult.ERR_NOT_READY,
            f.controller.applySharedListeningMaskEdit(edit.copy(address = "00:00:00:00:00:01")))
        assertEquals(AirPodsResult.ERR_NOT_READY,
            f.controller.applySharedListeningMaskEdit(edit.copy(sessionId = 18)))
        assertEquals(AirPodsResult.ERR_INVALID_ARG,
            f.controller.applySharedListeningMaskEdit(edit.copy(expected = 16)))
        assertEquals(AirPodsResult.ERR_INVALID_ARG,
            f.controller.applySharedListeningMaskEdit(edit.copy(target = 0)))
        f.sessionId++
        // A stale sessionId is rejected; current sessionId can keep editing from same-device history.
        assertEquals(AirPodsResult.ERR_NOT_READY, f.controller.applySharedListeningMaskEdit(edit))
        assertTrue(f.wire.commands.isEmpty())
        assertEquals(AirPodsResult.OK, f.controller.applySharedListeningMaskEdit(f.edit(7, 6)))
        assertEquals(0x1a to listOf(6), f.wire.commands.single())
    }
}
