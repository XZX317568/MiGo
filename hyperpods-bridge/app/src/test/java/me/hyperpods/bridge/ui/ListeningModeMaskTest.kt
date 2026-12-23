package me.hyperpods.bridge.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「按住 AirPods」页的位掩码闸门(纯策略)。
 *
 * 与 protocol 侧 `LongPressMaskPolicy.gate` 同一口径:界面把**服务端/型号支持之外**的位
 * (隐藏的 Off、型号不支持的自适应)在读取与每次点击时都清掉,再按"实际支持的位数"判至少两位。
 * 没有这道闸,界面会拿一个含隐藏位的掩码去数"至少两个",点下去才被服务端拒绝。
 */
class ListeningModeMaskTest {

    private val all = ListeningModeMask.OFF or ListeningModeMask.ANC or
        ListeningModeMask.TRANSPARENCY or ListeningModeMask.ADAPTIVE

    @Test
    fun supportedMaskUnionsTheGivenBits() {
        assertEquals(
            ListeningModeMask.TRANSPARENCY or ListeningModeMask.ANC,
            ListeningModeMask.supportedMask(listOf(ListeningModeMask.TRANSPARENCY, ListeningModeMask.ANC))
        )
        assertEquals(0, ListeningModeMask.supportedMask(emptyList()))
    }

    @Test
    fun gateDropsOffWhenAllowOffIsFalse() {
        assertEquals(0x0E, ListeningModeMask.gate(all, allowOff = false, supportedMask = all))
        assertEquals(0x0F, ListeningModeMask.gate(all, allowOff = true, supportedMask = all))
    }

    @Test
    fun gateDropsBitsTheModelDoesNotSupport() {
        // 没有 ADAPTIVE_AUDIO 的型号:0x08 被清掉。
        val supported = ListeningModeMask.OFF or ListeningModeMask.ANC or ListeningModeMask.TRANSPARENCY
        assertEquals(0x07, ListeningModeMask.gate(all, allowOff = true, supportedMask = supported))
        // 自适应 + Off 且 allow_off=false → 只剩自适应一位,计数为 1。
        val onlyAdaptive = ListeningModeMask.ADAPTIVE or ListeningModeMask.OFF
        val noOff = ListeningModeMask.ADAPTIVE
        assertEquals(noOff, ListeningModeMask.gate(onlyAdaptive, allowOff = false, supportedMask = all))
        assertEquals(1, ListeningModeMask.countSupported(ListeningModeMask.gate(onlyAdaptive, false, all), all))
    }

    @Test
    fun countSupportedIgnoresHiddenBits() {
        // 掩码里有 Off(被 allow_off 隐藏)+ 两个支持位:计数只看支持位。
        val supported = ListeningModeMask.ANC or ListeningModeMask.TRANSPARENCY
        assertEquals(2, ListeningModeMask.countSupported(0x0F, supported))
        assertEquals(4, ListeningModeMask.count(0x0F)) // 老口径:把隐藏位也算进去,正是要避免的
    }

    @Test
    fun isUsableRequiresTwoSupportedBits() {
        val supported = ListeningModeMask.OFF or ListeningModeMask.ANC or ListeningModeMask.TRANSPARENCY
        assertTrue(ListeningModeMask.isUsable(ListeningModeMask.ANC or ListeningModeMask.TRANSPARENCY, supported))
        assertFalse(ListeningModeMask.isUsable(ListeningModeMask.ANC, supported))
        // 含不支持位 → 不可用(即便位数够)。
        assertFalse(ListeningModeMask.isUsable(ListeningModeMask.ANC or ListeningModeMask.ADAPTIVE, supported))
    }

    /**
     * 耳机没连 / 型号未知时不支持 LISTENING_MODE → 界面把 supportedMask 取 0,
     * 于是任何掩码过闸后都是 0:没有可点的模式,也没有"至少两位"的假象。
     */
    @Test
    fun unknownModelSupportCollapsesEverythingToZero() {
        assertEquals(0, ListeningModeMask.gate(all, allowOff = true, supportedMask = 0))
        assertFalse(ListeningModeMask.isUsable(0, supportedMask = 0))
        assertEquals(0, ListeningModeMask.countSupported(all, supportedMask = 0))
    }
}
