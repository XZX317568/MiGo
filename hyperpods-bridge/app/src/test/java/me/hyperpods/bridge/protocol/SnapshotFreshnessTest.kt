package me.hyperpods.bridge.protocol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/** Cold start may restore a display name; battery and identity require current admission. */
class SnapshotFreshnessTest {

    private val src: String
        get() = SourceTree.unit(SourceUnit.PROTOCOL_SESSION)

    @Test
    fun aStaleSnapshotIsNotRestored() {
        // ProtocolSession 不许出现墙钟（DailyPathGuardTest 的同一条纪律）
        assertFalse(src.contains("System.currentTimeMillis()"))
        val init = src.substringAfter("    init {").substringBefore("private fun createPacketDispatcher()")
        assertTrue(init.contains("prefs.getString(KEY_DEVICE_NAME, snapshot.name)"))
        for (cached in listOf("snapshot.left", "snapshot.right", "snapshot.caseBatt", "snapshot.model")) {
            assertFalse("cached state cannot grant current identity or battery: $cached", init.contains(cached))
        }
        assertTrue(init.contains("modelNumber = \"\""))
        assertTrue(init.contains("noiseMode = -1"))
    }

    /** 自适应强度：只有真回读才落盘，是**有意**的设计（见 save 处注释），别改回去。 */
    @Test
    fun adaptiveStrengthPersistenceStaysReportDriven() {
        val f = SessionSettingsControllerTest.Fixture()
        org.junit.Assert.assertEquals(0, f.controller.setAdaptiveAncStrength(75))
        assertFalse(f.prefs.saved.containsKey("adaptive_anc_strength"))
        f.report(0x2e, 41)
        org.junit.Assert.assertEquals(41, f.prefs.saved["adaptive_anc_strength"])
        org.junit.Assert.assertEquals(41, f.state.adaptiveAncStrength)
        org.junit.Assert.assertEquals(1, f.wire.commands.size)
    }
}
