package me.hyperpods.bridge.xposed

import org.junit.Assert.*
import org.junit.Test

class NativeBatteryIconPolicyTest {
    @Test fun chargingUsesTheHostsChargingAssetForEveryValidLevel() {
        for (level in 0..100) {
            // 2026-10-21：0% 单独落 0 这一档。原来 `coerceAtLeast(1)` 把 0 抬成 battery10 ——
            // 文本写「0%」、图标画「还有一格电」，充电时还画 *_charge。
            val bucket = ((level + 9) / 10) * 10
            assertEquals("battery${bucket}_charge", NativeBatteryIconPolicy.drawableName(level, true))
            assertEquals("battery$bucket", NativeBatteryIconPolicy.drawableName(level, false))
        }
        assertEquals("battery0", NativeBatteryIconPolicy.drawableName(0, false))
        assertEquals("battery10", NativeBatteryIconPolicy.drawableName(1, false))
    }
    @Test fun unknownOrInvalidLevelsCannotShowCharging() {
        for (level in listOf(-1, -100, 101, 255)) {
            assertEquals("battery100", NativeBatteryIconPolicy.drawableName(level, true))
        }
    }
    @Test fun rightEarChargingDoesNotLeakToOtherSlots() {
        val names = listOf(100 to false, 66 to true, 99 to false).map {
            NativeBatteryIconPolicy.drawableName(it.first, it.second)
        }
        assertEquals(listOf("battery100", "battery70_charge", "battery100"), names)
    }
}
