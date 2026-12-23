package me.hyperpods.bridge.ui

import me.hyperpods.bridge.backend.ControlUiSnapshot

/** Passive configuration facts. Opening access is never evidence that a host works. */
internal object EnhancementSetupChecklist {
    enum class Surface(val key: String, val runtimeId: String, val hostPackage: String?) {
        BLUETOOTH("system_bluetooth", "native_settings", "com.android.settings"),
        HUB("system_hub", "native_hub", "com.milink.service"),
        ISLAND("system_island", "native_island", null),
        WIDGET("system_securitycenter", "official_widget", "com.miui.securitycenter"),
        MULTI_DEVICE("system_multidevice", "multi_device", null)
    }

    enum class State { AVAILABLE, NEEDS_SETUP, UNSUPPORTED, ON_DEMAND, UNCONFIRMED, PAUSED }
    data class Item(
        val surface: Surface,
        val state: State,
        val reason: String,
        val environmentReady: Boolean = false
    )

    private val inactiveReasons = setOf(
        "system_enhancements_paused", "enhancement_not_enabled", "enhancement_not_entitled",
        "entitlement_required", "enhancement_access_required"
    )

    fun evaluate(
        snapshot: ControlUiSnapshot?,
        nowElapsedMs: Long,
        installed: Map<String, Boolean?> = emptyMap(),
        @Suppress("UNUSED_PARAMETER") verifiedSurfaces: Set<Surface> = emptySet(),
        paused: Boolean = false
    ): List<Item> {
        val fresh = snapshot != null && nowElapsedMs >= snapshot.capturedAtElapsedMs &&
            nowElapsedMs - snapshot.capturedAtElapsedMs <= 15_000L
        return Surface.entries.map { surface ->
            val prefix = "runtime_${surface.runtimeId}"
            val observed = if (fresh) snapshot?.intValues?.get("${prefix}_state") else null
            val reason = if (fresh) snapshot?.textValues?.get("${prefix}_reason").orEmpty()
                else if (snapshot == null) "host_unconfirmed" else "snapshot_expired"
            val hostMissing = surface.hostPackage?.let { installed[it] } == false
            val environmentReady = !paused && !hostMissing && reason !in inactiveReasons && observed == 1
            val state = when {
                hostMissing -> State.UNSUPPORTED
                paused || reason == "system_enhancements_paused" -> State.PAUSED
                reason in inactiveReasons -> State.NEEDS_SETUP
                environmentReady -> State.AVAILABLE
                observed == 2 -> State.UNSUPPORTED
                // No island observation channel exists yet. A setting or successful post call
                // cannot establish what this ROM actually displayed — offer it on demand
                // instead of calling it a failure or a verified surface.
                surface == Surface.ISLAND -> State.ON_DEMAND
                else -> State.UNCONFIRMED
            }
            Item(surface, state, reason, environmentReady)
        }
    }
}
