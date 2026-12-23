package me.hyperpods.bridge.xposed

import android.os.SystemClock
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.protocol.BoolFeature
import me.hyperpods.bridge.protocol.ChoiceFeature

/** Old-service compatibility only. Background reads preserve individual getter semantics, but
 * cannot promise a single atomic firmware capture or a physical session ID from that service.
 */
internal object NativeLegacyUiSnapshot {
    fun read(c: IAirPodsControl): ControlUiSnapshot {
        val text = linkedMapOf<String, String>()
        val bool = linkedMapOf<String, Boolean>()
        val ints = linkedMapOf<String, Int>()
        val toggles = linkedMapOf<String, Boolean>()
        val choices = linkedMapOf<String, Int>()
        fun <T> read(to: MutableMap<String, T>, id: String, getter: () -> T) {
            try { to[id] = getter() } catch (e: android.os.DeadObjectException) { throw e }
            catch (e: SecurityException) { throw e } catch (_: android.os.RemoteException) { /* Unknown, not false/0. */ }
        }
        val connected = c.isConnected
        val address = c.connectedDeviceAddress.orEmpty()
        read(text, "device_name") { c.deviceName.orEmpty() }
        read(text, "model_name") { c.modelName.orEmpty() }
        read(text, "model_number") { c.modelNumber.orEmpty() }
        read(text, "firmware") { c.firmwareVersion.orEmpty() }
        read(text, "serial") { c.serialNumber.orEmpty() }
        read(text, "status") { c.statusMessage.orEmpty() }
        read(bool, "ear_detection") { c.isEarDetectionEnabled }
        read(bool, "conversation") { c.isConversationalAwarenessEnabled }
        read(bool, "adaptive_volume") { c.isAdaptiveVolumeEnabled }
        read(bool, "case_connected") { c.isCaseConnected }
        read(bool, "in_case_tone") { c.isInCaseToneEnabled }
        read(bool, "hearing_aid") { c.isHearingAidEnabled }
        read(bool, "multi_device") { c.isMultiDeviceEnabled }
        read(bool, "auto_connect") { c.isAutomaticConnectionEnabled }
        read(bool, "eq_enabled") { c.isCustomEqEnabled }
        read(ints, "noise_mode") { c.noiseMode }
        read(ints, "adaptive_strength") { c.adaptiveAncStrength }
        read(ints, "mic_mode") { c.micMode }
        read(ints, "press_hold_left") { c.pressHoldLeft }
        read(ints, "press_hold_right") { c.pressHoldRight }
        read(ints, "stem_single") { c.getStemPressAction(0) }
        read(ints, "stem_double") { c.getStemPressAction(1) }
        read(ints, "stem_triple") { c.getStemPressAction(2) }
        read(ints, "long_press_modes") { c.longPressNoiseModes }
        read(ints, "chime_volume") { c.toneVolume }
        read(ints, "in_case_tone_volume") { c.inCaseToneVolume }
        read(ints, "eq_low") { c.customEqLow }
        read(ints, "eq_mid") { c.customEqMid }
        read(ints, "eq_high") { c.customEqHigh }
        BoolFeature.entries.forEach { f -> read(toggles, f.id) { c.getToggle(f.id) } }
        read(toggles, ControlUiSnapshot.LOCAL_LID_POPUP) { c.getToggle(ControlUiSnapshot.LOCAL_LID_POPUP) }
        read(toggles, ControlUiSnapshot.LOCAL_LID_ISLAND) { c.getToggle(ControlUiSnapshot.LOCAL_LID_ISLAND) }
        read(toggles, ControlUiSnapshot.LOCAL_CASE_ALERT) { c.getToggle(ControlUiSnapshot.LOCAL_CASE_ALERT) }
        // Added local preferences are unknown to old services. Read only advertised IDs, so
        // an old getToggle default cannot turn an unavailable policy into a confirmed false.
        val advertised = try { c.listToggleIds()?.toSet().orEmpty() }
            catch (e: android.os.DeadObjectException) { throw e }
            catch (e: SecurityException) { throw e }
            catch (_: android.os.RemoteException) { emptySet() }
        val automaticReturn = me.hyperpods.bridge.protocol.SessionMediaCoordinator.KEY_AUTOMATIC_AUDIO_RETURN
        if (automaticReturn in advertised) {
            read(toggles, automaticReturn) { c.getToggle(automaticReturn) }
            toggles[automaticReturn]?.let { bool[automaticReturn] = it }
        }
        ChoiceFeature.entries.forEach { f -> read(choices, f.id) { c.getChoice(f.id) } }
        check(c.isConnected == connected && c.connectedDeviceAddress.orEmpty() == address) { "Legacy UI target changed during read" }
        return ControlUiSnapshot(0, SystemClock.elapsedRealtime(), address, connected, c.linkState,
            text, bool, ints, toggles, choices)
    }
}
