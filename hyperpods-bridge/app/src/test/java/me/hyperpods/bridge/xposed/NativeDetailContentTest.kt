package me.hyperpods.bridge.xposed

import org.junit.Assert.*
import org.junit.Test

class NativeDetailContentTest {
    @Test fun homeDoesNotMaterializeAnyDetailAndFirstOpenOnlyBuildsItsOwnRows() {
        val content = NativeDetailContent()
        val created = mutableListOf<Pair<String, Any>>()
        for ((key, placement) in ROW_LAYOUT) {
            val page = NativeDetailContent.pageFor(placement.first) ?: continue
            if (key != KEY_FIND_CASE) content.defer(page, key) { created += key to it }
        }
        assertNull(NativeDetailContent.pageFor(SEC_DEVICE))
        assertNull(NativeDetailContent.pageFor(SEC_ABOUT))
        assertTrue(PAGE_CONTENTS.keys.all { content.hasVisibleRows(it) })
        assertTrue(created.isEmpty())
        val tone = Any()
        content.populate("tone", tone)
        content.populate("tone", tone)
        val expected = ROW_LAYOUT.filterValues { it.first in PAGE_CONTENTS.getValue("tone") }.keys
        assertEquals(expected.toList(), created.map { it.first })
        assertTrue(created.all { it.second === tone })
        assertFalse(content.isPending(KEY_MIC))
        assertTrue(content.isPending(KEY_HEAD_GESTURES))
        content.populate("control", Any())
        assertEquals(1, created.count { it.first == KEY_HEAD_GESTURES })
        assertTrue(content.isPending(KEY_CASE_ALERT))
    }

    @Test fun filterWithoutOpeningPreservesCapabilitiesAndDoesNotCountAnEmptyGroup() {
        val content = NativeDetailContent()
        val calls = mutableListOf<String>()
        val group = groupKeyOf(SEC_HEALTH)
        content.defer("experiments", group) { calls += "group" }
        assertFalse(content.hasVisibleRows("experiments"))
        content.defer("experiments", KEY_HEARING_AID_UI) { calls += "row" }
        assertTrue(content.setVisibility(KEY_HEARING_AID_UI, false))
        assertFalse(content.hasVisibleRows("experiments"))
        assertTrue(content.setVisibility(KEY_HEARING_AID_UI, true))
        assertTrue(content.hasVisibleRows("experiments"))
        assertTrue(calls.isEmpty())
        content.populate("experiments", Any())
        assertEquals(listOf("group", "row"), calls)
        assertFalse(content.setVisibility(KEY_HEARING_AID_UI, false))
    }

    @Test fun interruptedBuildCanRetryWithoutDuplicatingRowsAndCloseDropsRemainingWork() {
        val content = NativeDetailContent()
        var attempts = 0
        var groups = 0
        content.defer("adv", groupKeyOf(SEC_ADV)) { groups++ }
        content.defer("adv", KEY_CASE_ALERT) { if (++attempts == 1) error("interrupted") }
        content.defer("call", toggleKey("auto_answer")) { fail("released page") }
        assertTrue(runCatching { content.populate("adv", Any()) }.isFailure)
        assertTrue(content.hasVisibleRows("adv"))
        content.populate("adv", Any())
        assertEquals(1, groups)
        assertEquals(2, attempts)
        content.clear()
        content.expandFlat(Any())
        assertFalse(content.isPending(toggleKey("auto_answer")))
    }

    @Test fun hostAdoptionGroupsAreEarlyAndFlatFallbackIsComplete() {
        val required = setOf(SEC_TONE, SEC_AUTOPLAY, SEC_CASE, SEC_FIND, SEC_CONNECT)
        assertEquals(required, GROUP_TITLES.keys.filter { NativeDetailContent.needsHostGroup(it) }.toSet())
        val content = NativeDetailContent()
        val flat = Any()
        val seen = mutableListOf<String>()
        for (key in listOf(KEY_FIND, KEY_CHIME_VOLUME, KEY_MULTI_DEVICE, KEY_MIC)) {
            content.defer(NativeDetailContent.pageFor(sectionOf(key))!!, key) {
                assertSame(flat, it)
                seen += key
            }
        }
        content.expandFlat(flat)
        content.expandFlat(flat)
        assertEquals(listOf(KEY_FIND, KEY_CHIME_VOLUME, KEY_MULTI_DEVICE, KEY_MIC), seen)
    }
}
