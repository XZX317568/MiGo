package me.hyperpods.bridge.xposed

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import me.hyperpods.bridge.protocol.AudioReturnRouteCommand
import me.hyperpods.bridge.protocol.AudioReturnRouteLedger
import me.hyperpods.bridge.utils.CommunicationAudio
import java.util.concurrent.Executor
import java.util.concurrent.ConcurrentHashMap

/** Only HyperPods-issued return effects use this gate; system/user profile operations are untouched. */
internal object AudioReturnRouteGate {
    private val ledger = AudioReturnRouteLedger()
    private var installed = false
    private var lastCallAt = -1L
    private val lastUserSelectionAt = java.util.concurrent.atomic.AtomicLong(-1L)
    private val lastDisconnectAt = ConcurrentHashMap<String, Long>()
    private fun now() = SystemClock.elapsedRealtime()
    private fun callMode(mode: Int) = CommunicationAudio.activeMode(mode) != false
    private fun inCall(context: Context) =
        CommunicationAudio.active(context.getSystemService(AudioManager::class.java)) != false
    private fun supported(command: AudioReturnRouteCommand): Boolean {
        val support = DeviceSupport.enhancedLease(command.request.address) ?: return false
        return support.publisher == command.publisher && support.session == command.request.session
    }

    // The platform can call these from Binder while execute() is waiting on a platform operation.
    // Record a nonblocking boundary; the next admission/execution retires the matching request.
    fun noteUserSelection() { lastUserSelectionAt.accumulateAndGet(now(), ::maxOf) }
    fun noteLocalDisconnect(address: String) { lastDisconnectAt.merge(address.uppercase(), now(), ::maxOf) }

    private fun invalid(context: Context, command: AudioReturnRouteCommand): Boolean =
        !supported(command) || inCall(context) || command.request.startedAt <= lastCallAt ||
            command.request.startedAt <= lastUserSelectionAt.get() ||
            command.request.startedAt <= (lastDisconnectAt[command.request.address] ?: -1L) ||
            !WearAudioRouting.returnIntentCurrent(command)

    fun install(context: Context) {
        if (installed) return
        installed = true
        DeviceSupport.onChanged { synchronized(this) { ledger.revokeUnless(now(), ::supported) } }
        if (Build.VERSION.SDK_INT >= 31) {
            val main = Handler(Looper.getMainLooper())
            runCatching { context.getSystemService(AudioManager::class.java)?.addOnModeChangedListener(
                Executor { main.post(it) }) { mode ->
                // Use the reported edge: a short call that has already ended still cancels the old intent.
                if (callMode(mode)) synchronized(this) {
                    lastCallAt = now()
                    ledger.revokeUnless(lastCallAt) { false }
                    WearAudioRouting.cancelReturn()
                }
            } }.onFailure { Log.w("HyperPods/ReturnRoute", "call observer unavailable; execution still checks current mode", it) }
        }
    }

    @Synchronized fun admit(context: Context, command: AudioReturnRouteCommand): Boolean {
        if (invalid(context, command)) {
            revoke(command)
            return false
        }
        return ledger.admit(command, now())
    }

    @Synchronized fun revoke(command: AudioReturnRouteCommand) {
        ledger.revoke(command, now())
        WearAudioRouting.cancelReturn(command)
    }

    @Synchronized fun current(context: Context, command: AudioReturnRouteCommand): Boolean {
        if (invalid(context, command)) {
            revoke(command)
            return false
        }
        return ledger.current(command, now()).also { if (!it) WearAudioRouting.cancelReturn(command) }
    }

    /** Serialize cancellation with the final platform mutation, including deferred wear selection. */
    @Synchronized fun execute(context: Context, command: AudioReturnRouteCommand, action: () -> Unit): Boolean {
        if (!current(context, command)) return false
        action()
        return true
    }
}
