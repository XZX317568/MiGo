package me.hyperpods.bridge.ui

import me.hyperpods.bridge.ui.OnboardingFeatureControls.Feature
import me.hyperpods.bridge.ui.OnboardingFeatureControls.State
import me.hyperpods.bridge.ui.OnboardingFeatureControls.Status
import me.hyperpods.bridge.ui.OnboardingSetupChecks.Item

/** Stores explicit guide decisions only. System facts and hardware authority are never restored. */
internal class OnboardingSetupFlow {
    enum class Outcome {
        KEPT, LOCAL_ON, LOCAL_OFF, CONFIRMED_ON, CONFIRMED_OFF, PENDING_ON, PENDING_OFF, FAILED, SKIPPED,
        UNCONFIRMED_ON, UNCONFIRMED_OFF, SENT_ON, SENT_OFF;

        val sentValue: Boolean? get() = when (this) { SENT_ON -> true; SENT_OFF -> false; else -> null }

        val pendingValue: Boolean? get() = when (this) { PENDING_ON -> true; PENDING_OFF -> false; else -> null }
        val unconfirmed get() = this == UNCONFIRMED_ON || this == UNCONFIRMED_OFF
        fun withoutLiveRequest() = when (this) {
            PENDING_ON, SENT_ON -> UNCONFIRMED_ON
            PENDING_OFF, SENT_OFF -> UNCONFIRMED_OFF
            else -> this
        }
    }
    val checked = mutableSetOf<Item>()
    val skipped = mutableSetOf<Item>()
    val outcomes = mutableMapOf<Feature, Outcome>()
    var headBefore: Boolean? = null
    var awaitingHead = false

    fun beginChecks() { checked.addAll(Item.entries) }
    fun skipOpen(report: OnboardingSetupChecks.Report) {
        report.rows.filterNot { it.canAdvance }.forEach { skipped.add(it.item) }
    }
    fun chose(feature: Feature, enabled: Boolean, state: State) {
        outcomes[feature] = when {
            state.status == Status.FAILED -> Outcome.FAILED
            state.value == enabled && state.status == Status.PHONE_PREFERENCE -> if (enabled) Outcome.LOCAL_ON else Outcome.LOCAL_OFF
            state.value == enabled && state.status == Status.DEVICE_CONFIRMED -> if (enabled) Outcome.CONFIRMED_ON else Outcome.CONFIRMED_OFF
            state.status == Status.PENDING -> if (enabled) Outcome.PENDING_ON else Outcome.PENDING_OFF
            state.status == Status.LAST_SET && state.value == enabled -> if (enabled) Outcome.SENT_ON else Outcome.SENT_OFF
            else -> if (enabled) Outcome.UNCONFIRMED_ON else Outcome.UNCONFIRMED_OFF
        }
    }
    fun returnedHead(state: State) {
        if (!awaitingHead) return
        awaitingHead = false
        if (headBefore != null && state.status == Status.PHONE_PREFERENCE && state.value != null && state.value != headBefore) {
            chose(Feature.HEAD_GESTURES, state.value, state)
        }
        headBefore = null
    }
    fun tokens(): Set<String> = buildSet {
        checked.forEach { add("check:" + it.name) }; skipped.forEach { add("skip:" + it.name) }
        outcomes.forEach { (feature, result) -> add(feature.id + ":" + result.name) }
        if (awaitingHead) add("head:" + (headBefore?.toString() ?: "unknown"))
    }
    fun restore(tokens: Set<String>) {
        checked.clear(); skipped.clear(); outcomes.clear(); awaitingHead = false; headBefore = null
        for (token in tokens) {
            val key = token.substringBefore(':'); val value = token.substringAfter(':', "")
            when (key) {
                "check" -> Item.entries.find { it.name == value }?.let(checked::add)
                "skip" -> Item.entries.find { it.name == value }?.let(skipped::add)
                "head" -> { awaitingHead = true; headBefore = value.toBooleanStrictOrNull() }
                else -> Feature.entries.find { it.id == key }?.let { feature ->
                    Outcome.entries.find { it.name == value }?.let { outcomes[feature] = it.withoutLiveRequest() }
                }
            }
        }
    }
    companion object { const val KEY = "first_run_setup_decisions_v2" }
}
