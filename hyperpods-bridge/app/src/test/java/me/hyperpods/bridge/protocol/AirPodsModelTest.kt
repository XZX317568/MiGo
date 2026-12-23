package me.hyperpods.bridge.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The model numbers and capability sets were transcribed by hand from LibrePods (via the earlier
 * HyperPods work). I already got AirPods 4 wrong once (A2896… instead of A3053…) purely from
 * memory, and a wrong model number silently hides or shows the wrong rows — so they are pinned
 * here.
 */
class AirPodsModelTest {

    @Test
    fun modelNumbersBelongToExactlyOneModel() {
        val seen = HashMap<String, String>()
        for (m in AirPodsModels.all) {
            for (num in m.modelNumbers) {
                val prev = seen.put(num, m.name)
                assertTrue("型号号 $num 同时属于 ${prev ?: "?"} 和 ${m.name}", prev == null)
            }
        }
    }

    @Test
    fun knownModelsResolveToTheRightName() {
        assertEquals("AirPods 1", AirPodsModels.of("A1523").name)
        assertEquals("AirPods 2", AirPodsModels.of("A2031").name)
        assertEquals("AirPods 3", AirPodsModels.of("A2565").name)
        assertEquals("AirPods 4", AirPodsModels.of("A3053").name)
        assertEquals("AirPods 4 (降噪)", AirPodsModels.of("A3056").name)
        assertEquals("AirPods Pro", AirPodsModels.of("A2084").name)
        assertEquals("AirPods Pro 2", AirPodsModels.of("A2931").name)
        assertEquals("AirPods Pro 2", AirPodsModels.of("A3047").name)
        assertEquals("AirPods Pro 3", AirPodsModels.of("A3063").name)
    }

    /** AirPods 4 / 4 ANC are the ones I got wrong; pin their exact numbers. */
    @Test
    fun airPods4NumbersArePinned() {
        assertEquals(
            listOf("A3053", "A3050", "A3054"),
            AirPodsModels.of("A3053").modelNumbers
        )
        assertEquals(
            listOf("A3056", "A3055", "A3057"),
            AirPodsModels.of("A3056").modelNumbers
        )
    }

    @Test
    fun heartRateIsPro3Only() {
        assertTrue(AirPodsModels.supports("A3063", Capability.HRM))
        assertFalse(AirPodsModels.supports("A2931", Capability.HRM))
        assertFalse(AirPodsModels.supports("A3053", Capability.HRM))
    }

    @Test
    fun ppeIsPro3Only() {
        assertTrue(AirPodsModels.supports("A3063", Capability.PPE))
        assertFalse(AirPodsModels.supports("A2084", Capability.PPE))
    }

    @Test
    fun swipeVolumeIsPro2AndLater() {
        assertTrue(AirPodsModels.supports("A2931", Capability.SWIPE_FOR_VOLUME))
        assertTrue(AirPodsModels.supports("A3063", Capability.SWIPE_FOR_VOLUME))
        assertFalse(AirPodsModels.supports("A2084", Capability.SWIPE_FOR_VOLUME))
        assertFalse(AirPodsModels.supports("A3053", Capability.SWIPE_FOR_VOLUME))
    }

    @Test
    fun crownBelongsOnlyToMaxAcrossTheWholeCatalog() {
        for (model in AirPodsModels.all) {
            assertEquals(model.name, model.overEar && !model.beats, model.supports(Capability.CROWN))
            if (model.overEar) {
                for (capability in listOf(Capability.STEM_CONFIG, Capability.SWIPE_FOR_VOLUME,
                    Capability.ONE_BUD_ANC, Capability.CASE_SPEAKER, Capability.MIC_SELECTION,
                    Capability.HEARING_AID, Capability.HRM)) {
                    assertFalse("${model.name}: $capability", model.supports(capability))
                }
            }
        }
    }

    @Test
    fun hearingAidIsNotOnNonProPairs() {
        assertTrue(AirPodsModels.supports("A2931", Capability.HEARING_AID))
        assertFalse(AirPodsModels.supports("A2565", Capability.HEARING_AID))
        assertFalse(AirPodsModels.supports("A3053", Capability.HEARING_AID))
    }

    /** 没有证据就不放开：未知 / 空型号一个能力都不算支持（只展示真实可用的能力）。 */
    @Test
    fun unknownModelSupportsNothing() {
        for (m in listOf("", "  ", "A0000", "garbage")) {
            val model = AirPodsModels.of(m)
            assertTrue("未知型号 '$m' 的能力集应为空", model.capabilities.isEmpty())
            for (cap in Capability.entries) {
                assertFalse("未知型号 '$m' 不该支持 ${cap.name}", model.supports(cap))
            }
        }
    }

    /**
     * 归一化：型号带空白 / 小写也要认出来 —— 否则一个已知型号会被当成未知
     * （现在"未知"意味着比过去更保守：一行都不显示）。
     */
    @Test
    fun modelLookupNormalisesCaseAndWhitespace() {
        assertEquals("AirPods Pro 2", AirPodsModels.of("  a2931 ").name)
        assertTrue(AirPodsModels.of("a3063").supports(Capability.HRM))
        assertTrue(AirPodsModels.of(" A3056 ").supports(Capability.ADAPTIVE_AUDIO))
    }

    /**
     * 「认得型号」不能等同于「能力非空」：AirPods 1 / 2 是**已知**型号，只是能力集为空。
     * 这是 App 侧「只有型号未知才收通用行」策略的基石 —— AirPods 1 不能被当成未知。
     */
    @Test
    fun legacyModelsAreRecognisedWithoutNoiseControl() {
        assertTrue("AirPods 1 是已知型号", AirPodsModels.isKnown("A1523"))
        assertFalse(AirPodsModels.of("A1523").supports(Capability.LISTENING_MODE))
        assertTrue("AirPods 2 也是已知型号（带空白也要认）", AirPodsModels.isKnown(" a2032 "))
        for (unknown in listOf("", "  ", "A0000", "garbage")) {
            assertFalse("'$unknown' 不是已知型号", AirPodsModels.isKnown(unknown))
        }
    }

    /**
     * The settings screen filters on capability names written as plain strings (it runs in the
     * Settings process and cannot see this module's enums), so a typo would not fail the build —
     * the row would just silently show on every model. Pin the list the UI actually uses.
     */
    @Test
    fun everyCapabilityNameTheUiUsesExists() {
        val names = Capability.entries.map { it.name }.toSet()
        for (used in me.hyperpods.bridge.xposed.UI_CAPABILITY_NAMES) {
            assertTrue("UI 引用了不存在的能力名 $used", used in names)
        }
    }
}