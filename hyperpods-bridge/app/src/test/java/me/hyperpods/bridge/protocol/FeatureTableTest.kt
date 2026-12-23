package me.hyperpods.bridge.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the two tables that decide which AACP command a settings row sends.
 *
 * These ids came from LibrePods' control_commands.md (extracted from an iOS 19.1 beta Bluetooth
 * stack), transcribed by hand. A wrong id does not fail loudly — it silently sends a *different*
 * setting to the user's earbuds — so the mapping is pinned here.
 */
class FeatureTableTest {

    /** id -> expected AACP command byte, from librepods/docs/control_commands.md */
    private val boolCommands = mapOf(
        "software_mute" to 0x27,
        "sleep_detection" to 0x35,
        "auto_answer" to 0x1E,
        "one_bud_anc" to 0x1B,
        "siri_multitone" to 0x32,
        "hearing_assist" to 0x33,
        "volume_swipe" to 0x25,
        "hrm" to 0x30,
        "ppe" to 0x37,
        "allow_off" to 0x34,
        "dynamic_end_of_charge" to 0x3B,
        "hps_gain_swipe" to 0x2F,
        "system_siri_message" to 0x3C
    )

    private val choiceCommands = mapOf(
        "double_click_interval" to 0x17,
        "click_hold_interval" to 0x18,
        "volume_swipe_interval" to 0x23,
        "crown_rotation" to 0x1C
    )

    @Test
    fun everyBoolFeatureMapsToItsDocumentedCommand() {
        for ((id, expected) in boolCommands) {
            val f = BoolFeature.byId(id)
            assertNotNull("BoolFeature 表里没有 $id", f)
            assertEquals(
                "$id 的 AACP 命令不对",
                expected.toByte(),
                f!!.cmd.value.toInt().toByte()
            )
        }
        assertEquals(
            "BoolFeature 表里有文档外的条目",
            boolCommands.size,
            BoolFeature.entries.size
        )
    }

    @Test
    fun everyChoiceFeatureMapsToItsDocumentedCommand() {
        for ((id, expected) in choiceCommands) {
            val f = ChoiceFeature.byId(id)
            assertNotNull("ChoiceFeature 表里没有 $id", f)
            assertEquals(
                "$id 的 AACP 命令不对",
                expected.toByte(),
                f!!.cmd.value.toInt().toByte()
            )
        }
        assertEquals(
            "ChoiceFeature 表里有文档外的条目",
            choiceCommands.size,
            ChoiceFeature.entries.size
        )
    }

    @Test
    fun idsAndPrefKeysAreUnique() {
        val boolIds = BoolFeature.entries.map { it.id }
        assertEquals("BoolFeature id 重复", boolIds.size, boolIds.toSet().size)
        val boolKeys = BoolFeature.entries.map { it.prefKey }
        assertEquals("BoolFeature prefs key 重复", boolKeys.size, boolKeys.toSet().size)

        val choiceIds = ChoiceFeature.entries.map { it.id }
        assertEquals("ChoiceFeature id 重复", choiceIds.size, choiceIds.toSet().size)
    }

    @Test
    fun anUnknownIdIsRejectedRatherThanGuessed() {
        assertNull(BoolFeature.byId("no_such_feature"))
        assertNull(ChoiceFeature.byId("no_such_feature"))
        assertNull(BoolFeature.byId(""))
    }

    /** Only the wire values LibrePods documented: 0/1/2, and the crown pair 1/2. */
    @Test
    fun valueListsStayInsideTheDocumentedRange() {
        for (f in ChoiceFeature.entries) {
            assertTrue("$f 有空值域", f.values.isNotEmpty())
            for (v in f.values) {
                assertTrue(
                    "${f.id} 的值 0x${v.toString(16)} 不在 0x00..0x03 内",
                    v in 0x00..0x03
                )
            }
            assertTrue(
                "${f.id} 的 defaultIndex 越界",
                f.defaultIndex in f.values.indices
            )
            assertNotNull("${f.id} 的默认下标取不到值", f.valueAt(f.defaultIndex))
        }
    }

    /** The crown default must be protocol 0x02, not the raw "0 means default" of the others. */
    @Test
    fun crownRotationDefaultsToTheSystemsOwnDirection() {
        val crown = ChoiceFeature.byId("crown_rotation")
        assertNotNull(crown)
        assertEquals(0x02, crown!!.valueAt(crown.defaultIndex))
    }

    @Test
    fun intervalFeaturesUseDefaultSlowerSlowest() {
        for (id in listOf("double_click_interval", "click_hold_interval", "volume_swipe_interval")) {
            val f = ChoiceFeature.byId(id)!!
            assertEquals("$id 的默认应为协议 0x00", 0x00, f.valueAt(f.defaultIndex))
            assertEquals("$id 应有三档", 3, f.values.size)
        }
    }

    @Test
    fun valueAtRefusesOutOfRangeIndexes() {
        val f = ChoiceFeature.byId("double_click_interval")!!
        assertNull(f.valueAt(-1))
        assertNull(f.valueAt(f.values.size))
    }
}