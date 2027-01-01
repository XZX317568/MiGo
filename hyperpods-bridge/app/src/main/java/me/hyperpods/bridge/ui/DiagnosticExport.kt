package me.hyperpods.bridge.ui

/** Export is constructed from these fields only; it never serializes a Bundle or a log line. */
internal enum class SupportConnection { CONTROL_READY, SYSTEM_ONLY, OFFLINE, NOT_STARTED, UNKNOWN }
internal enum class SupportCapability(val wireId: String) {
    CONTROL("aacp_control"), READBACK("aacp_read"), LOCAL_ADDRESS("local_address"),
    VENDOR_ID("vendor_id"), PRECISE_ROUTE("precise_route"), MULTI_DEVICE("multi_device"),
    NATIVE_SETTINGS("native_settings"), NATIVE_HUB("native_hub"), OFFICIAL_WIDGET("official_widget")
}
internal enum class SupportAvailability { AVAILABLE, UNAVAILABLE, UNVERIFIED }
internal enum class SupportReason {
    NOT_OBSERVED, HARDWARE_UNSUPPORTED, MODEL_UNCONFIRMED, SESSION_UNCONFIRMED,
    HOST_UNCONFIRMED, HANDSHAKE_AND_MODEL_CONFIRMED, CONTROL_DISCONNECTED,
    LOCAL_ADDRESS_OBSERVED, LOCAL_ADDRESS_UNAVAILABLE, VENDOR_HOOK_CONFIRMED,
    VENDOR_HOOK_UNAVAILABLE, ROUTE_HOST_CONFIRMED, ROUTE_HOST_UNAVAILABLE,
    MULTIPOINT_ENVIRONMENT_CONFIRMED, SESSION_READBACK_OBSERVED, AWAITING_READBACK,
    SNAPSHOT_EXPIRED, SYSTEM_ENHANCEMENTS_PAUSED, HOST_WIRING_OBSERVED, HOST_WIRING_UNAVAILABLE,
    NATIVE_CARD_WIRING_OBSERVED, NATIVE_CARD_WIRING_UNAVAILABLE, ENHANCEMENT_NOT_ENABLED;

    companion object {
        fun fromWire(value: String?) = entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: NOT_OBSERVED
    }
}
internal data class SupportCapabilityState(
    val capability: SupportCapability,
    val availability: SupportAvailability = SupportAvailability.UNVERIFIED,
    val reason: SupportReason = SupportReason.NOT_OBSERVED
)
internal enum class SupportIssue {
    NONE, NOT_READ, PERMISSION_REQUIRED, BLUETOOTH_OFF, DISCONNECTED, BACKGROUND_RESTRICTED,
    NOTIFICATIONS_DISABLED, SERVICE_START_FAILED, HOST_UNAVAILABLE, WIDGET_REPAIR_AVAILABLE
}
internal data class SupportCheck(val kind: DiagnosticKind, val level: DiagnosticLevel, val reason: SupportIssue)
internal enum class SupportEventKind { CONNECTION_STATE, CONNECTION_REQUESTED, CONNECTION_TIMEOUT, PERMISSION_REQUIRED, CHECK_FAILED }
internal data class SupportEvent(
    val elapsedMs: Long, val connection: SupportConnection? = null,
    val kind: SupportEventKind = SupportEventKind.CONNECTION_STATE
)

internal data class DiagnosticExportSnapshot(
    val appVersion: String,
    val phoneManufacturer: String,
    val phoneModel: String,
    val androidRelease: String,
    val androidApi: Int,
    val systemBuild: String,
    val securityPatch: String,
    val headphoneModel: String,
    val modelAdapted: Boolean,
    val connection: SupportConnection,
    val capabilities: List<SupportCapabilityState>,
    val checks: List<SupportCheck>,
    val events: List<SupportEvent>,
    val capturedAtElapsedMs: Long
)

/** In-memory, bounded and typed. It has no API accepting arbitrary messages or identifiers. */
internal object DiagnosticEventHistory {
    private const val LIMIT = 32
    private val events = ArrayDeque<SupportEvent>()

    @Synchronized fun observe(connection: SupportConnection, elapsedMs: Long) {
        if (events.lastOrNull()?.elapsedMs?.let { elapsedMs < it } == true) events.clear()
        if (events.lastOrNull()?.connection == connection) return
        events.addLast(SupportEvent(elapsedMs, connection))
        while (events.size > LIMIT) events.removeFirst()
    }

    @Synchronized fun record(kind: SupportEventKind, elapsedMs: Long) {
        require(kind != SupportEventKind.CONNECTION_STATE)
        if (events.lastOrNull()?.elapsedMs?.let { elapsedMs < it } == true) events.clear()
        events.addLast(SupportEvent(elapsedMs, kind = kind))
        while (events.size > LIMIT) events.removeFirst()
    }

    @Synchronized fun snapshot(): List<SupportEvent> = events.toList()
    @Synchronized internal fun clear() = events.clear()
}

internal object DiagnosticExport {
    private val address = Regex("(?i)(?:[0-9a-f]{2}[:-]){5}[0-9a-f]{2}")
    private val secretHex = Regex("(?i)[0-9a-f]{24,}")

    /** Metadata comes only from app/package/system constants, never user-assigned device names. */
    fun safeMetadata(value: String): String = value.trim()
        .replace(address, "[redacted]").replace(secretHex, "[redacted]")
        .take(96)
        .replace(Regex("[^\\p{L}\\p{N} ._+()\\[\\]/-]"), "_")
        .ifBlank { "unknown" }

    fun safeModel(value: String): String = value.trim().uppercase()
        .takeIf { it.matches(Regex("A[0-9]{4}")) } ?: "unknown"

    fun render(value: DiagnosticExportSnapshot): String = buildString {
        appendLine("MiGo diagnostic report / schema 1")
        appendLine("app_version=${safeMetadata(value.appVersion)}")
        appendLine("phone_manufacturer=${safeMetadata(value.phoneManufacturer)}")
        appendLine("phone_model=${safeMetadata(value.phoneModel)}")
        appendLine("android=${safeMetadata(value.androidRelease)}")
        appendLine("android_api=${value.androidApi.coerceIn(1, 999)}")
        appendLine("system_build=${safeMetadata(value.systemBuild)}")
        appendLine("security_patch=${value.securityPatch.takeIf { it.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")) } ?: "unknown"}")
        appendLine("headphone_model=${safeModel(value.headphoneModel)}")
        appendLine("model_code_adapted=${value.modelAdapted}")
        // A successful runtime check is not the 30-cycle / seven-day product acceptance.
        appendLine("physical_acceptance=pending")
        appendLine("clean_rootless_rom_acceptance=pending")
        appendLine("connection=${value.connection.name.lowercase()}")
        appendLine()
        appendLine("[capabilities]")
        for (id in SupportCapability.entries) {
            val item = value.capabilities.firstOrNull { it.capability == id } ?: SupportCapabilityState(id)
            appendLine("${id.wireId}=${item.availability.name.lowercase()}; reason=${item.reason.name.lowercase()}")
        }
        appendLine()
        appendLine("[checks]")
        value.checks.distinctBy { it.kind }.take(DiagnosticKind.entries.size).forEach {
            appendLine("${it.kind.name.lowercase()}=${it.level.name.lowercase()}; reason=${it.reason.name.lowercase()}")
        }
        appendLine()
        appendLine("[recent_connection_observations]")
        value.events.takeLast(32).forEach {
            val age = ((value.capturedAtElapsedMs - it.elapsedMs).coerceAtLeast(0) / 1_000)
            appendLine("${age}s_ago=${(it.connection?.name ?: it.kind.name).lowercase()}")
        }
    }
}
