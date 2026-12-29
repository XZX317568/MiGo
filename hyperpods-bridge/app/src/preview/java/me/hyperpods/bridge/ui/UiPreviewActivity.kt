package me.hyperpods.bridge.ui

import android.os.Bundle
import android.content.Intent
import androidx.appcompat.app.AppCompatDelegate
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.IAirPodsCallback
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.protocol.AirPodsModels
import me.hyperpods.bridge.service.AirPodsControlService

/** Included only with -PhpUiPreview; it never binds a service or opens Bluetooth. */
class UiPreviewActivity : MainActivity() {
    override fun onCreate(state: Bundle?) {
        if (intent.hasExtra("night")) {
            AppCompatDelegate.setDefaultNightMode(if (intent.getBooleanExtra("night", false))
                AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO)
        } else {
            AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        }
        super.onCreate(state)
        if (state == null) intent.getStringExtra("page")?.takeIf { it != "home" }?.let { openPage(it) }
        intent.getStringExtra("scenario")?.let { scenario ->
            window.decorView.postDelayed({ PreviewScenarios(this).run(scenario, state != null) }, 700)
        }
    }

    override fun previewControl(): IAirPodsControl = fixture
    var lastAppStateRequest = ""
        private set

    override fun requestAppState(requestId: String) {
        lastAppStateRequest = requestId
        sendPreviewBattery(requestId)
    }

    override fun onStart() {
        super.onStart()
        // MainActivity can request the first sample during onCreate, before its receiver is
        // registered. Replay that one correlated sample after the receiver joins in onStart.
        lastAppStateRequest.takeIf { it.isNotEmpty() }?.let(::sendPreviewBattery)
    }

    fun sendPreviewBattery(requestId: String? = null, session: Long = fixture.batterySession) {
        sendBroadcast(Intent(AirPodsControlService.ACTION_STATE_CHANGED).setPackage(packageName).apply {
            putExtra(AirPodsControlService.EXTRA_DEVICE_ADDRESS, fixture.connectedDeviceAddress)
            putExtra(AirPodsControlService.EXTRA_APP_STATE_REQUEST, requestId)
            putExtra(AirPodsControlService.EXTRA_BATTERY_SESSION, session)
            putExtra(AirPodsControlService.EXTRA_BATTERY_SEQUENCE, fixture.batterySequence)
            putExtra(AirPodsControlService.EXTRA_BATTERY_LEFT, fixture.batteryLeft)
            putExtra(AirPodsControlService.EXTRA_BATTERY_RIGHT, fixture.batteryRight)
            putExtra(AirPodsControlService.EXTRA_BATTERY_CASE, fixture.batteryCase)
            putExtra(AirPodsControlService.EXTRA_CHARGING_LEFT, fixture.chargingLeft)
            putExtra(AirPodsControlService.EXTRA_CHARGING_RIGHT, fixture.chargingRight)
            putExtra(AirPodsControlService.EXTRA_CHARGING_CASE, fixture.chargingCase)
            putExtra(AirPodsControlService.EXTRA_STRENGTH_SESSION, session)
            putExtra(AirPodsControlService.EXTRA_STRENGTH_SEQUENCE, fixture.strengthSequence)
            putExtra(AirPodsControlService.EXTRA_STRENGTH_OBSERVED_AT, fixture.strengthObservedAt)
            putExtra(AirPodsControlService.EXTRA_STRENGTH_VALUE, fixture.reportedStrength)
        })
    }

    val fixture by lazy { PreviewControl() }
    override fun onStop() {
        fixture.modeSession.cancelPending()
        super.onStop()
    }

    inner class PreviewControl : IAirPodsControl.Default() {
        internal val modeSession = PreviewModeSession(
            { rawSnapshot() }, { mode = it }, { notifyChanged() })

        private fun rawSnapshot(): me.hyperpods.bridge.backend.ControlUiSnapshot {
            val value = me.hyperpods.bridge.xposed.NativeLegacyUiSnapshot.read(this)
            val observedAt = android.os.SystemClock.elapsedRealtime()
            return me.hyperpods.bridge.backend.ControlUiSnapshot(batterySession, observedAt,
                value.deviceAddress, value.connected, value.linkState,
                textValues = value.textValues + mapOf(
                    "display_device_name" to value.textValues["device_name"].orEmpty(),
                    "display_model_number" to value.textValues["model_number"].orEmpty(),
                    "battery_reading_at" to observedAt.toString(),
                    "battery_sequence" to batterySequence.toString(),
                    "battery_case_source" to "aacp_case",
                    "battery_case_address" to value.deviceAddress,
                    "battery_case_session" to batterySession.toString(),
                    "battery_case_observed_at" to observedAt.toString()),
                booleanValues = value.booleanValues + mapOf(
                    "notification_battery_fresh" to value.connected,
                    "battery_left_charging" to chargingLeft,
                    "battery_right_charging" to chargingRight,
                    "battery_case_charging" to chargingCase),
                intValues = value.intValues + mapOf(
                    "battery_left" to batteryLeft,
                    "battery_right" to batteryRight,
                    "battery_case" to batteryCase),
                toggles = value.toggles, choices = value.choices)
        }

        override fun getUiSnapshot(): android.os.Bundle {
            return me.hyperpods.bridge.backend.ControlUiSnapshotCodec.encode(
                modeSession.append(rawSnapshot()))
        }

        override fun setExtendedConfigJson(json: String): Int {
            me.hyperpods.bridge.backend.ScopedRenameEdit.decode(json)?.let {
                if (it.address != connectedDeviceAddress || it.sessionId != batterySession)
                    return me.hyperpods.bridge.AirPodsResult.ERR_NOT_READY
                return setDeviceName(it.name)
            }
            modeSession.failWrites = failWrite
            modeSession.confirmationDelayMs = if (confirmMode) 0 else null
            val before = modeSession.writes
            val result = modeSession.submit(json)
            modeWrites += modeSession.writes - before
            if (result != me.hyperpods.bridge.AirPodsResult.ERR_UNSUPPORTED) return result
            val decoded = me.hyperpods.bridge.backend.ScopedStrengthEditCodec.decode(json)
            if (decoded is me.hyperpods.bridge.backend.ScopedStrengthEditCodec.Decoded.Edit) {
                val edit = decoded.value
                if (!connected || edit.sessionId != batterySession || edit.address != connectedDeviceAddress)
                    return me.hyperpods.bridge.AirPodsResult.ERR_NOT_READY
                return setAdaptiveAncStrength(edit.target)
            }
            return if (decoded is me.hyperpods.bridge.backend.ScopedStrengthEditCodec.Decoded.Invalid)
                me.hyperpods.bridge.AirPodsResult.ERR_INVALID_ARG else result
        }
        private val callbacks = mutableListOf<IAirPodsCallback>()
        override fun registerCallback(callback: IAirPodsCallback) { callbacks.add(callback) }
        override fun unregisterCallback(callback: IAirPodsCallback) { callbacks.remove(callback) }
        fun notifyChanged() {
            callbacks.toList().forEach { it.onStateChanged(connected, mode,
                batteryLeft, batteryRight, batteryCase, isEarDetectionEnabled,
                isConversationalAwarenessEnabled, name, status) }
        }
        var mode = intent.getIntExtra("mode", NoiseMode.TRANSPARENCY)
        var strength = intent.getIntExtra("strength", 50).coerceIn(0, 100)
        var reportedStrength = strength
        var strengthSequence = 1L
        var strengthObservedAt = android.os.SystemClock.elapsedRealtime()
        var confirmStrength = true
        var connected = intent.getBooleanExtra("connected", true)
        var confirmMode = true
        var failWrite = false
        var strengthWrites = 0
        var strengthAttempts = 0
        val strengthSamples = mutableListOf<Pair<Long, Int>>()
        var modeWrites = 0
        var toggleWrites = 0
        var status = "Isolated UI preview"
        var name = "AirPods Pro"
        val toggles = mutableMapOf<String, Boolean>()
        val choices = mutableMapOf<String, Int>()
        var mask = 14
        var mic = 0
        var left = 0
        var right = 0
        var tone = 75
        var model = intent.getStringExtra("model") ?: "A3049"
        var customEq = intent.getBooleanExtra("custom_eq", false)
        var eqLow = intent.getIntExtra("eq_low", 50)
        var eqMid = intent.getIntExtra("eq_mid", 50)
        var eqHigh = intent.getIntExtra("eq_high", 50)
        var eqWrites = 0
        var eqAttempts = 0
        var eqModeAttempts = 0
        var failEqWrite = false
        var failEqModeWrite = false
        var batterySession = 1L
        var batterySequence = 1L
        var leftLevel = intent.getIntExtra("battery_left", 93)
        var rightLevel = intent.getIntExtra("battery_right", 100)
        var caseLevel = intent.getIntExtra("battery_case", 68)
        var chargingLeft = intent.getBooleanExtra("charging_left", false)
        var chargingRight = intent.getBooleanExtra("charging_right", false)
        var chargingCase = intent.getBooleanExtra("charging_case", false)
        override fun isConnected() = connected
        override fun isCaseConnected() = isConnected && intent.getBooleanExtra("case", true)
        override fun getConnectedDeviceAddress() = if (isConnected) "00:00:00:00:00:01" else ""
        override fun getDeviceName() = name
        override fun setDeviceName(value: String): Int { name = value; return 0 }
        override fun getModelNumber() = model
        override fun getModelName() = AirPodsModels.of(model).name
        override fun getFirmwareVersion() = "Preview"
        override fun getSerialNumber() = "UI-PREVIEW"
        override fun getBatteryLeft() = if (isConnected) leftLevel else -1
        override fun getBatteryRight() = if (isConnected) rightLevel else -1
        override fun getBatteryCase() = if (isCaseConnected) caseLevel else -1
        override fun getNoiseMode() = mode
        override fun setNoiseMode(value: Int): Int {
            if (failWrite) return -4
            modeWrites++
            status = "Isolated UI preview"
            if (confirmMode) mode = value
            return 0
        }
        override fun getAdaptiveAncStrength() = strength
        override fun setAdaptiveAncStrength(value: Int): Int {
            strengthAttempts++
            if (failWrite) return -4
            strengthWrites++
            strengthSamples.add(android.os.SystemClock.uptimeMillis() to value)
            strength = value
            if (confirmStrength) reportStrength(value)
            return 0
        }
        fun reportStrength(value: Int) {
            strength = value
            reportedStrength = value
            strengthSequence++
            strengthObservedAt = android.os.SystemClock.elapsedRealtime()
            HpControlBus.acceptAdaptiveStrengthReport(
                me.hyperpods.bridge.protocol.AdaptiveStrengthReadback(
                    batterySession, strengthSequence, strengthObservedAt, value, value))
        }
        override fun getToggle(id: String) = toggles[id] ?: when (id) {
            "one_bud_anc" -> true
            "allow_off" -> intent.getBooleanExtra("allow_off", false)
            else -> false
        }
        override fun setToggle(id: String, value: Boolean): Int {
            toggleWrites++
            toggles[id] = value
            return 0
        }
        override fun getChoice(id: String) = choices[id] ?: 0
        override fun setChoice(id: String, value: Int): Int { choices[id] = value; return 0 }
        override fun isEarDetectionEnabled() = toggles["ear"] ?: true
        override fun setEarDetectionEnabled(value: Boolean): Int { toggles["ear"] = value; return 0 }
        override fun isAdaptiveVolumeEnabled() = toggles["av"] ?: false
        override fun setAdaptiveVolumeEnabled(value: Boolean): Int { toggles["av"] = value; return 0 }
        override fun isConversationalAwarenessEnabled() = toggles["ca"] ?: false
        override fun setConversationalAwarenessEnabled(value: Boolean): Int { toggles["ca"] = value; return 0 }
        override fun getLongPressNoiseModes() = mask
        override fun setLongPressNoiseModes(value: Int): Int { mask = value; return 0 }
        override fun getPressHoldLeft() = left
        override fun getPressHoldRight() = right
        override fun setPressHoldLeft(value: Int): Int { left = value; return 0 }
        override fun setPressHoldRight(value: Int): Int { right = value; return 0 }
        override fun getMicMode() = mic
        override fun setMicMode(value: Int): Int { mic = value; return 0 }
        override fun getToneVolume() = tone
        override fun setToneVolume(value: Int): Int { tone = value; return 0 }
        override fun isCustomEqEnabled() = customEq
        override fun setCustomEqEnabled(value: Boolean): Int {
            eqModeAttempts++
            customEq = value
            notifyChanged()
            return if (failEqModeWrite) -4 else 0
        }
        override fun getCustomEqLow() = eqLow
        override fun getCustomEqMid() = eqMid
        override fun getCustomEqHigh() = eqHigh
        override fun setCustomEq(low: Int, mid: Int, high: Int): Int {
            eqAttempts++
            eqLow = low; eqMid = mid; eqHigh = high
            notifyChanged()
            if (failEqWrite) return -4
            eqWrites++
            return 0
        }
        override fun getStatusMessage() = status
    }
}
