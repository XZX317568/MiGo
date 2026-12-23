package me.hyperpods.bridge.protocol

/** Runtime facts, independent of saved preferences and advertised model capabilities. */
enum class RuntimeAvailability(val code: Int) { UNVERIFIED(0), AVAILABLE(1), UNAVAILABLE(2) }

data class RuntimeCapability(
    val availability: RuntimeAvailability = RuntimeAvailability.UNVERIFIED,
    val reason: String = "not_observed",
    val observedAtElapsedMs: Long = 0L,
) {
    val available: Boolean get() = availability == RuntimeAvailability.AVAILABLE
}

/** A reply from the Bluetooth host. Never persisted or inferred from JNI/OS version/root files. */
internal data class RuntimeHostEvidence(
    val observedAtElapsedMs: Long = 0L,
    val vendorIdReady: Boolean? = null,
    val preciseRoutingReady: Boolean? = null,
    val localAddress: String = "",
    val earPlaybackReady: Boolean? = null,
) {
    val multipointAvailable: Boolean get() = vendorIdReady == true && preciseRoutingReady == true &&
        RuntimeCapabilities.validLocalAddress(localAddress)
}

class RuntimeCapabilities private constructor(private val values: Map<String, RuntimeCapability>) {
    operator fun get(id: String): RuntimeCapability = values[id] ?: RuntimeCapability()
    fun intValues(): Map<String, Int> = values.mapKeys { "runtime_${it.key}_state" }
        .mapValues { it.value.availability.code }
    fun textValues(): Map<String, String> = buildMap {
        this@RuntimeCapabilities.values.forEach { (id, value) ->
            put("runtime_${id}_reason", value.reason)
            put("runtime_${id}_observed_at", value.observedAtElapsedMs.toString())
        }
    }

    companion object {
        const val AACP_CONTROL = "aacp_control"
        const val AACP_READ = "aacp_read"
        const val LOCAL_ADDRESS = "local_address"
        const val VENDOR_ID = "vendor_id"
        const val PRECISE_ROUTE = "precise_route"
        const val MULTI_DEVICE = "multi_device"
        const val EAR_PLAYBACK = "ear_playback"
        val IDS = listOf(AACP_CONTROL, AACP_READ, LOCAL_ADDRESS, VENDOR_ID, PRECISE_ROUTE, MULTI_DEVICE, EAR_PLAYBACK)

        /** This combines three independent facts. Missing evidence never becomes permission. */
        fun intersect(hardware: Boolean?, environment: RuntimeCapability, sessionConfirmed: Boolean): RuntimeCapability =
            when {
                hardware == false -> RuntimeCapability(RuntimeAvailability.UNAVAILABLE, "hardware_unsupported")
                environment.availability == RuntimeAvailability.UNAVAILABLE -> environment
                hardware == null -> RuntimeCapability(reason = "model_unconfirmed")
                !environment.available -> environment
                !sessionConfirmed -> RuntimeCapability(reason = "session_unconfirmed")
                else -> environment
            }

        internal fun capture(
            connected: Boolean,
            identityConfirmed: Boolean,
            readbackObserved: Boolean,
            host: RuntimeHostEvidence,
            localAddress: String,
            now: Long,
            enhancementsPaused: Boolean = false,
            enhancementEntitled: Boolean = true,
        ): RuntimeCapabilities {
            fun observation(value: Boolean?, yes: String, no: String) = when (value) {
                true -> RuntimeCapability(RuntimeAvailability.AVAILABLE, yes, host.observedAtElapsedMs)
                false -> RuntimeCapability(RuntimeAvailability.UNAVAILABLE, no, host.observedAtElapsedMs)
                null -> RuntimeCapability(reason = "host_unconfirmed")
            }
            val control = if (connected && identityConfirmed)
                RuntimeCapability(RuntimeAvailability.AVAILABLE, "handshake_and_model_confirmed", now)
            else RuntimeCapability(reason = if (connected) "model_unconfirmed" else "control_disconnected")
            val address = if (validLocalAddress(localAddress))
                RuntimeCapability(RuntimeAvailability.AVAILABLE, "local_address_observed", now)
            else RuntimeCapability(reason = "local_address_unavailable")
            val vendor = observation(host.vendorIdReady, "vendor_hook_confirmed", "vendor_hook_unavailable")
            val route = observation(host.preciseRoutingReady, "route_host_confirmed", "route_host_unavailable")
            val ear = observation(host.earPlaybackReady, "ear_media_host_confirmed", "ear_media_host_unavailable")
            val environment = listOf(vendor, route, address).firstOrNull { !it.available }
                ?: RuntimeCapability(RuntimeAvailability.AVAILABLE, "multipoint_environment_confirmed", host.observedAtElapsedMs)
            val privileged = when {
                !enhancementEntitled ->
                    RuntimeCapability(RuntimeAvailability.UNVERIFIED, "enhancement_not_enabled", now)
                enhancementsPaused ->
                    RuntimeCapability(RuntimeAvailability.UNAVAILABLE, "system_enhancements_paused", now)
                else -> null
            }
            return RuntimeCapabilities(mapOf(
                AACP_CONTROL to control,
                AACP_READ to if (control.available && readbackObserved)
                    RuntimeCapability(RuntimeAvailability.AVAILABLE, "session_readback_observed", now)
                else RuntimeCapability(reason = if (control.available) "awaiting_readback" else control.reason),
                LOCAL_ADDRESS to (privileged ?: address), VENDOR_ID to (privileged ?: vendor),
                PRECISE_ROUTE to (privileged ?: route),
                EAR_PLAYBACK to intersect(if (identityConfirmed) true else null, ear, control.available),
                MULTI_DEVICE to (privileged ?: intersect(if (identityConfirmed) true else null, environment, control.available)),
            ))
        }

        fun validLocalAddress(address: String): Boolean =
            me.hyperpods.bridge.protocol.utils.FastBleCrypto.isMacAddress(address) &&
                address != "00:00:00:00:00:00" && address != "02:00:00:00:00:00" &&
                !address.equals("FF:FF:FF:FF:FF:FF", ignoreCase = true)
    }
}
