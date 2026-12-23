package me.hyperpods.bridge.protocol

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import me.hyperpods.bridge.diagnostics.WearRouteTrace
import me.hyperpods.bridge.xposed.FeatureUiInjector

/** Only framework types cross the host boundary. Never copy arbitrary reply text into diagnostics. */
internal object EarMediaReply {
    private val reasons = setOf(
        "no_lease", "stale_lease", "expired_command", "no_pause", "different_lease", "wrong_token",
        "unconfirmed", "not_paused", "play_failed", "identity", "call", "output_selection", "a2dp",
        "addressed_changed", "not_local", "profile_lost", "session_lost", "session_destroyed", "media_key",
        "peer_pause", "revoked", "not_ready", "inactive", "newer_event", "no_addressed_session",
        "not_playing_at_request", "replaced", "repeat_pause", "metadata", "pause_timeout", "pause_failed",
        "app_cancel", "consumed", "state_changed", "duplicate_pause"
    )

    fun send(reply: ResultReceiver?, reason: String? = null, ended: String? = null) {
        reply?.send(if (reason == null) 1 else 0, Bundle().apply {
            putString("build", FeatureUiInjector.BUILD_MARK)
            if (reason in reasons) putString("reason", reason)
            if (ended in reasons) putString("ended", ended)
        })
    }

    fun describe(result: String, data: Bundle?): String = buildString {
        append(result)
        if (result == "host_rejected") {
            append(":reason=").append(data?.getString("reason")?.takeIf { it in reasons } ?: "unknown")
            data?.getString("ended")?.takeIf { it in reasons }?.let { append(" ended=").append(it) }
        }
        append(" host_build=").append(when (data?.getString("build")) {
            null -> "unknown"
            FeatureUiInjector.BUILD_MARK -> "current"
            else -> "different"
        })
    }
}

/** App-created reply capability; the host receiver authenticates requests with signature permission. */
internal object PeerAudioBridge {
    const val ACTION = "me.hyperpods.bridge.action.PEER_AUDIO"
    const val HOST = "com.android.bluetooth"
    private val pending = java.util.concurrent.ConcurrentHashMap<String, DeviceSupportChannel.Token>()
    private val earPending = java.util.concurrent.ConcurrentHashMap<String, DeviceSupportChannel.Token>()

    fun send(context: Context, command: String, token: String, address: String?, reply: ((Boolean) -> Unit)? = null) {
        val ear = command in setOf("ear_pause", "ear_resume", "ear_cancel")
        fun trace(result: String) {
            if (ear) WearRouteTrace.record(context, "ear_media", "command=$command result=$result")
        }
        val saved = if (ear) earPending else pending
        val pausing = command == "pause" || command == "ear_pause"
        val canceling = command == "cancel" || command == "ear_cancel"
        // A resume/cancel must retain the pause's original authorization, even after reconnection.
        val support = if (command == "resume" || command == "ear_resume" || canceling) saved.remove(token)
            else DeviceSupportChannel.token(address)
        if (support == null || (!canceling && !support.address.equals(address, true))) {
            trace(if (support == null) "no_lease" else "target_changed")
            reply?.invoke(false)
            return
        }
        if (pausing) saved[token] = support
        val main = Handler(Looper.getMainLooper())
        val completed = java.util.concurrent.atomic.AtomicBoolean(false)
        fun finish(value: Boolean, result: String) {
            if (!completed.compareAndSet(false, true)) return
            trace(result)
            // A host may already have paused while its success reply is still in flight.
            // Cancel with the original capability before notifying the coordinator; it cannot
            // recover that capability after pending.remove(), and late success must stay inert.
            if (pausing && !value && saved.remove(token, support)) {
                runCatching { context.sendBroadcast(envelope(if (ear) "ear_cancel" else "cancel", token, support)) }
            }
            reply?.invoke(value)
        }
        val receiver = object : ResultReceiver(main) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                val result = when {
                    resultCode != 1 -> "host_rejected"
                    pausing -> "confirmed"
                    else -> "play_dispatched"
                }
                finish(resultCode == 1, if (ear) EarMediaReply.describe(result, resultData) else result)
            }
        }
        try {
            // The Bluetooth host unpacks the reply before dispatching even resume/cancel.
            trace("request")
            context.sendBroadcast(envelope(command, token, support)
                .putExtra("reply", RuntimeHostBridge.frameworkReceiver(receiver)))
            if (reply != null || command == "ear_resume") main.postDelayed({ finish(false, "timeout") }, 2_500)
        } catch (_: RuntimeException) { finish(false, "send_failed") }
    }

    private fun envelope(command: String, token: String, support: DeviceSupportChannel.Token) =
        support.attachTo(Intent(ACTION).setPackage(HOST).putExtra("command", command)
            .putExtra("address", support.address).putExtra("token", token)
            .putExtra("sent", android.os.SystemClock.elapsedRealtime()))
}
