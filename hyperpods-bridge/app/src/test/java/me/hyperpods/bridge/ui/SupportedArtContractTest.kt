package me.hyperpods.bridge.ui

import org.junit.Assert.*
import org.junit.Test

class SupportedArtContractTest {
    @Test fun airPods5ArtUsesEachModelsOriginalPartsWithoutRenumberingWidgets() {
        val art = me.hyperpods.bridge.ui.AppleDeviceArt
        assertEquals(6, art.id("A3531")); assertEquals(7, art.id("A3439"))
        assertEquals(me.hyperpods.bridge.R.drawable.pair_airpods5, art.of("A3531")!!.product)
        assertEquals(me.hyperpods.bridge.R.drawable.pair_airpods5wireless, art.of("A3439")!!.product)
        assertEquals(me.hyperpods.bridge.R.drawable.pair_airpods5_left, art.of("A3532")!!.left)
        assertEquals(me.hyperpods.bridge.R.drawable.pair_airpods5wireless_case, art.of("A3441")!!.case)
        assertNull(art.of("A3454")); assertNull(art.of("A3476"))
        assertEquals(0, art.id("A3479"))
    }
    @Test fun allSupportedConfigurationIdsStayStable() {
        val representatives = listOf("A1523", "A2032", "A2565", "A3053", "A3056", "A3531", "A3439",
            "A2084", "A2931", "A3049", "A3063")
        representatives.forEachIndexed { index, number -> assertEquals(number, index + 1, AppleDeviceArt.id(number)) }
        for (number in listOf("A2096", "A3184", "A3454", "A3157", "A2576", "A3058", "A9999", "")) {
            assertNull(number, AppleDeviceArt.of(number))
            assertEquals(number, 0, AppleDeviceArt.id(number))
        }
    }
}
