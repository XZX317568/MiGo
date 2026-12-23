package me.hyperpods.bridge.backend

import me.hyperpods.bridge.protocol.BatteryFreshness
import me.hyperpods.bridge.protocol.data.BatteryStatus

/** A case timestamp belongs to an explicit received CASE component, never to another slot. */
internal object CaseBatteryProvenance {
    private const val CASE_SOURCE = "battery_case_source"
    private const val CASE_ADDRESS = "battery_case_address"
    private const val CASE_SESSION = "battery_case_session"
    private const val CASE_OBSERVED_AT = "battery_case_observed_at"
    private const val AACP_SOURCE = "aacp_case"

    /** Run beside the session snapshot capture, while the report and its identity are stable. */
    fun appendReport(snapshot: ControlUiSnapshot, observation: CaseBatteryObservation?): ControlUiSnapshot {
        val report = observation ?: return snapshot
        if (!snapshot.connected || snapshot.booleanValues["notification_battery_fresh"] != true ||
            report.sessionId != snapshot.sessionId || !sameAddress(report.deviceAddress, snapshot.deviceAddress) ||
            report.level !in 0..100 || report.level != snapshot.intValues["battery_case"] ||
            report.status == BatteryStatus.DISCONNECTED ||
            !fresh(report.receivedAtElapsedMs, snapshot.capturedAtElapsedMs)) return snapshot
        return snapshot.withValues(textValues = mapOf(
            CASE_SOURCE to AACP_SOURCE,
            CASE_ADDRESS to report.deviceAddress,
            CASE_SESSION to report.sessionId.toString(),
            CASE_OBSERVED_AT to report.receivedAtElapsedMs.toString()
        ))
    }

    /** Missing fields from an older service mean unknown case age, without hiding its level. */
    fun observedAt(snapshot: ControlUiSnapshot, aacp: Boolean): Long {
        val values = snapshot.textValues
        val at = if (aacp) {
            if (values[CASE_SOURCE] != AACP_SOURCE ||
                values[CASE_SESSION]?.toLongOrNull() != snapshot.sessionId ||
                !sameAddress(values[CASE_ADDRESS].orEmpty(), snapshot.deviceAddress)) return 0L
            values[CASE_OBSERVED_AT]?.toLongOrNull()
        } else {
            if (values["passive_battery_source"] != "ble_verified" ||
                values["passive_battery_address"].isNullOrBlank() || !passiveTargetMatches(snapshot)) return 0L
            values["passive_battery_case_observed_at"]?.toLongOrNull()
        } ?: return 0L
        return at.takeIf { fresh(it, snapshot.capturedAtElapsedMs) } ?: 0L
    }

    /** Older services already check the target before publishing. A new explicit conflict is rejected. */
    fun passiveTargetMatches(snapshot: ControlUiSnapshot): Boolean {
        val observedAddress = snapshot.textValues["passive_battery_address"].orEmpty()
        return observedAddress.isBlank() || snapshot.deviceAddress.isBlank() ||
            sameAddress(observedAddress, snapshot.deviceAddress)
    }

    private fun sameAddress(first: String, second: String): Boolean =
        first.isNotBlank() && first.trim().equals(second.trim(), ignoreCase = true)

    private fun fresh(at: Long, now: Long): Boolean =
        BatteryFreshness.isFresh(at, now, clockToleranceMs = 0)
}
