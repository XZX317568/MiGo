package me.hyperpods.bridge.backend

import org.junit.Assert.*
import org.junit.Test

class SharedSettingUiTest {
    private fun snapshot(fields: Map<String, String> = emptyMap()) = ControlUiSnapshot(
        4, 100, "AA:BB:CC:DD:EE:FF", true, 0, fields,
        booleanValues = mapOf("conversation" to true), intValues = mapOf("mic_mode" to 0),
        toggles = mapOf("allow_off" to false), choices = mapOf("press_speed" to 0))

    private fun field(state: String, confirmed: String? = null, target: String? = null) =
        mapOf("setting_conversation_state" to state) +
            (confirmed?.let { mapOf("setting_conversation_confirmed" to it) } ?: emptyMap()) +
            (target?.let { mapOf("setting_conversation_target" to it) } ?: emptyMap())

    @Test fun legacyDefaultsNeverBecomeSharedReadback() {
        for (id in listOf("conversation", "mic_mode", "allow_off", "press_speed")) {
            val value = SharedSettingUi.from(snapshot(), id)
            assertEquals(SharedSettingUi.Phase.UNKNOWN, value.phase)
            assertNull(value.display)
            assertFalse(value.settled)
        }
    }

    @Test fun onlyMatchingLivePhysicalSessionSuppliesValues() {
        val state = snapshot(field("confirmed", "true"))
        val invalid = listOf(null, state.copy(connected = false), state.copy(sessionId = 0),
            state.copy(deviceAddress = ""))
        invalid.forEach { assertNull(SharedSettingUi.from(it, "conversation").booleanValue()) }
        assertNull(SharedSettingUi.from(state, "conversation", "11:22:33:44:55:66").booleanValue())
        assertNull(SharedSettingUi.from(state, "conversation", expectedSession = 3).booleanValue())
        assertEquals(true, SharedSettingUi.from(state, "conversation", "aa:bb:cc:dd:ee:ff", 4).booleanValue())
    }

    @Test fun acceptedTargetIsVisibleButIsNotASettledCompanion() {
        val value = SharedSettingUi.from(snapshot(field("requested", "false", "true")), "conversation")
        assertEquals(true, value.booleanValue())
        assertEquals(false, value.confirmedBoolean())
        assertEquals("setting_value_sent", value.statusKey)
        assertFalse(value.settled)
    }

    @Test fun readbackReplacesTargetAndClearsSentStatus() {
        val value = SharedSettingUi.from(snapshot(field("confirmed", "true")), "conversation")
        assertEquals(true, value.booleanValue())
        assertNull(value.target)
        assertNull(value.statusKey)
        assertTrue(value.settled)
    }

    @Test fun failureRestoresOnlyActuallyKnownValue() {
        val known = SharedSettingUi.from(snapshot(field("failed", "false", "true")), "conversation")
        assertEquals(false, known.booleanValue())
        assertEquals("setting_value_failed", known.statusKey)
        assertTrue(known.settled)
        assertNull(SharedSettingUi.from(snapshot(field("failed", target = "true")), "conversation").booleanValue())
    }

    @Test fun phoneSideHistorySurvivesDisconnectButNeverAnotherHeadset() {
        val fields = mapOf("setting_in_case_tone_state" to "remembered",
            "setting_in_case_tone_confirmed" to "true", "setting_in_case_tone_recalled" to "a")
        val offline = snapshot(fields).copy(connected = false, sessionId = 0)
        val value = SharedSettingUi.from(offline, "in_case_tone")
        assertEquals(SharedSettingUi.Phase.RECALLED, value.phase)
        assertEquals(true, value.booleanValue())
        assertEquals("setting_value_written", value.statusKey)
        // 显示归显示：这份记录来自本机历史，不是本次会话的确认值，不能拿去拼复合写入。
        assertFalse(value.settled)
        assertEquals("耳机放回盒里/重连前仍要显示上次真值", SharedSettingUi.Phase.RECALLED, value.phase)
        assertEquals(SharedSettingUi.Phase.UNKNOWN,
            SharedSettingUi.from(offline, "in_case_tone", expectedAddress = "11:22:33:44:55:66").phase)
    }

    @Test fun rememberedNeedsARealSameHeadsetSource() {
        val fields = mapOf("setting_in_case_tone_state" to "remembered",
            "setting_in_case_tone_confirmed" to "true", "setting_in_case_tone_recalled" to "d")
        val state = snapshot(fields).copy(connected = false, sessionId = 0)
        assertEquals(SharedSettingUi.Phase.RECALLED,
            SharedSettingUi.from(state, "in_case_tone", expectedAddress = "aa:bb:cc:dd:ee:ff").phase)
        assertEquals(SharedSettingUi.Phase.UNKNOWN,
            SharedSettingUi.from(state.copy(deviceAddress = ""), "in_case_tone").phase)
        assertEquals(SharedSettingUi.Phase.UNKNOWN,
            SharedSettingUi.from(state, "in_case_tone", expectedAddress = "").phase)
        assertEquals(SharedSettingUi.Phase.UNKNOWN,
            SharedSettingUi.from(state, "in_case_tone", expectedAddress = " ").phase)
        assertEquals(SharedSettingUi.Phase.UNKNOWN, SharedSettingUi.from(state.copy(
            textValues = state.textValues + ("setting_in_case_tone_confirmed" to "  ")), "in_case_tone").phase)
        assertEquals(SharedSettingUi.Phase.UNKNOWN, SharedSettingUi.from(state.copy(
            textValues = state.textValues + ("setting_in_case_tone_recalled" to "x")), "in_case_tone").phase)
        assertEquals(SharedSettingUi.Phase.UNKNOWN, SharedSettingUi.from(state.copy(
            textValues = state.textValues - "setting_in_case_tone_recalled"), "in_case_tone").phase)
    }

    @Test fun phoneSideSettingIsAlsoScopedToANonEmptyAddress() {
        val fields = mapOf("setting_mic_mode_state" to "local",
            "setting_mic_mode_local" to "2")
        val state = snapshot(fields).copy(connected = false, sessionId = 0)
        assertEquals(SharedSettingUi.Phase.LOCAL,
            SharedSettingUi.from(state, "mic_mode", expectedAddress = "aa:bb:cc:dd:ee:ff").phase)
        assertEquals(SharedSettingUi.Phase.UNKNOWN,
            SharedSettingUi.from(state.copy(deviceAddress = ""), "mic_mode").phase)
        assertEquals(SharedSettingUi.Phase.UNKNOWN,
            SharedSettingUi.from(state, "mic_mode", expectedAddress = "11:22:33:44:55:66").phase)
        assertEquals(SharedSettingUi.Phase.UNKNOWN,
            SharedSettingUi.from(state, "mic_mode", expectedAddress = "").phase)
        assertEquals(SharedSettingUi.Phase.UNKNOWN,
            SharedSettingUi.from(state.copy(textValues = state.textValues +
                ("setting_mic_mode_local" to "")), "mic_mode").phase)
    }

    @Test fun hostOwnedSettingIsLabelledAsPhoneSide() {
        val value = SharedSettingUi.from(snapshot(mapOf("setting_mic_mode_state" to "local",
            "setting_mic_mode_local" to "2")), "mic_mode")
        assertEquals(SharedSettingUi.Phase.LOCAL, value.phase)
        assertEquals(2, value.intValue())
        assertEquals("setting_value_local", value.statusKey)
        assertFalse("本机设置不是耳机回报，不能当作复合写入的已确认值", value.settled)
    }

    @Test fun malformedStatesNeverInventAReading() {
        for (fields in listOf(field("confirmed"), field("confirmed", "true", "false"),
            field("requested", "true"), field("future", "true"))) {
            assertEquals(SharedSettingUi.Phase.UNKNOWN, SharedSettingUi.from(snapshot(fields), "conversation").phase)
        }
        assertNull(SharedSettingUi.from(snapshot(field("confirmed", "TRUE")), "conversation").booleanValue())
        assertNull(SharedSettingUi.from(snapshot(field("confirmed", "no-number")), "conversation").intValue())
    }
}
