package me.hyperpods.bridge.backend

import java.util.Collections
import org.junit.Assert.*
import org.junit.Test

class ControlUiSnapshotTest {
    private val version = ControlSnapshotVersion("service", 5)
    private fun snapshot(text: Map<String, String> = linkedMapOf("status" to "ready", "missing" to ""),
        booleans: Map<String, Boolean> = linkedMapOf("ear_detection" to false),
        ints: Map<String, Int> = linkedMapOf("battery_left" to -1, "battery_right" to 0),
        toggles: Map<String, Boolean> = linkedMapOf("allow_off" to false),
        choices: Map<String, Int> = linkedMapOf("microphone" to -1)) =
        ControlUiSnapshot(17, 123, "02:11:22:33:44:55", true, 0, text, booleans, ints, toggles, choices, version)

    @Test fun constructionOwnsAllFiveMapsEvenWhenInputsAreReadOnlyViews() {
        val text = linkedMapOf("status" to "ready", "missing" to "")
        val booleans = linkedMapOf("ear_detection" to false)
        val ints = linkedMapOf("battery_left" to -1, "battery_right" to 0)
        val toggles = linkedMapOf("allow_off" to false)
        val choices = linkedMapOf("microphone" to -1)
        val captured = snapshot(Collections.unmodifiableMap(text), Collections.unmodifiableMap(booleans),
            Collections.unmodifiableMap(ints), Collections.unmodifiableMap(toggles), Collections.unmodifiableMap(choices))
        text.clear(); booleans.clear(); ints.clear(); toggles.clear(); choices.clear()
        assertEquals(mapOf("status" to "ready", "missing" to ""), captured.textValues)
        assertEquals(mapOf("ear_detection" to false), captured.booleanValues)
        assertEquals(mapOf("battery_left" to -1, "battery_right" to 0), captured.intValues)
        assertEquals(mapOf("allow_off" to false), captured.toggles)
        assertEquals(mapOf("microphone" to -1), captured.choices)
        assertEquals(listOf("status", "missing"), captured.textValues.keys.toList())
        assertFalse(captured.booleanValues.containsKey("conversation"))
    }

    @Test fun copiedMapsAndTheirCollectionViewsRemainImmutable() {
        val original = snapshot()
        for (value in listOf(original, original.copy(), original.copy(sessionId = 18),
                original.serviceValues("changing", true))) {
            unchangedByMutations(value.textValues, "status", "changed")
            unchangedByMutations(value.booleanValues, "ear_detection", true)
            unchangedByMutations(value.intValues, "battery_left", 99)
            unchangedByMutations(value.toggles, "allow_off", true)
            unchangedByMutations(value.choices, "microphone", 2)
        }
    }

    @Test fun equalReplacementMapsAreCopiedAndCannotMutateEitherSnapshot() {
        val original = snapshot()
        val text = original.textValues.toMutableMap()
        val booleans = original.booleanValues.toMutableMap()
        val ints = original.intValues.toMutableMap()
        val toggles = original.toggles.toMutableMap()
        val choices = original.choices.toMutableMap()
        val next = original.copy(textValues = Collections.unmodifiableMap(text), booleanValues = booleans,
            intValues = ints, toggles = toggles, choices = choices)
        text["status"] = "changed"; booleans.clear(); ints.clear(); toggles.clear(); choices.clear()
        assertEquals(original.textValues, next.textValues)
        assertEquals(original.booleanValues, next.booleanValues)
        assertEquals(original.intValues, next.intValues)
        assertEquals(original.toggles, next.toggles)
        assertEquals(original.choices, next.choices)
        unchangedByMutations(next.textValues, "status", "changed")
    }

    @Test fun metadataAndSingleFieldUpdatesReuseOnlyOwnedUnchangedMaps() {
        val original = snapshot()
        val next = original.copy(sessionId = 18, capturedAtElapsedMs = 456, deviceAddress = "other",
            connected = false, linkState = 2, version = null)
        assertEquals(18L, next.sessionId); assertEquals(456L, next.capturedAtElapsedMs)
        assertEquals("other", next.deviceAddress); assertFalse(next.connected)
        assertEquals(2, next.linkState); assertNull(next.version)
        assertSame(original.textValues, next.textValues)
        assertSame(original.booleanValues, next.booleanValues)
        assertSame(original.intValues, next.intValues)
        assertSame(original.toggles, next.toggles)
        assertSame(original.choices, next.choices)
        val changed = next.copy(intValues = next.intValues + ("battery_left" to 25))
        assertEquals(-1, original.intValues["battery_left"])
        assertEquals(25, changed.intValues["battery_left"])
        assertNotSame(next.intValues, changed.intValues)
        assertSame(next.textValues, changed.textValues)
        assertSame(next.booleanValues, changed.booleanValues)
        assertSame(next.toggles, changed.toggles)
        assertSame(next.choices, changed.choices)
    }

    @Test fun servicePreferencesPreserveAllOtherDataAndKeyOrder() {
        val original = snapshot(toggles = linkedMapOf("allow_off" to false,
            ControlUiSnapshot.LOCAL_LID_POPUP to true, "unknown_future_setting" to false))
        val enriched = original.serviceValues("pending", true, false, false, true)
        assertEquals(original.sessionId, enriched.sessionId)
        assertEquals(original.capturedAtElapsedMs, enriched.capturedAtElapsedMs)
        assertEquals(original.deviceAddress, enriched.deviceAddress)
        assertEquals(original.connected, enriched.connected)
        assertEquals(original.linkState, enriched.linkState)
        assertEquals(version, enriched.version)
        assertEquals(mapOf("status" to "pending", "missing" to ""), enriched.textValues)
        assertEquals(listOf("allow_off", ControlUiSnapshot.LOCAL_LID_POPUP, "unknown_future_setting",
            ControlUiSnapshot.LOCAL_CASE_ALERT, ControlUiSnapshot.LOCAL_LID_ISLAND,
            ControlUiSnapshot.LOCAL_PEER_ISLAND), enriched.toggles.keys.toList())
        assertEquals(listOf(false, false, false, true, false, true), enriched.toggles.values.toList())
        assertSame(original.booleanValues, enriched.booleanValues)
        assertSame(original.intValues, enriched.intValues)
        assertSame(original.choices, enriched.choices)
        assertEquals("ready", original.textValues["status"])
        assertEquals(true, original.toggles[ControlUiSnapshot.LOCAL_LID_POPUP])
    }

    @Test fun fieldAdditionsOwnAllInputsAndPreserveValuesOrderAndMetadata() {
        val original = snapshot()
        val text = linkedMapOf("later" to "", "status" to "pending")
        val booleans = linkedMapOf("future" to false, "ear_detection" to true)
        val ints = linkedMapOf("future" to -1, "battery_left" to 0)
        val toggles = linkedMapOf("future" to false, "allow_off" to true)
        val choices = linkedMapOf("future" to -1, "microphone" to 2)
        val next = original.withValues(Collections.unmodifiableMap(text), booleans, ints, toggles, choices)
        fun <T> checkFields(before: Map<String, T>, additions: MutableMap<String, T>, actual: Map<String, T>,
            key: String, value: T) {
            val expected = before + additions
            assertEquals(expected, actual)
            assertEquals(expected.keys.toList(), actual.keys.toList())
            additions.clear()
            assertEquals(expected, actual)
            unchangedByMutations(actual, key, value)
        }
        checkFields(original.textValues, text, next.textValues, "status", "changed")
        checkFields(original.booleanValues, booleans, next.booleanValues, "ear_detection", false)
        checkFields(original.intValues, ints, next.intValues, "battery_left", 99)
        checkFields(original.toggles, toggles, next.toggles, "allow_off", false)
        checkFields(original.choices, choices, next.choices, "microphone", 1)
        assertEquals(original.sessionId, next.sessionId)
        assertEquals(original.capturedAtElapsedMs, next.capturedAtElapsedMs)
        assertEquals(original.deviceAddress, next.deviceAddress)
        assertEquals(original.connected, next.connected)
        assertEquals(original.linkState, next.linkState)
        assertSame(original.version, next.version)
        assertEquals("ready", original.textValues["status"])
        assertEquals(-1, original.intValues["battery_left"])
    }

    @Test fun emptyAdditionsCannotClearFieldsButCopyStillReplacesWholeMaps() {
        val original = snapshot()
        val next = original.withValues()
        assertSame(original.textValues, next.textValues)
        assertSame(original.booleanValues, next.booleanValues)
        assertSame(original.intValues, next.intValues)
        assertSame(original.toggles, next.toggles)
        assertSame(original.choices, next.choices)
        val cleared = next.copy(textValues = emptyMap(), booleanValues = emptyMap(),
            intValues = emptyMap(), toggles = emptyMap(), choices = emptyMap())
        assertTrue(cleared.textValues.isEmpty())
        assertTrue(cleared.booleanValues.isEmpty())
        assertTrue(cleared.intValues.isEmpty())
        assertTrue(cleared.toggles.isEmpty())
        assertTrue(cleared.choices.isEmpty())
        assertEquals("ready", next.textValues["status"])
    }

    @Test fun laterAdditionsCannotChangePriorSnapshotsOrRetainMutableViews() {
        val original = snapshot()
        val additions = original.textValues.toMutableMap()
        val first = original.withValues(textValues = Collections.unmodifiableMap(additions))
        additions["status"] = "late mutation"
        val second = first.withValues(textValues = mapOf("status" to "next", "new" to ""))
        assertEquals("ready", original.textValues["status"])
        assertEquals("ready", first.textValues["status"])
        assertFalse(first.textValues.containsKey("new"))
        assertEquals("next", second.textValues["status"])
        assertEquals(listOf("status", "missing", "new"), second.textValues.keys.toList())
        assertSame(original.intValues, second.intValues)
        unchangedByMutations(first.textValues, "status", "changed")
        unchangedByMutations(second.textValues, "status", "changed")
    }

    private fun <T> unchangedByMutations(values: Map<String, T>, key: String, value: T) {
        val before = values.toMap()
        val mutable = values as MutableMap<String, T>
        for (mutation in listOf<() -> Unit>(
            { mutable[key] = value }, { mutable.clear() }, { mutable.remove(key) },
            { mutable.entries.first().setValue(value) },
            { mutable.entries.iterator().apply { next(); remove() } },
            { mutable.keys.remove(key) }, { mutable.values.clear() },
            { mutable.replaceAll { _, _ -> value } }, { mutable.compute(key) { _, _ -> value } }
        )) {
            try { mutation(); fail("mutable snapshot escaped") } catch (_: UnsupportedOperationException) {}
            assertEquals(before, values)
        }
    }
}
