package me.hyperpods.bridge.ui

import android.content.Context
import android.os.SystemClock
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.ui.OnboardingFeatureControls.Feature
import me.hyperpods.bridge.ui.OnboardingFeatureControls.Block
import me.hyperpods.bridge.ui.OnboardingFeatureControls.State
import me.hyperpods.bridge.ui.OnboardingFeatureControls.Status
import me.hyperpods.bridge.ui.OnboardingSetupFlow.Outcome

/** Activity-owned session. Discard facts after navigation; restore decisions, never observations. */
internal class OnboardingFlowHost(private val context: Context) {
    val flow = OnboardingSetupFlow()
    private val controls = OnboardingFeatureControls(context)
    private var force = true
    private var featureState: State? = null
    private var stamp: List<Any?>? = null
    // Only the current page owns the draft. Never persist it or replay it on reconnect.
    private data class Draft(val feature: Feature, val value: Boolean, val target: OnboardingFeatureControls.Target)
    private var draft: Draft? = null
    private class Pending(val target: OnboardingFeatureControls.Target, var observed: Boolean,
        val deadline: Long = SystemClock.elapsedRealtime() + me.hyperpods.bridge.protocol.SharedSettingsKnowledge.READBACK_WAIT_MS)
    private val pending = mutableMapOf<Feature, Pending>()
    fun invalidate() { force = true }
    fun reset(tokens: Set<String>) {
        flow.restore(tokens); draft = null; featureState = null; stamp = null; pending.clear(); invalidate()
    }
    fun checks(snapshot: ControlUiSnapshot?, address: String?, granted: Boolean): OnboardingSetupChecks.Report {
        val now = SystemClock.elapsedRealtime()
        val facts = if (flow.checked.isNotEmpty()) {
            val target = address?.trim()?.takeIf { it.isNotBlank() }
                ?: snapshot?.takeIf { DiagnosticSupportReader.isFresh(it, now) }?.deviceAddress
            // Power, bonds and notification access can change while this page remains visible.
            OnboardingSetupChecks.read(context, granted, snapshot, target, now)
        } else null
        return OnboardingSetupChecks.evaluate(facts, now, flow.checked, flow.skipped)
    }
    /** Ordinary navigation reconciles pending choices. Passive Bluetooth events only call checks(). */
    fun enterChecks(address: String?, granted: Boolean) {
        draft = null
        reconcile(address, granted)
    }
    fun render(view: OnboardingView, step: Int, snapshot: ControlUiSnapshot?, address: String?, granted: Boolean) {
        if (step == OnboardingProgress.CONNECT) {
            enterChecks(address, granted)
            view.showChecks(checks(snapshot, address, granted))
            return
        }
        if (draft?.feature != OnboardingProgress.feature(step)) draft = null
        val observations = reconcile(address, granted)
        if (step == OnboardingProgress.SUMMARY) {
            val report = checks(snapshot, address, granted)
            view.showSummary(
                granted,
                report[OnboardingSetupChecks.Item.NOTIFICATIONS].status,
                report[OnboardingSetupChecks.Item.BLE_LOCATION].status
            )
            return
        }
        val feature = OnboardingProgress.feature(step) ?: return
        // Opening/return and changed physical evidence refresh controls, not scroll, paint or replay.
        val targetMismatch = address != null && snapshot != null && !address.equals(snapshot.deviceAddress, true)
        val key = listOf(feature, address, granted, HpControlBus.api,
            DiagnosticSupportReader.isFresh(snapshot, SystemClock.elapsedRealtime()),
            snapshot?.deviceAddress, snapshot?.sessionId, snapshot?.connected,
            snapshot?.textValues, snapshot?.booleanValues, snapshot?.intValues, snapshot?.toggles)
        if (force || stamp != key || featureState?.feature != feature || feature in observations) {
            stamp = key; force = false
            val hardware = feature == Feature.ADAPTIVE_VOLUME || feature == Feature.CONVERSATION || feature == Feature.MULTI_DEVICE
            var state = if (hardware && (!granted || targetMismatch)) State(feature, block = Block.DISCONNECTED)
                else observations[feature] ?: controls.read(feature)
            val wanted = flow.outcomes[feature]?.pendingValue
            if (wanted != null && pending[feature]?.target?.matches(state.target) == true &&
                state.status == Status.DEVICE_CONFIRMED) {
                state = state.copy(status = Status.PENDING, value = wanted, block = Block.PENDING)
            }
            if (feature == Feature.HEAD_GESTURES) flow.returnedHead(state)
            featureState = state
        }
        val state = featureState ?: State(feature)
        draft = draft?.takeIf { it.target.matches(state.target) && state.canSet(it.value) }
        view.showFeature(state, flow.outcomes[feature], draft?.value)
    }
    /** All in-flight choices belong to the guide, not just its currently visible step. */
    private fun reconcile(address: String?, granted: Boolean): Map<Feature, State> = buildMap {
        val entries = pending.iterator()
        while (entries.hasNext()) {
            val (feature, request) = entries.next()
            val outcome = flow.outcomes[feature]
            val wanted = outcome?.pendingValue ?: outcome?.sentValue
            if (outcome == null || wanted == null) { entries.remove(); continue }
            val state = if (!granted || (address != null && !address.equals(request.target.address, true)))
                State(feature, block = Block.DISCONNECTED) else controls.read(feature)
            put(feature, state)
            when {
                !request.target.matches(state.target) -> flow.outcomes[feature] = outcome.withoutLiveRequest()
                state.status == Status.FAILED -> flow.chose(feature, wanted, state)
                state.status == Status.DEVICE_CONFIRMED && state.value == wanted -> flow.chose(feature, wanted, state)
                SystemClock.elapsedRealtime() >= request.deadline -> flow.outcomes[feature] = outcome.withoutLiveRequest()
                state.status == Status.LAST_SET && state.value == wanted -> {
                    // The first snapshot after submit may still predate the write. Keep tracking
                    // this session when the sent value arrives, without locking the buttons.
                    flow.chose(feature, wanted, state)
                    continue
                }
                outcome.sentValue != null -> {
                    flow.outcomes[feature] = if (wanted) Outcome.UNCONFIRMED_ON else Outcome.UNCONFIRMED_OFF
                }
                state.status == Status.DEVICE_CONFIRMED && request.observed -> flow.outcomes[feature] = outcome.withoutLiveRequest()
                state.status == Status.PENDING && state.value != wanted -> flow.outcomes[feature] = outcome.withoutLiveRequest()
                state.status == Status.PENDING -> request.observed = request.observed || state.requestObserved
                state.status != Status.DEVICE_CONFIRMED -> flow.outcomes[feature] = outcome.withoutLiveRequest()
            }
            if (flow.outcomes[feature]?.pendingValue == null) entries.remove()
        }
    }

    fun choose(view: OnboardingView, feature: Feature, value: Boolean) {
        val before = featureState?.takeIf { it.feature == feature && it.canSet(value) } ?: return
        if (feature.deviceReported) {
            draft = Draft(feature, value, before.target ?: return)
            view.showFeature(before, flow.outcomes[feature], value)
            return
        }
        val current = controls.read(feature)
        if (!current.canSet(value) || (before.target != null && !before.target.matches(current.target))) {
            featureState = current; view.showFeature(current, flow.outcomes[feature]); return
        }
        val result = controls.apply(feature, value, expected = before.target)
        featureState = result; flow.chose(feature, value, result)
        stamp = null
        view.showFeature(result, flow.outcomes[feature])
    }
    fun detail(feature: Feature): String? {
        val state = controls.read(feature)
        if (feature == Feature.HEAD_GESTURES) { flow.awaitingHead = true; flow.headBefore = state.value }
        return state.detailPage
    }
    fun keep(feature: Feature): Boolean {
        val state = featureState?.takeIf { it.feature == feature } ?: return false
        val edit = draft?.takeIf { it.feature == feature }
        if (edit != null) {
            draft = null
            // apply revalidates the device/session and skips an already confirmed value.
            val result = controls.apply(feature, edit.value, expected = edit.target)
            featureState = result
            stamp = null
            flow.chose(feature, edit.value, result)
            pending.remove(feature)
            if ((result.status == Status.PENDING || flow.outcomes[feature]?.sentValue != null) && result.target != null) {
                pending[feature] = Pending(result.target, result.requestObserved)
            }
            return result.status != Status.FAILED && edit.target.matches(result.target)
        }
        val old = flow.outcomes[feature]
        if (old != null && old != Outcome.SKIPPED && old != Outcome.FAILED) return true
        if (state.status == Status.PENDING || state.status == Status.LAST_SET) return true
        if (state.status != Status.PHONE_PREFERENCE && state.status != Status.DEVICE_CONFIRMED) return false
        flow.outcomes[feature] = Outcome.KEPT
        return true
    }
}
