package me.hyperpods.bridge.protocol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [CapabilityGate] 是「这一行要不要显示」的最终判据，所以这里测的是**行为**，不是表里有什么：
 * 型号 / 能力名任一空、未知、非法 → 一律 false；已知型号 → 用 [AirPodsModels] 的集合，不多不少。
 */
class CapabilityGateTest {

    // ── 失败就收起 ────────────────────────────────────────────────────────────

    @Test
    fun unknownOrBlankModelSupportsNothing() {
        for (model in listOf("", "   ", "A0000", "garbage", "zzz")) {
            for (cap in Capability.entries) {
                assertFalse(
                    "未知/空型号 '$model' 不该支持 ${cap.name}",
                    CapabilityGate.supports(model, cap.name)
                )
            }
        }
    }

    @Test
    fun blankOrIllegalCapabilityNameIsFalseEvenOnACapableModel() {
        val model = "A3063" // AirPods Pro 3：能力最全的一只
        for (name in listOf("", "   ", "bogus", "hrm", "Hrm", "HRM_", "LISTENING", "HR M")) {
            assertFalse(
                "非法/空能力名 '$name' 必须 false（不许猜）",
                CapabilityGate.supports(model, name)
            )
        }
    }

    // ── 已知型号：不多推一个能力 ─────────────────────────────────────────────

    @Test
    fun knownModelUsesExactlyItsCapabilitySet() {
        for (model in AirPodsModels.all) {
            val sample = model.modelNumbers.first()
            for (cap in Capability.entries) {
                assertTrue(
                    "${model.name} 的 ${cap.name} 判定与模型集合不一致",
                    CapabilityGate.supports(sample, cap.name) == model.supports(cap)
                )
            }
        }
    }

    @Test
    fun realExamplesMatchTheModelTable() {
        assertTrue(CapabilityGate.supports("A3063", "HRM"))                 // Pro 3 有心率
        assertFalse(CapabilityGate.supports("A2931", "HRM"))                // Pro 2 没有心率
        assertTrue(CapabilityGate.supports("A2931", "LISTENING_MODE"))
        assertFalse(CapabilityGate.supports("A1523", "LISTENING_MODE"))     // AirPods 1 连 ANC 都没有
        assertFalse(CapabilityGate.supports("A3053", "ADAPTIVE_AUDIO"))     // AirPods 4（非降噪）
        assertTrue(CapabilityGate.supports("A3056", "ADAPTIVE_AUDIO"))      // AirPods 4（降噪）
    }

    @Test
    fun capabilityNameLookupIsStrict() {
        assertSame(Capability.HRM, CapabilityGate.capabilityOf("HRM"))
        assertSame(Capability.HRM, CapabilityGate.capabilityOf(" HRM ")) // 容忍首尾空格
        assertNull(CapabilityGate.capabilityOf("hrm"))                   // 不做大小写折叠
        assertNull(CapabilityGate.capabilityOf(""))
        assertNull(CapabilityGate.capabilityOf("nope"))
    }
}