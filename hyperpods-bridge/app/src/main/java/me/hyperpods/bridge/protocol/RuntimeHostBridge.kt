package me.hyperpods.bridge.protocol

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Parcel
import android.os.ResultReceiver
import android.os.SystemClock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Read-only, bounded host query on the existing connection worker. Never invokes a shell. */
internal object RuntimeHostBridge {
    const val ACTION = "me.hyperpods.bridge.action.RUNTIME_CAPABILITIES"
    const val SCHEMA = 1
    const val TIMEOUT_MS = 600L

    internal data class Request(val reply: ResultReceiver, val command: String? = null,
        val watch: String = "", val sentNanos: Long = -1)

    /** Parse only after the host's signature-permission and profile-owner checks. */
    @Suppress("DEPRECATION")
    fun readRequest(intent: Intent): Request? = try {
        val extras = intent.extras
        val reply = extras?.get("reply") as? ResultReceiver
        when {
            extras == null || reply == null -> null
            !extras.containsKey("command") -> Request(reply)
            else -> {
                val command = extras.get("command") as? String
                val watch = extras.get("watch") as? String
                val sent = extras.get("sent_nanos") as? Long
                if (command !in setOf("subscribe", "unsubscribe") || watch == null || sent == null) null
                else Request(reply, command, watch, sent)
            }
        }
    } catch (_: RuntimeException) {
        // BadParcelableException and malformed Bundle values must not crash the Bluetooth host.
        null
    }

    fun frameworkReceiver(receiver: ResultReceiver): ResultReceiver {
        val parcel = Parcel.obtain()
        return try {
            // Parcel.writeParcelable records the runtime class name. Old module classloaders
            // cannot load a new anonymous receiver, but every host knows the framework class.
            receiver.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            ResultReceiver.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
    }

    fun permitted(context: Context): Boolean = android.os.Build.VERSION.SDK_INT < 31 ||
        context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun decode(resultCode: Int, data: Bundle?): RuntimeHostEvidence? {
        if (resultCode != SCHEMA || data == null || !data.containsKey("vendor_ready") ||
            !data.containsKey("route_ready")) return null
        return RuntimeHostEvidence(SystemClock.elapsedRealtime(), data.getBoolean("vendor_ready"),
            data.getBoolean("route_ready"), data.getString("local_address").orEmpty()
                .takeIf(RuntimeCapabilities::validLocalAddress).orEmpty(),
            data.takeIf { it.containsKey("ear_playback_ready") }?.getBoolean("ear_playback_ready"))
    }

    /** Exactly one receiver per running environment/session; no timer or scan. */
    class Watch(private val context: Context,
        private val changed: (Watch, Long, RuntimeHostEvidence) -> Unit) {
        private val token = java.util.UUID.randomUUID().toString()
        private val closed = java.util.concurrent.atomic.AtomicBoolean(false)
        private val receiver = object : ResultReceiver(null) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                if (closed.get() || resultData?.getString("watch") != token) return
                val value = decode(resultCode, resultData) ?: return
                changed(this@Watch, resultData.getLong("sequence", 0), value)
            }
        }

        fun request() {
            if (!closed.get() && permitted(context)) send("subscribe")
        }

        fun close() {
            if (closed.compareAndSet(false, true)) send("unsubscribe")
        }

        private fun send(command: String) {
            val sent = SystemClock.elapsedRealtimeNanos()
            for (pkg in listOf("com.android.bluetooth", "com.google.android.bluetooth")) {
                runCatching { context.sendBroadcast(Intent(ACTION).setPackage(pkg)
                    .putExtra("command", command).putExtra("watch", token)
                    .putExtra("sent_nanos", sent).putExtra("reply", frameworkReceiver(receiver))) }
            }
        }
    }

    fun query(context: Context): RuntimeHostEvidence {
        if (!permitted(context)) return RuntimeHostEvidence()
        // ResultReceiver without a Handler delivers on Binder, so this wait never needs main.
        check(android.os.Looper.myLooper() != android.os.Looper.getMainLooper())
        val latch = CountDownLatch(1)
        val result = AtomicReference<RuntimeHostEvidence?>(null)
        val receiver = object : ResultReceiver(null) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                val evidence = decode(resultCode, resultData) ?: return
                // Only a profile-owning host may answer. Late replies cannot mutate session state.
                if (result.compareAndSet(null, evidence)) latch.countDown()
            }
        }
        for (pkg in listOf("com.android.bluetooth", "com.google.android.bluetooth")) {
            runCatching { context.sendBroadcast(Intent(ACTION).setPackage(pkg)
                .putExtra("reply", frameworkReceiver(receiver))) }
        }
        try { latch.await(TIMEOUT_MS, TimeUnit.MILLISECONDS) }
        catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        return result.get() ?: RuntimeHostEvidence()
    }
}
