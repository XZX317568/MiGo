package me.hyperpods.bridge.xposed

import me.hyperpods.bridge.backend.ControlUiSnapshot
import org.junit.Assert.*
import org.junit.Test

class NativeUiValuesTest {
    private fun values(fields: Map<String, String> = emptyMap(), connected: Boolean = true) = NativeUiValues(
        ControlUiSnapshot(7, 100, "AA:BB:CC:DD:EE:FF", connected, 0, fields,
            booleanValues = mapOf("conversation" to true, "auto_connect" to true, "multi_device" to false),
            intValues = mapOf("mic_mode" to 0), toggles = mapOf("lid_popup_enabled" to true)))

    @Test fun cachedSharedGettersAreIgnoredButLocalPreferencesRemainReadable() {
        val state = values()
        assertEquals(-1, state.micMode)
        assertTrue(runCatching { state.isConversationalAwarenessEnabled }.isFailure)
        assertTrue(state.isAutomaticConnectionEnabled)
        assertFalse(state.isMultiDeviceEnabled)
        assertTrue(state.getToggle("lid_popup_enabled"))
    }

    @Test fun pendingValueCanBeDescribedButNotUsedForCompoundWrite() {
        val state = values(mapOf("setting_mic_mode_state" to "requested",
            "setting_mic_mode_target" to "2", "setting_mic_mode_confirmed" to "1"))
        assertEquals(2, state.micMode)
        assertNull(state.confirmedInt("mic_mode"))
        assertEquals("setting_value_sent", state.status("mic_mode"))
    }

    @Test fun offlineProjectionKeepsPhoneSideValuesAndDropsLiveFacts() {
        val source = ControlUiSnapshot(7, 100, "AA:BB:CC:DD:EE:FF", true, 0,
            mapOf("setting_in_case_tone_state" to "remembered",
                "setting_in_case_tone_confirmed" to "true",
                "setting_in_case_tone_recalled" to "a",
                "device_name" to "old-name", "firmware" to "5B58", "serial" to "H2Y000000000"),
            booleanValues = mapOf("case_connected" to true, "multi_device" to true),
            toggles = mapOf("lid_popup_enabled" to true))
        val offline = NativeUiValues.offline("AA:BB:CC:DD:EE:FF", "A3049", source)
        val tone = offline.setting("in_case_tone")
        assertEquals(me.hyperpods.bridge.backend.SharedSettingUi.Phase.RECALLED, tone.phase)
        assertEquals(true, tone.booleanValue())
        assertFalse(offline.isConnected)
        assertFalse("旧快照不能说盒子现在连着", offline.isCaseConnected)
        assertTrue(offline.getToggle("lid_popup_enabled"))
        assertTrue(offline.isMultiDeviceEnabled)
        assertEquals("A3049", offline.modelNumber)
        assertFalse("没有本次会话身份，就不能带旧设备名", offline.snapshot.textValues.containsKey("device_name"))
        assertEquals("5B58", offline.firmwareVersion)
        assertEquals("H2Y000000000", offline.serialNumber)
    }

    @Test fun offlineDowngradesLiveReadbackAndSentTargetsToHistory() {
        val source = ControlUiSnapshot(7, 100, "AA:BB:CC:DD:EE:FF", true, 0,
            mapOf(
                "setting_conversation_state" to "confirmed",
                "setting_conversation_confirmed" to "true",
                "setting_mic_mode_state" to "requested",
                "setting_mic_mode_target" to "2",
                "setting_mic_mode_confirmed" to "1",
                "setting_in_case_tone_state" to "failed",
                "setting_in_case_tone_target" to "false",
                "setting_in_case_tone_confirmed" to "true",
                "setting_eq_enabled_state" to "failed",
                "setting_eq_enabled_target" to "true"
            ))
        val offline = NativeUiValues.offline("AA:BB:CC:DD:EE:FF", "A3049", source)

        val read = offline.setting("conversation")
        assertEquals(me.hyperpods.bridge.backend.SharedSettingUi.Phase.RECALLED, read.phase)
        assertEquals(true, read.booleanValue())
        assertEquals("setting_value_recalled", read.statusKey)
        assertFalse(read.recalledApplied)

        val applied = offline.setting("mic_mode")
        assertEquals(me.hyperpods.bridge.backend.SharedSettingUi.Phase.RECALLED, applied.phase)
        assertEquals(2, applied.intValue())
        assertEquals("setting_value_written", applied.statusKey)
        assertTrue(applied.recalledApplied)
        assertNull(offline.confirmedInt("mic_mode"))

        val failedWithHistory = offline.setting("in_case_tone")
        assertEquals(me.hyperpods.bridge.backend.SharedSettingUi.Phase.RECALLED, failedWithHistory.phase)
        assertEquals(true, failedWithHistory.booleanValue())
        assertFalse("失败目标不能成为成功值", failedWithHistory.display == "false")

        val failedWithoutHistory = offline.setting("eq_enabled")
        assertEquals(me.hyperpods.bridge.backend.SharedSettingUi.Phase.UNKNOWN, failedWithoutHistory.phase)
        assertNull(failedWithoutHistory.display)
        assertFalse(offline.snapshot.textValues.keys.any { it.endsWith("_target") })
    }

    @Test fun offlineNeverBorrowsAnotherHeadsetOrAnUnknownTarget() {
        val source = ControlUiSnapshot(7, 100, "AA:BB:CC:DD:EE:FF", true, 0,
            mapOf("firmware" to "5B58", "serial" to "H2Y000000000",
                "setting_conversation_state" to "confirmed",
                "setting_conversation_confirmed" to "true"),
            booleanValues = mapOf("multi_device" to true),
            toggles = mapOf("lid_popup_enabled" to true))

        val otherDevice = NativeUiValues.offline("11:22:33:44:55:66", "A3049", source)
        assertEquals("11:22:33:44:55:66", otherDevice.snapshot.deviceAddress)
        assertEquals(me.hyperpods.bridge.backend.SharedSettingUi.Phase.UNKNOWN,
            otherDevice.setting("conversation").phase)
        assertFalse(otherDevice.snapshot.textValues.containsKey("firmware"))
        assertFalse(otherDevice.snapshot.textValues.containsKey("serial"))
        assertFalse(otherDevice.snapshot.booleanValues.containsKey("multi_device"))
        assertFalse(otherDevice.snapshot.toggles.containsKey("lid_popup_enabled"))

        val otherModel = NativeUiValues.offline("AA:BB:CC:DD:EE:FF", "A3056", source.copy(
            textValues = source.textValues + ("model_number" to "A3049")))
        assertEquals(me.hyperpods.bridge.backend.SharedSettingUi.Phase.UNKNOWN,
            otherModel.setting("conversation").phase)
        assertFalse(otherModel.snapshot.textValues.containsKey("firmware"))

        val unknownModel = NativeUiValues.offline("AA:BB:CC:DD:EE:FF", "", source.copy(
            textValues = source.textValues + ("model_number" to "A3049")))
        assertEquals(me.hyperpods.bridge.backend.SharedSettingUi.Phase.UNKNOWN,
            unknownModel.setting("conversation").phase)
        assertFalse(unknownModel.snapshot.textValues.containsKey("firmware"))

        val sameModel = NativeUiValues.offline("aa:bb:cc:dd:ee:ff", "A3049", source.copy(
            textValues = source.textValues + ("model_number" to "A3049")))
        assertEquals(me.hyperpods.bridge.backend.SharedSettingUi.Phase.RECALLED,
            sameModel.setting("conversation").phase)
        assertEquals("5B58", sameModel.firmwareVersion)

        val noAddress = NativeUiValues.offline("", "A3049", source)
        assertEquals("", noAddress.snapshot.deviceAddress)
        assertEquals(me.hyperpods.bridge.backend.SharedSettingUi.Phase.UNKNOWN,
            noAddress.setting("conversation").phase)
        assertFalse(noAddress.snapshot.textValues.containsKey("firmware"))
    }

    @Test fun offlineKeepsOnlySameHeadsetIdentityAndPhoneSideState() {
        val source = ControlUiSnapshot(7, 100, "AA:BB:CC:DD:EE:FF", true, 0,
            mapOf("device_name" to "old-name", "firmware" to "5B58", "serial" to "H2Y000000000",
                "status" to "connected", "setting_mic_mode_state" to "local",
                "setting_mic_mode_local" to "2"),
            booleanValues = mapOf("multi_device" to true, "auto_connect" to true,
                "case_connected" to true, "wear_left" to true, "battery_left_charging" to true,
                "peer_visible" to true, "system_enhancements_active" to true),
            intValues = mapOf("battery_left" to 88, "noise_mode" to 2),
            toggles = mapOf("lid_popup_enabled" to true))
        val offline = NativeUiValues.offline("AA:BB:CC:DD:EE:FF", "A3049", source)

        assertEquals("5B58", offline.firmwareVersion)
        assertEquals("H2Y000000000", offline.serialNumber)
        assertEquals("A3049", offline.modelNumber)
        assertEquals("AirPods Pro 2", offline.modelName)
        assertFalse(offline.snapshot.textValues.containsKey("device_name"))
        assertFalse(offline.snapshot.textValues.containsKey("status"))
        assertFalse(offline.isConnected)
        assertFalse(offline.isCaseConnected)
        assertTrue(offline.isMultiDeviceEnabled)
        assertTrue(offline.isAutomaticConnectionEnabled)
        assertTrue(offline.snapshot.intValues.isEmpty())
        assertFalse(offline.snapshot.booleanValues.containsKey("wear_left"))
        assertFalse(offline.snapshot.booleanValues.containsKey("battery_left_charging"))
        assertFalse(offline.snapshot.booleanValues.containsKey("peer_visible"))
        assertFalse(offline.snapshot.booleanValues.containsKey("system_enhancements_active"))
        assertEquals(me.hyperpods.bridge.backend.SharedSettingUi.Phase.LOCAL,
            offline.setting("mic_mode").phase)
        assertEquals(2, offline.micMode)
    }

    @Test fun offlineIdentitySurvivesEvenWhenEverySettingIsUnknown() {
        val source = ControlUiSnapshot(7, 100, "AA:BB:CC:DD:EE:FF", true, 0,
            mapOf("firmware" to "5B58", "serial" to "H2Y000000000",
                "setting_conversation_state" to "unknown",
                "setting_conversation_target" to "true"))
        val offline = NativeUiValues.offline("AA:BB:CC:DD:EE:FF", "A3049", source)

        assertEquals("5B58", offline.firmwareVersion)
        assertEquals("H2Y000000000", offline.serialNumber)
        assertEquals(me.hyperpods.bridge.backend.SharedSettingUi.Phase.UNKNOWN,
            offline.setting("conversation").phase)
        assertNull(offline.setting("conversation").display)
        assertTrue("快照仍然存在，渲染器不能把整页判成不可用",
            offline.snapshot.textValues.keys.any { it.startsWith("setting_") })
        assertFalse(offline.snapshot.textValues.containsKey("setting_conversation_confirmed"))
        assertFalse(offline.snapshot.textValues.containsKey("setting_conversation_target"))
    }

    @Test fun confirmedAndFailedValuesAreSettledOnlyInLiveSession() {
        for (phase in listOf("confirmed", "failed")) {
            val fields = mapOf("setting_conversation_state" to phase,
                "setting_conversation_confirmed" to "false")
            assertEquals(false, values(fields).confirmedBoolean("conversation"))
            assertNull(values(fields, connected = false).confirmedBoolean("conversation"))
        }
    }
}
