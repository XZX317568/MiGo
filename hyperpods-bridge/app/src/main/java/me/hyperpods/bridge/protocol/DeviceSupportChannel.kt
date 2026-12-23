package me.hyperpods.bridge.protocol

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import me.hyperpods.bridge.ModuleContract

/** The module is the sole publisher. Hosts authenticate its signature at receiver registration. */
object DeviceSupportChannel {
    const val ACTION = "me.hyperpods.bridge.action.DEVICE_SUPPORT"
    const val PERMISSION = ModuleContract.A2DP_CONTROL_PERMISSION
    const val PREFS = "hyperpods_verified_devices_v1"
    /** Existing physical connect (12s) plus identity (20s) bounds, never renewed by replay. */
    const val CONNECTION_RESERVATION_MS = 32_000L
    private val bluetoothTargets = setOf("com.android.bluetooth", "com.google.android.bluetooth", "com.xiaomi.bluetooth")
    private val targets = bluetoothTargets + setOf("com.android.settings", "com.miui.securitycenter", "com.milink.service")
    private val publisher = SystemClock.elapsedRealtimeNanos()
    private var sequence = 0L
    private var feedSequence = 0L
    /** 小组件「读数租约」的附加字段：只读展示用，不授予任何写入/路由权限。 */
    const val EXTRA_FEED_MODEL = "feed_model"
    const val EXTRA_FEED_READING_AT = "feed_reading_at"
    const val EXTRA_FEED_PUBLISHER = "feed_publisher"
    const val EXTRA_FEED_SEQUENCE = "feed_sequence"
    const val EXTRA_FEED_SENT = "feed_sent"
    private data class State(val model: String, val session: Long, val active: Boolean, val at: Long)
    private val states = mutableMapOf<String, State>()
    private val invalidatedSessions = mutableMapOf<String, Long>()
    internal data class ConnectionReservationToken(val address: String, val publisher: Long, val attempt: Long)
    private data class ConnectionReservation(
        val token: ConnectionReservationToken, val model: String, val at: Long
    )
    private var connectionAttempt = 0L
    private var connectionReservation: ConnectionReservation? = null
    data class Token(val address: String, val publisher: Long, val session: Long) {
        fun attachTo(intent: Intent): Intent = intent
            .putExtra("support_publisher", publisher).putExtra("support_session", session)
    }

    /**
     * 给小组件电量广播盖一枚「读数租约」章：型号 + 读数时刻 + publisher/sequence。
     *
     * 30 秒控制租约随会话结束而撤销；桌面展示只依赖这枚章 + 10 分钟 TTL，
     * 因此探针让出通道后读数仍在。接收侧用它拒绝过期读数与漏收重放。
     */
    @Synchronized fun stampFeed(intent: Intent, address: String, model: String, readingAtMs: Long): Boolean {
        if (address(address) == null || !AirPodsModels.isKnown(model) || readingAtMs <= 0L) return false
        intent.putExtra(EXTRA_FEED_MODEL, model)
            .putExtra(EXTRA_FEED_READING_AT, readingAtMs)
            .putExtra(EXTRA_FEED_PUBLISHER, publisher)
            .putExtra(EXTRA_FEED_SEQUENCE, ++feedSequence)
            .putExtra(EXTRA_FEED_SENT, SystemClock.elapsedRealtime())
        return true
    }
    /** A pairing read may block across a new session; this observation never expires by time. */
    internal data class SessionObservation(
        val address: String, val session: Long?, val retiredSession: Long?, val connectionAttempt: Long?
    )
    @Synchronized internal fun observeSession(address: String): SessionObservation? {
        val key = address(address) ?: return null
        return SessionObservation(key, states[key]?.session, invalidatedSessions[key],
            connectionReservation?.takeIf { it.token.address == key }?.token?.attempt)
    }
    @Synchronized internal fun invalidate(context: Context, observation: SessionObservation): Boolean {
        if (observeSession(observation.address) != observation) return false
        invalidate(context, observation.address)
        return true
    }
    /** Capture when creating work; reuse that token when clearing or delivering it later. */
    @Synchronized fun token(address: String?): Token? {
        val key = address?.let(::address) ?: return null
        val state = states[key] ?: return null
        if (!state.active || SystemClock.elapsedRealtime() - state.at !in 0 until 30_000L) return null
        return Token(key, publisher, state.session)
    }
    @Synchronized fun remainingLeaseMs(token: Token): Long {
        if (this.token(token.address) != token) return 0L
        val state = states[token.address] ?: return 0L
        return (30_000L - (SystemClock.elapsedRealtime() - state.at)).coerceIn(0L, 30_000L)
    }
    /** No receiver or service-lifetime resource is retained. */
    fun installPublisher(context: Context) = replay(context)
    private fun address(value: String): String? =
        me.hyperpods.bridge.protocol.utils.FastBleCrypto.normalizeExactMac(value, rejectZero = true)

    /** Only an actual attempt with fresh pairing evidence may protect a previously verified target. */
    @Synchronized internal fun reserveConnection(
        context: Context, address: String, bonded: Boolean
    ): ConnectionReservationToken? {
        val key = address(address) ?: return null
        if (!bonded) return null
        val model = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(key, null)
            ?.takeIf(AirPodsModels::isKnown) ?: return null
        val token = ConnectionReservationToken(key, publisher, ++connectionAttempt)
        val reservation = ConnectionReservation(token, model, SystemClock.elapsedRealtime())
        connectionReservation = reservation
        sendConnection(context, reservation, active = true)
        return token
    }

    /** Read-only check: neither renew the reservation nor publish a support lease. */
    @Synchronized internal fun allowsOpeningReport(
        token: ConnectionReservationToken, receivedAt: Long, currentModel: String
    ): Boolean {
        val reservation = connectionReservation ?: return false
        val now = SystemClock.elapsedRealtime()
        return reservation.token == token && receivedAt in reservation.at..now &&
            now - reservation.at < CONNECTION_RESERVATION_MS &&
            (currentModel.isEmpty() || currentModel == reservation.model) &&
            states.values.none { it.active && receivedAt - it.at < 30_000L }
    }

    /** A late failure from an older attempt cannot withdraw its replacement. */
    @Synchronized internal fun releaseConnection(context: Context, token: ConnectionReservationToken): Boolean {
        val reservation = connectionReservation?.takeIf { it.token == token } ?: return false
        connectionReservation = null
        sendConnection(context, reservation, active = false)
        return true
    }

    @Synchronized fun publish(context: Context, address: String, model: String, sessionId: Long, active: Boolean) {
        val key = address(address) ?: return
        if (!AirPodsModels.isKnown(model) || sessionId < 0) return
        if (sessionId <= (invalidatedSessions[key] ?: -1)) return
        val previous = states[key]
        if (previous != null && sessionId < previous.session) return
        if (active) states.entries.filter { it.key != key && it.value.active }.forEach {
            it.setValue(it.value.copy(active = false)); send(context, it.key, it.value, false)
        }
        val state = State(model, sessionId, active, SystemClock.elapsedRealtime())
        states[key] = state
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // Lease renewals keep the same verified model; avoid rewriting XML to flash every 16s.
        if (prefs.getString(key, null) != model) {
            prefs.edit().putString(key, model).apply()
        }
        send(context, key, state, false)
        if (active && connectionReservation?.token?.address == key) connectionReservation = null
    }

    @Synchronized fun invalidate(context: Context, address: String) {
        val key = address(address) ?: return
        val old = states.remove(key)
        invalidatedSessions[key] = maxOf(old?.session ?: 0, invalidatedSessions[key] ?: 0)
        if (connectionReservation?.token?.address == key) connectionReservation = null
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.contains(key)) {
            prefs.edit().remove(key).apply()
        }
        send(context, key, old ?: State("", invalidatedSessions.getValue(key), false, 0), true)
    }

    /** Called from the service's existing authenticated state-request endpoint. */
    @Synchronized fun replay(context: Context) {
        val now = SystemClock.elapsedRealtime()
        val stored = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all
        for ((key, value) in stored) {
            val model = value as? String ?: continue
            if (address(key) == null || !AirPodsModels.isKnown(model)) continue
            val current = states[key]
            val state = current?.copy(active = current.active && now - current.at in 0 until 30_000L)
                ?: State(model, 0, false, now)
            send(context, key, state, false)
        }
        connectionReservation?.let {
            if (now - it.at in 0 until CONNECTION_RESERVATION_MS) sendConnection(context, it, active = true)
            else connectionReservation = null
        }
    }

    private fun send(context: Context, address: String, state: State, invalidated: Boolean) {
        val serial = ++sequence
        val app = context.applicationContext
        for (pkg in targets) {
            if (me.hyperpods.bridge.SystemHostIdentity.uid(app, pkg) < 0) continue
            app.sendBroadcast(Intent(ACTION).setPackage(pkg)
            .putExtra("address", address).putExtra("model", state.model).putExtra("session", state.session)
            .putExtra("active", state.active && !invalidated).putExtra("invalidate", invalidated)
            .putExtra("publisher", publisher).putExtra("sequence", serial)
            .putExtra("lease_at", state.at)
            .putExtra("sent", SystemClock.elapsedRealtime()))
        }
    }

    private fun sendConnection(context: Context, reservation: ConnectionReservation, active: Boolean) {
        val serial = ++sequence
        val app = context.applicationContext
        for (pkg in bluetoothTargets) {
            runCatching {
                if (me.hyperpods.bridge.SystemHostIdentity.uid(app, pkg) < 0) return@runCatching
                app.sendBroadcast(Intent(ACTION).setPackage(pkg)
                    .putExtra("connection_reservation", true)
                    .putExtra("address", reservation.token.address).putExtra("model", reservation.model)
                    .putExtra("attempt", reservation.token.attempt).putExtra("active", active)
                    .putExtra("publisher", publisher).putExtra("sequence", serial)
                    .putExtra("lease_at", reservation.at).putExtra("sent", SystemClock.elapsedRealtime()))
            }.onFailure {
                android.util.Log.w("DeviceSupportChannel", "connection reservation publication failed for $pkg", it)
            }
        }
    }
}
