package me.hyperpods.bridge.ui

import org.junit.Assert.*
import org.junit.Test
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/** Keep the dynamic selection page subscribed, like static setting controls. */
class PressHoldRefreshGuardTest {
    private fun page(): String {
        val text = SourceTree.unit(SourceUnit.MAIN_ACTIVITY)
        return text.substring(text.indexOf("private fun buildPressHoldPage("), text.indexOf("private fun sectionHeader("))
    }
    @Test fun dynamicPageSubscribesOnlyWhileAttached() {
        val p = page()
        assertTrue(p.contains("HpControlBus.Client"))
        assertTrue(p.contains("override fun onAttachedToWindow()"))
        assertTrue(p.contains("HpControlBus.register(this)"))
        assertTrue(p.contains("override fun onDetachedFromWindow()"))
        assertTrue(p.contains("HpControlBus.unregister(this)"))
        assertTrue(p.contains("post { applyState() }"))
    }
    @Test fun eachClickUsesLiveCapabilitiesAndOneMaskWrite() {
        val p = page()
        assertTrue(p.contains("Capability.LISTENING_MODE.name"))
        assertTrue(p.contains("Capability.ADAPTIVE_AUDIO.name"))
        assertTrue(p.contains("if (!listeningOk) 0"))
        assertTrue(p.contains("val current = liveEffectiveMask(gate)"))
        assertTrue(p.contains("HpControlBus.listeningMaskSnapshot()"))
        assertEquals(1, p.split("HpControlBus.applyListeningMask(opening.edit(next))").size - 1)
        assertTrue(p.contains("r.isEnabled = actionEnabled"))
        assertTrue(p.contains("actionIndex = row.choiceIndex()"))
    }
}
