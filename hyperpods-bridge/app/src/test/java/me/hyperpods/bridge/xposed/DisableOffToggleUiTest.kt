package me.hyperpods.bridge.xposed

import org.junit.Assert.*
import org.junit.Test

class DisableOffToggleUiTest {
    @Test fun restrictionSwitchIsNoLongerExposed() {
        assertFalse(BOOL_TOGGLE_UI.any { it.id == "allow_off" })
    }
    @Test fun remainingToggleMappingsRoundTrip() {
        for (row in BOOL_TOGGLE_UI) for (checked in listOf(false, true)) {
            assertEquals(checked, row.checkedValue(row.deviceValue(checked)))
            assertEquals(checked, row.deviceValue(checked))
        }
    }
}
