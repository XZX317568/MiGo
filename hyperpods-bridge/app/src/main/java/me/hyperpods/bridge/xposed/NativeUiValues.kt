package me.hyperpods.bridge.xposed

import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.SharedSettingUi
import me.hyperpods.bridge.protocol.AirPodsModels
import me.hyperpods.bridge.protocol.BoolFeature
import me.hyperpods.bridge.protocol.ChoiceFeature
import me.hyperpods.bridge.protocol.ToneVolumeChannels

/** Read-only local projection for existing renderers. Missing fields throw into their existing
 * per-row unread handling; this type deliberately has no Binder or command interface.
 */
internal class NativeUiValues(val snapshot: ControlUiSnapshot) {
    fun setting(id: String) = SharedSettingUi.from(snapshot, id, expectedAddress = snapshot.deviceAddress)
    fun confirmedInt(id: String) = setting(id).takeIf { it.settled }?.confirmedInt()
    fun confirmedBoolean(id: String) = setting(id).takeIf { it.settled }?.confirmedBoolean()
    fun status(id: String): String? {
        val value = setting(id)
        // Only write-only switches show a labelled suggestion. A choice or slider needs a real value.
        if (value.phase == SharedSettingUi.Phase.UNKNOWN && id != "eq_enabled" &&
            id in me.hyperpods.bridge.protocol.writeOnlySettings && defaultValue(id) is Boolean)
            return "setting_value_default"
        return value.statusKey
    }

    /** Documented defaults used only when the headset has not supplied a value. */
    private fun defaultValue(id: String): Any? = when (id) {
        "ear_detection" -> true
        "conversation", "adaptive_volume" -> false
        "in_case_tone" -> true
        "hearing_aid" -> false
        "mic_mode" -> 0
        "press_hold_left", "press_hold_right" -> 0
        "long_press_modes" -> 0x0F
        "in_case_tone_volume" -> ToneVolumeChannels.DEFAULT_CASE
        "chime_volume" -> ToneVolumeChannels.DEFAULT_TONE
        "adaptive_strength" -> 50
        "eq_enabled" -> false
        "eq_low", "eq_mid", "eq_high" -> 50
        else -> BoolFeature.byId(id)?.defaultOn ?: ChoiceFeature.byId(id)?.defaultIndex
    }

    /** For display only. Editors must check the session and settled values separately. */
    fun intValue(id: String): Int? = setting(id).intValue() ?: (defaultValue(id) as? Int)
    fun booleanValue(id: String): Boolean? = setting(id).booleanValue() ?: (defaultValue(id) as? Boolean)

    private fun sharedBoolean(id: String): Boolean =
        booleanValue(id) ?: throw NoSuchElementException("Unread $id")
    private fun sharedInt(id: String): Int = intValue(id) ?: -1
    val isConnected get() = snapshot.connected
    val deviceName get() = snapshot.textValues.getValue("device_name")
    val modelNumber get() = snapshot.textValues.getValue("model_number")
    val modelName get() = snapshot.textValues.getValue("model_name")
    val firmwareVersion get() = snapshot.textValues.getValue("firmware")
    val serialNumber get() = snapshot.textValues.getValue("serial")
    val statusMessage get() = snapshot.textValues["status"]
    val isEarDetectionEnabled get() = sharedBoolean("ear_detection")
    val isConversationalAwarenessEnabled get() = sharedBoolean("conversation")
    val isAdaptiveVolumeEnabled get() = sharedBoolean("adaptive_volume")
    val isCaseConnected get() = snapshot.booleanValues.getValue("case_connected")
    val isInCaseToneEnabled get() = sharedBoolean("in_case_tone")
    val isHearingAidEnabled get() = sharedBoolean("hearing_aid")
    val isMultiDeviceEnabled get() = snapshot.booleanValues.getValue("multi_device")
    val isAutomaticConnectionEnabled get() = snapshot.booleanValues.getValue("auto_connect")
    val isCustomEqEnabled get() = sharedBoolean("eq_enabled")
    val pressHoldLeft get() = sharedInt("press_hold_left")
    val pressHoldRight get() = sharedInt("press_hold_right")
    val micMode get() = sharedInt("mic_mode")
    val toneVolume get() = sharedInt("chime_volume")
    val inCaseToneVolume get() = sharedInt("in_case_tone_volume")
    val customEqLow get() = sharedInt("eq_low")
    val customEqMid get() = sharedInt("eq_mid")
    val customEqHigh get() = sharedInt("eq_high")
    fun getToggle(id: String) = if (id in LOCAL_TOGGLES) snapshot.toggles.getValue(id) else sharedBoolean(id)
    fun getChoice(id: String) = sharedInt(id)
    companion object {
        /** No former values, physical session or local switches cross into offline presentation. */
        fun unavailable(address: String, model: String) = NativeUiValues(ControlUiSnapshot(
            -1, 0, address, false, 2, textValues = mapOf(
                ControlUiSnapshot.MODEL_NUMBER to model,
                ControlUiSnapshot.MODEL_NAME to me.hyperpods.bridge.protocol.AirPodsModels.of(model).name)))

        /**
         * 离线投影：只沿用同一台耳机上次留下的值，丢掉任何「现场」连接态。
         *
         * 耳机放回盒里、合盖后控制通道会掉线，但「耳机上次回报的值」和「本机保存的设置」
         * 并不会因此失效；整页退回「未读取」才是谎报。连接态、盒连接、佩戴状态这类
         * 只在当下成立的事实一律不带过去；firmware / serial 这类只读身份可以保留。
         *
         * [address] 是页面目标，绝不采用快照里的另一个地址。地址为空、或快照属于另一台
         * 耳机（包括已知型号不同）时，不借用它的任何值。
         */
        fun offline(address: String, model: String, snapshot: ControlUiSnapshot?): NativeUiValues {
            val source = snapshot?.takeIf { sameHeadset(it, address, model) }
            val text = buildMap {
                put(ControlUiSnapshot.MODEL_NUMBER, model)
                put(ControlUiSnapshot.MODEL_NAME, AirPodsModels.of(model).name)
                if (source != null) {
                    OFFLINE_IDENTITY_KEYS.forEach { key ->
                        source.textValues[key]?.trim()?.takeIf { it.isNotEmpty() }?.let { put(key, it) }
                    }
                    putAll(offlineSettings(source.textValues))
                }
            }
            return NativeUiValues(ControlUiSnapshot(
                -1, 0, address, false, 2,
                textValues = text,
                booleanValues = source?.booleanValues.orEmpty().filterKeys { it in PHONE_SIDE_BOOLEANS } +
                    ("case_connected" to false),
                toggles = source?.toggles.orEmpty()))
        }

        /** 断连后仍然成立的本机策略，不是耳机现场状态。 */
        private val PHONE_SIDE_BOOLEANS = setOf("multi_device", "auto_connect")

        /** 只读身份；连接态、佩戴、电池和当前模式都不属于这一类。 */
        private val OFFLINE_IDENTITY_KEYS = setOf(
            ControlUiSnapshot.FIRMWARE, ControlUiSnapshot.SERIAL)

        private val SETTING_FIELDS = setOf("state", "confirmed", "recalled", "local")

        private fun sameHeadset(source: ControlUiSnapshot, address: String, model: String): Boolean {
            val target = address.trim()
            val sourceAddress = source.deviceAddress.trim()
            if (target.isEmpty() || sourceAddress.isEmpty() ||
                !sourceAddress.equals(target, true)) return false
            val sourceModel = source.textValues[ControlUiSnapshot.MODEL_NUMBER].orEmpty().trim()
            if (!AirPodsModels.isKnown(sourceModel)) return true
            return AirPodsModels.isKnown(model) && sourceModel.equals(model.trim(), true)
        }

        /**
         * 把上次会话的实时档降级为「上次读取 / 上次设定」，并删掉不再有意义的 target。
         * 失败写入只有在已有真实回报值时才保留历史，失败目标本身绝不冒充成功值。
         */
        private fun offlineSettings(text: Map<String, String>): Map<String, String> {
            val ids = text.keys.mapNotNull { key ->
                if (!key.startsWith("setting_")) return@mapNotNull null
                val rest = key.removePrefix("setting_")
                val split = rest.lastIndexOf('_')
                if (split <= 0 || rest.substring(split + 1) !in SETTING_FIELDS) null
                else rest.substring(0, split)
            }.toSet()
            return buildMap {
                for (id in ids) {
                    val prefix = "setting_${id}_"
                    fun value(field: String) = text[prefix + field]?.takeIf { it.isNotBlank() }
                    fun remember(confirmed: String, recalled: String) {
                        put(prefix + "state", "remembered")
                        put(prefix + "confirmed", confirmed)
                        put(prefix + "recalled", recalled)
                    }
                    fun unknown() {
                        put(prefix + "state", "unknown")
                    }
                    when (text[prefix + "state"]) {
                        "remembered" -> {
                            val confirmed = value("confirmed")
                            val recalled = text[prefix + "recalled"]
                            if (confirmed == null || (recalled != "a" && recalled != "d")) {
                                unknown()
                            } else {
                                remember(confirmed, recalled)
                            }
                        }
                        "local" -> {
                            val local = value("local")
                            if (local == null) {
                                unknown()
                            } else {
                                put(prefix + "state", "local")
                                put(prefix + "local", local)
                            }
                        }
                        "confirmed" -> {
                            val confirmed = value("confirmed")
                            if (confirmed == null) unknown() else remember(confirmed, "d")
                        }
                        "requested" -> {
                            val target = value("target")
                            if (target == null) unknown() else remember(target, "a")
                        }
                        "failed" -> {
                            val confirmed = value("confirmed")
                            if (confirmed == null) unknown() else remember(confirmed, "d")
                        }
                        "unknown" -> unknown()
                    }
                }
            }
        }

        private val LOCAL_TOGGLES = setOf("case_low_battery_alert", "lid_popup_enabled", "lid_island_enabled")
    }
}
