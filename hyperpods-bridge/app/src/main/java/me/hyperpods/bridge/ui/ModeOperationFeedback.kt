package me.hyperpods.bridge.ui

import me.hyperpods.bridge.ListeningModePresentation
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.SharedModeOperation

/** Correlates this entry's feedback while displaying the service's latest accepted operation. */
internal class ModeOperationFeedback {
    data class Display(val mode: Int?, val pending: Boolean)
    private data class Local(
        val token: String, val mode: Int, val session: Long, val address: String,
        val baselineRevision: Long, val requestedAt: Long
    )
    private var local: Local? = null
    private var failedOperation: SharedModeOperation? = null

    @Synchronized fun begin(snapshot: ControlUiSnapshot, token: String, mode: Int, now: Long) {
        local = Local(token, mode, snapshot.sessionId, snapshot.deviceAddress,
            SharedModeOperation.from(snapshot)?.revision ?: -1, now)
        failedOperation = null
    }

    @Synchronized fun complete(token: String, accepted: Boolean) {
        if (!accepted && local?.token == token) clear()
    }

    @Synchronized fun observe(snapshot: ControlUiSnapshot?, now: Long): Display? {
        val operation = SharedModeOperation.from(snapshot)
        if (failedOperation != operation) failedOperation = null
        if (snapshot != null && !snapshot.connected) clear()
        local?.let { request ->
            val changed = snapshot != null && (request.session != snapshot.sessionId ||
                !request.address.equals(snapshot.deviceAddress, true))
            val unpublished = operation == null || operation.revision <= request.baselineRevision
            if (changed || (unpublished && now - request.requestedAt >= ListeningModePresentation.GRACE_MS)) clear()
        }
        if (operation == null || snapshot == null) return null
        if (!snapshot.connected) return Display(null, false)
        val request = local
        if (request != null) {
            if (operation.token == request.token &&
                operation.revision > request.baselineRevision && operation.terminal) {
                failedOperation = operation.takeIf { failureFor(it) != null }
                local = null
            } else if (operation.token != request.token && operation.revision > request.baselineRevision) {
                // This also catches a replacement whose pending snapshot was coalesced away.
                clear()
            }
        }
        val unpublished = local?.takeIf {
            operation.revision <= it.baselineRevision &&
                now - it.requestedAt in 0 until ListeningModePresentation.GRACE_MS
        }
        val mode = unpublished?.mode ?: operation.target.takeIf { operation.pending }
            ?: snapshot.intValues["noise_mode"]?.takeIf { it in 0..3 }
        return Display(mode, unpublished != null || operation.pending)
    }

    @Synchronized fun takeFailure(): ModeRequestFeedback.Failure? =
        failureFor(failedOperation).also { failedOperation = null }
    @Synchronized fun clear() { local = null; failedOperation = null }

    companion object {
        /** Persistent presentation follows the current operation, independent of an entry's toast. */
        fun currentFailure(snapshot: ControlUiSnapshot?): ModeRequestFeedback.Failure? {
            if (snapshot?.connected != true) return null
            return failureFor(SharedModeOperation.from(snapshot))
        }

        private fun failureFor(operation: SharedModeOperation?): ModeRequestFeedback.Failure? =
            when (operation?.phase) {
                "send_failed", "expired_before_send" -> ModeRequestFeedback.Failure.SEND_FAILED
                "expired_mismatch", "expired_no_new_report" -> ModeRequestFeedback.Failure.UNCONFIRMED
                else -> null
            }
    }
}
