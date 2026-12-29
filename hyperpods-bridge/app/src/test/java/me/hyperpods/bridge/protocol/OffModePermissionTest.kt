package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.AirPodsResult
import org.junit.Assert.*
import org.junit.Test

class OffModePermissionTest {
    @Test fun allowedDoesNotSendAnExtraCommand() {
        assertEquals(0, OffModePermission.ensure(true, { error("unexpected write") }, { true }))
    }
    @Test fun unknownDefaultsToAllowedWithoutWritingThePermission() {
        var writes = 0
        assertEquals(AirPodsResult.OK,
            OffModePermission.ensure(null, { writes++; 0 }, { true }))
        assertEquals(0, writes)
    }
    @Test fun legacyRestrictionIsEnabledOnce() {
        var writes = 0
        assertEquals(0, OffModePermission.ensure(false, { writes++; 0 }, { true }))
        assertEquals(1, writes)
    }
    @Test fun failureIsReturnedAndNotRetried() {
        var writes = 0
        assertEquals(AirPodsResult.ERR_PROTOCOL,
            OffModePermission.ensure(false, { writes++; AirPodsResult.ERR_PROTOCOL }, { true }))
        assertEquals(1, writes)
    }
    @Test fun disconnectedDoesNotWrite() {
        assertEquals(AirPodsResult.ERR_NOT_CONNECTED,
            OffModePermission.ensure(false, { error("unexpected write") }, { false }))
    }
    @Test fun sessionChangeDuringPermissionWriteRejectsTheModeIntent() {
        var live = true
        assertEquals(AirPodsResult.ERR_NOT_CONNECTED,
            OffModePermission.ensure(false, { live = false; 0 }, { live }))
    }
}
