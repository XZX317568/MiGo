package me.hyperpods.bridge.ui

import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.protocol.AirPodsModels
import me.hyperpods.bridge.R

/**
 * Passive first-run compatibility read: every input is an already-read snapshot or an
 * on-disk SharedPreferences value. No binder call, no service start, no permission ask.
 */
internal object OnboardingCompatibility {

    enum class Pill { READY, PENDING, UNAVAILABLE, UNSUPPORTED, SETUP_OPTIONAL, ON_DEMAND }

    data class Row(
        val titleRes: Int,
        val detailRes: Int,
        val detailText: String? = null,
        val pill: Pill,
        val pillRes: Int
    )

    data class ConnectedReport(val rows: List<Row>)
    data class EnvironmentReport(val summaryRes: Int, val summaryArg: Int, val rows: List<Row>)

    private val inactiveReasons = setOf(
        "system_enhancements_paused", "enhancement_not_enabled", "enhancement_not_entitled",
        "entitlement_required", "enhancement_access_required")

    /** Connected-headset detail rows for step 2; null while there is nothing honest to show. */
    fun connectedReport(
        recovery: ConnectionRecovery.State,
        snapshot: ControlUiSnapshot?,
        fallbackModelCode: String = "",
        nowElapsedMs: Long
    ): ConnectedReport? = when (recovery) {
        ConnectionRecovery.State.HIDDEN -> ConnectedReport(listOf(
            headphoneModelRow(snapshot, fallbackModelCode),
            capabilityRow(snapshot, nowElapsedMs, "runtime_aacp_control_state",
                R.string.onboarding_compat_control,
                R.string.onboarding_compat_control_ready,
                R.string.onboarding_compat_control_pending),
            capabilityRow(snapshot, nowElapsedMs, "runtime_aacp_read_state",
                R.string.onboarding_compat_readback,
                R.string.onboarding_compat_readback_ready,
                R.string.onboarding_compat_readback_pending)))
        ConnectionRecovery.State.UNSUPPORTED -> ConnectedReport(listOf(Row(
            titleRes = R.string.onboarding_compat_model_support,
            detailRes = 0,
            detailText = snapshot?.textValues?.get(ControlUiSnapshot.STATUS)
                ?.takeIf { it.isNotBlank() },
            pill = Pill.UNSUPPORTED,
            pillRes = R.string.onboarding_pill_unsupported)))
        else -> null
    }

    private fun headphoneModelRow(snapshot: ControlUiSnapshot?, fallbackModelCode: String): Row {
        val model = DiagnosticExport.safeModel(
            snapshot?.textValues?.get(ControlUiSnapshot.MODEL_NUMBER).orEmpty()
                .ifBlank { fallbackModelCode })
        val known = AirPodsModels.isKnown(model)
        return Row(
            titleRes = R.string.onboarding_compat_headphone,
            detailRes = 0,
            detailText = if (known) "${AirPodsModels.of(model).name} · $model" else null,
            pill = if (known) Pill.READY else Pill.PENDING,
            pillRes = if (known) R.string.onboarding_pill_supported else R.string.onboarding_pill_pending)
    }

    private fun capabilityRow(snapshot: ControlUiSnapshot?, nowElapsedMs: Long, key: String,
        titleRes: Int, readyDetailRes: Int, pendingDetailRes: Int): Row {
        val fresh = DiagnosticSupportReader.isFresh(snapshot, nowElapsedMs)
        val state = if (fresh) snapshot?.intValues?.get(key) else null
        return when (state) {
            1 -> Row(titleRes, readyDetailRes, pill = Pill.READY, pillRes = R.string.onboarding_pill_ready)
            2 -> Row(titleRes, pendingDetailRes, pill = Pill.UNAVAILABLE,
                pillRes = R.string.onboarding_pill_unavailable)
            else -> Row(titleRes, pendingDetailRes, pill = Pill.PENDING,
                pillRes = R.string.onboarding_pill_pending)
        }
    }

    /**
     * 本机系统增强环境预检（第 3 步）。完全不读 EntitlementStore：付费登记与
     * 本机能不能跑增强是两回事。
     */
    fun environmentReport(
        phoneManufacturer: String,
        phoneModel: String,
        androidRelease: String,
        hosts: Map<String, EnhancementSetupReader.Host>,
        localHostStates: Map<String, Int>,
        snapshot: ControlUiSnapshot?,
        nowElapsedMs: Long,
        paused: Boolean
    ): EnvironmentReport {
        val fresh = DiagnosticSupportReader.isFresh(snapshot, nowElapsedMs)
        val rows = EnhancementSetupChecklist.Surface.entries.map { surface ->
            val prefix = "runtime_${surface.runtimeId}"
            val observed = if (fresh) snapshot?.intValues?.get("${prefix}_state") else null
            val reason = if (fresh) snapshot?.textValues?.get("${prefix}_reason").orEmpty() else ""
            val hostState = when (val installed = surface.hostPackage?.let { hosts[it]?.installed }) {
                false -> false to false   // missing
                true -> true to false     // installed
                else -> null to (installed == null)  // no host package / unknown
            }
            val localState = localHostStates[surface.runtimeId] ?: 0
            val inactive = reason in inactiveReasons || paused
            val pill = when {
                hostState.first == false -> Pill.UNSUPPORTED to R.string.onboarding_pill_not_on_system
                observed == 1 && !inactive -> Pill.READY to R.string.onboarding_pill_ready
                observed == 2 && !inactive -> Pill.UNAVAILABLE to R.string.onboarding_pill_unavailable
                inactive -> Pill.SETUP_OPTIONAL to R.string.onboarding_pill_setup_optional
                // Fresh snapshot exists but this runtime key was never reported: nothing proven.
                fresh && observed == null && surface.hostPackage == null ->
                    Pill.ON_DEMAND to R.string.onboarding_pill_on_demand
                // Offline evidence only covers the three declared hosts.
                surface.hostPackage != null && localState == 1 ->
                    Pill.READY to R.string.onboarding_pill_ready
                surface.hostPackage != null && localState == 2 ->
                    Pill.UNAVAILABLE to R.string.onboarding_pill_unavailable
                hostState.first == true -> Pill.SETUP_OPTIONAL to R.string.onboarding_pill_setup_optional
                else -> Pill.ON_DEMAND to R.string.onboarding_pill_on_demand
            }
            Row(
                titleRes = setupTitle(surface),
                detailRes = setupDetail(surface),
                pill = pill.first,
                pillRes = pill.second)
        }
        val readyCount = rows.count { it.pill == Pill.READY }
        val declaredHosts = listOf("com.android.settings", "com.milink.service", "com.miui.securitycenter")
        val anyMissing = declaredHosts.any { hosts[it]?.installed == false }
        val summaryRes = when {
            readyCount > 0 -> R.string.onboarding_compat_summary_ready
            !anyMissing && declaredHosts.all { hosts[it]?.installed == true } ->
                R.string.onboarding_compat_summary_hosts_present
            else -> R.string.onboarding_compat_summary_partial
        }
        return EnvironmentReport(summaryRes, readyCount, rows)
    }

    private fun setupTitle(surface: EnhancementSetupChecklist.Surface): Int = when (surface) {
        EnhancementSetupChecklist.Surface.BLUETOOTH -> R.string.enhanced_setup_bluetooth
        EnhancementSetupChecklist.Surface.HUB -> R.string.enhanced_setup_hub
        EnhancementSetupChecklist.Surface.ISLAND -> R.string.enhanced_setup_island
        EnhancementSetupChecklist.Surface.WIDGET -> R.string.enhanced_setup_widget
        EnhancementSetupChecklist.Surface.MULTI_DEVICE -> R.string.enhanced_setup_multi
    }

    private fun setupDetail(surface: EnhancementSetupChecklist.Surface): Int = when (surface) {
        EnhancementSetupChecklist.Surface.BLUETOOTH -> R.string.enhanced_setup_bluetooth_detail
        EnhancementSetupChecklist.Surface.HUB -> R.string.enhanced_setup_hub_detail
        EnhancementSetupChecklist.Surface.ISLAND -> R.string.enhanced_setup_island_detail
        EnhancementSetupChecklist.Surface.WIDGET -> R.string.enhanced_setup_widget_detail
        EnhancementSetupChecklist.Surface.MULTI_DEVICE -> R.string.enhanced_setup_multi_detail
    }
}
