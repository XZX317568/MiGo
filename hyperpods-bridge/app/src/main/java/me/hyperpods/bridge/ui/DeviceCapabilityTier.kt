package me.hyperpods.bridge.ui

import android.content.Context
import android.os.Build
import android.os.SystemClock
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.protocol.VoiceAssistantLauncher
import me.hyperpods.bridge.service.HostCapabilityEvidence
import me.hyperpods.bridge.service.NativeHubAvailability
import me.hyperpods.bridge.service.SystemEnhancementPreferences

/**
 * Unified device capability tier classification shared by Onboarding, Diagnostics,
 * and feature pages:
 * Tiers select setup options. Only individual host observations can establish readiness.
 *
 * Passive detection NEVER invokes `su` or triggers a Root prompt; Root probing is only
 * executed when the user explicitly taps the "检测 Root / 系统增强" (or "重新检测 Root")
 * button. A granted probe result is remembered in app preferences across restarts so the
 * user is not asked to re-probe on every launch, and is cleared immediately if a subsequent
 * explicit re-check does not observe Root.
 */
internal enum class DeviceCapabilityTier {
    NO_ROOT,
    ROOT_GENERAL,
    XIAOMI_ENHANCED;

    val hasRootOrEnhancement: Boolean get() = this != NO_ROOT
    val hasXiaomiEnhancements: Boolean get() = this == XIAOMI_ENHANCED
}

internal data class DeviceCapabilityProfile(
    val tier: DeviceCapabilityTier,
    val isXiaomiDevice: Boolean,
    val hasHyperOsHosts: Boolean,
    val hasActiveHostEvidence: Boolean,
    val rootGranted: Boolean?,
    val enhancementsPaused: Boolean,
    val verifiedFeatures: List<Int>
) {
    val titleRes: Int get() = when (tier) {
        DeviceCapabilityTier.NO_ROOT -> R.string.tier_no_root_title
        DeviceCapabilityTier.ROOT_GENERAL -> R.string.tier_root_title
        DeviceCapabilityTier.XIAOMI_ENHANCED -> R.string.tier_xiaomi_title
    }

    val hintRes: Int get() = when {
        enhancementsPaused -> R.string.tier_paused
        rootGranted == false -> R.string.tier_probe_root_missing
        else -> R.string.tier_no_root_quiet_hint
    }

    fun summary(context: Context): String = when {
        enhancementsPaused -> context.getString(R.string.tier_paused)
        verifiedFeatures.isNotEmpty() -> context.getString(R.string.tier_verified,
            verifiedFeatures.joinToString(context.getString(R.string.tier_separator)) { context.getString(it) })
        rootGranted == true -> context.getString(R.string.tier_root_summary)
        else -> context.getString(hintRes)
    }

    /** Whether a given onboarding feature step is relevant for this device tier. */
    fun supportsOnboardingFeature(feature: OnboardingFeatureControls.Feature): Boolean = when (feature) {
        OnboardingFeatureControls.Feature.LID_ISLAND -> tier == DeviceCapabilityTier.XIAOMI_ENHANCED
        OnboardingFeatureControls.Feature.MULTI_DEVICE -> tier != DeviceCapabilityTier.NO_ROOT
        else -> true
    }

    /** Short hint shown without enhancement evidence where system enhancements would otherwise live. */
    val needsRootOrLsposedHint: Boolean get() = tier == DeviceCapabilityTier.NO_ROOT

    /** True when the current tier relies on an explicit/remembered Root probe without live host evidence. */
    val reliesOnRememberedRoot: Boolean get() = rootGranted == true && !hasActiveHostEvidence
}

internal object DeviceCapabilityDetector {
    private const val PREFS_NAME = "hyperpods_settings"
    private const val KEY_EXPLICIT_ROOT_GRANTED = "explicit_root_granted"

    @Volatile
    private var sessionRootGranted: Boolean? = null

    fun cachedRootResult(): Boolean? = sessionRootGranted

    fun clearCachedRootForTest(context: Context? = null) {
        sessionRootGranted = null
        context?.let { ctx ->
            runCatching {
                (ctx.applicationContext ?: ctx)
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .remove(KEY_EXPLICIT_ROOT_GRANTED)
                    .apply()
            }
        }
    }

    /** Explicit user-initiated Root probe (only called on button tap, never passively). */
    fun probeRootExplicit(context: Context? = null): Boolean =
        probeRootExplicit(context) { VoiceAssistantLauncher.suExec("id -u") }

    internal fun probeRootExplicit(context: Context?, exec: () -> String): Boolean {
        val result = runCatching {
            parseRootProbeOutput(exec())
        }.getOrDefault(false)
        sessionRootGranted = result
        context?.let { ctx ->
            runCatching {
                val editor = (ctx.applicationContext ?: ctx)
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                if (result) editor.putBoolean(KEY_EXPLICIT_ROOT_GRANTED, true)
                else editor.remove(KEY_EXPLICIT_ROOT_GRANTED)
                editor.apply()
            }
        }
        return result
    }

    private fun persistedRootGranted(context: Context): Boolean? = runCatching {
        val prefs = (context.applicationContext ?: context)
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_EXPLICIT_ROOT_GRANTED, false)) true else null
    }.getOrNull()

    /**
     * Parses [VoiceAssistantLauncher.suExec] output (`"code=0\n0\n"`) or raw `"0"`.
     * Requires exit code 0 when a `code=` header is present, and uid 0 in the output body.
     */
    internal fun parseRootProbeOutput(out: String): Boolean {
        val trimmed = out.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("su_failed", ignoreCase = true)) return false
        val lines = trimmed.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return false
        val body = if (lines.first().startsWith("code=")) {
            if (lines.first() != "code=0") return false
            lines.drop(1)
        } else {
            lines
        }
        return body.any { line -> line == "0" || line.startsWith("uid=0(") || line == "uid=0" }
    }

    /** Passive evaluation using Build info, PackageManager hosts, local hook evidence, and fresh snapshot. */
    fun detect(
        context: Context,
        snapshot: ControlUiSnapshot? = null,
        nowElapsedMs: Long = SystemClock.elapsedRealtime()
    ): DeviceCapabilityProfile {
        val hosts = runCatching { EnhancementSetupReader.hosts(context) }.getOrDefault(emptyMap())
        val localSettings = runCatching {
            HostCapabilityEvidence.state(context, HostCapabilityEvidence.SETTINGS)
        }.getOrDefault(0)
        val localWidget = runCatching {
            HostCapabilityEvidence.state(context, HostCapabilityEvidence.WIDGET)
        }.getOrDefault(0)
        val localHub = runCatching { NativeHubAvailability.state(context) }.getOrDefault(0)
        val paused = runCatching { SystemEnhancementPreferences.paused(context) }.getOrDefault(false)
        return classify(
            manufacturer = Build.MANUFACTURER.orEmpty(),
            brand = Build.BRAND.orEmpty(),
            hosts = hosts,
            localStates = listOf(localSettings, localWidget, localHub),
            snapshot = snapshot,
            nowElapsedMs = nowElapsedMs,
            rootGranted = sessionRootGranted ?: persistedRootGranted(context),
            enhancementsPaused = paused
        )
    }

    fun classify(
        manufacturer: String,
        brand: String,
        hosts: Map<String, EnhancementSetupReader.Host>,
        localStates: List<Int>,
        snapshot: ControlUiSnapshot?,
        nowElapsedMs: Long,
        rootGranted: Boolean?,
        enhancementsPaused: Boolean
    ): DeviceCapabilityProfile {
        val isXiaomi = isXiaomiVendor(manufacturer) || isXiaomiVendor(brand)
        val hasHyperOsHosts = hosts["com.milink.service"]?.installed == true ||
            hosts["com.miui.securitycenter"]?.installed == true
        val fresh = snapshot?.takeIf { DiagnosticSupportReader.isFresh(it, nowElapsedMs) }
        fun ready(id: String) = fresh?.intValues?.get("runtime_${id}_state") == 1
        val observed = buildList {
            if (ready("native_settings") || localStates.getOrNull(0) == 1) add(R.string.tier_settings)
            if (ready("official_widget") || localStates.getOrNull(1) == 1) add(R.string.tier_widget)
            if (ready("native_hub") || localStates.getOrNull(2) == 1) add(R.string.tier_hub)
            if (ready("native_island")) add(R.string.tier_island)
            if (ready("precise_route")) add(R.string.tier_route)
            if (ready("vendor_id")) add(R.string.tier_vendor)
            // The service combines routing, vendor ID, local address and control readiness.
            if (fresh?.connected == true && ready("multi_device")) add(R.string.tier_multi)
        }
        val hasActiveEvidence = observed.isNotEmpty()
        val hasPrivilegedAccess = hasActiveEvidence || rootGranted == true
        val tier = when {
            !hasPrivilegedAccess -> DeviceCapabilityTier.NO_ROOT
            isXiaomi || hasHyperOsHosts -> DeviceCapabilityTier.XIAOMI_ENHANCED
            else -> DeviceCapabilityTier.ROOT_GENERAL
        }
        return DeviceCapabilityProfile(
            tier = tier,
            isXiaomiDevice = isXiaomi,
            hasHyperOsHosts = hasHyperOsHosts,
            hasActiveHostEvidence = hasActiveEvidence,
            rootGranted = rootGranted,
            enhancementsPaused = enhancementsPaused,
            verifiedFeatures = if (enhancementsPaused) emptyList() else observed
        )
    }

    private fun isXiaomiVendor(value: String): Boolean {
        val v = value.trim()
        return v.equals("Xiaomi", true) || v.equals("Redmi", true) || v.equals("POCO", true)
    }
}
