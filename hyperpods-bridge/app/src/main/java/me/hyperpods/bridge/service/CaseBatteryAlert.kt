package me.hyperpods.bridge.service

import me.hyperpods.bridge.backend.CaseBatteryObservation
import me.hyperpods.bridge.protocol.data.BatteryStatus
import java.util.Locale

/** Main-thread event consumer; its persistent low-battery cycle is separate from the bud alerts. */
internal class CaseBatteryAlert(
    private val wasNotified: (String) -> Boolean,
    private val setNotified: (String, Boolean) -> Boolean,
    private val notify: (String) -> Boolean,
    private val cancel: () -> Unit
) {
    private data class ReportId(val sessionId: Long, val sequence: Long)
    private val consumed = mutableMapOf<String, ReportId>()
    private val disconnectedAt = mutableMapOf<String, Long>()
    private var visibleAddress: String? = null

    fun onObservation(observation: CaseBatteryObservation?, enabled: Boolean, nowElapsedMs: Long) {
        val report = observation ?: return
        val address = report.deviceAddress.trim().uppercase(Locale.ROOT)
        if (address.isEmpty()) return
        val previous = consumed[address]
        if (previous != null && (report.sessionId < previous.sessionId ||
                report.sessionId == previous.sessionId && report.sequence <= previous.sequence)) return
        consumed[address] = ReportId(report.sessionId, report.sequence)
        if (report.receivedAtElapsedMs < 0 || nowElapsedMs < report.receivedAtElapsedMs ||
            nowElapsedMs - report.receivedAtElapsedMs > MAX_AGE_MS) return
        if (report.receivedAtElapsedMs <= (disconnectedAt[address] ?: -1L)) return
        val charging = when (report.status) {
            BatteryStatus.CHARGING, BatteryStatus.OPTIMIZED_CHARGING -> true
            BatteryStatus.NOT_CHARGING -> false
            else -> return
        }
        if (report.level in 0..100 && report.level > REARM_ABOVE) {
            if (wasNotified(address)) setNotified(address, false)
            cancelFor(address)
            return
        }
        if (charging) {
            cancelFor(address)
            return
        }
        if (report.level !in 0..100) return
        if (!enabled) {
            if (visibleAddress != null) onDisabled()
            return
        }
        if (report.level <= NOTIFY_AT_OR_BELOW && !wasNotified(address) && notify(address)) {
            // Persist only a successfully posted notification. If storage failed, withdraw it.
            if (setNotified(address, true)) visibleAddress = address else onDisabled()
        }
    }

    fun onDisconnected(deviceAddress: String, nowElapsedMs: Long) {
        val address = deviceAddress.trim().uppercase(Locale.ROOT)
        if (address.isEmpty()) return
        disconnectedAt[address] = nowElapsedMs
        cancelFor(address)
    }

    /** Dismissal, toggling, transport standby and service shutdown never erase a low cycle. */
    fun onDisabled() {
        cancel()
        visibleAddress = null
    }

    private fun cancelFor(address: String) {
        if (visibleAddress == address) onDisabled()
    }

    companion object {
        const val NOTIFY_AT_OR_BELOW = 20
        const val REARM_ABOVE = 25
        const val MAX_AGE_MS = 5_000L
    }
}
