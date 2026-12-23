package me.hyperpods.bridge.service

import android.content.Context
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.backend.ControlUiSnapshot

/** App-process enhancement state (pause/resume only). Injected hosts use SystemEnhancementGate. */
internal object EnhancementAccess {
    internal data class State(val paused: Boolean) {
        val active: Boolean get() = !paused
        val operationResult: Int get() = if (paused) AirPodsResult.ERR_NOT_READY else AirPodsResult.OK

        fun append(snapshot: ControlUiSnapshot): ControlUiSnapshot {
            val reason = "system_enhancements_paused"
            return snapshot.withValues(
                intValues = if (active) emptyMap() else enhancedRuntimeIds.associate { "runtime_${it}_state" to 2 },
                textValues = if (active) emptyMap() else enhancedRuntimeIds.associate { "runtime_${it}_reason" to reason },
                booleanValues = mapOf(
                    "enhancements_paused" to paused,
                    "system_enhancements_paused" to paused,
                    "system_enhancements_active" to active
                )
            )
        }

        private companion object {
            val enhancedRuntimeIds = listOf(
                "vendor_id", "precise_route", "multi_device", "local_address",
                "native_settings", "native_hub", "official_widget", "native_island"
            )
        }
    }

    fun state(context: Context) = State(SystemEnhancementPreferences.paused(context))
    fun active(context: Context): Boolean = state(context).active
}
