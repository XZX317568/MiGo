package me.hyperpods.bridge.backend

import android.content.Context
import me.hyperpods.bridge.protocol.ProtocolSession

/**
 * Real protocol backend for the HyperPods standalone module.
 * Uses vendored LibrePods AACP stack via [ProtocolSession] — no LibrePods app required.
 */
class ProtocolAirPodsBackend(
    appContext: Context
) : AirPodsBackend {

    private val session = ProtocolSession(appContext.applicationContext)
    private var onChanged: (() -> Unit)? = null

    init {
        session.onStateChanged = { onChanged?.invoke() }
    }

    override fun isReady(): Boolean = true

    override fun isConnected(): Boolean = session.uiConnected

    override fun uiSnapshot(): ControlUiSnapshot = session.uiSnapshot()

    override fun setHeadTrackingListener(listener: ((me.hyperpods.bridge.protocol.HeadTrackingSample) -> Unit)?) =
        session.setHeadTrackingListener(listener)
    override fun startHeadTracking(address: String, sessionId: Long) = session.startHeadTracking(address, sessionId)
    override fun stopHeadTracking(address: String, sessionId: Long) = session.stopHeadTracking(address, sessionId)
    override fun headTrackingState() = session.headTrackingState()

    override fun systemLinkUp(): Boolean = session.systemLinkUp
    override fun observedLinkState(): Int? = session.observedLinkState()

    override fun linkDropReasonCode(): Int = session.linkDropReason.ordinal

    override fun controlRecoveryAttempts(): Int = session.controlRecoveryAttempts

    override fun controlRecoveryStopped(): Boolean = session.controlRecoveryStopped

    override fun controlBlockedByUser(): Boolean = session.controlBlockedByUser

    override fun notifyUiSurface(visible: Boolean) = session.notifyUiSurface(visible)

    override fun requestBatteryProbe(address: String?): Boolean = session.requestBatteryProbe(address)
    override fun onOpeningProbe(address: String, openingAt: Long, cancel: Boolean) =
        session.onOpeningProbe(address, openingAt, cancel)
    override fun onVerifiedLidState(address: String, lidOpen: Boolean, observedAtMs: Long) =
        session.onVerifiedLidState(address, lidOpen, observedAtMs)
    override fun requestOpeningBattery(address: String, openingAt: Long, deadline: Long,
        support: me.hyperpods.bridge.protocol.DeviceSupportChannel.Token?): Boolean =
        session.requestOpeningBattery(address, openingAt, deadline, support)
    override fun cancelOpeningBattery(address: String, openingAt: Long,
        support: me.hyperpods.bridge.protocol.DeviceSupportChannel.Token?) =
        session.cancelOpeningBattery(address, openingAt, support)

    override fun isCaseConnected(): Boolean = session.isCaseConnected

    override fun statusMessage(): String = session.statusMessage

    override fun deviceName(): String = session.deviceName.ifEmpty { "AirPods" }

    override fun setDeviceName(name: String): Int =
        session.submitControl("setDeviceName", queueWhileHandshaking = false) { session.setDeviceName(name) }

    override fun batteryLeft(): Int = session.batteryLeft

    override fun lastBatteryReadingAtMs(): Long = session.lastBatteryReadingAtMs

    override fun batteryRight(): Int = session.batteryRight

    override fun batteryCase(): Int = session.batteryCase

    override fun appBatterySnapshot() = session.appBatterySnapshot

    override fun caseBatteryObservation() = session.caseBatteryObservation

    override fun batteryLeftCharging(): Boolean = session.batteryLeftCharging

    override fun batteryRightCharging(): Boolean = session.batteryRightCharging

    override fun batteryCaseCharging(): Boolean = session.batteryCaseCharging

    override fun noiseMode(): Int = session.uiNoiseMode
    override fun confirmedNoiseMode(): Int = session.confirmedNoiseMode
    override fun listeningModeReadback() = session.listeningModeReadback

    override fun setNoiseMode(mode: Int): Int = session.submitControl("setNoiseMode", queueWhileHandshaking = false) {
        session.setNoiseMode(mode)
    }

    override fun setNoiseModeForSession(mode: Int, sessionId: Long, address: String): Int =
        session.setNoiseModeForSession(mode, sessionId, address)

    override fun ensureOffModeForSession(sessionId: Long, address: String): Int =
        session.ensureOffModeForSession(sessionId, address)

    override fun earDetectionEnabled(): Boolean = session.earDetection

    override fun setEarDetectionEnabled(enabled: Boolean): Int = session.submitControl("setEarDetectionEnabled") { session.setEarDetection(enabled) }

    override fun conversationalAwarenessEnabled(): Boolean = session.conversational

    override fun setConversationalAwarenessEnabled(enabled: Boolean): Int =
        session.submitControl("setConversationalAwarenessEnabled") { session.setConversational(enabled) }

    override fun adaptiveVolumeEnabled(): Boolean = session.adaptiveVolume

    override fun setAdaptiveVolumeEnabled(enabled: Boolean): Int =
        session.submitControl("setAdaptiveVolumeEnabled") { session.setAdaptiveVolume(enabled) }

    override fun adaptiveAncStrength(): Int = session.adaptiveAncStrength
    override fun adaptiveStrengthReadback() = session.adaptiveStrengthReadback

    override fun setAdaptiveAncStrength(strength: Int): Int =
        session.submitControl("setAdaptiveAncStrength", queueWhileHandshaking = false) {
            session.setAdaptiveAncStrength(strength)
        }
    override fun setAdaptiveAncStrengthScoped(strength: Int, sessionId: Long, address: String): Int =
        session.setAdaptiveAncStrengthScoped(strength, sessionId, address)

    override fun customEqEnabled(): Boolean = session.customEqEnabled

    override fun setCustomEqEnabled(enabled: Boolean): Int =
        session.submitControl("setCustomEqEnabled", queueWhileHandshaking = false) { session.setCustomEqEnabled(enabled) }

    override fun customEqLow(): Int = session.customEqLow

    override fun customEqMid(): Int = session.customEqMid

    override fun customEqHigh(): Int = session.customEqHigh

    override fun setCustomEq(low: Int, mid: Int, high: Int): Int =
        session.submitControl("setCustomEq", queueWhileHandshaking = false) { session.setCustomEq(low, mid, high) }

    override fun micMode(): Int = if (session.micModeKnown) session.micMode else -1

    override fun setMicMode(mode: Int): Int = session.submitControl("setMicMode", queueWhileHandshaking = false) { session.setMicMode(mode) }

    override fun inCaseToneEnabled(): Boolean = session.inCaseToneEnabled

    override fun setInCaseToneEnabled(enabled: Boolean): Int =
        session.submitControl("setInCaseToneEnabled", queueWhileHandshaking = false) { session.setInCaseToneEnabled(enabled) }

    override fun inCaseToneVolume(): Int = session.inCaseToneVolume

    override fun setInCaseToneVolume(volume: Int): Int =
        session.submitControl("setInCaseToneVolume", queueWhileHandshaking = false) { session.setInCaseToneVolume(volume) }

    override fun toneVolume(): Int = session.toneVolume

    override fun setToneVolume(volume: Int): Int =
        session.submitControl("setToneVolume", queueWhileHandshaking = false) { session.setToneVolume(volume) }
    override fun boolFeature(id: String): Boolean = session.boolFeature(id)

    override fun setBoolFeature(id: String, enabled: Boolean): Int =
        if (id == "automatic_audio_return") session.setBoolFeature(id, enabled)
        else session.submitControl("setBoolFeature:$id", queueWhileHandshaking = false) { session.setBoolFeature(id, enabled) }

    override fun boolFeatureIds(): List<String> =
        me.hyperpods.bridge.protocol.BoolFeature.entries.map { it.id } + "automatic_audio_return"

    override fun choiceFeature(id: String): Int = session.choiceFeature(id)

    override fun setChoiceFeature(id: String, index: Int): Int =
        session.submitControl("setChoiceFeature:$id") { session.setChoiceFeature(id, index) }

    override fun choiceFeatureIds(): List<String> =
        me.hyperpods.bridge.protocol.ChoiceFeature.entries.map { it.id }

    override fun hearingAidEnabled(): Boolean = session.hearingAidEnabled

    override fun setHearingAidEnabled(enabled: Boolean): Int =
        session.submitControl("setHearingAidEnabled", queueWhileHandshaking = false) { session.setHearingAidEnabled(enabled) }

    override fun probeCommand(name: String, value: Int): Int = session.probeCommand(name, value)

    override fun modelNumber(): String = session.modelNumber

    override fun firmwareVersion(): String = session.firmwareVersion

    override fun serialNumber(): String = session.serialNumber

    override fun longPressNoiseModes(): Int = session.longPressNoiseModes

    override fun setLongPressNoiseModes(mask: Int): Int = session.submitControl("setLongPressNoiseModes", queueWhileHandshaking = false) { session.setLongPressNoiseModes(mask) }

    override fun pressHoldLeft(): Int = session.pressHoldLeft

    override fun setPressHoldLeft(action: Int): Int = session.submitControl("setPressHoldLeft", queueWhileHandshaking = false) { session.setPressHoldLeft(action) }

    override fun pressHoldRight(): Int = session.pressHoldRight

    override fun setPressHoldRight(action: Int): Int = session.submitControl("setPressHoldRight", queueWhileHandshaking = false) { session.setPressHoldRight(action) }

    override fun stemPressAction(pressType: Int): Int = session.stemPressAction(pressType)

    override fun setStemPressAction(pressType: Int, action: Int): Int =
        session.setStemPressAction(pressType, action)

    override fun multiDeviceEnabled(): Boolean = session.multiDeviceDesired

    override fun stateDigest(reason: String): String = session.digestLine(reason)
    override fun connectionTrace(): List<String> = session.connectionTrace()

    override fun setMultiDeviceEnabled(enabled: Boolean): Int =
        session.setMultiDeviceEnabled(enabled)

    override fun automaticConnectionEnabled(): Boolean = session.automaticConnectionEnabled

    override fun setAutomaticConnectionEnabled(enabled: Boolean): Int =
        session.setAutomaticConnectionEnabled(enabled)

    override fun takeOverAudio(): Int = session.takeOverAudio()
    override fun returnAudio(address: String, sessionId: Long, generation: Long) = session.returnAudio(address, sessionId, generation)
    override fun refreshPeerCallState() = session.refreshPeerCallState()

    override fun playCaseFindSound(): Int = session.playCaseFindSound()

    override fun stopCaseFindSound(): Int = session.stopCaseFindSound()

    override fun extendedConfigJson(): String = "{}"

    override fun setExtendedConfigJson(json: String): Int = when (val decoded = SharedEqEditCodec.decode(json)) {
        is SharedEqEditCodec.Decoded.Edit -> session.submitControl("applySharedEqEdit", queueWhileHandshaking = false) {
            session.applySharedEqEdit(decoded.value)
        }
        SharedEqEditCodec.Decoded.Invalid -> me.hyperpods.bridge.AirPodsResult.ERR_INVALID_ARG
        SharedEqEditCodec.Decoded.Unsupported -> when (val strength = ScopedStrengthEditCodec.decode(json)) {
            is ScopedStrengthEditCodec.Decoded.Edit -> session.setAdaptiveAncStrengthForSession(
                strength.value.target, strength.value.sessionId, strength.value.address,
                requireAdaptiveMode = false)
            ScopedStrengthEditCodec.Decoded.Invalid -> me.hyperpods.bridge.AirPodsResult.ERR_INVALID_ARG
            ScopedStrengthEditCodec.Decoded.Unsupported -> when (val mask = SharedListeningMaskEditCodec.decode(json)) {
                is SharedListeningMaskEditCodec.Decoded.Edit ->
                    session.submitControl("applySharedListeningMaskEdit", queueWhileHandshaking = false) {
                        session.applySharedListeningMaskEdit(mask.value)
                    }
                SharedListeningMaskEditCodec.Decoded.Invalid -> me.hyperpods.bridge.AirPodsResult.ERR_INVALID_ARG
                SharedListeningMaskEditCodec.Decoded.Unsupported -> when (val tone = ScopedToneEditCodec.decode(json)) {
                    is ScopedToneEditCodec.Decoded.Edit ->
                        session.submitControl("applyScopedToneEdit", queueWhileHandshaking = false) {
                            session.applyScopedToneEdit(tone.value)
                        }
                    ScopedToneEditCodec.Decoded.Invalid -> me.hyperpods.bridge.AirPodsResult.ERR_INVALID_ARG
                    ScopedToneEditCodec.Decoded.Unsupported -> when (val gesture = ScopedGestureEditCodec.decode(json)) {
                        is ScopedGestureEditCodec.Decoded.Edit ->
                            session.submitControl("applyScopedGestureEdit", queueWhileHandshaking = false) {
                                session.applyScopedGestureEdit(gesture.value)
                            }
                        ScopedGestureEditCodec.Decoded.Invalid -> me.hyperpods.bridge.AirPodsResult.ERR_INVALID_ARG
                        ScopedGestureEditCodec.Decoded.Unsupported -> when (val boolean = ScopedBooleanEditCodec.decode(json)) {
                            is ScopedBooleanEditCodec.Decoded.Edit ->
                                if (boolean.value.id == "auto_connect") session.applyConnectionPreference(boolean.value)
                                else session.submitControl("applyScopedBooleanEdit", queueWhileHandshaking = false) {
                                    session.applyScopedBooleanEdit(boolean.value)
                                }
                            ScopedBooleanEditCodec.Decoded.Invalid -> me.hyperpods.bridge.AirPodsResult.ERR_INVALID_ARG
                            ScopedBooleanEditCodec.Decoded.Unsupported -> when (val findRoute = FindRouteLeaseCodec.decode(json)) {
                                is FindRouteLeaseCodec.Decoded.Lease -> session.applyFindRouteLease(findRoute.value)
                                FindRouteLeaseCodec.Decoded.Invalid -> me.hyperpods.bridge.AirPodsResult.ERR_INVALID_ARG
                                FindRouteLeaseCodec.Decoded.Unsupported -> ScopedChoiceEdit.decode(json)?.let {
                                    session.applyScopedChoice(it)
                                } ?: ScopedRenameEdit.decode(json)?.let { session.renameForSession(it) }
                                    ?: me.hyperpods.bridge.AirPodsResult.ERR_UNSUPPORTED
                            }
                        }
                    }
                }
            }
        }
    }

    override fun connectedDeviceAddress(): String = session.connectedDeviceAddress

    override fun requestConnect(): Int {
        // Only explicit control operations request a fresh channel; page binding is passive.
        session.applySavedConnectionPreferences()
        session.requestImmediateAttempt()
        session.start()
        return 0
    }

    override fun requestConnectDevice(address: String): Int = session.requestConnectDevice(address)

    internal fun refreshImportedLocalPreferences(address: String?) = session.refreshImportedLocalPreferences(address)

    override fun onStart() {
        session.start()
    }

    override fun onStop() {
        session.stop()
    }

    override fun setOnStateChanged(listener: () -> Unit) {
        onChanged = listener
        session.onStateChanged = { listener() }
    }

    override fun settleUiNoiseMode() {
        session.settleUiNoiseMode()
    }
}
