package me.hyperpods.bridge.xposed

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test

/** Verify the actual hub selector targets, not Settings' unrelated ic_mode_adaptive resources. */
class HubCardResourceTest {
    private val module = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
        .first { File(it, "src/main/res").isDirectory }
    private fun paths(name: String): List<String> {
        val dom = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(module, "src/main/res/drawable/$name.xml"))
        val paths = dom.getElementsByTagName("path")
        return (0 until paths.length).map { (paths.item(it) as org.w3c.dom.Element).getAttribute("android:pathData") }
    }
    @Test fun actualAdaptiveSelectorHasIdenticalGeometryAndTwoProperlyPlacedSparkles() {
        val on = paths("hp_hub_adaptive_on")
        assertEquals(on, paths("hp_hub_adaptive_off"))
        assertEquals(4, on.size)
        assertTrue(on[0].startsWith("M14.004,5.744"))
        assertTrue(on[1].startsWith("M13.896,16.87"))
        assertTrue(on[2].startsWith("M24.1,3.5"))
        assertTrue(on[3].startsWith("M20.5,0.9"))
        assertFalse(on.any { it.contains("M49.801,64") || it.contains("M65.801,80") })
        val selector = File(module, "src/main/res/drawable/hp_hub_adaptive_selector.xml").readText()
        assertTrue(selector.contains("@drawable/hp_hub_adaptive_on"))
        assertTrue(selector.contains("@drawable/hp_hub_adaptive_off"))
    }
    @Test fun volumeStatesKeepOneBodyAndUseSlashInsteadOfCross() {
        val all = listOf("mute", "low", "mid", "high").map { paths("hp_hub_volume_$it") }
        assertEquals(1, all.map { it.first() }.distinct().size)
        assertEquals(listOf(2, 2, 3, 4), all.map { it.size })
        assertEquals("M2,3L21,22", all[0][1])
        assertEquals(all[1][1], all[2][1]); assertEquals(all[2].drop(1), all[3].drop(1).take(2))
    }
}
