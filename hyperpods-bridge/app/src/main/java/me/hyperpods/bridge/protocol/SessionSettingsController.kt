/* Settings extracted from the LibrePods-derived ProtocolSession (GPL-3.0). */
package me.hyperpods.bridge.protocol

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.HoldActionValue
import me.hyperpods.bridge.backend.SharedEqEdit
import me.hyperpods.bridge.backend.SharedEqValue
import me.hyperpods.bridge.protocol.bluetooth.AACPManager
import me.hyperpods.bridge.protocol.ProtocolSession.Companion.AACP_OFF
import me.hyperpods.bridge.protocol.ProtocolSession.Companion.AACP_ON
import me.hyperpods.bridge.protocol.ProtocolSession.Companion.KEY_ADAPTIVE_ANC
import me.hyperpods.bridge.protocol.ProtocolSession.Companion.KEY_AUTO_CONNECT
import me.hyperpods.bridge.protocol.ProtocolSession.Companion.KEY_CUSTOM_EQ_HIGH
import me.hyperpods.bridge.protocol.ProtocolSession.Companion.KEY_CUSTOM_EQ_LOW
import me.hyperpods.bridge.protocol.ProtocolSession.Companion.KEY_CUSTOM_EQ_MID
import me.hyperpods.bridge.protocol.ProtocolSession.Companion.KEY_CUSTOM_EQ_ON
import me.hyperpods.bridge.protocol.ProtocolSession.Companion.KEY_HEARING_AID
import me.hyperpods.bridge.protocol.ProtocolSession.Companion.KEY_IN_CASE_TONE
import me.hyperpods.bridge.protocol.ProtocolSession.Companion.KEY_IN_CASE_TONE_VOLUME
import me.hyperpods.bridge.protocol.ProtocolSession.Companion.KEY_LONG_PRESS_MODES
import me.hyperpods.bridge.protocol.ProtocolSession.Companion.KEY_MIC_MODE
import me.hyperpods.bridge.protocol.ProtocolSession.Companion.KEY_PRESS_HOLD_LEFT
import me.hyperpods.bridge.protocol.ProtocolSession.Companion.KEY_PRESS_HOLD_RIGHT
import me.hyperpods.bridge.protocol.ProtocolSession.Companion.KEY_STEM_DOUBLE
import me.hyperpods.bridge.protocol.ProtocolSession.Companion.KEY_STEM_SINGLE
import me.hyperpods.bridge.protocol.ProtocolSession.Companion.KEY_STEM_TRIPLE
import me.hyperpods.bridge.protocol.ProtocolSession.Companion.KEY_TONE_VOLUME
import me.hyperpods.bridge.protocol.ProtocolSession.Companion.STEM_CYCLE

/** Live read-only control identity plus explicit publication/media lifecycle boundaries. */
internal interface SessionSettingsHost {
    val connected: Boolean
    val controlReady: Boolean
    val sessionId: Long
    val deviceAddress: String
    /** Owner of the selected preferences, independent of the live control address. */
    val settingsAddress: String get() = deviceAddress
    val settingsTarget: String get() = settingsAddress
    val modelNumber: String
    val reportedBooleanFeatures: MutableSet<BoolFeature>
    var statusMessage: String
    fun notifyState()
    fun scheduleSettingsRefresh(delayMs: Long) {}
    fun startIfStopped()
    fun updateEarDetection(enabled: Boolean)
    fun requireCaseConnected(): Int
    fun onListeningModeReport(raw: Int)
    fun recordAdaptiveStrength(raw: Int): AdaptiveStrengthReadback
}

/** Settings validate, encode and commit together; the owner retains queue/session admission.
 * Construction never sends, starts threads, connects or registers media callbacks.
 */
internal class SessionSettingsController(
    private val values: SessionSettingsState,
    private val preferences: () -> SharedPreferences,
    private val transport: SessionSettingsWire,
    private val appContext: Context?,
    private val pendingControls: Any,
    private val host: SessionSettingsHost,
) {
    private val prefs get() = preferences()
    // Every transport acceptance is checked against the captured device/session before saving.
    private val wire = object : SessionSettingsWire by transport {
        override fun sendControlCommand(identifier: Byte, value: Boolean) =
            sessionWrite { transport.sendControlCommand(identifier, value) }
        override fun sendControlCommand(identifier: Byte, value: Int) =
            sessionWrite { transport.sendControlCommand(identifier, value) }
        override fun sendControlCommand(identifier: Byte, value: ByteArray) =
            sessionWrite { transport.sendControlCommand(identifier, value) }
        override fun sendDataPacket(data: ByteArray) = sessionWrite { transport.sendDataPacket(data) }
        override fun sendCustomEqPacket(customEq: me.hyperpods.bridge.protocol.data.CustomEq) =
            sessionWrite { transport.sendCustomEqPacket(customEq) }
        override fun sendStemConfigPacket(singlePressCustomized: Boolean, doublePressCustomized: Boolean,
            triplePressCustomized: Boolean, longPressCustomized: Boolean) = sessionWrite {
            transport.sendStemConfigPacket(singlePressCustomized, doublePressCustomized,
                triplePressCustomized, longPressCustomized)
        }
    }
    private var lastWriteScope: SharedSettingsKnowledge.Scope? = null
    private val knowledge = SharedSettingsKnowledge()
    /** Reconnect history for this controller. Persisted values are read separately, without defaults. */
    private val memory = SharedSettingMemory()
    /** Also retained in the device profile so a service restart cannot revive an uncertain pair. */
    private data class HoldPair(val scope: SharedSettingsKnowledge.Scope, val left: Int, val right: Int)
    private var currentHoldPair: HoldPair? = null
    private val invalidHoldPairs = mutableSetOf<String>()
    private fun settingScope() = SharedSettingsKnowledge.Scope(
        host.deviceAddress.uppercase(), host.sessionId)

    /**
     * 本次固件探测未收到回报的 opcode（2026-11-17）：
     * 0x01 麦克风、0x16 长按模式、0x1A 聆听模式配置、0x1E 自动接听、0x27 软件静音、
     * 0x31 盒声音、0x32 Siri 提示音、0x34 允许关机、0x37 听力保护、0x30 心率、0x3C 系统 Siri、0x40 盒音量。
     * 成功发送先显示「上次设定」；以后收到真实报告时仍由 reported() 覆盖。
     */
    private val WRITE_ONLY_SETTINGS = writeOnlySettings

    // These controls are readable at connection time but need not echo a write (A3049, 0x26).
    // Publish sent history immediately; only the headset may promote it to confirmed.
    private fun refreshAfterWrite(id: String) = id == "adaptive_volume" || id == "conversation"

    /** AIDL snapshot extension; legacy value getters remain binary compatible. */
    fun settingStatusFields(address: String = host.deviceAddress): Map<String, String> = synchronized(pendingControls) {
        val holdPairUncertain = address.uppercase() in invalidHoldPairs ||
            (address.isNotBlank() && address.equals(host.settingsAddress, true) &&
                prefs.getBoolean(KEY_HOLD_PAIR_UNCERTAIN, false))
        val ids = listOf("ear_detection", "conversation", "adaptive_volume", "adaptive_strength",
            "mic_mode", "in_case_tone", "in_case_tone_volume", "chime_volume", "hearing_aid",
            "long_press_modes", "press_hold_left", "press_hold_right", "eq_enabled", "eq_low", "eq_mid", "eq_high") +
            BoolFeature.entries.map { it.id } + ChoiceFeature.entries.map { it.id }
        buildMap {
            for (id in ids) {
                val current = connected && controlReady && address.isNotBlank() &&
                    address.equals(host.deviceAddress, true)
                val status = if (current) knowledge.status(settingScope(), id)
                    else SharedSettingsKnowledge.Status()
                // No echo was observed for these controls; a sent value remains labelled as sent history.
                val noEcho = id in WRITE_ONLY_SETTINGS || refreshAfterWrite(id)
                val sentHistory = status.phase == "requested" && noEcho
                val previousWrite = if (status.phase == "failed" && noEcho)
                    memory.recall(address, id)?.takeIf { it.source == SharedSettingMemory.Source.APPLIED }
                    else null
                val expired = status.phase == "unconfirmed"
                val phase = if (sentHistory || expired || previousWrite != null) "unknown" else status.phase
                // 本会话的回报/写入永远优先；其次是本机记录的真实历史；最后才是本机设置值。
                val recalled = if (phase == "unknown") memory.recall(address, id) else null
                val local = if (phase == "unknown" && recalled == null &&
                    address.isNotBlank() && address.equals(host.settingsAddress, true)) localValue(id) else null
                put("setting_${id}_state", when {
                    phase != "unknown" -> phase
                    recalled != null -> "remembered"
                    local != null -> "local"
                    else -> "unknown"
                })
                // 只写不读的项没有「在途目标」可等：值已经落到「上次设定」，不留 target。
                if (!sentHistory && !expired) status.target?.let { put("setting_${id}_target", it) }
                (recalled?.value ?: status.confirmed)?.let { put("setting_${id}_confirmed", it) }
                recalled?.let { put("setting_${id}_recalled", it.source.token) }
                local?.let { put("setting_${id}_local", it) }
                if (previousWrite != null) put("setting_${id}_write_failed", "true")
                if ((id == "press_hold_left" || id == "press_hold_right") && holdPairUncertain)
                    put("setting_${id}_write_failed", "true")
                // Display history never grants a new session permission to change listening modes.
                if (sentHistory && current && id in WRITE_ONLY_SETTINGS) put("setting_${id}_accepted_current", "true")
            }
        }
    }

    fun isSettingReported(id: String): Boolean = synchronized(pendingControls) {
        settledSetting(id) != null
    }

    private fun settledSetting(id: String): String? = if (connected && controlReady &&
        host.sessionId > 0 && host.deviceAddress.isNotBlank()) knowledge.settled(settingScope(), id) else null

    private fun settledInt(id: String): Int? = settledSetting(id)?.toIntOrNull()
    private fun settledBoolean(id: String): Boolean? = settledSetting(id)?.toBooleanStrictOrNull()

    private fun settledEq(): SharedEqValue? {
        return SharedEqValue(settledBoolean("eq_enabled") ?: return null,
            settledInt("eq_low") ?: return null, settledInt("eq_mid") ?: return null,
            settledInt("eq_high") ?: return null).takeIf { it.valid }
    }

    private fun reported(id: String, value: Any): Boolean {
        val text = value.toString()
        memory.remember(host.deviceAddress, id, text, SharedSettingMemory.Source.REPORTED)
        return knowledge.reported(settingScope(), id, text)
    }

    /**
     * Only an existing, typed value in this headset's profile is a saved phone value.
     * Field initializers and getBoolean/getInt defaults are not observations or user choices.
     */
    private fun localValue(id: String): String? {
        fun savedBoolean(key: String): String? =
            if (prefs.contains(key)) runCatching { prefs.getBoolean(key, false).toString() }.getOrNull() else null
        fun savedInt(key: String, range: IntRange): String? =
            if (prefs.contains(key)) runCatching { prefs.getInt(key, -1).takeIf { it in range }?.toString() }.getOrNull()
            else null
        BoolFeature.byId(id)?.let { return savedBoolean(it.prefKey) }
        ChoiceFeature.byId(id)?.let { return savedInt(it.prefKey, it.values.indices) }
        return when (id) {
            "adaptive_strength" -> savedInt(KEY_ADAPTIVE_ANC, 0..100)
            "long_press_modes" -> savedInt(KEY_LONG_PRESS_MODES, 1..15)
            "press_hold_left" -> savedInt(KEY_PRESS_HOLD_LEFT, 0..1)
            "press_hold_right" -> savedInt(KEY_PRESS_HOLD_RIGHT, 0..1)
            "mic_mode" -> savedInt(KEY_MIC_MODE, 0..2)
            "in_case_tone" -> savedBoolean(KEY_IN_CASE_TONE)
            "in_case_tone_volume" -> savedInt(KEY_IN_CASE_TONE_VOLUME, 0..100)
            "chime_volume" -> savedInt(KEY_TONE_VOLUME, 0..100)
            "hearing_aid" -> savedBoolean(KEY_HEARING_AID)
            "eq_enabled" -> savedBoolean(KEY_CUSTOM_EQ_ON)
            "eq_low" -> savedInt(KEY_CUSTOM_EQ_LOW, 0..100)
            "eq_mid" -> savedInt(KEY_CUSTOM_EQ_MID, 0..100)
            "eq_high" -> savedInt(KEY_CUSTOM_EQ_HIGH, 0..100)
            else -> null
        }
    }

    private fun result(id: String, target: Any, code: Int, preserveConfirmed: Boolean = true): Int {
        if (connected && controlReady && lastWriteScope == settingScope()) {
            if (code == AirPodsResult.OK) {
                val refresh = refreshAfterWrite(id)
                val waitForEcho = !refresh && id !in WRITE_ONLY_SETTINGS
                knowledge.accepted(settingScope(), id, target.toString(), waitForReadback = waitForEcho)
                // 传输层真的发出去了才记；失败、断连一律不落，避免把没生效的值记成状态。
                memory.remember(host.deviceAddress, id, target.toString(), SharedSettingMemory.Source.APPLIED)
                if (refresh) {
                    // One read-only refresh on this session, never repeat the setting or reconnect.
                    // Failure to refresh is not failure of the already accepted transport write.
                    val sent = runCatching { wire.sendNotificationRequest() }.getOrDefault(false)
                    Log.i(TAG, "$id notification refresh session=$controlSessionId sent=$sent")
                } else if (waitForEcho) host.scheduleSettingsRefresh(SharedSettingsKnowledge.READBACK_WAIT_MS)
            } else {
                knowledge.failed(settingScope(), id, target.toString(), preserveConfirmed)
            }
        }
        return code
    }

    /** The caller's monitor serializes this with target changes and disconnects. */
    private fun sessionWrite(send: () -> Boolean): Boolean {
        val expected = settingScope()
        lastWriteScope = expected
        if (!connected || !controlReady) return false
        return send() && connected && controlReady && settingScope() == expected
    }

    private fun needsReadback(): Int {
        statusMessage = "尚未读取耳机设置，请稍后重试"
        host.notifyState()
        return AirPodsResult.ERR_NOT_READY
    }
    private val connected get() = host.connected
    private val controlReady get() = host.controlReady
    private val controlSessionId get() = host.sessionId
    private val modelNumber get() = host.modelNumber
    private val reportedBooleanFeatures get() = host.reportedBooleanFeatures
    private var statusMessage: String
        get() = host.statusMessage
        set(value) { host.statusMessage = value }
    private fun currentModel() = AirPodsModels.of(modelNumber)
    private fun supportsFeature(id: String) = ModelFeaturePolicy.supports(modelNumber, id)
    private var earDetection by values::earDetection
    private var conversational by values::conversational
    private var adaptiveVolume by values::adaptiveVolume
    private var longPressNoiseModes by values::longPressNoiseModes
    private var pressHoldLeft by values::pressHoldLeft
    private var pressHoldRight by values::pressHoldRight
    private val stemPressActions by values::stemPressActions
    private var automaticConnectionEnabled by values::automaticConnectionEnabled
    private var micMode by values::micMode
    private var inCaseToneEnabled by values::inCaseToneEnabled
    private var hearingAidEnabled by values::hearingAidEnabled
    private var inCaseToneVolume by values::inCaseToneVolume
    private var toneVolume by values::toneVolume
    private var adaptiveAncStrength by values::adaptiveAncStrength
    private var customEqEnabled by values::customEqEnabled
    private var customEqLow by values::customEqLow
    private var customEqMid by values::customEqMid
    private var customEqHigh by values::customEqHigh

    /**
     * setBoolFeature 的写入生命周期:成功才记忆;readbackOwned 断连不发不存;失败不记忆。
     */
    private val boolWriter = BooleanSettingWriter(
        save = { prefKey, enabled -> prefs.edit().putBoolean(prefKey, enabled).apply() },
        // Raw transport write keeps a local attempted value out of the device-report cache.
        send = { cmdId, value ->
            wire.sendDataPacket(
                wire.createControlCommandPacket(cmdId.toByte(), byteArrayOf(value.toByte()))
            )
        }
    )

    /**
     * 提示声音量 / 充电盒提示音量的写入生命周期:只发自己那一个 opcode,成功才落盘,断连拒发。
     * 传输走 sendDataPacket,原因同 boolWriter —— socket 写入不是设备回读,不污染状态缓存。
     */
    private val toneWriter = ToneVolumeWriter(
        save = { prefKey, value -> prefs.edit().putInt(prefKey, value).apply() },
        send = { cmdId, value ->
            wire.sendDataPacket(
                wire.createControlCommandPacket(cmdId.toByte(), byteArrayOf(value.toByte()))
            )
        }
    )

    /**
     * [ChoiceFeature]（按下速度 / 按住时长 / 轻扫等待时间 / 旋钮方向）的写入生命周期。
     * 与 `boolWriter` 同型：**只有发送成功才落盘**——旧实现先写 prefs 再发送，导致「失败提示」与
     * 「界面已改成新档」同时出现，且重连握手回放会把这条失败值真的写进耳机（OI-K3 家族新锚点）。
     *
     * 传输走 `sendControlCommand`（与旧实现一致）：它是 *request*，不会把尝试值写进设备回读缓存
     * （见 `AACPManager.sendControlCommand` 上方的 NOTE），所以不需要像 `boolWriter` 那样走 `sendDataPacket`。
     */
    private val choiceWriter = ChoiceSettingWriter(
        save = { prefKey, index -> prefs.edit().putInt(prefKey, index).apply() },
        send = { cmdId, value ->
            wire.sendControlCommand(cmdId, value)
        }
    )

    fun setEarDetection(enabled: Boolean): Int = synchronized(pendingControls) {
        if (connected && !supportsFeature("ear_detection")) return AirPodsResult.ERR_UNSUPPORTED
        if (connected && !controlReady) return AirPodsResult.ERR_NOT_READY
        if (!connected) return AirPodsResult.ERR_NOT_CONNECTED
        // AACP boolean: true=0x01, false=0x02 (LibrePods setControlCommandBoolean)
        val ok = wire.sendControlCommand(
            AACPManager.Companion.ControlCommandIdentifiers.EAR_DETECTION_CONFIG.value,
            enabled
        )
        Log.i(TAG, "setEarDetection enabled=$enabled ok=$ok")
        result("ear_detection", enabled, if (ok) AirPodsResult.OK else AirPodsResult.ERR_PROTOCOL)
        if (!ok) { host.notifyState(); return AirPodsResult.ERR_PROTOCOL }
        host.updateEarDetection(enabled)
        statusMessage = if (enabled) "佩戴检测：开（摘下一只会暂停）" else "佩戴检测：关"
        host.notifyState()
        return AirPodsResult.OK
    }

    fun setConversational(enabled: Boolean): Int = synchronized(pendingControls) {
        if (connected && !supportsFeature("conversation")) return AirPodsResult.ERR_UNSUPPORTED
        if (connected && !controlReady) return AirPodsResult.ERR_NOT_READY
        if (!connected) return AirPodsResult.ERR_NOT_CONNECTED
        val ok = wire.sendControlCommand(
            AACPManager.Companion.ControlCommandIdentifiers.CONVERSATION_DETECT_CONFIG.value,
            enabled
        )
        // 这行日志是"设置页开关巡检"的证据来源：没有它，UI 往返成功也无法证明真的发给了耳机。
        Log.i(TAG, "setConversational enabled=$enabled (CONVERSATION_DETECT_CONFIG) ok=$ok")
        result("conversation", enabled, if (ok) AirPodsResult.OK else AirPodsResult.ERR_PROTOCOL)
        if (!ok) { host.notifyState(); return AirPodsResult.ERR_PROTOCOL }
        conversational = enabled
        host.notifyState()
        return AirPodsResult.OK
    }

    fun applyScopedBooleanEdit(edit: me.hyperpods.bridge.backend.ScopedBooleanEdit): Int = synchronized(pendingControls) {
        if (edit.sessionId <= 0 || edit.address.isBlank()) return AirPodsResult.ERR_INVALID_ARG
        if (!connected) return AirPodsResult.ERR_NOT_CONNECTED
        if (!controlReady) return AirPodsResult.ERR_NOT_READY
        if (host.sessionId != edit.sessionId || !host.deviceAddress.equals(edit.address, true))
            return AirPodsResult.ERR_SUPERSEDED
        when (edit.id) {
            "adaptive_volume" -> setAdaptiveVolume(edit.target)
            "conversation" -> setConversational(edit.target)
            "ear_detection" -> setEarDetection(edit.target)
            "in_case_tone" -> setInCaseToneEnabled(edit.target)
            "hearing_aid" -> setHearingAidEnabled(edit.target)
            else -> setBoolFeature(edit.id, edit.target)
        }
    }

    fun setAdaptiveVolume(enabled: Boolean): Int = synchronized(pendingControls) {
        if (connected && !supportsFeature("adaptive_volume")) return AirPodsResult.ERR_UNSUPPORTED
        if (connected && !controlReady) return AirPodsResult.ERR_NOT_READY
        if (!connected) return AirPodsResult.ERR_NOT_CONNECTED
        val ok = wire.sendControlCommand(
            AACPManager.Companion.ControlCommandIdentifiers.ADAPTIVE_VOLUME_CONFIG.value,
            enabled
        )
        Log.i(TAG, "setAdaptiveVolume enabled=$enabled (ADAPTIVE_VOLUME_CONFIG) ok=$ok")
        result("adaptive_volume", enabled, if (ok) AirPodsResult.OK else AirPodsResult.ERR_PROTOCOL)
        if (!ok) { host.notifyState(); return AirPodsResult.ERR_PROTOCOL }
        adaptiveVolume = enabled
        host.notifyState()
        return AirPodsResult.OK
    }

    fun setAdaptiveAncStrength(strength: Int): Int = synchronized(pendingControls) {
        val code = run {
            val result = AdaptiveStrengthWriter(
                send = { raw ->
                    wire.sendControlCommand(
                        AACPManager.Companion.ControlCommandIdentifiers.AUTO_ANC_STRENGTH.value, raw
                    )
                },
                save = { ui ->
                    // Transport acceptance is not a headset acknowledgement. Keep the local
                    // compatibility value, but only a real 0x2E report may persist it as last observed.
                    adaptiveAncStrength = ui
                }
            ).write(strength, connected, controlReady,
                Capability.ADAPTIVE_AUDIO in currentModel().capabilities)
            if (result == AirPodsResult.OK) {
                // Some firmware does not echo a strength write. Refresh the notification
                // subscription once; never repeat the control value or reconnect for an ack.
                val requested = runCatching { wire.sendNotificationRequest() }.getOrDefault(false)
                Log.i(TAG, "adaptive strength notification refresh session=$controlSessionId sent=$requested")
            }
            result
        }
        statusMessage = if (code == AirPodsResult.OK) {
            me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext, "status_cmd_sent", "自适应强度")
        } else {
            me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext, "status_set_failed_no_code", "自适应强度")
        }
        result("adaptive_strength", strength, code)
        host.notifyState()
        return code
    }

    fun setCustomEqEnabled(enabled: Boolean): Int = synchronized(pendingControls) {
        if (!connected) return AirPodsResult.ERR_NOT_CONNECTED
        if (!controlReady) return AirPodsResult.ERR_NOT_READY
        if (!supportsFeature("eq_enabled")) return AirPodsResult.ERR_UNSUPPORTED
        val current = settledEq() ?: return needsReadback()
        if (current.enabled == enabled) return AirPodsResult.OK
        writeCustomEq(enabled, current.low, current.mid, current.high)
    }

    fun setCustomEq(low: Int, mid: Int, high: Int): Int = synchronized(pendingControls) {
        // 越界**拒绝**，不做静默修正：`coerceIn` 会把 150/-10 变成 100/0 并返回 OK ——
        // 设备被改成用户没要求的边界值，而且没有任何错误位。静默修正只保留在 init 读 prefs 时。
        if (low !in 0..100 || mid !in 0..100 || high !in 0..100) {
            statusMessage = "均衡器:参数越界"
            host.notifyState()
            return AirPodsResult.ERR_INVALID_ARG
        }
        if (!connected) return AirPodsResult.ERR_NOT_CONNECTED
        if (!controlReady) return AirPodsResult.ERR_NOT_READY
        if (!supportsFeature("eq_enabled")) return AirPodsResult.ERR_UNSUPPORTED
        val current = settledEq() ?: return needsReadback()
        if (current == SharedEqValue(current.enabled, low, mid, high)) return AirPodsResult.OK
        return writeCustomEq(current.enabled, low, mid, high)
    }

    private fun currentSessionOrSavedEq(): SharedEqValue? {
        if (!connected || !controlReady || host.sessionId <= 0 || host.deviceAddress.isBlank()) return null
        val fields = settingStatusFields(host.deviceAddress)
        fun value(id: String): String? {
            if (fields["setting_${id}_write_failed"] == "true") return null
            return when (fields["setting_${id}_state"]) {
                "confirmed", "failed", "remembered" -> fields["setting_${id}_confirmed"]
                "local" -> fields["setting_${id}_local"]
                else -> null
            }
        }
        return SharedEqValue(
            value("eq_enabled")?.toBooleanStrictOrNull() ?: return null,
            value("eq_low")?.toIntOrNull() ?: return null,
            value("eq_mid")?.toIntOrNull() ?: return null,
            value("eq_high")?.toIntOrNull() ?: return null
        ).takeIf { it.valid }
    }

    /** Validate the caller's complete snapshot immediately before one complete AACP write. */
    fun applySharedEqEdit(edit: SharedEqEdit): Int = synchronized(pendingControls) {
        if (edit.sessionId <= 0 || edit.address.isBlank() || !edit.expected.valid || !edit.target.valid)
            return AirPodsResult.ERR_INVALID_ARG
        if (!connected) return AirPodsResult.ERR_NOT_CONNECTED
        if (!controlReady) return AirPodsResult.ERR_NOT_READY
        if (!supportsFeature("eq_enabled")) return AirPodsResult.ERR_UNSUPPORTED
        if (host.sessionId != edit.sessionId || !host.deviceAddress.equals(edit.address, true))
            return AirPodsResult.ERR_NOT_READY
        val current = settledEq() ?: currentSessionOrSavedEq()
        if (current == null) {
            // Resetting to recommended (off, 50/50/50) is a complete packet and needs no prior readback.
            if (edit.target == SharedEqValue.RECOMMENDED && edit.expected == SharedEqValue.RECOMMENDED) {
                return writeCustomEq(edit.target.enabled, edit.target.low, edit.target.mid, edit.target.high)
            }
            return needsReadback()
        }
        if (current != edit.expected) {
            statusMessage = me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext, "setting_values_changed")
            host.notifyState()
            return AirPodsResult.ERR_NOT_READY
        }
        if (current == edit.target) return AirPodsResult.OK
        writeCustomEq(edit.target.enabled, edit.target.low, edit.target.mid, edit.target.high)
    }

    private fun writeCustomEq(enabled: Boolean, low: Int, mid: Int, high: Int): Int = synchronized(pendingControls) {
        if (connected && !supportsFeature("eq_enabled")) return AirPodsResult.ERR_UNSUPPORTED
        if (connected && !controlReady) return AirPodsResult.ERR_NOT_READY
        if (!connected) return AirPodsResult.ERR_NOT_CONNECTED
        val connectedNow = connected
        val code = commitSetting(connectedNow, send = {
            wire.sendCustomEqPacket(me.hyperpods.bridge.protocol.data.CustomEq(
                state = if (enabled) 2 else 1, low = low, mid = mid, high = high))
        }, save = {
            customEqEnabled = enabled
            customEqLow = low
            customEqMid = mid
            customEqHigh = high
            prefs.edit().putBoolean(KEY_CUSTOM_EQ_ON, enabled).putInt(KEY_CUSTOM_EQ_LOW, low)
                .putInt(KEY_CUSTOM_EQ_MID, mid).putInt(KEY_CUSTOM_EQ_HIGH, high).apply()
        })
        // A failed follow-up must not revive a report superseded by an unechoed EQ write.
        // Decide once for the whole packet before result() changes any field.
        val preserveConfirmed = code == AirPodsResult.OK || settledEq() != null
        result("eq_enabled", enabled, code, preserveConfirmed)
        result("eq_low", low, code, preserveConfirmed)
        result("eq_mid", mid, code, preserveConfirmed)
        result("eq_high", high, code, preserveConfirmed)
        statusMessage = when {
            code != AirPodsResult.OK -> me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext, "status_write_failed_keep", "均衡器")
            else -> me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext, "status_cmd_sent", "均衡器")
        }
        host.notifyState()
        return code
    }

    fun applyCustomEqFromHeadset(eq: me.hyperpods.bridge.protocol.data.CustomEq) {
        if (!connected || !controlReady || !supportsFeature("eq_enabled")) return
        if (eq.state !in 1..2) return
        val en = eq.isEnabled()
        val l = eq.low.coerceIn(0, 100)
        val m = eq.mid.coerceIn(0, 100)
        val h = eq.high.coerceIn(0, 100)
        val first = listOf(reported("eq_enabled", en), reported("eq_low", l),
            reported("eq_mid", m), reported("eq_high", h)).any { it }
        if (!first && en == customEqEnabled && l == customEqLow && m == customEqMid && h == customEqHigh) return
        customEqEnabled = en
        customEqLow = l
        customEqMid = m
        customEqHigh = h
        prefs.edit()
            .putBoolean(KEY_CUSTOM_EQ_ON, en)
            .putInt(KEY_CUSTOM_EQ_LOW, l)
            .putInt(KEY_CUSTOM_EQ_MID, m)
            .putInt(KEY_CUSTOM_EQ_HIGH, h)
            .apply()
        Log.i(TAG, "CUSTOM_EQ from headset enabled=$en L/M/H=$l/$m/$h")
        host.notifyState()
    }

    fun setMicMode(mode: Int): Int = synchronized(pendingControls) {
        // 同上：mic 5 原来被静默改成 2（「始终左耳」）并返回 OK。
        if (mode !in 0..2) {
            statusMessage = "麦克风:参数越界"
            host.notifyState()
            return AirPodsResult.ERR_INVALID_ARG
        }
        if (connected && !supportsFeature("mic_mode")) return AirPodsResult.ERR_UNSUPPORTED
        if (connected && !controlReady) return AirPodsResult.ERR_NOT_READY
        val m = mode
        if (!connected) return AirPodsResult.ERR_NOT_CONNECTED
        val connectedNow = connected
        val code = commitSetting(connectedNow, send = {
            wire.sendControlCommand(AACPManager.Companion.ControlCommandIdentifiers.MIC_MODE.value, m)
        }, save = {
            micMode = m
            prefs.edit().putInt(KEY_MIC_MODE, m).apply()
        })
        statusMessage = when {
            code != AirPodsResult.OK -> me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext, "status_write_failed_keep", "麦克风")
            else -> "麦克风：" + micModeLabel(m) +
                me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext, "status_cmd_sent_suffix")
        }
        result("mic_mode", mode, code)
        host.notifyState()
        return code
    }

    fun setInCaseToneEnabled(enabled: Boolean): Int = synchronized(pendingControls) {
        if (connected && !supportsFeature("in_case_tone")) return AirPodsResult.ERR_UNSUPPORTED
        if (connected && !controlReady) return AirPodsResult.ERR_NOT_READY
        // 盒相关开关必须盒在身边(否则没有回读、也无从确认);此门不过一律不写字段、不写 pref。
        val gate = host.requireCaseConnected()
        if (gate != AirPodsResult.OK) return gate
        // 只发 0x31(0x01 开 / 0x02 关)。以前这里还顺手夹带一条 CHIME_VOLUME(0x1F),
        // 于是「开关一次盒提示音」会顺手改写提示声音量 —— 两个设置被搅在一起。现在各归各位。
        val ok = wire.sendControlCommand(
            AACPManager.Companion.ControlCommandIdentifiers.IN_CASE_TONE_CONFIG.value,
            enabled
        )
        result("in_case_tone", enabled, if (ok) AirPodsResult.OK else AirPodsResult.ERR_PROTOCOL)
        Log.i(TAG, "setInCaseTone $enabled ok=$ok")
        // 写入成功只代表指令已发出,不是设备回读确认;仅成功才落盘,设备报告另行回读覆盖。
        if (ok) {
            inCaseToneEnabled = enabled
            prefs.edit().putBoolean(KEY_IN_CASE_TONE, enabled).apply()
        }
        statusMessage = if (ok) {
            me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext, "status_cmd_sent", "入盒提示音")
        } else {
            me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext, "status_write_failed_keep", "入盒提示音")
        }
        host.notifyState()
        return if (ok) AirPodsResult.OK else AirPodsResult.ERR_PROTOCOL
    }

    private fun micModeLabel(m: Int): String = when (m) {
        1 -> me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext, "mic_always_right")
        2 -> me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext, "mic_always_left")
        else -> me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext, "mic_auto")
    }

    fun setInCaseToneVolume(volume: Int): Int = synchronized(pendingControls) {
        if (connected && !supportsFeature("in_case_tone_volume")) return AirPodsResult.ERR_UNSUPPORTED
        if (connected && !controlReady) return AirPodsResult.ERR_NOT_READY
        // 2026-10-20 审查 S2-9：0x40 写的是**充电盒**的提示音量，判据必须与同一页的盒开关
        // （setInCaseToneEnabled 先过 host.requireCaseConnected()）保持一致。
        // 旧实现只判 connected —— 盒不在身边时滑杆照样返回 OK 并落盘，用户看到"设置成功"
        // 而耳机侧根本没收到，是标准的假成功；同页两个盒控件判据不一致本身也说不通。
        val gate = host.requireCaseConnected()
        if (gate != AirPodsResult.OK) {
            statusMessage = me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext, "inject_case_volume_unavailable")
            host.notifyState()
            return gate
        }
        val code = toneWriter.write(KEY_IN_CASE_TONE_VOLUME, ToneVolumeChannels.CASE_CMD, volume, connected)
        if (code == AirPodsResult.OK) {
            inCaseToneVolume = volume.coerceIn(0, 100)
            statusMessage = me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext, "status_cmd_sent", "入盒提示音音量")
        } else {
            // 失败也必须改文案：注入页用**实时** statusMessage 做结果行与 Toast，
            // 不写就会继续显示上一条「…指令已发送」—— 用户看到的是成功，实际没发出去。
            statusMessage = me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext, "status_set_failed", "入盒提示音音量", code)
        }
        Log.i(TAG, "setInCaseToneVolume $volume code=$code connected=$connected")
        result("in_case_tone_volume", volume, code)
        host.notifyState()
        return code
    }

    fun applyScopedToneEdit(edit: me.hyperpods.bridge.backend.ScopedToneEdit): Int =
        synchronized(pendingControls) {
            if (edit.sessionId <= 0 || edit.address.isBlank() || edit.target !in 0..100)
                return AirPodsResult.ERR_INVALID_ARG
            if (!connected) return AirPodsResult.ERR_NOT_CONNECTED
            if (!controlReady) return AirPodsResult.ERR_NOT_READY
            if (host.sessionId != edit.sessionId || !host.deviceAddress.equals(edit.address, true))
                return AirPodsResult.ERR_NOT_READY
            if (!supportsFeature("chime_volume")) return AirPodsResult.ERR_UNSUPPORTED
            val current = settledInt("chime_volume")?.takeIf { it in 0..100 } ?: return needsReadback()
            if (current == edit.target) return AirPodsResult.OK
            setToneVolume(edit.target)
        }

    fun setToneVolume(volume: Int): Int = synchronized(pendingControls) {
        if (connected && !supportsFeature("chime_volume")) return AirPodsResult.ERR_UNSUPPORTED
        if (connected && !controlReady) return AirPodsResult.ERR_NOT_READY
        val code = toneWriter.write(KEY_TONE_VOLUME, ToneVolumeChannels.TONE_CMD, volume, connected)
        if (code == AirPodsResult.OK) {
            toneVolume = volume.coerceIn(0, 100)
            statusMessage = me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext, "status_cmd_sent", "提示声音量")
        } else {
            // 同上：失败不写文案 = 界面继续显示上一次的成功行。
            statusMessage = me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext, "status_set_failed", "提示声音量", code)
        }
        Log.i(TAG, "setToneVolume $volume code=$code connected=$connected")
        result("chime_volume", volume, code)
        host.notifyState()
        return code
    }

    fun boolFeature(id: String): Boolean {
        val f = BoolFeature.byId(id) ?: return false
        // Only Pro 2/3 expose this permission. A stale Pro preference cannot disable Off on Max/4/5.
        if (f == BoolFeature.ALLOW_OFF && AirPodsModels.isKnown(modelNumber) &&
            !supportsFeature(id)) return true
        return prefs.getBoolean(f.prefKey, f.defaultOn)
    }

    fun setBoolFeature(id: String, enabled: Boolean): Int = synchronized(pendingControls) {
        val f = BoolFeature.byId(id) ?: run {
            Log.w(TAG, "setBoolFeature: 未知 id=$id")
            return AirPodsResult.ERR_INVALID_ARG
        }
        if (connected && !supportsFeature(id)) return AirPodsResult.ERR_UNSUPPORTED
        if (connected && !controlReady) return AirPodsResult.ERR_NOT_READY
        if (!connected) return AirPodsResult.ERR_NOT_CONNECTED
        val code = boolWriter.write(f.cmd.value.toInt() and 0xff, f.prefKey, f.readbackOwned, enabled, connected)
        Log.i(TAG, "setBoolFeature ${f.id}=$enabled (${f.cmd.name}) code=$code readbackOwned=${f.readbackOwned}")
        result(id, enabled, code)
        statusMessage = me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext,
            if (code == AirPodsResult.OK) "status_cmd_sent" else "status_write_failed_keep", f.id)
        // 失败也要 notify,供 UI 把开关回退到真实状态。
        host.notifyState()
        return code
    }

    fun setHearingAidEnabled(enabled: Boolean): Int = synchronized(pendingControls) {
        if (connected && !supportsFeature("hearing_aid")) return AirPodsResult.ERR_UNSUPPORTED
        if (connected && !controlReady) return AirPodsResult.ERR_NOT_READY
        if (!connected) return AirPodsResult.ERR_NOT_CONNECTED
        val connectedNow = connected
        val code = commitSetting(connectedNow, send = {
            wire.sendControlCommand(AACPManager.Companion.ControlCommandIdentifiers.HEARING_AID.value,
                byteArrayOf(AACP_ON.toByte(), (if (enabled) AACP_ON else AACP_OFF).toByte()))
        }, save = {
            hearingAidEnabled = enabled
            prefs.edit().putBoolean(KEY_HEARING_AID, enabled).apply()
        })
        statusMessage = when {
            code != AirPodsResult.OK -> me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext, "status_write_failed_keep", "听力辅助")
            else -> me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext, "status_cmd_sent", "听力辅助")
        }
        result("hearing_aid", enabled, code)
        host.notifyState()
        return code
    }

    fun choiceFeature(id: String): Int {
        val f = ChoiceFeature.byId(id) ?: return 0
        return prefs.getInt(f.prefKey, f.defaultIndex).coerceIn(0, f.values.size - 1)
    }

    fun setChoiceFeature(id: String, index: Int): Int = synchronized(pendingControls) {
        val f = ChoiceFeature.byId(id) ?: run {
            Log.w(TAG, "setChoiceFeature: 未知 id=$id")
            return AirPodsResult.ERR_INVALID_ARG
        }
        val value = f.valueAt(index) ?: run {
            Log.w(TAG, "setChoiceFeature: $id index $index 越界")
            return AirPodsResult.ERR_INVALID_ARG
        }
        if (id == "crown_rotation") return AirPodsResult.ERR_UNSUPPORTED
        val connectedNow = connected
        if (connectedNow && !supportsFeature(id)) return AirPodsResult.ERR_UNSUPPORTED
        if (connectedNow && !controlReady) return AirPodsResult.ERR_NOT_READY
        if (!connectedNow) return AirPodsResult.ERR_NOT_CONNECTED
        // Neither a UI default nor the last phone profile is evidence for this dependency.
        if (id == "volume_swipe_interval" && settledBoolean("volume_swipe") != true) return needsReadback()
        val code = choiceWriter.write(f.cmd.value, f.prefKey, index, value, connectedNow)
        result(id, index, code)
        statusMessage = me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext,
            if (code == AirPodsResult.OK) "status_cmd_sent" else "status_write_failed_keep", f.id)
        Log.i(TAG, "setChoiceFeature ${f.id}=$index (${f.cmd.name} $value) code=$code")
        host.notifyState()
        return code
    }

    private fun currentOrSavedListeningMask(): Int? {
        settledInt("long_press_modes")?.takeIf { it in 1..15 }?.let { return it }
        if (!connected || !controlReady || host.sessionId <= 0 || host.deviceAddress.isBlank()) return null
        val fields = settingStatusFields(host.deviceAddress)
        if (fields["setting_long_press_modes_write_failed"] == "true") return null
        val raw = when (fields["setting_long_press_modes_state"]) {
            "remembered" -> fields["setting_long_press_modes_confirmed"]
            "local" -> fields["setting_long_press_modes_local"]
            else -> null
        }
        return raw?.toIntOrNull()?.takeIf { it in 1..15 }
    }

    fun applySharedListeningMaskEdit(edit: me.hyperpods.bridge.backend.SharedListeningMaskEdit): Int =
        synchronized(pendingControls) {
            if (edit.sessionId <= 0 || edit.address.isBlank() ||
                edit.expected !in 1..15 || edit.target !in 1..15) return AirPodsResult.ERR_INVALID_ARG
            if (!connected) return AirPodsResult.ERR_NOT_CONNECTED
            if (!controlReady) return AirPodsResult.ERR_NOT_READY
            if (!currentModel().supports(Capability.LISTENING_MODE)) return AirPodsResult.ERR_UNSUPPORTED
            if (host.sessionId != edit.sessionId || !host.deviceAddress.equals(edit.address, true))
                return AirPodsResult.ERR_NOT_READY
            val current = currentOrSavedListeningMask() ?: return needsReadback()
            if (current != edit.expected) {
                statusMessage = me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext, "setting_values_changed")
                host.notifyState()
                return AirPodsResult.ERR_NOT_READY
            }
            // An expected edit is exact: do not strip a forbidden bit and acknowledge a different mask.
            if (edit.target and supportedListeningMask() != edit.target || !LongPressMaskPolicy.isUsable(edit.target))
                return AirPodsResult.ERR_INVALID_ARG
            val includesOff = edit.target and LongPressMaskPolicy.OFF_BIT != 0
            if (includesOff && supportsFeature("allow_off") && settledBoolean("allow_off") == false)
                return needsReadback()
            if (current == edit.target) return AirPodsResult.OK
            if (knowledge.status(settingScope(), "allow_off").phase == "requested") return needsReadback()
            return writeLongPressNoiseModes(edit.target, allowOff = includesOff)
        }

    fun setLongPressNoiseModes(mask: Int): Int = synchronized(pendingControls) {
        if (connected && !currentModel().supports(Capability.LISTENING_MODE)) return AirPodsResult.ERR_UNSUPPORTED
        if (connected && !controlReady) return AirPodsResult.ERR_NOT_READY
        if (!connected) return AirPodsResult.ERR_NOT_CONNECTED
        val allowOff = if (supportsFeature("allow_off")) {
            if (knowledge.status(settingScope(), "allow_off").phase == "requested") return needsReadback()
            settledBoolean("allow_off") != false
        } else true
        writeLongPressNoiseModes(mask, allowOff)
    }

    /** Explicit choices retain their device/session and, for a side edit, the captured companion. */
    fun applyScopedGestureEdit(edit: me.hyperpods.bridge.backend.ScopedGestureEdit): Int =
        synchronized(pendingControls) {
            if (edit.sessionId <= 0 || edit.address.isBlank()) return AirPodsResult.ERR_INVALID_ARG
            if (!connected) return AirPodsResult.ERR_NOT_CONNECTED
            if (!controlReady || host.sessionId != edit.sessionId ||
                !host.deviceAddress.equals(edit.address, true)) return AirPodsResult.ERR_NOT_READY
            when (edit) {
                is me.hyperpods.bridge.backend.ScopedGestureEdit.Side -> {
                    if (edit.action !in 0..1 || edit.companion.action !in 0..1) return AirPodsResult.ERR_INVALID_ARG
                    if (!supportsFeature("press_hold_left")) return AirPodsResult.ERR_UNSUPPORTED
                    val current = ControlUiSnapshot(host.sessionId, 0, host.deviceAddress, connected, 0,
                        settingStatusFields())
                    // A newer observation, another choice or a failed partial write invalidates the
                    // captured companion, including a change of value provenance.
                    if (HoldActionValue.from(current, !edit.left) != edit.companion) return needsReadback()
                    val code = writeHoldActions(
                        if (edit.left) edit.action else edit.companion.action,
                        if (edit.left) edit.companion.action else edit.action)
                    statusMessage = me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext,
                        if (code == AirPodsResult.OK) "status_cmd_sent" else "status_hold_write_failed",
                        me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext,
                            if (edit.left) "row_press_hold_left" else "row_press_hold_right"))
                    host.notifyState()
                    code
                }
                is me.hyperpods.bridge.backend.ScopedGestureEdit.Actions -> {
                    if (edit.left !in 0..1 || edit.right !in 0..1) return AirPodsResult.ERR_INVALID_ARG
                    if (!supportsFeature("press_hold_left")) return AirPodsResult.ERR_UNSUPPORTED
                    val code = writeHoldActions(edit.left, edit.right)
                    statusMessage = me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext,
                        if (code == AirPodsResult.OK) "status_cmd_sent" else "status_write_failed_keep",
                        me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext, "setting_hold_pair"))
                    host.notifyState()
                    code
                }
                is me.hyperpods.bridge.backend.ScopedGestureEdit.Modes -> {
                    if (!currentModel().supports(Capability.LISTENING_MODE)) return AirPodsResult.ERR_UNSUPPORTED
                    if (edit.mask !in 1..15 || edit.mask and supportedListeningMask() != edit.mask ||
                        !LongPressMaskPolicy.isUsable(edit.mask)) return AirPodsResult.ERR_INVALID_ARG
                    val allowOff = !supportsFeature("allow_off") ||
                        SharedSettingPermission.booleanValue(settingStatusFields(), "allow_off") != false
                    if (edit.mask and LongPressMaskPolicy.OFF_BIT != 0 && !allowOff) return needsReadback()
                    writeLongPressNoiseModes(edit.mask, allowOff)
                }
            }
        }

    private fun writeLongPressNoiseModes(mask: Int, allowOff: Boolean): Int {
        val effective = LongPressMaskPolicy.gate(mask, allowOff, supportedListeningMask())
        val code = ListeningMaskWriter(
            send = { value ->
                wire.sendDataPacket(wire.createControlCommandPacket(
                    AACPManager.Companion.ControlCommandIdentifiers.LISTENING_MODE_CONFIGS.value,
                    byteArrayOf(value.toByte())
                ))
            },
            save = { value ->
                longPressNoiseModes = value
                prefs.edit().putInt(KEY_LONG_PRESS_MODES, value).apply()
            }
        ).write(effective, allowOff, supportedListeningMask(), connected)
        Log.i(TAG, "setLongPressNoiseModes mask=0x${mask.toString(16)} code=$code")
        if (code == AirPodsResult.OK) statusMessage = "按住模式指令已发送"
        result("long_press_modes", effective, code)
        host.notifyState()
        return code
    }

    fun supportedListeningMask(): Int {
        val model = currentModel()
        return model.listeningModeMask()
    }

    fun setPressHoldLeft(action: Int): Int = setPressHoldSide(left = true, action = action)

    fun setPressHoldRight(action: Int): Int = setPressHoldSide(left = false, action = action)

    private fun setPressHoldSide(left: Boolean, action: Int): Int = synchronized(pendingControls) {
        if (action !in 0..1) return AirPodsResult.ERR_INVALID_ARG
        if (connected && !supportsFeature("press_hold_left")) return AirPodsResult.ERR_UNSUPPORTED
        if (connected && !controlReady) return AirPodsResult.ERR_NOT_READY
        if (!connected) return AirPodsResult.ERR_NOT_CONNECTED
        // This packet writes both buds. Never fill the untouched side from an old phone cache.
        val currentLeft = settledInt("press_hold_left")?.takeIf { it in 0..1 } ?: return needsReadback()
        val currentRight = settledInt("press_hold_right")?.takeIf { it in 0..1 } ?: return needsReadback()
        val nextLeft = if (left) action else currentLeft
        val nextRight = if (left) currentRight else action
        val code = writeHoldActions(nextLeft, nextRight)
        if (code != AirPodsResult.OK) {
            statusMessage = me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext, "status_hold_write_failed")
            host.notifyState()
            return code
        }
        val label = me.hyperpods.bridge.xposed.ModuleStrings.resolve(
            appContext, if (action == 1) "inject_hold_action_assistant" else "inject_hold_action_listening"
        )
        val side = me.hyperpods.bridge.xposed.ModuleStrings.resolve(
            appContext, if (left) "row_side_left" else "row_side_right"
        )

        Log.i(
            TAG,
            "setPressHold $side=$action code=$code connected=$connected " +
                "L=$pressHoldLeft R=$pressHoldRight"
        )
        statusMessage = me.hyperpods.bridge.xposed.ModuleStrings.resolve(
            appContext, "status_hold_sent", side, label
        )
        host.notifyState()
        return AirPodsResult.OK
    }

    private fun writeHoldActions(left: Int, right: Int): Int {
        val opening = settingScope()
        val openingPrefs = prefs.takeIf { opening.address.equals(host.settingsAddress, true) }
        var holdWritten = false
        val code = HoldConfigurationWriter(
            sendHold = { l, r -> sendClickHoldMode(l, r) { holdWritten = true } },
            sendStem = { l, r -> applyStemConfigForHoldActions(l, r) },
            save = { l, r ->
                pressHoldLeft = l
                pressHoldRight = r
                prefs.edit().putInt(KEY_PRESS_HOLD_LEFT, l).putInt(KEY_PRESS_HOLD_RIGHT, r).apply()
            }
        ).write(left, right, connected)
        if (code == AirPodsResult.OK) {
            currentHoldPair = HoldPair(opening, left, right)
            invalidHoldPairs.remove(opening.address)
            if (openingPrefs?.contains(KEY_HOLD_PAIR_UNCERTAIN) == true)
                openingPrefs.edit().remove(KEY_HOLD_PAIR_UNCERTAIN).apply()
        } else if (holdWritten) {
            currentHoldPair = null
            invalidHoldPairs.add(opening.address)
            openingPrefs?.edit()?.putBoolean(KEY_HOLD_PAIR_UNCERTAIN, true)?.apply()
        }
        // A partial write cannot leave the old report usable as a companion.
        result("press_hold_left", left, code, preserveConfirmed = !holdWritten)
        result("press_hold_right", right, code, preserveConfirmed = !holdWritten)
        return code
    }

    fun applyHoldAndStemToHeadset(): Boolean = synchronized(pendingControls) {
        if (!connected || !controlReady || !supportsFeature("stem_single")) return false
        return try {
            // Reconnection restores this host's event subscription only. CLICK_HOLD_MODE
            // is a shared headset preference and is written only by an explicit hold edit.
            applyStemConfigForHoldActions()
        } catch (t: Throwable) {
            Log.w(TAG, "applyHoldAndStemToHeadset", t)
            false
        }
    }

    private fun sendClickHoldMode(left: Int, right: Int, onSent: () -> Unit): Boolean {
        // The shared codec owns both action meanings and the right/left wire order.
        val bytes = HoldActionEncoding.encode(left, right)
        // Documented order: right, left.
        val ok = sessionWrite {
            transport.sendControlCommand(
                AACPManager.Companion.ControlCommandIdentifiers.CLICK_HOLD_MODE.value, bytes
            ).also { if (it) onSent() }
        }
        Log.i(TAG, "CLICK_HOLD_MODE R=${"%02X".format(bytes[0])} L=${"%02X".format(bytes[1])} ok=$ok")
        return ok
    }

    /**
     * STEM_CONFIG (0x39): host owns single/double/triple always so custom mapping works.
     * Long-press host-owned only when either ear is 手机助理 (otherwise firmware cycles
     * listening modes via CLICK_HOLD 0x05 + LISTENING_MODE_CONFIGS).
     */
    private fun applyStemConfigForHoldActions(): Boolean {
        val pair = currentHoldPair?.takeIf { it.scope == settingScope() }
        return applyStemConfigForHoldActions(pair?.left, pair?.right)
    }

    private fun applyStemConfigForHoldActions(left: Int?, right: Int?): Boolean {
        val longPressCustomized = left == 1 || right == 1
        val ok = wire.sendStemConfigPacket(
            singlePressCustomized = true,
            doublePressCustomized = true,
            triplePressCustomized = true,
            longPressCustomized = longPressCustomized
        )
        Log.i(
            TAG,
            "STEM_CONFIG single/double/triple=host longPressCustomized=$longPressCustomized ok=$ok"
        )
        return ok
    }

    fun stemPressAction(pressType: Int): Int {
        val i = pressType.coerceIn(0, 2)
        return stemPressActions[i]
    }

    fun setStemPressAction(pressType: Int, action: Int): Int = synchronized(pendingControls) {
        if (connected && !supportsFeature("stem_single")) return AirPodsResult.ERR_UNSUPPORTED
        if (connected && !controlReady) return AirPodsResult.ERR_NOT_READY
        if (host.settingsTarget.isBlank() || !host.settingsTarget.equals(host.settingsAddress, true))
            return AirPodsResult.ERR_NOT_READY
        val i = pressType.coerceIn(0, 2)
        val a = action.coerceIn(0, STEM_CYCLE)
        stemPressActions[i] = a
        val key = when (i) {
            0 -> KEY_STEM_SINGLE
            1 -> KEY_STEM_DOUBLE
            else -> KEY_STEM_TRIPLE
        }
        prefs.edit().putInt(key, a).apply()
            statusMessage = "按压" + ProtocolSession.pressTypeLabel(appContext, i) + "：" + ProtocolSession.stemActionLabel(appContext, a)
        host.notifyState()
        if (!connected) {
            Log.i(TAG, "setStemPress $i=$a saved locally; next admitted session may subscribe")
            return AirPodsResult.OK
        }
        val ok = applyStemConfigForHoldActions()
        // Local mapping survives, but failed host-event configuration is visible.
        statusMessage = if (ok) {
            me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext, "status_press_map_sent")
        } else {
            me.hyperpods.bridge.xposed.ModuleStrings.resolve(appContext, "status_press_map_failed")
        }
        host.notifyState()
        Log.i(TAG, "setStemPress $i=$a stemConfigOk=$ok")
        return if (ok) AirPodsResult.OK else AirPodsResult.ERR_PROTOCOL
    }

    /** This phone's connection preference must not rewrite the headset's Apple-host preference. */
    fun setAutomaticConnectionEnabled(enabled: Boolean): Int = synchronized(pendingControls) {
        automaticConnectionEnabled = enabled
        prefs.edit().putBoolean(KEY_AUTO_CONNECT, enabled).apply()
        statusMessage = if (enabled) "本机自动连接已开启" else "本机自动连接已关闭"
        host.notifyState()
        return AirPodsResult.OK
    }

    /**
     * Compatibility entry point for the owner's once-per-session ticket. Saved shared
     * values are retained for migration/reference only; the headset supplies current values.
     * Session-level stem subscriptions are restored separately by the owner.
     */
    fun replaySavedSettings(): Unit = synchronized(pendingControls) {
        if (!connected || !controlReady || !AirPodsModels.isKnown(modelNumber)) return@synchronized
        Log.i(TAG, "shared settings await headset reports session=$controlSessionId")
    }

    fun onControlCommandReceived(controlCommand: ByteArray) {
        if (!connected || !controlReady || !AirPodsModels.isKnown(modelNumber)) return
        // Device reports update shared settings and listening mode without writeback.
        try {
            val cmd = AACPManager.ControlCommand.fromByteArray(controlCommand)
            val feature = BoolFeature.entries.firstOrNull { it.cmd.value == cmd.identifier }
            if (feature != null) {
                if (!supportsFeature(feature.id)) return
                val enabled = BooleanControlValue.decode(cmd.value) ?: return
                reportedBooleanFeatures.add(feature)
                val observed = reported(feature.id, enabled)
                val changed = !prefs.contains(feature.prefKey) ||
                    prefs.getBoolean(feature.prefKey, feature.defaultOn) != enabled
                if (changed) prefs.edit().putBoolean(feature.prefKey, enabled).apply()
                Log.i(TAG, "control readback ${feature.id}=$enabled changed=$changed")
                if (changed || observed) host.notifyState()
                return
            }
            val choice = ChoiceFeature.entries.firstOrNull { it.cmd.value == cmd.identifier }
            if (choice != null) {
                if (!supportsFeature(choice.id)) return
                val raw = cmd.value.firstOrNull()?.toInt()?.and(0xFF) ?: return
                val index = choice.indexOfRaw(raw) ?: return
                val observed = reported(choice.id, index)
                val changed = !prefs.contains(choice.prefKey) ||
                    prefs.getInt(choice.prefKey, choice.defaultIndex) != index
                if (changed) prefs.edit().putInt(choice.prefKey, index).apply()
                Log.i(TAG, "control readback ${choice.id}=$index raw=$raw changed=$changed")
                if (changed || observed) host.notifyState()
                return
            }
            when (cmd.identifier) {
                AACPManager.Companion.ControlCommandIdentifiers.MIC_MODE.value -> {
                    if (!supportsFeature("mic_mode")) return
                    val value = cmd.value.firstOrNull()?.toInt()?.and(0xFF) ?: return
                    if (value !in 0..2) return
                    reported("mic_mode", value)
                    micMode = value
                    prefs.edit().putInt(KEY_MIC_MODE, value).apply()
                    host.notifyState()
                }
                AACPManager.Companion.ControlCommandIdentifiers.EAR_DETECTION_CONFIG.value -> {
                    if (!supportsFeature("ear_detection")) return
                    val enabled = BooleanControlValue.decode(cmd.value) ?: return
                    reported("ear_detection", enabled)
                    host.updateEarDetection(enabled)
                    host.notifyState()
                }
                AACPManager.Companion.ControlCommandIdentifiers.CONVERSATION_DETECT_CONFIG.value -> {
                    if (!supportsFeature("conversation")) return
                    conversational = BooleanControlValue.decode(cmd.value) ?: return
                    reported("conversation", conversational)
                    host.notifyState()
                }
                AACPManager.Companion.ControlCommandIdentifiers.ADAPTIVE_VOLUME_CONFIG.value -> {
                    if (!supportsFeature("adaptive_volume")) return
                    adaptiveVolume = BooleanControlValue.decode(cmd.value) ?: return
                    reported("adaptive_volume", adaptiveVolume)
                    host.notifyState()
                }
                AACPManager.Companion.ControlCommandIdentifiers.AUTOMATIC_CONNECTION_CONFIG.value -> {
                    // 0x20 is a headset preference. It does not change this phone's reconnect policy.
                    return
                }
                AACPManager.Companion.ControlCommandIdentifiers.CHIME_VOLUME.value -> {
                    if (!supportsFeature("chime_volume")) return
                    // 提示声音量设备回读(0x1F),与盒音量 0x40 完全分开。
                    val v = cmd.value.firstOrNull()?.toInt()?.and(0xFF) ?: return
                    if (v in 0..100) {
                        // 回读一律落 pref(即使正好等于默认值):否则重启后读不出来过。
                        prefs.edit().putInt(KEY_TONE_VOLUME, v).apply()
                        if (reported("chime_volume", v) || v != toneVolume) {
                            toneVolume = v
                            Log.i(TAG, "tone volume readback=$v")
                            host.notifyState()
                        }
                    }
                }
                AACPManager.Companion.ControlCommandIdentifiers.IN_CASE_TONE_CONFIG.value -> {
                    if (!supportsFeature("in_case_tone")) return
                    // 盒开关设备回读(0x31):单字节,on/off 与本地一致。
                    val enabled = BooleanControlValue.decode(cmd.value) ?: return
                    if (reported("in_case_tone", enabled) || enabled != inCaseToneEnabled) {
                        inCaseToneEnabled = enabled
                        prefs.edit().putBoolean(KEY_IN_CASE_TONE, enabled).apply()
                        Log.i(TAG, "in_case_tone readback=$enabled")
                        host.notifyState()
                    }
                }
                AACPManager.Companion.ControlCommandIdentifiers.IN_CASE_TONE_VOLUME.value -> {
                    if (!supportsFeature("in_case_tone_volume")) return
                    // 盒提示音量设备回读(0x40)。
                    val v = cmd.value.firstOrNull()?.toInt()?.and(0xFF) ?: return
                    if (v in 0..100) {
                        prefs.edit().putInt(KEY_IN_CASE_TONE_VOLUME, v).apply()
                        if (reported("in_case_tone_volume", v) || v != inCaseToneVolume) {
                            inCaseToneVolume = v
                            Log.i(TAG, "case tone volume readback=$v")
                            host.notifyState()
                        }
                    }
                }
                AACPManager.Companion.ControlCommandIdentifiers.HEARING_AID.value -> {
                    if (!supportsFeature("hearing_aid")) return
                    // Enrollment and enabled are distinct bytes. Reconnection reads the
                    // enabled byte; it never enrolls or changes the hearing-aid setting.
                    val raw = cmd.value.getOrNull(1) ?: return
                    val enabled = BooleanControlValue.decode(byteArrayOf(raw)) ?: return
                    val changed = reported("hearing_aid", enabled) || hearingAidEnabled != enabled
                    hearingAidEnabled = enabled
                    prefs.edit().putBoolean(KEY_HEARING_AID, enabled).apply()
                    Log.i(TAG, "control readback hearing_aid=$enabled changed=$changed")
                    if (changed) host.notifyState()
                }
                AACPManager.Companion.ControlCommandIdentifiers.LISTENING_MODE.value -> {
                    if (!currentModel().supports(Capability.LISTENING_MODE)) return
                    // value[0] is AACP mode: 1=Off 2=ANC 3=Transparency 4=Adaptive
                    val raw = cmd.value.firstOrNull()?.toInt()?.and(0xFF) ?: return
                    host.onListeningModeReport(raw)
                }
                AACPManager.Companion.ControlCommandIdentifiers.LISTENING_MODE_CONFIGS.value -> {
                    if (!currentModel().supports(Capability.LISTENING_MODE)) return
                    val raw = cmd.value.firstOrNull()?.toInt()?.and(0xFF) ?: return
                    val m = raw and 0x0F
                    if (m != 0 && (reported("long_press_modes", m) || m != longPressNoiseModes)) {
                        longPressNoiseModes = m
                        prefs.edit().putInt(KEY_LONG_PRESS_MODES, m).apply()
                        Log.i(TAG, "LISTENING_MODE_CONFIGS from headset=0x${m.toString(16)}")
                        host.notifyState()
                    }
                }
                AACPManager.Companion.ControlCommandIdentifiers.AUTO_ANC_STRENGTH.value -> {
                    if (!supportsFeature("adaptive_strength")) return
                    val raw = cmd.value.firstOrNull()?.toInt()?.and(0xFF) ?: return
                    if (raw !in 0..100) return
                    val report = host.recordAdaptiveStrength(raw)
                    reported("adaptive_strength", report.strength)
                    adaptiveAncStrength = report.strength
                    prefs.edit().putInt(KEY_ADAPTIVE_ANC, report.strength).apply()
                    Log.i(TAG, "AUTO_ANC_STRENGTH readback session=${report.sessionId} " +
                        "seq=${report.sequence} raw=$raw ui=${report.strength}")
                    host.notifyState()
                }
                AACPManager.Companion.ControlCommandIdentifiers.CLICK_HOLD_MODE.value -> {
                    if (!supportsFeature("press_hold_left")) return
                    // value[0]=right, value[1]=left
                    val r = cmd.value.getOrNull(0)?.toInt()?.and(0xFF) ?: return
                    val l = cmd.value.getOrNull(1)?.toInt()?.and(0xFF)
                        ?: run {
                            // ControlCommand trims zero padding. A missing/zero left
                            // value is unknown, not permission to copy the right bud.
                            Log.w(TAG, "CLICK_HOLD_MODE: missing left value, ignored")
                            return
                        }
                    // 与发送共用编码：05=聆听模式，01=手机助理。
                    // 未知值只记日志、不落盘，不能把未知报告变成默认动作再重放。
                    val newR = HoldActionEncoding.decode(r) ?: run {
                        Log.w(TAG, "CLICK_HOLD_MODE: unknown right=0x${Integer.toHexString(r)}, ignored")
                        return
                    }
                    val newL = HoldActionEncoding.decode(l) ?: run {
                        Log.w(TAG, "CLICK_HOLD_MODE: unknown left=0x${Integer.toHexString(l)}, ignored")
                        return
                    }
                    currentHoldPair = HoldPair(settingScope(), newL, newR)
                    invalidHoldPairs.remove(host.deviceAddress.uppercase())
                    if (host.deviceAddress.equals(host.settingsAddress, true) &&
                        prefs.contains(KEY_HOLD_PAIR_UNCERTAIN))
                        prefs.edit().remove(KEY_HOLD_PAIR_UNCERTAIN).apply()
                    val observed = listOf(reported("press_hold_left", newL),
                        reported("press_hold_right", newR)).any { it }
                    if (observed || newR != pressHoldRight || newL != pressHoldLeft) {
                        pressHoldRight = newR
                        pressHoldLeft = newL
                        prefs.edit()
                            .putInt(KEY_PRESS_HOLD_LEFT, pressHoldLeft)
                            .putInt(KEY_PRESS_HOLD_RIGHT, pressHoldRight)
                            .apply()
                        Log.i(TAG, "CLICK_HOLD_MODE from headset L=$newL R=$newR")
                        host.notifyState()
                    }
                }
            }
        } catch (t: Throwable) {
            Log.d(TAG, "onControlCommand: ${t.message}")
        }
    }

    companion object {
        private const val TAG = "HyperPods/Protocol"
        private const val KEY_HOLD_PAIR_UNCERTAIN = "press_hold_pair_uncertain"
    }
}

/** Remembered controls belong to one earbud address. Legacy values migrate only to their saved target. */
internal object SessionSettingsProfiles {
    private const val MIGRATED = "profile_initialized"
    private val keys = setOf(KEY_ADAPTIVE_ANC, KEY_AUTO_CONNECT, KEY_CUSTOM_EQ_HIGH, KEY_CUSTOM_EQ_LOW,
        KEY_CUSTOM_EQ_MID, KEY_CUSTOM_EQ_ON, KEY_HEARING_AID, KEY_IN_CASE_TONE, KEY_IN_CASE_TONE_VOLUME,
        KEY_LONG_PRESS_MODES, KEY_MIC_MODE, KEY_PRESS_HOLD_LEFT, KEY_PRESS_HOLD_RIGHT, KEY_STEM_DOUBLE,
        KEY_STEM_SINGLE, KEY_STEM_TRIPLE, KEY_TONE_VOLUME, "preferred_noise_mode", "mode_before_transparency",
        "user_chose_transparency") + BoolFeature.entries.map { it.prefKey } + ChoiceFeature.entries.map { it.prefKey }

    // 2026-11-11 continuousfix1：首次迁移与偏好导入必须串行，否则较早的迁移快照会覆盖
    // 已经报告成功的导入值。锁对象就是这个文件的 SharedPreferences 实例本身。
    fun migrateLegacy(legacy: SharedPreferences, target: SharedPreferences, address: String) =
        synchronized(target) {
            if (target.getBoolean(MIGRATED, false)) return@synchronized
            val edit = target.edit()
            if (address.equals(legacy.getString(ProtocolSession.KEY_DEVICE_MAC, ""), true)) {
                for ((key, value) in legacy.all) {
                    if (key !in keys || target.contains(key)) continue
                    when (value) {
                        is Boolean -> edit.putBoolean(key, value)
                        is Int -> edit.putInt(key, value)
                    }
                }
            }
            edit.putBoolean(MIGRATED, true).apply()
        }
}
