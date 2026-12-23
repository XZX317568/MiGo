package me.hyperpods.bridge.ui

import android.content.Context
import android.os.SystemClock
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec
import me.hyperpods.bridge.backend.SharedSettingUi
import me.hyperpods.bridge.head.HeadSettings
import me.hyperpods.bridge.protocol.AirPodsModels
import me.hyperpods.bridge.protocol.ModelFeaturePolicy
import me.hyperpods.bridge.service.EnhancementAccess
import me.hyperpods.bridge.service.LidIslandPreferences
import me.hyperpods.bridge.service.LidPopupPreferences

/** Reads existing settings. Only an explicit choice calls a setter; no guide settings are stored. */
internal class OnboardingFeatureControls(
    private val observe: (Feature) -> State,
    private val submit: (State, Boolean) -> Int
) {
    constructor(context: Context) : this(Platform(context.applicationContext))
    private constructor(platform: Platform) : this(platform::read, platform::write)

    enum class Feature(val id: String) {
        ADAPTIVE_VOLUME("adaptive_volume"), HEAD_GESTURES("head_gestures"),
        LID_ISLAND("lid_island_enabled"), LID_POPUP("lid_popup_enabled"),
        MULTI_DEVICE("multi_device"), CONVERSATION("conversation");

        internal val deviceReported get() = this == ADAPTIVE_VOLUME || this == CONVERSATION
    }

    enum class Status { UNREAD, PHONE_PREFERENCE, DEVICE_CONFIRMED, PENDING, FAILED, LAST_READ, LAST_SET, LOCAL_PROFILE }
    enum class Block { NONE, DISCONNECTED, MODEL_UNKNOWN, UNSUPPORTED, UNREAD, PENDING, ENHANCEMENT_INACTIVE, HEAD_SETTINGS }

    internal class Target(val owner: IAirPodsControl, val address: String, val session: Long) {
        fun matches(other: Target?) = other != null && owner === other.owner &&
            address.equals(other.address, true) && session == other.session
    }

    data class State(val feature: Feature, val status: Status = Status.UNREAD, val value: Boolean? = null,
        val block: Block = Block.UNREAD, val popupTakesPriority: Boolean = false, val errorCode: Int? = null,
        internal val target: Target? = null, internal val requestObserved: Boolean = false) {
        fun canSet(enabled: Boolean): Boolean = value != null && (block == Block.NONE ||
            (block == Block.ENHANCEMENT_INACTIVE && !enabled))

        val detailPage: String? get() = when {
            feature == Feature.HEAD_GESTURES -> "head_gestures"
            block == Block.ENHANCEMENT_INACTIVE -> "system_enhancements"
            else -> null
        }
    }

    fun read(feature: Feature): State = runCatching { observe(feature) }.getOrElse { State(feature) }

    /** A null choice explicitly skips without writing. Returning from a detail page uses read(). */
    fun apply(feature: Feature, enabled: Boolean?, expected: Target? = null): State {
        val before = read(feature)
        // A request started elsewhere while the user was choosing is not this draft's write.
        if (expected != null && (!expected.matches(before.target) || (enabled != null && !before.canSet(enabled))))
            return State(feature)
        if (enabled == null || !before.canSet(enabled)) return before
        if (before.value == enabled && (before.status == Status.PHONE_PREFERENCE ||
                before.status == Status.DEVICE_CONFIRMED)) return before
        val code = runCatching { submit(before, enabled) }.getOrDefault(AirPodsResult.ERR_NOT_READY)
        val after = read(feature)
        if (before.target != null && !before.target.matches(after.target)) return State(feature, errorCode = code.takeUnless { it == AirPodsResult.OK })
        if (code != AirPodsResult.OK) return after.copy(status = Status.FAILED, errorCode = code)
        if (feature.deviceReported) {
            if (after.status == Status.FAILED || (after.status == Status.DEVICE_CONFIRMED && after.value == enabled) ||
                after.block == Block.DISCONNECTED || after.block == Block.UNSUPPORTED || after.block == Block.MODEL_UNKNOWN) return after
            if (after.status == Status.LAST_SET && after.value == enabled) return after
            // Accepted is not an acknowledgement, even when the old confirmed value is still in the snapshot.
            return after.copy(status = Status.PENDING, value = enabled, block = Block.PENDING)
        }
        return if (after.status == Status.PHONE_PREFERENCE && after.value == enabled) after
            else after.copy(status = Status.UNREAD, value = null, block = if (after.block == Block.NONE) Block.UNREAD else after.block)
    }

    internal companion object {
        internal fun shared(feature: Feature, value: SharedSettingUi, availability: Block): State {
            val status = when {
                value.writeFailed || value.phase == SharedSettingUi.Phase.FAILED -> Status.FAILED
                value.phase == SharedSettingUi.Phase.REQUESTED -> Status.PENDING
                value.phase == SharedSettingUi.Phase.CONFIRMED -> Status.DEVICE_CONFIRMED
                value.phase == SharedSettingUi.Phase.RECALLED -> if (value.recalledApplied) Status.LAST_SET else Status.LAST_READ
                value.phase == SharedSettingUi.Phase.LOCAL -> Status.LOCAL_PROFILE
                else -> Status.UNREAD
            }
            // Only address-bound history/profile may survive a disconnect; never show a stale live acknowledgement.
            if (availability != Block.NONE && !(availability == Block.DISCONNECTED &&
                    (value.phase == SharedSettingUi.Phase.RECALLED || value.phase == SharedSettingUi.Phase.LOCAL))) {
                return State(feature, block = availability)
            }
            val current = value.booleanValue()
            val block = when {
                availability != Block.NONE -> availability
                status == Status.PENDING -> Block.PENDING
                current == null -> Block.UNREAD
                else -> Block.NONE
            }
            return State(feature, if (current == null && status != Status.FAILED) Status.UNREAD else status, current, block,
                requestObserved = value.phase == SharedSettingUi.Phase.REQUESTED)
        }

        internal fun preference(feature: Feature, value: Boolean?, availability: Block = Block.NONE,
            enhancementActive: Boolean = true, popupEnabled: Boolean = false): State {
            val gate = when {
                feature == Feature.HEAD_GESTURES -> Block.HEAD_SETTINGS
                availability != Block.NONE -> availability
                (feature == Feature.LID_ISLAND || feature == Feature.MULTI_DEVICE) && !enhancementActive -> Block.ENHANCEMENT_INACTIVE
                value == null -> Block.UNREAD
                else -> Block.NONE
            }
            val popupFirst = (feature == Feature.LID_ISLAND && popupEnabled) || (feature == Feature.LID_POPUP && value == true)
            return State(feature, if (value == null) Status.UNREAD else Status.PHONE_PREFERENCE, value, gate, popupFirst)
        }

        internal fun deviceWrite(api: IAirPodsControl, feature: Feature, value: Boolean): Int = when (feature) {
            Feature.ADAPTIVE_VOLUME -> api.setAdaptiveVolumeEnabled(value)
            Feature.CONVERSATION -> api.setConversationalAwarenessEnabled(value)
            Feature.MULTI_DEVICE -> api.setMultiDeviceEnabled(value)
            else -> AirPodsResult.ERR_INVALID_ARG
        }
    }

    private class Platform(private val context: Context) {
        private fun availability(feature: Feature) = when {
            !HpControlBus.isConnected -> Block.DISCONNECTED
            !HpControlBus.isModelKnown() -> Block.MODEL_UNKNOWN
            !HpControlBus.supportsFeature(feature.id) -> Block.UNSUPPORTED
            else -> Block.NONE
        }

        private fun snapshot(owner: IAirPodsControl): ControlUiSnapshot? = owner.uiSnapshot?.let(ControlUiSnapshotCodec::decode)
            ?.takeIf { it.connected && it.sessionId > 0 && DiagnosticSupportReader.isFresh(it, SystemClock.elapsedRealtime()) }

        // A delayed bus event can still describe the previous device. Read the bound service directly;
        // the physical session is only in its snapshot, not in the bus's logical generation counter.
        private fun hardware(feature: Feature, owner: IAirPodsControl? = HpControlBus.api, expected: Target? = null): State {
            if (owner == null || !owner.isConnected) return State(feature, block = Block.DISCONNECTED)
            val address = owner.connectedDeviceAddress?.trim().orEmpty()
            if (address.isEmpty() || (expected != null && (owner !== expected.owner || !address.equals(expected.address, true)))) return State(feature)
            val first = snapshot(owner) ?: return State(feature)
            if (!first.deviceAddress.equals(address, true)) return State(feature)
            val target = Target(owner, address, expected?.session ?: first.sessionId)
            // With no earlier target, bracket the observation with an independent current-session read.
            val current = if (expected == null) snapshot(owner) ?: return State(feature) else first
            if (current.sessionId != target.session || !current.deviceAddress.equals(address, true) ||
                HpControlBus.api !== owner || !owner.isConnected || !address.equals(owner.connectedDeviceAddress, true)) return State(feature)
            val model = current.textValues[ControlUiSnapshot.MODEL_NUMBER].orEmpty()
            if (!AirPodsModels.isKnown(model)) return State(feature, block = Block.MODEL_UNKNOWN)
            if (!ModelFeaturePolicy.supports(model, feature.id)) return State(feature, block = Block.UNSUPPORTED)
            return shared(feature, SharedSettingUi.from(current, feature.id, address, target.session), Block.NONE).copy(target = target)
        }

        fun read(feature: Feature): State = when (feature) {
            Feature.ADAPTIVE_VOLUME, Feature.CONVERSATION -> hardware(feature)
            // Same private preferences as the real settings service; its Binder getter refreshes the coordinator.
            Feature.HEAD_GESTURES -> preference(feature, HeadSettings(context).enabled)
            Feature.LID_POPUP -> preference(feature, LidPopupPreferences.enabled(context))
            Feature.LID_ISLAND -> preference(feature, LidIslandPreferences.enabled(context),
                enhancementActive = EnhancementAccess.active(context), popupEnabled = LidPopupPreferences.enabled(context))
            Feature.MULTI_DEVICE -> {
                val gate = availability(feature)
                // This getter is the sharing preference, not proof that two devices are connected.
                preference(feature, HpControlBus.read(null as Boolean?) { it.isMultiDeviceEnabled },
                    gate, enhancementActive = EnhancementAccess.active(context))
            }
        }

        fun write(state: State, value: Boolean): Int = when (val feature = state.feature) {
            Feature.ADAPTIVE_VOLUME, Feature.CONVERSATION -> HpControlBus.write scoped@{ owner ->
                val target = state.target ?: return@scoped AirPodsResult.ERR_NOT_READY
                val check = hardware(feature, owner, target)
                if (!target.matches(check.target) || !check.canSet(value)) AirPodsResult.ERR_SUPERSEDED
                else owner.setExtendedConfigJson(me.hyperpods.bridge.backend.ScopedBooleanEditCodec.encode(
                    me.hyperpods.bridge.backend.ScopedBooleanEdit(target.address, target.session, feature.id, value)))
            }
            Feature.MULTI_DEVICE -> HpControlBus.write { deviceWrite(it, feature, value) }
            Feature.LID_POPUP -> {
                LidPopupPreferences.setEnabled(context, value)
                AirPodsResult.OK
            }
            Feature.LID_ISLAND -> {
                val access = EnhancementAccess.state(context)
                if (value && !access.active) access.operationResult else {
                    LidIslandPreferences.setEnabled(context, value)
                    AirPodsResult.OK
                }
            }
            Feature.HEAD_GESTURES -> AirPodsResult.ERR_UNSUPPORTED
        }
    }
}
