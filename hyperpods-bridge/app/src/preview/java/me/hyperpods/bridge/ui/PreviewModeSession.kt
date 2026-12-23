package me.hyperpods.bridge.ui

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ScopedNoiseModeEditCodec
import me.hyperpods.bridge.backend.SharedModeOperation
import me.hyperpods.bridge.protocol.NoiseModeStateMachine

internal class PreviewModeSession(
    private val snapshot: () -> ControlUiSnapshot,
    private val reportMode: (Int) -> Unit,
    private val changed: () -> Unit,
    private val now: () -> Long = SystemClock::uptimeMillis
) {
    private val handler = Handler(Looper.getMainLooper())
    private val machine = NoiseModeStateMachine()
    private var generation = 0L
    var confirmationDelayMs: Long? = 80L
    var failWrites = false
    var attempts = 0
        private set
    var writes = 0
        private set
    var operation = SharedModeOperation()
        private set
    var event: (String, Map<String, Any>) -> Unit = { _, _ -> }

    fun append(value: ControlUiSnapshot) = operation.append(value)

    fun submit(json: String): Int {
        val edit = when (val decoded = ScopedNoiseModeEditCodec.decode(json)) {
            is ScopedNoiseModeEditCodec.Decoded.Edit -> decoded.value
            ScopedNoiseModeEditCodec.Decoded.Invalid -> return AirPodsResult.ERR_INVALID_ARG
            ScopedNoiseModeEditCodec.Decoded.Unsupported -> return AirPodsResult.ERR_UNSUPPORTED
        }
        val current = snapshot()
        if (!current.connected || current.sessionId != edit.sessionId ||
            !current.deviceAddress.equals(edit.address, true)) return AirPodsResult.ERR_NOT_READY
        if (edit.retry && operation.token == edit.token) return AirPodsResult.OK
        attempts++
        cancelPending()
        operation = SharedModeOperation(operation.revision + 1, edit.token, edit.mode,
            if (failWrites) "send_failed" else "sent", current.sessionId, current.deviceAddress)
        event("request", mapOf("token" to edit.token, "mode" to edit.mode,
            "session" to current.sessionId, "accepted" to !failWrites))
        if (failWrites) {
            changed()
            return AirPodsResult.ERR_PROTOCOL
        }
        writes++
        val pending = machine.request(edit.mode, now())
        machine.markSent(now())
        val expectedGeneration = generation
        confirmationDelayMs?.let { delay ->
            handler.postDelayed({
                if (generation == expectedGeneration)
                    report(edit.mode, current.sessionId)
            }, delay)
        }
        handler.postDelayed({
            if (generation == expectedGeneration && machine.expirePending(now())) {
                operation = operation.copy(revision = operation.revision + 1,
                    phase = "expired_no_new_report")
                event("timeout", mapOf("token" to operation.token))
                changed()
            }
        }, (pending.deadline - now()).coerceAtLeast(0))
        changed()
        return AirPodsResult.OK
    }

    fun report(mode: Int, session: Long = snapshot().sessionId) {
        val current = snapshot()
        if (!current.connected || session != current.sessionId) {
            event("ignored_report", mapOf("mode" to mode, "session" to session))
            return
        }
        val result = machine.onReport(mode, now())
        reportMode(mode)
        if (result == NoiseModeStateMachine.Report.CONFIRMED && operation.pending) {
            handler.removeCallbacksAndMessages(null)
            operation = operation.copy(revision = operation.revision + 1, phase = "observed_match")
        }
        event("report", mapOf("mode" to mode, "session" to session, "classification" to result.name))
        changed()
    }

    fun reset(mode: Int, resetCounters: Boolean = true) {
        cancelPending()
        machine.setInitial(mode)
        machine.onReport(mode, now())
        val current = snapshot()
        operation = SharedModeOperation(operation.revision + 1,
            sessionId = current.sessionId, address = current.deviceAddress)
        if (resetCounters) { attempts = 0; writes = 0 }
    }

    fun cancelPending() {
        generation++
        handler.removeCallbacksAndMessages(null)
        machine.releasePending()
    }
}
