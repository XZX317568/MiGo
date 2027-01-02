package me.hyperpods.bridge.service

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.protocol.DeviceSupportChannel

/** Independent of the foreground text/action dedupe and of screen-on battery polling. */
internal class PeerIslandPublisher(
    private val context: Context,
    private val supportToken: (String) -> DeviceSupportChannel.Token? = DeviceSupportChannel::token,
    private val screenInteractive: () -> Boolean = { true },
    private val refresh: () -> Unit
) {
    private data class Publication(val snapshot: ControlUiSnapshot, val token: DeviceSupportChannel.Token)
    private val main = Handler(Looper.getMainLooper())
    private var stopped = false
    private var latest: Publication? = null
    private var lastPayload = ""
    private var lastSent = 0L
    private var lastSession = -1L
    private var lastCapturedAt = Long.MIN_VALUE
    private var publishedKey = ""
    private var publishedAddress = ""
    private var publishedToken: DeviceSupportChannel.Token? = null
    /**
     * The withdrawal currently being (re)sent, with the exact target captured at publish time and
     * the attempts already spent on it. Cleared the moment a newer publication wins.
     */
    private data class Withdrawal(
        val key: String,
        val address: String,
        val token: DeviceSupportChannel.Token?,
        var attempts: Int = 0
    )
    private var withdrawal: Withdrawal? = null
    private val clearTick = Runnable { sendClear() }
    private val preferences = LidPopupPreferences.preferences(context)
    private val preferenceListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == PeerIslandPreferences.FEATURE_ID) onMain {
            if (!stopped) {
                if (!PeerIslandPreferences.enabled(context)) withdraw() else refresh()
            }
        }
    }
    private var audioModeObserver: Any? = null

    init {
        preferences.registerOnSharedPreferenceChangeListener(preferenceListener)
    }

    private val tick = object : Runnable {
        override fun run() {
            if (stopped || latest == null || !screenInteractive()) return
            if (!PeerIslandPreferences.enabled(context)) { withdraw(); return }
            val sentBefore = lastSent
            refresh()
            if (lastSent == sentBefore) latest?.let { publish(it) }
            if (latest != null && !stopped && screenInteractive()) main.postDelayed(this, RENEWAL_MS)
        }
    }

    fun onScreenStateChanged(interactive: Boolean) = onMain {
        if (stopped) return@onMain
        main.removeCallbacks(tick)
        if (interactive && latest != null) {
            if (!PeerIslandPreferences.enabled(context)) { withdraw(); return@onMain }
            val sentBefore = lastSent
            refresh()
            if (lastSent == sentBefore) latest?.let { publish(it) }
            if (latest != null && !stopped && screenInteractive()) main.postDelayed(tick, RENEWAL_MS)
        }
    }

    private fun startAudioModeWatch() {
        if (audioModeObserver != null || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        runCatching {
            val audio = context.getSystemService(AudioManager::class.java) ?: return
            val listener = AudioManager.OnModeChangedListener {
                onMain { if (!stopped && latest != null) refresh() }
            }
            audio.addOnModeChangedListener(context.mainExecutor, listener)
            audioModeObserver = listener
        }
    }

    private fun stopAudioModeWatch() {
        val observer = audioModeObserver ?: return
        audioModeObserver = null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        runCatching {
            val audio = context.getSystemService(AudioManager::class.java) ?: return
            audio.removeOnModeChangedListener(observer as AudioManager.OnModeChangedListener)
        }
    }

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == main.looper) action() else main.post { action() }
    }

    fun update(snapshot: ControlUiSnapshot) { onMain {
        if (stopped || snapshot.sessionId < lastSession) return@onMain
        // Within one session only a monotonic observation may act: a replayed older snapshot must
        // not resurrect an island that a newer observation already withdrew.
        if (snapshot.sessionId == lastSession && snapshot.capturedAtElapsedMs < lastCapturedAt) return@onMain
        lastSession = snapshot.sessionId
        lastCapturedAt = snapshot.capturedAtElapsedMs
        val token = supportToken(snapshot.deviceAddress)?.takeIf { it.session == snapshot.sessionId }
        if (!PeerIslandPreferences.enabled(context) || !EnhancementAccess.active(context) ||
            !snapshot.connected || snapshot.deviceAddress.isBlank() ||
            !me.hyperpods.bridge.protocol.AirPodsModels.isKnown(snapshot.textValues["model_number"].orEmpty()) ||
            snapshot.booleanValues["peer_visible"] != true || token == null) {
            if (latest != null) withdraw()
        } else {
            val wasEmpty = latest == null
            val publication = Publication(snapshot, token)
            latest = publication
            publish(publication)
            if (wasEmpty && latest != null) {
                startAudioModeWatch()
                if (screenInteractive()) main.postDelayed(tick, RENEWAL_MS)
            }
        }
    } }

    private fun publish(publication: Publication) {
        val snapshot = publication.snapshot
        if (!PeerIslandPreferences.enabled(context) || !EnhancementAccess.active(context) ||
            supportToken(snapshot.deviceAddress) != publication.token) {
            withdraw()
            return
        }
        val text = snapshot.textValues
        val key = "${snapshot.deviceAddress}/${snapshot.sessionId}/${text["peer_generation"]}"
        val unavailable = snapshot.booleanValues["peer_local_audio_unavailable"] == true
        val actionable = snapshot.booleanValues["peer_can_return"] == true && !unavailable
        val payload = "$key|${text["device_name"]}|${text["model_number"]}|${text["peer_name"]}|${text["peer_occupancy"]}|${text["peer_phase"]}|$actionable|${snapshot.booleanValues["peer_local_call"]}|$unavailable"
        val now = SystemClock.elapsedRealtime()
        if (payload == lastPayload && now - lastSent < RENEWAL_MS) return
        if (me.hyperpods.bridge.SystemHostIdentity.uid(context, NOTIFICATION_HOST) < 0) {
            withdraw()
            return
        }
        val intent = Intent(ACTION).setPackage(NOTIFICATION_HOST)
            .putExtra("key", key).putExtra("sent", now)
            .putExtra("address", snapshot.deviceAddress).putExtra("session", snapshot.sessionId)
            .putExtra("title", text["device_name"].orEmpty().ifEmpty { "AirPods" })
            .putExtra("model", text["model_number"])
            .putExtra("name", text["peer_name"])
            .putExtra("occupancy", text["peer_occupancy"])
            .putExtra("phase", text["peer_phase"])
            .putExtra("local_call", snapshot.booleanValues["peer_local_call"] == true)
            .putExtra("local_audio_unavailable", unavailable)
        if (actionable) {
            val command = Intent(context, InternalControlService::class.java)
                .setAction(RETURN_ACTION)
                .setData(Uri.parse("hyperpods://peer-return/${NotificationCommandScope.publisher}/$key"))
                .putExtra(NotificationCommandScope.EXTRA_PUBLISHER, NotificationCommandScope.publisher)
                .putExtra("address", snapshot.deviceAddress).putExtra("session", snapshot.sessionId)
                .putExtra("generation", text["peer_generation"]?.toLongOrNull() ?: -1)
                .putExtra(InternalControlService.EXTRA_REQUIRE_FOREGROUND, true)
            intent.putExtra("return", PendingIntent.getForegroundService(context, 0, command,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        }
        publication.token.attachTo(intent)
        runCatching { context.sendBroadcast(intent) }.onSuccess {
            // A newer publication owns the island now; a leftover withdrawal retry for the
            // previous key must not fire and ask the host to drop what we just showed.
            abandonClear()
            lastSent = now
            lastPayload = payload
            publishedKey = key
            publishedAddress = snapshot.deviceAddress
            publishedToken = publication.token
        }
    }

    /**
     * Drop the current publication and withdraw the island it put on the host.
     *
     * The withdrawal carries the exact key/address/token captured when that island was published,
     * so a later target switch cannot make us clear a different island. Once a withdrawal is
     * pending, another request to withdraw the same (already dropped) island reuses it untouched:
     * no extra broadcast and no fresh attempt budget.
     *
     * [final] is the shutdown path: at most one more attempt, never re-scheduled.
     */
    private fun withdraw(final: Boolean = false) {
        latest = null
        lastPayload = ""
        main.removeCallbacks(tick)
        stopAudioModeWatch()
        if (publishedKey.isEmpty()) {
            // Nothing new to withdraw; an outstanding retry keeps its own remaining budget.
            if (final) sendClear(true)
            return
        }
        // publish() abandons any pending withdrawal the moment a newer island is shown, so a
        // non-empty published key never has one in flight; a repeat withdraw of the same island
        // therefore falls into the isEmpty() branch above and cannot extend the retry budget.
        abandonClear()
        withdrawal = Withdrawal(publishedKey, publishedAddress, publishedToken)
        publishedKey = ""
        publishedAddress = ""
        publishedToken = null
        sendClear(final)
    }

    /**
     * Send (or re-send) the one outstanding withdrawal using its saved key/address/token, at most
     * [MAX_CLEAR_ATTEMPTS] broadcasts and one second apart. A thrown send counts as an attempt.
     * A newer successful publication, a newer withdrawal, or [stop] drops the retry — so a stuck
     * transport never loops and never races a fresher island; [final] sends the last attempt
     * without scheduling another one.
     */
    private fun sendClear(final: Boolean = false) {
        main.removeCallbacks(clearTick)
        val pending = withdrawal ?: return
        if ((stopped && !final) || pending.attempts >= MAX_CLEAR_ATTEMPTS ||
            me.hyperpods.bridge.SystemHostIdentity.uid(context, NOTIFICATION_HOST) < 0) {
            abandonClear()
            return
        }
        val clear = Intent(ACTION).setPackage(NOTIFICATION_HOST)
            .putExtra("address", pending.address).putExtra("key", pending.key)
            .putExtra("clear", true).putExtra("sent", SystemClock.elapsedRealtime())
        pending.token?.attachTo(clear)
        pending.attempts++
        val failure = runCatching { context.sendBroadcast(clear) }.exceptionOrNull()
        if (failure == null) { abandonClear(); return }
        if (final || pending.attempts >= MAX_CLEAR_ATTEMPTS) {
            // Report the truth instead of looping: the host's own 120s timeout is the backstop.
            Log.w("HyperPods/PeerIsland", "withdraw session=${pending.token?.session} gave up after ${pending.attempts} attempts; error=${failure.javaClass.simpleName}")
            abandonClear()
            return
        }
        main.postDelayed(clearTick, CLEAR_RETRY_DELAY_MS)
    }

    private fun abandonClear() {
        main.removeCallbacks(clearTick)
        withdrawal = null
    }

    fun clear() { onMain { withdraw() } }
    /** Shutdown: cancel every callback, then do exactly one bounded final withdrawal. */
    fun stop() { onMain {
        stopped = true
        main.removeCallbacks(tick)
        main.removeCallbacks(clearTick)
        latest = null
        stopAudioModeWatch()
        preferences.unregisterOnSharedPreferenceChangeListener(preferenceListener)
        withdraw(final = true)
    } }

    companion object {
        // MiuiBluetoothNotification lives in BluetoothExtension despite its Java package name.
        const val NOTIFICATION_HOST = "com.xiaomi.bluetooth"
        const val ACTION = "me.hyperpods.bridge.action.PEER_ISLAND"
        const val RETURN_ACTION = "me.hyperpods.bridge.action.RETURN_AUDIO"
        /** Match the host renewal cadence instead of waking the service every second. */
        internal const val RENEWAL_MS = 30_000L
        /** A stuck transport must not leave an unbounded retry loop on the main thread. */
        internal const val MAX_CLEAR_ATTEMPTS = 3
        internal const val CLEAR_RETRY_DELAY_MS = 1_000L
    }
}
