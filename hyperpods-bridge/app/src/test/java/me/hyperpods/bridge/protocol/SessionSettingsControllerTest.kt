package me.hyperpods.bridge.protocol

import android.content.SharedPreferences
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.SharedEqEdit
import me.hyperpods.bridge.backend.SharedEqSnapshot
import me.hyperpods.bridge.backend.SharedEqValue
import me.hyperpods.bridge.protocol.bluetooth.AACPManager
import me.hyperpods.bridge.protocol.data.CustomEq
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy

/** Execute the extracted owner with ordinary construction and recorded protocol boundaries. */
class SessionSettingsControllerTest {
    internal class Preferences {
        val saved = linkedMapOf<String, Any>()
        /** 跨会话「上次真值」记忆单独存放：它不是设置写入，不该影响写入次数与落盘内容断言。 */
        val memory = linkedMapOf<String, Any>()
        var commits = 0
        private var pendingSettingWrite = false
        private val editor = Proxy.newProxyInstance(javaClass.classLoader,
            arrayOf(SharedPreferences.Editor::class.java)) { proxy, method, args ->
            when {
                method.name.startsWith("put") -> {
                    val key = args!![0] as String
                    if (key.startsWith("shared_last_")) {
                        memory[key] = args[1]
                    } else {
                        saved[key] = args[1]
                        pendingSettingWrite = true
                    }
                    proxy
                }
                method.name == "apply" -> {
                    if (pendingSettingWrite) commits++
                    pendingSettingWrite = false
                    null
                }
                method.name == "commit" -> {
                    if (pendingSettingWrite) commits++
                    pendingSettingWrite = false
                    true
                }
                method.name == "remove" -> {
                    val key = args!![0] as String
                    saved.remove(key)
                    memory.remove(key)
                    pendingSettingWrite = true
                    proxy
                }
                else -> error(method.name)
            }
        } as SharedPreferences.Editor
        val api = Proxy.newProxyInstance(javaClass.classLoader,
            arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when {
                method.name == "edit" -> editor
                method.name == "contains" -> saved.containsKey(args!![0]) || memory.containsKey(args!![0])
                method.name == "getAll" -> saved.toMap() + memory.toMap()
                method.name.startsWith("get") -> saved[args!![0]] ?: memory[args!![0]] ?: args[1]
                else -> error(method.name)
            }
        } as SharedPreferences
    }

    internal class Wire : SessionSettingsWire {
        val commands = mutableListOf<Pair<Int, List<Int>>>()
        val eq = mutableListOf<CustomEq>()
        val stem = mutableListOf<List<Boolean>>()
        var accepted = true
        var duringSend: (() -> Unit)? = null
        var notifications = 0
        var stemAccepted: Boolean? = null
        override fun sendControlCommand(identifier: Byte, value: Boolean) =
            sendControlCommand(identifier, if (value) 1 else 2)
        override fun sendControlCommand(identifier: Byte, value: Int) =
            sendControlCommand(identifier, byteArrayOf(value.toByte()))
        override fun sendControlCommand(identifier: Byte, value: ByteArray): Boolean {
            commands += (identifier.toInt() and 255) to value.map { it.toInt() and 255 }
            duringSend?.invoke()
            return accepted
        }
        override fun createControlCommandPacket(identifier: Byte, data: ByteArray) = byteArrayOf(identifier) + data
        override fun sendDataPacket(data: ByteArray) = sendControlCommand(data[0], data.drop(1).toByteArray())
        override fun sendCustomEqPacket(customEq: CustomEq): Boolean {
            eq += customEq; duringSend?.invoke(); return accepted
        }
        override fun sendNotificationRequest(): Boolean { notifications++; return accepted }
        override fun sendStemConfigPacket(singlePressCustomized: Boolean, doublePressCustomized: Boolean,
            triplePressCustomized: Boolean, longPressCustomized: Boolean): Boolean {
            stem += listOf(singlePressCustomized, doublePressCustomized, triplePressCustomized, longPressCustomized)
            return stemAccepted ?: accepted
        }
    }

    internal class Fixture : SessionSettingsHost {
        val state = SessionSettingsState()
        val prefs = Preferences()
        val wire = Wire()
        override var connected = true
        override var controlReady = true
        override var sessionId = 17L
        override var deviceAddress = "AA:BB:CC:DD:EE:FF"
        override var settingsAddress = deviceAddress
        override var modelNumber = "A3049"
        override val reportedBooleanFeatures = mutableSetOf<BoolFeature>()
        override var statusMessage = "baseline"
        var notifications = 0
        var starts = 0
        var earChanges = 0
        var casePresent = true
        override fun notifyState() { notifications++ }
        override fun startIfStopped() { starts++ }
        override fun updateEarDetection(enabled: Boolean) { state.earDetection = enabled; earChanges++ }
        val modeReports = mutableListOf<Int>()
        override fun onListeningModeReport(raw: Int) { modeReports += raw }
        private val strengthReports = AdaptiveStrengthReadbackTracker()
        override fun recordAdaptiveStrength(raw: Int) = strengthReports.record(sessionId, raw, 1234L)
        override fun requireCaseConnected() = when {
            !connected -> AirPodsResult.ERR_NOT_CONNECTED
            !casePresent -> AirPodsResult.ERR_CASE_NOT_CONNECTED
            else -> AirPodsResult.OK
        }
        val controller = SessionSettingsController(state, { prefs.api }, wire, null, Any(), this)
        fun prepareCompositeReadbacks() {
            controller.applyCustomEqFromHeadset(CustomEq(1, 50, 50, 50))
            report(0x16, 0x05, 0x05)
            report(0x34, 1)
            prefs.saved.clear(); prefs.commits = 0; notifications = 0
        }
        fun report(id: Int, vararg values: Int) {
            require(values.size <= 4)
            controller.onControlCommandReceived(byteArrayOf(0x09, 0, id.toByte()) +
                ByteArray(4) { values.getOrElse(it) { 0 }.toByte() })
        }
    }

    @Test fun constructionDoesNotSendStartOrPublish() {
        val f = Fixture()
        assertTrue(f.wire.commands.isEmpty()); assertEquals(0, f.starts)
        assertEquals(0, f.notifications); assertEquals(0, f.prefs.commits)
    }

    @Test fun deviceOwnedBooleanReportsAcceptOnlyKnownValuesAndNeverWriteBack() {
        for (feature in listOf(BoolFeature.ALLOW_OFF, BoolFeature.ONE_BUD_ANC, BoolFeature.HEARING_ASSIST)) {
            val f = Fixture()
            f.report(feature.cmd.value.toInt(), 0)
            f.report(feature.cmd.value.toInt(), 3)
            assertTrue(f.reportedBooleanFeatures.isEmpty()); assertTrue(f.prefs.saved.isEmpty())
            f.report(feature.cmd.value.toInt(), 1)
            assertEquals(setOf(feature), f.reportedBooleanFeatures)
            assertEquals(true, f.prefs.saved[feature.prefKey]); assertEquals(1, f.notifications)
            f.report(feature.cmd.value.toInt(), 1)
            assertEquals(1, f.prefs.commits); assertEquals(1, f.notifications)
            f.report(feature.cmd.value.toInt(), 2)
            assertEquals(false, f.prefs.saved[feature.prefKey]); assertEquals(2, f.notifications)
            assertTrue(f.wire.commands.isEmpty()); assertEquals(0, f.starts)
        }
    }

    @Test fun unknownOrMissingHoldBytesCannotOverwriteEitherRememberedBud() {
        val f = Fixture(); f.state.pressHoldLeft = 1; f.state.pressHoldRight = 1
        for (bytes in listOf(intArrayOf(0x7f, 0x05), intArrayOf(0x05, 0x7f),
            intArrayOf(0x05), intArrayOf(0x05, 0), intArrayOf())) {
            f.report(0x16, *bytes)
            assertEquals(1, f.state.pressHoldLeft); assertEquals(1, f.state.pressHoldRight)
            assertTrue(f.prefs.saved.isEmpty()); assertEquals(0, f.notifications)
        }
        f.report(0x16, 0x01, 0x05)
        assertEquals(0, f.state.pressHoldLeft); assertEquals(1, f.state.pressHoldRight)
        assertEquals(mapOf("press_hold_left" to 0, "press_hold_right" to 1), f.prefs.saved)
        assertEquals(1, f.prefs.commits); assertTrue(f.wire.commands.isEmpty())
    }

    @Test fun readbackRetainsListeningStrengthAndHearingAidByteMeaning() {
        val f = Fixture()
        for (raw in 1..4) f.report(0x0d, raw)
        assertEquals(listOf(1, 2, 3, 4), f.modeReports)
        f.report(0x2e, 101); assertTrue(f.prefs.saved.isEmpty())
        f.report(0x2e, 0); assertEquals(0, f.state.adaptiveAncStrength)
        f.report(0x2e, 100); assertEquals(100, f.prefs.saved["adaptive_anc_strength"])
        f.report(AACPManager.Companion.ControlCommandIdentifiers.HEARING_AID.value.toInt(), 1)
        assertFalse(f.prefs.saved.containsKey("hearing_aid"))
        f.report(AACPManager.Companion.ControlCommandIdentifiers.HEARING_AID.value.toInt(), 2, 1)
        assertTrue(f.state.hearingAidEnabled)
        f.report(AACPManager.Companion.ControlCommandIdentifiers.HEARING_AID.value.toInt(), 1, 2)
        assertFalse(f.state.hearingAidEnabled)
        assertTrue(f.wire.commands.isEmpty()); assertEquals(0, f.starts)
    }

    @Test fun activeChoiceReportsUseProtocolValuesAndRetiredModelsStayIgnored() {
        for (choice in ChoiceFeature.entries.filter { it.id != "crown_rotation" }) {
            val f = Fixture()
            for (index in choice.values.indices) {
                f.report(choice.cmd.value.toInt(), choice.values[index])
                assertEquals(index, f.prefs.saved[choice.prefKey])
            }
            val commits = f.prefs.commits
            f.report(choice.cmd.value.toInt(), 255)
            assertEquals(commits, f.prefs.commits); assertTrue(f.wire.commands.isEmpty())
        }
        val beats = Fixture(); beats.modelNumber = "A3140"
        beats.report(BoolFeature.ALLOW_OFF.cmd.value.toInt(), 1)
        assertTrue(beats.prefs.saved.isEmpty()); assertTrue(beats.reportedBooleanFeatures.isEmpty())
    }

    @Test fun failedWritesKeepEveryRememberedSetting() {
        val f = Fixture(); f.prepareCompositeReadbacks(); f.wire.accepted = false
        val c = f.controller
        for (result in listOf(c.setMicMode(2), c.setInCaseToneEnabled(false), c.setToneVolume(40),
            c.setInCaseToneVolume(30), c.setCustomEq(20, 30, 40), c.setCustomEqEnabled(true),
            c.setHearingAidEnabled(true),
            c.setBoolFeature("one_bud_anc", true), c.setChoiceFeature("double_click_interval", 1),
            c.setPressHoldLeft(1), c.setLongPressNoiseModes(6))) {
            assertEquals(AirPodsResult.ERR_PROTOCOL, result)
        }
        assertTrue(f.prefs.saved.isEmpty()); assertEquals(0, f.prefs.commits)
        assertEquals(0, f.state.micMode); assertTrue(f.state.inCaseToneEnabled)
        assertFalse(f.state.customEqEnabled); assertEquals(50, f.state.customEqLow)
        assertEquals(0, f.state.pressHoldLeft); assertTrue(f.state.automaticConnectionEnabled)
    }

    @Test fun partialEqEditsWaitForTheCurrentCompanionReport() {
        val f = Fixture(); f.prepareCompositeReadbacks(); val c = f.controller
        assertEquals(AirPodsResult.OK, c.setCustomEq(20, 40, 80))
        assertEquals(listOf(20, 40, 80), listOf(f.state.customEqLow, f.state.customEqMid, f.state.customEqHigh))
        assertEquals(1, f.prefs.commits)
        assertEquals(1, f.wire.eq.single().state)
        assertEquals(AirPodsResult.ERR_NOT_READY, c.setCustomEqEnabled(true))
        assertEquals(1, f.wire.eq.size)
        c.applyCustomEqFromHeadset(CustomEq(1, 20, 40, 80))
        assertEquals(AirPodsResult.OK, c.setCustomEqEnabled(true))
        assertEquals(2, f.wire.eq.last().state)
        assertEquals(listOf(20, 40, 80), listOf(f.wire.eq.last().low, f.wire.eq.last().mid, f.wire.eq.last().high))
        c.applyCustomEqFromHeadset(CustomEq(2, 20, 40, 80))
        f.wire.accepted = false
        val commits = f.prefs.commits
        assertEquals(AirPodsResult.ERR_PROTOCOL, c.setCustomEq(90, 90, 90))
        assertEquals(commits, f.prefs.commits); assertEquals(20, f.state.customEqLow)
        assertEquals(AirPodsResult.ERR_INVALID_ARG, c.setCustomEq(-1, 40, 80))
        assertEquals(3, f.wire.eq.size)
    }

    @Test fun strengthRequiresReadinessAndNeverPersistsAnUnconfirmedRequest() {
        val f = Fixture(); f.controlReady = false
        assertEquals(AirPodsResult.ERR_NOT_READY, f.controller.setAdaptiveAncStrength(65))
        assertTrue(f.wire.commands.isEmpty()); assertEquals(0, f.wire.notifications)
        f.controlReady = true
        assertEquals(AirPodsResult.OK, f.controller.setAdaptiveAncStrength(65))
        assertEquals(listOf(0x2e to listOf(65)), f.wire.commands)
        assertEquals(1, f.wire.notifications); assertEquals(65, f.state.adaptiveAncStrength)
        assertTrue(f.prefs.saved.isEmpty())
        f.wire.accepted = false
        assertEquals(AirPodsResult.ERR_PROTOCOL, f.controller.setAdaptiveAncStrength(80))
        assertEquals(1, f.wire.notifications); assertEquals(65, f.state.adaptiveAncStrength)
    }

    private fun Fixture.eqEdit(target: SharedEqValue, expected: SharedEqValue = SharedEqValue.RECOMMENDED) =
        SharedEqEdit(deviceAddress, sessionId, expected, target)

    @Test fun atomicEqApplyAllowsContinuingEditsFromCurrentSessionAcceptedWrite() {
        val f = Fixture(); f.prepareCompositeReadbacks()
        val target = SharedEqValue(true, 20, 40, 80)
        assertEquals(AirPodsResult.OK, f.controller.applySharedEqEdit(f.eqEdit(target)))
        assertEquals(listOf(CustomEq(2, 20, 40, 80)), f.wire.eq)
        assertEquals(1, f.prefs.commits)
        val fields = f.controller.settingStatusFields()
        for (id in listOf("eq_enabled", "eq_low", "eq_mid", "eq_high")) {
            assertEquals("remembered", fields["setting_${id}_state"])
            assertEquals("true", fields["setting_${id}_accepted_current"])
            assertFalse(f.controller.isSettingReported(id))
        }
        assertEquals("true", fields["setting_eq_enabled_confirmed"])
        assertEquals("20", fields["setting_eq_low_confirmed"])
        // A stale baseline is rejected, while editing forward from this session's accepted write succeeds.
        assertEquals(AirPodsResult.ERR_NOT_READY, f.controller.applySharedEqEdit(f.eqEdit(target)))
        assertEquals(1, f.wire.eq.size)
        val next = SharedEqValue(true, 30, 40, 80)
        assertEquals(AirPodsResult.OK, f.controller.applySharedEqEdit(f.eqEdit(next, target)))
        assertEquals(2, f.wire.eq.size)
        f.controller.applyCustomEqFromHeadset(CustomEq(2, 30, 40, 80))
        assertEquals("confirmed", f.controller.settingStatusFields()["setting_eq_low_state"])
        assertEquals("30", f.controller.settingStatusFields()["setting_eq_low_confirmed"])
    }

    @Test fun unknownAndLocalEqAllowCompleteResetButBlockPartialWrites() {
        val f = Fixture()
        val reset = SharedEqValue.RECOMMENDED
        assertEquals(AirPodsResult.ERR_NOT_READY, f.controller.setCustomEqEnabled(true))
        assertEquals(AirPodsResult.ERR_NOT_READY, f.controller.setCustomEq(40, 50, 60))
        assertTrue(f.wire.eq.isEmpty())
        assertEquals(0, f.prefs.commits)
        // Complete reset works even with no prior readback or saved profile.
        assertEquals(AirPodsResult.OK, f.controller.applySharedEqEdit(f.eqEdit(reset)))
        assertEquals(listOf(CustomEq(1, 50, 50, 50)), f.wire.eq)
        assertEquals(1, f.prefs.commits)
        f.prefs.saved.putAll(mapOf("custom_eq_enabled" to false, "custom_eq_low" to 50,
            "custom_eq_mid" to 50, "custom_eq_high" to 50))
        assertEquals(AirPodsResult.ERR_NOT_READY, f.controller.setCustomEqEnabled(true))
        assertEquals(AirPodsResult.ERR_NOT_READY, f.controller.setCustomEq(40, 50, 60))
        assertEquals(1, f.wire.eq.size)
    }

    @Test fun sameAddressReconnectKeepsSavedEqEditableAndPrefersHeadsetReport() {
        val f = Fixture(); f.prepareCompositeReadbacks()
        f.sessionId++
        val changed = SharedEqValue(true, 10, 20, 30)
        // Fresh headset report always wins over remembered/local values.
        f.controller.applyCustomEqFromHeadset(CustomEq(2, 70, 50, 35))
        assertEquals(AirPodsResult.ERR_NOT_READY, f.controller.applySharedEqEdit(f.eqEdit(changed)))
        assertTrue(f.wire.eq.isEmpty())
        assertEquals(AirPodsResult.OK, f.controller.applySharedEqEdit(f.eqEdit(changed, SharedEqValue(true, 70, 50, 35))))
        assertEquals(listOf(CustomEq(2, 10, 20, 30)), f.wire.eq)
    }

    @Test fun swipeIntervalNeedsThisSessionsConfirmedEnabledParent() {
        val f = Fixture()
        val parent = BoolFeature.VOLUME_SWIPE.cmd.value.toInt()
        fun select() = f.controller.setChoiceFeature("volume_swipe_interval", 1)
        assertEquals(AirPodsResult.ERR_NOT_READY, select())
        f.prefs.saved["volume_swipe"] = true
        assertEquals(AirPodsResult.ERR_NOT_READY, select())
        f.report(parent, 2)
        assertEquals(AirPodsResult.ERR_NOT_READY, select())
        f.report(parent, 1); f.sessionId++
        assertEquals(AirPodsResult.ERR_NOT_READY, select())
        assertTrue(f.wire.commands.isEmpty())
        f.report(parent, 1)
        assertEquals(AirPodsResult.OK, select())
        assertEquals(1, f.wire.commands.size)
    }

    @Test fun atomicResetAndNoOpNeverSplitOrDuplicateTheWrite() {
        val f = Fixture()
        val previous = SharedEqValue(true, 70, 50, 35)
        f.controller.applyCustomEqFromHeadset(CustomEq(2, 70, 50, 35))
        val commits = f.prefs.commits
        assertEquals(AirPodsResult.OK, f.controller.applySharedEqEdit(f.eqEdit(previous, previous)))
        assertTrue(f.wire.eq.isEmpty()); assertEquals(commits, f.prefs.commits)
        assertEquals(AirPodsResult.OK,
            f.controller.applySharedEqEdit(f.eqEdit(SharedEqValue.RECOMMENDED, previous)))
        assertEquals(listOf(CustomEq(1, 50, 50, 50)), f.wire.eq)
        assertEquals(commits + 1, f.prefs.commits)
        assertEquals("remembered", f.controller.settingStatusFields()["setting_eq_enabled_state"])
        assertEquals("false", f.controller.settingStatusFields()["setting_eq_enabled_confirmed"])
    }

    @Test fun atomicEqRejectsStaleScopeExpectedValuesAndInvalidRangesWithoutWriting() {
        val f = Fixture(); f.prepareCompositeReadbacks()
        val edit = f.eqEdit(SharedEqValue(true, 20, 40, 80))
        for (stale in listOf(edit.copy(sessionId = 16), edit.copy(address = "11:22:33:44:55:66"),
            edit.copy(expected = edit.expected.copy(low = 20)))) {
            assertEquals(AirPodsResult.ERR_NOT_READY, f.controller.applySharedEqEdit(stale))
        }
        assertEquals(AirPodsResult.ERR_INVALID_ARG,
            f.controller.applySharedEqEdit(edit.copy(target = edit.target.copy(high = 101))))
        assertTrue(f.wire.eq.isEmpty()); assertEquals(0, f.prefs.commits)
        f.controller.applyCustomEqFromHeadset(CustomEq(1, 60, 50, 50))
        assertEquals(AirPodsResult.ERR_NOT_READY, f.controller.applySharedEqEdit(edit))
        assertTrue(f.wire.eq.isEmpty())
    }

    @Test fun failedAtomicEqCanRetryFromOriginalReadbackAndIgnoresLegacyTargets() {
        val f = Fixture(); f.prepareCompositeReadbacks()
        val edit = f.eqEdit(SharedEqValue(true, 20, 40, 80))
        f.wire.accepted = false
        assertEquals(AirPodsResult.ERR_PROTOCOL, f.controller.applySharedEqEdit(edit))
        assertEquals("failed", f.controller.settingStatusFields()["setting_eq_low_state"])
        f.state.customEqLow = 99; f.state.customEqMid = 98; f.state.customEqHigh = 97
        f.wire.accepted = true
        assertEquals(AirPodsResult.OK, f.controller.setCustomEqEnabled(true))
        assertEquals(CustomEq(2, 50, 50, 50), f.wire.eq.last())
        assertEquals(AirPodsResult.ERR_NOT_READY, f.controller.applySharedEqEdit(edit))
    }

    private fun Fixture.failSecondEqEditWithoutEcho() {
        prepareCompositeReadbacks()
        val sent = SharedEqValue(true, 20, 40, 80)
        assertEquals(AirPodsResult.OK, controller.applySharedEqEdit(eqEdit(sent)))
        wire.accepted = false
        assertEquals(AirPodsResult.ERR_PROTOCOL,
            controller.applySharedEqEdit(eqEdit(sent.copy(mid = 65), sent)))
        wire.accepted = true
        assertEquals(2, wire.eq.size)
        assertEquals(1, prefs.commits)
    }

    @Test fun failedFollowUpEqEditCannotTurnCompleteResetIntoNoOp() {
        val f = Fixture()
        f.failSecondEqEditWithoutEcho()
        val frame = ControlUiSnapshot(f.sessionId, 1, f.deviceAddress, true, 0,
            textValues = f.controller.settingStatusFields())
        assertNull(SharedEqSnapshot.from(frame))
        // With no usable snapshot the app requests a complete reset, even without a readback.
        assertEquals(AirPodsResult.OK, f.controller.applySharedEqEdit(f.eqEdit(SharedEqValue.RECOMMENDED)))
        assertEquals(listOf(CustomEq(1, 50, 50, 50)), f.wire.eq.drop(2))
        assertEquals(2, f.prefs.commits)
    }

    @Test fun failedFollowUpEqEditCannotReviveBandsFromBeforeTheAcceptedWrite() {
        val f = Fixture()
        f.failSecondEqEditWithoutEcho()
        val c = f.controller
        val code = c.setCustomEqEnabled(true)
        assertEquals("Unexpected EQ packets: ${f.wire.eq.drop(2)}", AirPodsResult.ERR_NOT_READY, code)
        assertEquals(AirPodsResult.ERR_NOT_READY,
            c.applySharedEqEdit(f.eqEdit(SharedEqValue.RECOMMENDED.copy(low = 35))))
        assertEquals(2, f.wire.eq.size)
        assertEquals(1, f.prefs.commits)

        c.applyCustomEqFromHeadset(CustomEq(2, 20, 55, 75))
        val reported = SharedEqValue(true, 20, 55, 75)
        assertEquals(AirPodsResult.OK, c.applySharedEqEdit(f.eqEdit(reported.copy(low = 35), reported)))
        assertEquals(listOf(CustomEq(2, 35, 55, 75)), f.wire.eq.drop(2))
    }

    @Test fun acceptedEqFromReplacedSessionCannotSaveOrConfirm() {
        val f = Fixture(); f.prepareCompositeReadbacks()
        f.wire.duringSend = { f.sessionId++; f.deviceAddress = "11:22:33:44:55:66" }
        assertEquals(AirPodsResult.ERR_PROTOCOL,
            f.controller.applySharedEqEdit(f.eqEdit(SharedEqValue(true, 20, 40, 80))))
        assertEquals(1, f.wire.eq.size); assertEquals(0, f.prefs.commits)
        // The replacement device has neither a report nor a saved profile.
        val eq = f.controller.settingStatusFields()
        assertEquals("unknown", eq["setting_eq_low_state"])
        assertNull(eq["setting_eq_low_local"])
        assertNull(eq["setting_eq_low_target"])
        assertEquals(50, f.state.customEqLow)
    }

    @Test fun holdAndAllowOffCompanionsUseSettledReadbackOnly() {
        val f = Fixture(); f.prepareCompositeReadbacks()
        f.state.pressHoldRight = 1
        assertEquals(AirPodsResult.OK, f.controller.setPressHoldLeft(1))
        assertEquals(0x16 to listOf(5, 1), f.wire.commands.single())
        assertEquals(AirPodsResult.ERR_NOT_READY, f.controller.setPressHoldRight(1))
        assertEquals(AirPodsResult.OK, f.controller.setBoolFeature("allow_off", false))
        val writes = f.wire.commands.size
        assertEquals(AirPodsResult.ERR_NOT_READY, f.controller.setLongPressNoiseModes(6))
        assertEquals(writes, f.wire.commands.size)
        f.report(0x34, 2)
        assertEquals(AirPodsResult.OK, f.controller.setLongPressNoiseModes(6))
    }

    @Test fun reconnectNeverWritesAnySavedSharedSettingEvenWithoutAReport() {
        val f = Fixture()
        f.prefs.saved.putAll(mapOf("adaptive_anc_strength" to 32, "mic_mode" to 2,
            "in_case_tone" to false, "in_case_tone_volume" to 30, "tone_volume" to 45,
            "custom_eq_enabled" to true, "custom_eq_low" to 20, "custom_eq_mid" to 40,
            "custom_eq_high" to 80, "hearing_aid" to true, "press_hold_left" to 1,
            "press_hold_right" to 1, "long_press_noise_modes" to 7))
        for (feature in BoolFeature.entries) f.prefs.saved[feature.prefKey] = !feature.defaultOn
        for (choice in ChoiceFeature.entries) f.prefs.saved[choice.prefKey] = choice.values.lastIndex
        f.state.adaptiveAncStrength = 90
        val remembered = f.prefs.saved.toMap()
        f.controller.replaySavedSettings()
        assertTrue(f.wire.commands.isEmpty()); assertTrue(f.wire.eq.isEmpty())
        assertEquals(remembered, f.prefs.saved); assertEquals(0, f.prefs.commits)
        f.report(0x01, 1); f.report(0x2e, 65); f.report(0x16, 1, 5)
        f.report(ChoiceFeature.DOUBLE_CLICK_INTERVAL.cmd.value.toInt(), 1)
        f.report(BoolFeature.VOLUME_SWIPE.cmd.value.toInt(), 2)
        f.controller.replaySavedSettings()
        assertTrue(f.wire.commands.isEmpty()); assertTrue(f.wire.eq.isEmpty())
        assertEquals(1, f.state.micMode); assertEquals(65, f.state.adaptiveAncStrength)
        assertEquals(0, f.state.pressHoldLeft); assertEquals(1, f.state.pressHoldRight)
        assertEquals(1, f.controller.choiceFeature("double_click_interval"))
        assertFalse(f.controller.boolFeature("volume_swipe"))
    }

    @Test fun holdEncodingRetainsRightLeftOrderAndOnlySavesAfterBothWrites() {
        val f = Fixture(); f.prepareCompositeReadbacks()
        assertEquals(AirPodsResult.OK, f.controller.setPressHoldLeft(1))
        assertEquals(0x16 to listOf(0x05, 0x01), f.wire.commands.single())
        assertEquals(listOf(true, true, true, true), f.wire.stem.single())
        assertEquals(1, f.state.pressHoldLeft); assertEquals(1, f.prefs.commits)
        assertEquals(AirPodsResult.ERR_NOT_READY, f.controller.setPressHoldRight(1))
        f.report(0x16, 0x05, 0x01)
        val commits = f.prefs.commits
        f.wire.accepted = false
        assertEquals(AirPodsResult.ERR_PROTOCOL, f.controller.setPressHoldRight(1))
        assertEquals(0, f.state.pressHoldRight); assertEquals(commits, f.prefs.commits)
    }

    @Test fun stemLocalMappingSurvivesFailedHostEventConfiguration() {
        val f = Fixture(); f.wire.accepted = false
        assertEquals(AirPodsResult.ERR_PROTOCOL, f.controller.setStemPressAction(1, ProtocolSession.STEM_ASSISTANT))
        assertEquals(ProtocolSession.STEM_ASSISTANT, f.controller.stemPressAction(1))
        assertEquals(ProtocolSession.STEM_ASSISTANT, f.prefs.saved["stem_double"])
        assertEquals(1, f.prefs.commits)
    }

    @Test fun caseGateAndUnknownModelsRejectBeforeAnyWriteOrSave() {
        val f = Fixture(); f.casePresent = false
        assertEquals(AirPodsResult.ERR_CASE_NOT_CONNECTED, f.controller.setInCaseToneVolume(50))
        assertEquals(AirPodsResult.ERR_CASE_NOT_CONNECTED, f.controller.setInCaseToneEnabled(false))
        f.modelNumber = ""
        assertEquals(AirPodsResult.ERR_UNSUPPORTED, f.controller.setMicMode(2))
        assertTrue(f.wire.commands.isEmpty()); assertTrue(f.prefs.saved.isEmpty())
        assertEquals(0, f.starts)
    }

    @Test fun offlineSharedSettingsCannotSaveADeferredWriteOrRestartTheService() {
        val f = Fixture(); f.connected = false
        val c = f.controller
        val results = listOf(c.setMicMode(2), c.setCustomEq(10, 20, 30), c.setCustomEqEnabled(true),
            c.setHearingAidEnabled(true), c.setBoolFeature("one_bud_anc", true),
            c.setBoolFeature("volume_swipe", false), c.setChoiceFeature("double_click_interval", 1),
            c.setToneVolume(70), c.setPressHoldLeft(1), c.setLongPressNoiseModes(6))
        assertTrue(results.all { it == AirPodsResult.ERR_NOT_CONNECTED })
        assertEquals(0, f.state.micMode); assertEquals(50, f.state.customEqLow)
        assertEquals(0, f.starts); assertTrue(f.wire.commands.isEmpty()); assertTrue(f.wire.eq.isEmpty())
        assertTrue(f.prefs.saved.isEmpty())
    }

    @Test fun localConnectionAndStemPreferencesRemainAvailableOffline() {
        val f = Fixture(); f.connected = false
        assertEquals(AirPodsResult.OK, f.controller.setAutomaticConnectionEnabled(false))
        assertEquals(false, f.prefs.saved["automatic_connection"])
        assertFalse(f.state.automaticConnectionEnabled); assertEquals(0, f.starts)
        assertEquals(AirPodsResult.OK, f.controller.setStemPressAction(1, ProtocolSession.STEM_ASSISTANT))
        assertEquals(ProtocolSession.STEM_ASSISTANT, f.prefs.saved["stem_double"])
        assertTrue(f.wire.commands.isEmpty()); assertTrue(f.wire.stem.isEmpty())
        f.connected = true
        f.report(0x20, 1)
        assertFalse(f.state.automaticConnectionEnabled)
    }

    @Test fun cachedCompoundValuesCannotSupplyAnUnreadOtherParameter() {
        val f = Fixture(); f.state.pressHoldRight = 1; f.state.customEqLow = 90
        f.prefs.saved["press_hold_right"] = 1; f.prefs.saved["custom_eq_low"] = 90
        assertEquals(AirPodsResult.ERR_NOT_READY, f.controller.setPressHoldLeft(1))
        assertTrue(f.wire.commands.isEmpty())
        f.report(0x16, 0x05, 0x01)
        assertEquals(AirPodsResult.OK, f.controller.setPressHoldLeft(0))
        assertEquals(0x16 to listOf(5, 5), f.wire.commands.single())
        f.controller.applyCustomEqFromHeadset(CustomEq(1, 20, 35, 80))
        assertEquals(AirPodsResult.OK, f.controller.setCustomEqEnabled(true))
        assertEquals(CustomEq(2, 20, 35, 80), f.wire.eq.single())
    }

    @Test fun acceptedWriteShowsLastSetUntilReportAndKeepsHistoryAcrossSessions() {
        val f = Fixture(); f.prefs.saved["mic_mode"] = 2
        fun fields() = f.controller.settingStatusFields()
        fun status() = fields()["setting_mic_mode_state"]
        // 麦克风 0x01 在这代固件只写不读：耳机没给过真值时显示本机设置（副标题会写明来源）。
        assertEquals("local", status()); assertFalse(f.controller.isSettingReported("mic_mode"))
        assertEquals(AirPodsResult.OK, f.controller.setMicMode(1))
        // 传输层已接受，但耳机永远不会确认：落到「上次设定」，不能永远停在等待确认。
        assertEquals("remembered", status()); assertFalse(f.controller.isSettingReported("mic_mode"))
        assertEquals("1", fields()["setting_mic_mode_confirmed"])
        assertNull(fields()["setting_mic_mode_target"])
        f.report(0x01, 1)
        assertEquals("confirmed", status()); assertTrue(f.controller.isSettingReported("mic_mode"))
        f.wire.accepted = false
        assertEquals(AirPodsResult.ERR_PROTOCOL, f.controller.setMicMode(2))
        assertEquals("failed", status()); assertEquals(1, f.state.micMode)
        assertEquals("1", fields()["setting_mic_mode_confirmed"])
        f.sessionId++
        // 新会话清空会话内证据；本机记下的真实历史仍然可用，不能退回「未读取」。
        assertEquals("remembered", status()); assertEquals("1", fields()["setting_mic_mode_confirmed"])
        assertFalse(f.controller.isSettingReported("mic_mode"))
        f.report(0x01, 1)
        f.deviceAddress = "11:22:33:44:55:66"
        // 换耳机：旧设备档案和历史都不能冒充新耳机的状态。
        assertEquals("unknown", status()); assertNull(fields()["setting_mic_mode_local"])
    }

    @Test fun firstReadbackEqualToRememberedValueStillPublishesConfirmation() {
        val f = Fixture(); f.prefs.saved["volume_swipe"] = true
        f.report(BoolFeature.VOLUME_SWIPE.cmd.value.toInt(), 1)
        assertEquals(1, f.notifications); assertEquals(0, f.prefs.commits)
        assertEquals("confirmed", f.controller.settingStatusFields()["setting_volume_swipe_state"])
        f.report(BoolFeature.VOLUME_SWIPE.cmd.value.toInt(), 1)
        assertEquals(1, f.notifications)
    }

    @Test fun transportAcceptanceFromAReplacedSessionCannotSaveOrConfirmItsTarget() {
        val f = Fixture(); f.wire.duringSend = { f.sessionId++; f.deviceAddress = "11:22:33:44:55:66" }
        assertEquals(AirPodsResult.ERR_PROTOCOL, f.controller.setMicMode(2))
        assertEquals(0, f.state.micMode); assertTrue(f.prefs.saved.isEmpty())
        val fields = f.controller.settingStatusFields()
        assertNull("a rejected write must not become the shown target", fields["setting_mic_mode_target"])
        assertEquals("unknown", fields["setting_mic_mode_state"])
        assertNull(fields["setting_mic_mode_local"])
    }

    @Test fun absentProfileNeverPromotesDefaultsToPhoneSettings() {
        val f = Fixture()
        val fields = f.controller.settingStatusFields()
        assertTrue(fields.filterKeys { it.endsWith("_state") }.values.all { it == "unknown" })
        assertTrue(fields.keys.none { it.endsWith("_local") || it.endsWith("_confirmed") })
        f.prefs.saved["mic_mode"] = 2
        assertEquals("2", f.controller.settingStatusFields()["setting_mic_mode_local"])
        f.prefs.saved["mic_mode"] = 99
        assertEquals("unknown", f.controller.settingStatusFields()["setting_mic_mode_state"])
        assertEquals(0, f.prefs.commits)
    }

    @Test fun disconnectedSnapshotUsesSelectedIdentityWithoutGrantingControl() {
        val f = Fixture()
        val address = f.deviceAddress
        f.report(0x0A, 2)
        assertEquals(AirPodsResult.OK, f.controller.setInCaseToneEnabled(false))
        f.connected = false; f.controlReady = false; f.deviceAddress = ""
        val fields = f.controller.settingStatusFields(address)
        assertEquals("remembered", fields["setting_ear_detection_state"])
        assertEquals("false", fields["setting_ear_detection_confirmed"])
        assertEquals("d", fields["setting_ear_detection_recalled"])
        assertEquals("false", fields["setting_in_case_tone_confirmed"])
        assertEquals("a", fields["setting_in_case_tone_recalled"])
        assertFalse(fields.containsKey("setting_in_case_tone_accepted_current"))
        assertEquals("unknown", f.controller.settingStatusFields("11:22:33:44:55:66")["setting_in_case_tone_state"])
    }

    @Test fun noEchoWriteDisplaysNewTargetInsteadOfOldReport() {
        val f = Fixture()
        f.report(0x31, 1)
        assertEquals(AirPodsResult.OK, f.controller.setInCaseToneEnabled(false))
        val fields = f.controller.settingStatusFields()
        assertEquals("remembered", fields["setting_in_case_tone_state"])
        assertEquals("false", fields["setting_in_case_tone_confirmed"])
        assertEquals("a", fields["setting_in_case_tone_recalled"])
        assertNull(fields["setting_in_case_tone_target"])
    }

    @Test fun acceptedPermissionExpiresWithItsPhysicalSession() {
        val f = Fixture()
        assertEquals(AirPodsResult.OK, f.controller.setBoolFeature("allow_off", true))
        assertTrue(SharedSettingPermission.enabled(f.controller.settingStatusFields(), "allow_off"))
        f.sessionId++
        assertFalse(SharedSettingPermission.enabled(f.controller.settingStatusFields(), "allow_off"))
        assertEquals("remembered", f.controller.settingStatusFields()["setting_allow_off_state"])
    }

    @Test fun failedNoEchoWriteRestoresTheLastSentValueInsteadOfAnOlderReport() {
        val f = Fixture()
        f.report(0x31, 1)
        assertEquals(AirPodsResult.OK, f.controller.setInCaseToneEnabled(false))
        f.wire.accepted = false
        assertEquals(AirPodsResult.ERR_PROTOCOL, f.controller.setInCaseToneEnabled(true))
        val fields = f.controller.settingStatusFields()
        assertEquals("false", fields["setting_in_case_tone_confirmed"])
        assertEquals("true", fields["setting_in_case_tone_write_failed"])
        val ui = me.hyperpods.bridge.backend.SharedSettingUi.from(
            me.hyperpods.bridge.backend.ControlUiSnapshot(f.sessionId, 0, f.deviceAddress, true, 0, fields),
            "in_case_tone")
        assertEquals(false, ui.booleanValue())
        assertEquals("setting_value_failed", ui.statusKey)
        assertFalse(ui.settled)
    }

    @Test fun replayCapabilityAndContainsGatesKeepAbsentSettingsAndBeatsUntouched() {
        val f = Fixture(); f.state.automaticConnectionEnabled = false
        f.controller.replaySavedSettings()
        assertTrue(f.wire.commands.isEmpty()); assertTrue(f.wire.eq.isEmpty())
        f.modelNumber = "A3140"; f.state.automaticConnectionEnabled = true
        f.prefs.saved["mic_mode"] = 2
        f.prefs.saved["tone_volume"] = 20
        f.prefs.saved["custom_eq_enabled"] = true
        f.controller.replaySavedSettings()
        assertTrue(f.wire.commands.isEmpty()); assertTrue(f.wire.eq.isEmpty())
    }

    @Test fun supportedInformationWithoutHandshakeCannotWriteOrRememberDeviceControls() {
        val f = Fixture(); f.controlReady = false
        val c = f.controller
        val results = listOf(c.setEarDetection(false), c.setConversational(true), c.setAdaptiveVolume(true),
            c.setAdaptiveAncStrength(70), c.setMicMode(2), c.setInCaseToneEnabled(false),
            c.setInCaseToneVolume(30), c.setToneVolume(40), c.setCustomEq(20, 30, 40),
            c.setCustomEqEnabled(true), c.setHearingAidEnabled(true),
            c.setBoolFeature("one_bud_anc", true), c.setChoiceFeature("double_click_interval", 1),
            c.setPressHoldLeft(1), c.setPressHoldRight(1), c.setLongPressNoiseModes(6),
            c.setStemPressAction(0, ProtocolSession.STEM_ASSISTANT))
        assertTrue(results.all { it == AirPodsResult.ERR_NOT_READY })
        assertFalse(c.applyHoldAndStemToHeadset())
        c.replaySavedSettings()
        assertTrue(f.wire.commands.isEmpty()); assertTrue(f.wire.eq.isEmpty()); assertTrue(f.wire.stem.isEmpty())
        assertEquals(0, f.wire.notifications); assertTrue(f.prefs.saved.isEmpty()); assertEquals(0, f.starts)
    }

    @Test fun unadmittedAndExcludedReadbacksCannotBecomeSettings() {
        for (model in listOf("", "A2096", "A3184", "A3185", "A3454", "A3140", "A2968", "A3049")) {
            val f = Fixture(); f.modelNumber = model; f.controlReady = model != "A3049"
            for (feature in BoolFeature.entries) f.report(feature.cmd.value.toInt(), 1)
            for (feature in ChoiceFeature.entries) f.report(feature.cmd.value.toInt(), feature.values.first())
            f.report(0x0d, 2); f.report(0x1a, 7); f.report(0x2e, 60); f.report(0x16, 1, 5)
            f.controller.applyCustomEqFromHeadset(CustomEq(2, 20, 30, 40))
            assertEquals(model, emptyMap<String, Any>(), f.prefs.saved)
            assertEquals(model, emptyList<Int>(), f.modeReports)
            assertTrue(f.reportedBooleanFeatures.isEmpty()); assertTrue(f.wire.commands.isEmpty())
        }
        val ordinary = Fixture(); ordinary.modelNumber = "A1523"
        ordinary.report(0x0d, 2); ordinary.report(0x1a, 7)
        ordinary.report(ChoiceFeature.entries.first { it.id == "crown_rotation" }.cmd.value.toInt(), 1)
        assertTrue(ordinary.modeReports.isEmpty()); assertTrue(ordinary.prefs.saved.isEmpty())
    }

    @Test fun legacyPreferencesMigrateOnlyOnceToTheirOriginalAddress() {
        val legacy = Preferences()
        legacy.saved.putAll(mapOf(ProtocolSession.KEY_DEVICE_MAC to "AA:BB:CC:DD:EE:FF",
            "mic_mode" to 2, "custom_eq_low" to 20, "one_bud_anc" to true,
            "cached_model" to "A3049", "device_name" to "My AirPods", "multi_device" to true,
            "peer_holds_audio" to true))
        val original = Preferences(); original.saved["custom_eq_low"] = 35
        val other = Preferences()
        val before = legacy.saved.toMap()
        SessionSettingsProfiles.migrateLegacy(legacy.api, original.api, "aa:bb:cc:dd:ee:ff")
        SessionSettingsProfiles.migrateLegacy(legacy.api, other.api, "11:22:33:44:55:66")
        assertEquals(mapOf("custom_eq_low" to 35, "mic_mode" to 2, "one_bud_anc" to true,
            "profile_initialized" to true), original.saved)
        assertEquals(mapOf("profile_initialized" to true), other.saved)
        assertEquals(before, legacy.saved)
        legacy.saved["mic_mode"] = 1
        SessionSettingsProfiles.migrateLegacy(legacy.api, original.api, "AA:BB:CC:DD:EE:FF")
        assertEquals(2, original.saved["mic_mode"]); assertEquals(1, original.commits)
    }
}
