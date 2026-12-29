package me.hyperpods.bridge.backend

import java.util.Collections

/** One physical control session, for passive UI only. Missing map entries mean unknown. */
class ControlUiSnapshot private constructor(
    val sessionId: Long,
    val capturedAtElapsedMs: Long,
    val deviceAddress: String,
    val connected: Boolean,
    val linkState: Int,
    val textValues: Map<String, String>,
    val booleanValues: Map<String, Boolean>,
    val intValues: Map<String, Int>,
    val toggles: Map<String, Boolean>,
    val choices: Map<String, Int>,
    val version: ControlSnapshotVersion?,
    @Suppress("UNUSED_PARAMETER") owned: Unit
) {
    /** External maps may be mutable, including read-only views of another owner's data. */
    constructor(
        sessionId: Long,
        capturedAtElapsedMs: Long,
        deviceAddress: String,
        connected: Boolean,
        linkState: Int,
        textValues: Map<String, String> = emptyMap(),
        booleanValues: Map<String, Boolean> = emptyMap(),
        intValues: Map<String, Int> = emptyMap(),
        toggles: Map<String, Boolean> = emptyMap(),
        choices: Map<String, Int> = emptyMap(),
        version: ControlSnapshotVersion? = null
    ) : this(sessionId, capturedAtElapsedMs, deviceAddress, connected, linkState,
        frozen(textValues), frozen(booleanValues), frozen(intValues), frozen(toggles), frozen(choices), version, Unit)

    /** Preserve one observation while enriching its immutable fields; never performs another read. */
    fun copy(
        sessionId: Long = this.sessionId,
        capturedAtElapsedMs: Long = this.capturedAtElapsedMs,
        deviceAddress: String = this.deviceAddress,
        connected: Boolean = this.connected,
        linkState: Int = this.linkState,
        textValues: Map<String, String> = this.textValues,
        booleanValues: Map<String, Boolean> = this.booleanValues,
        intValues: Map<String, Int> = this.intValues,
        toggles: Map<String, Boolean> = this.toggles,
        choices: Map<String, Int> = this.choices,
        version: ControlSnapshotVersion? = this.version
    ) = ControlUiSnapshot(sessionId, capturedAtElapsedMs, deviceAddress, connected, linkState,
        retainOrFreeze(textValues, this.textValues), retainOrFreeze(booleanValues, this.booleanValues),
        retainOrFreeze(intValues, this.intValues), retainOrFreeze(toggles, this.toggles),
        retainOrFreeze(choices, this.choices), version, Unit)

    // Only this snapshot's own frozen maps can be shared. Equal external maps still need a copy.
    private fun <T> retainOrFreeze(next: Map<String, T>, owned: Map<String, T>): Map<String, T> =
        if (next === owned) owned else frozen(next)

    /** Add or replace fields in one owned copy; copy() still replaces whole maps. */
    internal fun withValues(
        textValues: Map<String, String> = emptyMap(),
        booleanValues: Map<String, Boolean> = emptyMap(),
        intValues: Map<String, Int> = emptyMap(),
        toggles: Map<String, Boolean> = emptyMap(),
        choices: Map<String, Int> = emptyMap()
    ) = ControlUiSnapshot(sessionId, capturedAtElapsedMs, deviceAddress, connected, linkState,
        merged(this.textValues, textValues), merged(this.booleanValues, booleanValues),
        merged(this.intValues, intValues), merged(this.toggles, toggles),
        merged(this.choices, choices), version, Unit)

    /** Service-only additions do not read the backend again. */
    fun serviceValues(status: String, localAlert: Boolean, lidPopup: Boolean = false, lidIsland: Boolean = true,
        peerIsland: Boolean = true) = withValues(
        textValues = mapOf(STATUS to status),
        toggles = mapOf(LOCAL_CASE_ALERT to localAlert, LOCAL_LID_POPUP to lidPopup,
            LOCAL_LID_ISLAND to lidIsland, LOCAL_PEER_ISLAND to peerIsland))

    companion object {
        private fun <T> frozen(values: Map<String, T>): Map<String, T> =
            Collections.unmodifiableMap(LinkedHashMap(values))

        private fun <T> merged(owned: Map<String, T>, additions: Map<String, T>): Map<String, T> =
            if (additions.isEmpty()) owned
            else Collections.unmodifiableMap(LinkedHashMap(owned).apply { putAll(additions) })

        const val SCHEMA_VERSION = 1
        internal const val UNREAD_LINK_STATE = -1 // In-memory only; omitted from the Bundle.
        const val DEVICE_NAME = "device_name"
        const val MODEL_NAME = "model_name"
        const val MODEL_NUMBER = "model_number"
        const val FIRMWARE = "firmware"
        const val SERIAL = "serial"
        const val STATUS = "status"
        const val LOCAL_CASE_ALERT = "case_low_battery_alert"
        const val LOCAL_LID_POPUP = "lid_popup_enabled"
        const val LOCAL_LID_ISLAND = "lid_island_enabled"
        const val LOCAL_PEER_ISLAND = "peer_island_enabled"
    }
}
