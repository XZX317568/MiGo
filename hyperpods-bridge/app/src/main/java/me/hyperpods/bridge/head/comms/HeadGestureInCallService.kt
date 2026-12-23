package me.hyperpods.bridge.head.comms

import android.os.Handler
import android.os.Looper
import android.telecom.Call
import android.telecom.InCallService
import android.telecom.VideoProfile
import java.util.IdentityHashMap
import java.util.UUID

/** Companion non-UI service: the default dialer retains its UI, ringtone and account policy. */
class HeadGestureInCallService : InCallService() {
    private val main = Handler(Looper.getMainLooper())
    private val targets = IdentityHashMap<Call, CallTarget>()

    override fun onCreate() {
        super.onCreate()
        HeadCommunicationHub.inCallServiceConnected = true
    }

    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        if (targets.containsKey(call)) return
        val target = CallTarget(call)
        targets[call] = target
        call.registerCallback(target.observer, main)
        target.changed()
    }

    override fun onCallRemoved(call: Call) {
        targets.remove(call)?.close()
        super.onCallRemoved(call)
    }

    override fun onDestroy() {
        targets.values.toList().forEach { it.close() }
        targets.clear()
        HeadCommunicationHub.inCallServiceConnected = false
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private inner class CallTarget(private val call: Call) : HeadInteractionTarget {
        override val id = "call:${UUID.randomUUID()}"
        override val packageName: String
            get() = call.details?.accountHandle?.componentName?.packageName ?: "com.android.phone"
        override val sourceLabel: String
            get() = runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(packageName, 0)).toString() }
                .getOrDefault("电话")
        // Do not fetch contacts or expose a telephone number to the announcement pipeline.
        override val title = "来电"
        override val body = ""
        override val kind = HeadTargetKind.CALL
        override val canReply = false
        override val requiresUnlock = false
        private val gate = HeadActionGate()
        private var offered = false
        private var pendingAction: HeadTargetAction? = null
        private var pendingResult: ((HeadActionOutcome) -> Unit)? = null
        private val deadline = Runnable { finish(HeadActionOutcome.UNKNOWN) }

        val observer = object : Call.Callback() {
            override fun onStateChanged(call: Call, state: Int) = changed()
            override fun onDetailsChanged(call: Call, details: Call.Details) = changed()
            override fun onCallDestroyed(call: Call) = close()
        }

        override fun isValid(): Boolean = targets[call] === this && gate.available() && call.state == Call.STATE_RINGING &&
            HeadCallPermission.status(this@HeadGestureInCallService).permissionGranted

        fun changed() {
            if (pendingResult != null) {
                when {
                    pendingAction == HeadTargetAction.ACCEPT && call.state == Call.STATE_ACTIVE -> finish(HeadActionOutcome.CONFIRMED)
                    pendingAction == HeadTargetAction.REJECT && call.state == Call.STATE_DISCONNECTED -> finish(HeadActionOutcome.CONFIRMED)
                    pendingAction == HeadTargetAction.ACCEPT && call.state == Call.STATE_DISCONNECTED -> finish(HeadActionOutcome.FAILED)
                }
            }
            if (isValid() && !offered) {
                offered = true
                HeadCommunicationHub.offer(this)
            } else if (!isValid() && offered) {
                offered = false
                HeadCommunicationHub.remove(id)
            }
        }

        override fun perform(action: HeadTargetAction, text: String?, callback: (HeadActionOutcome) -> Unit) =
            HeadCommunicationHub.onMain {
                if (action !in setOf(HeadTargetAction.ACCEPT, HeadTargetAction.REJECT) || !isValid() || !gate.claim()) {
                    callback(HeadActionOutcome.FAILED)
                    return@onMain
                }
                pendingAction = action
                pendingResult = callback
                main.postDelayed(deadline, 5_000L)
                try {
                    if (action == HeadTargetAction.ACCEPT) {
                        // Preserve the video state provided by the owning connection service.
                        call.answer(call.details?.videoState ?: VideoProfile.STATE_AUDIO_ONLY)
                    } else {
                        call.reject(false, null)
                    }
                    changed()
                } catch (_: SecurityException) {
                    finish(HeadActionOutcome.FAILED)
                    changed()
                } catch (_: RuntimeException) {
                    // A binder failure after invocation cannot establish whether Telecom consumed it.
                    finish(HeadActionOutcome.UNKNOWN)
                    changed()
                }
            }

        private fun finish(outcome: HeadActionOutcome) {
            val callback = pendingResult ?: return
            pendingResult = null
            pendingAction = null
            main.removeCallbacks(deadline)
            callback(outcome)
        }

        fun close() {
            gate.invalidate()
            call.unregisterCallback(observer)
            HeadCommunicationHub.remove(id)
            finish(HeadActionOutcome.UNKNOWN)
        }
    }
}
