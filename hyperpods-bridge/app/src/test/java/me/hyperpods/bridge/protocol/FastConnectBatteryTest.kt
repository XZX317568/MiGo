package me.hyperpods.bridge.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FastConnectBatteryTest {

    /**
     * The ROM's own funnel drops an all-unknown report with
     * `notifyAndSaveBattery:data is not contains valid battery.` — sending one would only make the
     * host look busy while the sheet stays empty.
     */
    @Test fun aReportWithThreeUnknownSlotsIsNeverSent() {
        assertFalse(FastConnectBattery.hasReading(-1, -1, -1))
        assertFalse(FastConnectBattery.hasReading(101, -1, -1))
        assertFalse(FastConnectBattery.hasReading(-2, -3, -4))
    }

    /** A case-only reading is legitimate (both buds inside, levels unreadable) and must go through. */
    @Test fun oneKnownSlotIsEnoughIncludingTheCase() {
        assertTrue(FastConnectBattery.hasReading(0, -1, -1))
        assertTrue(FastConnectBattery.hasReading(-1, 100, -1))
        assertTrue(FastConnectBattery.hasReading(-1, -1, 46))
    }

    @Test fun levelsOutsideTheDisplayRangeBecomeUnknown() {
        assertEquals(-1, FastConnectBattery.level(-1))
        assertEquals(-1, FastConnectBattery.level(101))
        assertEquals(-1, FastConnectBattery.level(Int.MIN_VALUE))
        assertEquals(0, FastConnectBattery.level(0))
        assertEquals(100, FastConnectBattery.level(100))
    }

    /**
     * The mask is the low nibble of the ROM's `state` word and of its `mChargeStatus`: left is bit
     * 0, right bit 1, case bit 2. Verified against the ROM's own decoder
     * (`BLEBatteryHelper.updateBatteryInfo`, which sets bit 0 for component 4, bit 1 for component
     * 2 and bit 2 for component 8).
     */
    @Test fun theChargeMaskKeepsTheRomSlotOrder() {
        assertEquals(0, FastConnectBattery.chargeMask(false, false, false))
        assertEquals(1, FastConnectBattery.chargeMask(true, false, false))
        assertEquals(2, FastConnectBattery.chargeMask(false, true, false))
        assertEquals(4, FastConnectBattery.chargeMask(false, false, true))
        assertEquals(7, FastConnectBattery.chargeMask(true, true, true))
        assertEquals(5, FastConnectBattery.chargeMask(true, false, true))
    }

    /** The channel is the same shape as the identity channel: send to the host, gate on the sender. */
    @Test fun theChannelIsAddressedToTheFastConnectHost() {
        assertEquals("com.xiaomi.bluetooth", FastConnectBattery.HOST)
        assertEquals(me.hyperpods.bridge.ModuleContract.A2DP_CONTROL_PERMISSION, FastConnectBattery.SENDER_PERMISSION)
        assertEquals("me.hyperpods.bridge.action.FAST_CONNECT_BATTERY", FastConnectBattery.ACTION)
    }
}
