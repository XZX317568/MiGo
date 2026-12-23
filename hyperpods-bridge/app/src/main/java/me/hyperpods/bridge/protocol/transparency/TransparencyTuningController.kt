package me.hyperpods.bridge.protocol.transparency

import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

enum class TransparencyPhase { OFF, UNAVAILABLE, READING, READY, WRITING, VERIFYING, CONFIRMED, NOT_APPLIED, ACCEPTED_UNCONFIRMED, ERROR }

data class TransparencyTuningState(
    val phase: TransparencyPhase = TransparencyPhase.OFF,
    val settings: TransparencySettings? = null,
    val failure: TransparencyFailure? = null
) {
    val busy: Boolean get() = phase in setOf(TransparencyPhase.READING, TransparencyPhase.WRITING, TransparencyPhase.VERIFYING)
    val canEdit: Boolean get() = settings != null && phase in setOf(TransparencyPhase.READY, TransparencyPhase.CONFIRMED, TransparencyPhase.NOT_APPLIED)
}

/** One explicitly enabled page, with at most one accepted operation and one independent ATT socket. */
class TransparencyTuningController(
    private val authority: TransparencyAuthority,
    private val channels: (TransparencySessionKey) -> AttPacketChannel,
    private val dispatch: ((() -> Unit) -> Unit) = { it() }
) : Closeable {
    private val lock = Any()
    private val worker = Executors.newSingleThreadExecutor { task -> Thread(task, "HyperPods-transparency").apply { isDaemon = true } }
    private var epoch = 0L
    private var closed = false
    private var client: SerialAttClient? = null
    private var observer: ((TransparencyTuningState) -> Unit)? = null
    @Volatile var state = TransparencyTuningState()
        private set

    fun observe(listener: ((TransparencyTuningState) -> Unit)?) {
        synchronized(lock) { observer = listener }
        listener?.let { callback -> dispatch { if (synchronized(lock) { observer === callback }) callback(state) } }
    }

    /** Explicit read/retry; no stored preference opens the channel, and no headphone value is written. */
    fun read(): Boolean {
        val token: Long
        synchronized(lock) {
            if (closed || state.busy) return false
            token = ++epoch
            client?.close()
            client = null
            state = TransparencyTuningState(TransparencyPhase.READING)
        }
        notifyState(token)
        enqueue {
            try {
                val key = authority.current() ?: throw TransparencyException(TransparencyFailure.UNAVAILABLE)
                val next = SerialAttClient(channels(key), authority, key)
                val installed = synchronized(lock) {
                    if (closed || token != epoch) false else { client = next; true }
                }
                if (!installed) { next.close(); return@enqueue }
                next.connect()
                val read = next.readTransparency()
                update(token, TransparencyTuningState(TransparencyPhase.READY, read))
            } catch (error: Exception) {
                fail(token, error, false)
            }
        }
        return true
    }

    fun edit(edit: TransparencyEdit): Boolean {
        val token: Long
        val current: SerialAttClient
        synchronized(lock) {
            if (closed || !state.canEdit) return false
            current = client ?: return false
            token = epoch
            state = TransparencyTuningState(TransparencyPhase.WRITING, state.settings)
        }
        notifyState(token)
        enqueue {
            var accepted = false
            try {
                // Read immediately before patching, even if this page already showed a full value.
                val fresh = current.readTransparency()
                val requested = try { fresh.edited(edit) } catch (_: IllegalArgumentException) {
                    update(token, TransparencyTuningState(TransparencyPhase.NOT_APPLIED, fresh, TransparencyFailure.INVALID_VALUE))
                    return@enqueue
                }
                current.writeTransparency(requested)
                accepted = true
                update(token, TransparencyTuningState(TransparencyPhase.VERIFYING, fresh))
                val actual = current.readTransparency()
                update(token, TransparencyTuningState(
                    if (actual.confirms(edit, requested)) TransparencyPhase.CONFIRMED else TransparencyPhase.NOT_APPLIED,
                    actual))
            } catch (error: Exception) {
                fail(token, error, accepted)
            }
        }
        return true
    }

    /** Called synchronously on physical session replacement, target change or environment revocation. */
    fun invalidate() = disable(TransparencyFailure.SESSION_CHANGED)

    /** Stops the local experiment, not the headphone's shared settings. */
    fun disable(reason: TransparencyFailure? = null) {
        val token: Long
        synchronized(lock) {
            token = ++epoch
            client?.close()
            client = null
            state = TransparencyTuningState(if (reason == null) TransparencyPhase.OFF else TransparencyPhase.ERROR, failure = reason)
        }
        notifyState(token)
    }

    private fun fail(token: Long, error: Exception, accepted: Boolean) {
        val reason = (error as? TransparencyException)?.reason ?: TransparencyFailure.DISCONNECTED
        synchronized(lock) { if (token == epoch) { client?.close(); client = null } }
        update(token, TransparencyTuningState(
            if (accepted) TransparencyPhase.ACCEPTED_UNCONFIRMED else if (reason == TransparencyFailure.UNAVAILABLE) TransparencyPhase.UNAVAILABLE else TransparencyPhase.ERROR,
            failure = reason))
    }

    private fun enqueue(action: () -> Unit) {
        try { worker.execute(action) } catch (error: RejectedExecutionException) {
            // onStop may close the page between accepting the UI action and queueing it.
            if (!synchronized(lock) { closed }) throw error
        }
    }

    private fun update(token: Long, next: TransparencyTuningState) {
        synchronized(lock) {
            if (closed || token != epoch) return
            state = next
        }
        notifyState(token)
    }

    private fun notifyState(token: Long) = dispatch {
        val observation = synchronized(lock) { if (token != epoch) null else observer?.let { it to state } }
        observation?.let { (callback, value) -> callback(value) }
    }

    override fun close() {
        synchronized(lock) { if (closed) return; closed = true }
        disable()
        observe(null)
        worker.shutdownNow()
    }
}

/** ProtocolSession owns this host. A second page retires the first page's channel. */
class TransparencyTuningHost(
    private val authority: TransparencyAuthority,
    private val channels: (TransparencySessionKey) -> AttPacketChannel,
    private val dispatch: ((() -> Unit) -> Unit) = { it() }
) : Closeable {
    private var active: TransparencyTuningController? = null
    @Synchronized fun open(): TransparencyTuningController {
        active?.close()
        return TransparencyTuningController(authority, channels, dispatch).also { active = it }
    }
    @Synchronized fun invalidate() { active?.invalidate() }
    @Synchronized override fun close() { active?.close(); active = null }
}

/** In-app endpoint, no exported Binder methods or protocol owner duplication. Install from the active owner. */
object TransparencyTuningEndpoint {
    private var owner: Any? = null
    private var opener: (() -> TransparencyTuningController)? = null
    @Synchronized fun attach(owner: Any, open: () -> TransparencyTuningController) {
        this.owner = owner
        opener = open
    }
    @Synchronized fun detach(owner: Any) {
        if (this.owner === owner) { this.owner = null; opener = null }
    }
    @Synchronized fun open(): TransparencyTuningController? = opener?.invoke()
}
