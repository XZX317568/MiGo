package me.hyperpods.bridge.xposed

import android.os.Handler
import android.os.Looper
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.backend.ControlUiSnapshot
import java.util.IdentityHashMap
import java.util.concurrent.Executors

/** Process-local fan-out. One physical Binder has at most one read and one dirty bit.
 * State and tokens are guarded by this reader; only immutable captures cross onto the UI thread.
 * A subscription represents one binding/page lifetime, never a device command authority.
 */
internal class NativeUiSnapshotReader(
    private val delay: (Runnable, Long) -> Unit,
    private val background: (Runnable) -> Unit,
    private val deliver: (Runnable) -> Unit,
    private val load: (IAirPodsControl) -> ControlUiSnapshot = NativeUiSnapshotTransaction::read,
    private val legacy: (IAirPodsControl) -> ControlUiSnapshot = NativeLegacyUiSnapshot::read,
    private val error: (Throwable) -> Unit = { NativeFeatureLog.log("UI snapshot: ${it.javaClass.simpleName} ${it.message}") }
) {
    private class Entry(val api: IAirPodsControl) {
        val clients = linkedSetOf<Subscription>()
        var generation = 0L
        var scheduled = false
        var inFlight = false
        var dirty = false
        val order = me.hyperpods.bridge.backend.ControlSnapshotOrder()
    }
    // Binder equality is identity, not a remote method or a device address. Probe results survive
    // page recreation, but weak keys do not retain a dead service forever.
    private val entries = IdentityHashMap<android.os.IBinder, Entry>()
    private val unsupported = java.util.WeakHashMap<android.os.IBinder, Boolean>()

    inner class Subscription internal constructor(
        private val binder: android.os.IBinder,
        private val receive: (ControlUiSnapshot?) -> Unit
    ) {
        @Volatile var snapshot: ControlUiSnapshot? = null
            private set
        private var generation = 0L
        private var closed = false
        private var active = true

        fun request() = synchronized(this@NativeUiSnapshotReader) {
            if (!closed && active) entries[binder]?.let(::request)
        }

        /** Hidden pages retain their binding, but neither consume nor initiate captures. */
        fun setActive(value: Boolean) = synchronized(this@NativeUiSnapshotReader) {
            if (closed || active == value) return@synchronized
            active = value
            generation++
            snapshot = null
            if (value) entries[binder]?.let(::request)
        }

        /** Called synchronously on disconnect/target or local-operation changes, before posting UI work. */
        fun invalidate() = synchronized(this@NativeUiSnapshotReader) {
            if (closed || !active) return@synchronized
            entries[binder]?.let { entry ->
                entry.generation++
                entry.clients.forEach { it.snapshot = null; it.generation++ }
            }
        }

        /** Revoke pre-event/pre-write captures without blanking the displayed optimistic value. */
        fun changed() = synchronized(this@NativeUiSnapshotReader) {
            if (closed || !active) return@synchronized
            entries[binder]?.let { entry ->
                entry.generation++
                entry.clients.forEach { it.generation++ }
            }
        }

        fun close() = synchronized(this@NativeUiSnapshotReader) {
            if (closed) return@synchronized
            closed = true
            generation++
            snapshot = null
            entries[binder]?.let { entry ->
                entry.clients.remove(this)
                if (entry.clients.isEmpty() && !entry.inFlight && !entry.scheduled) entries.remove(binder)
            }
        }

        private fun accept(value: ControlUiSnapshot?, token: Long) {
            synchronized(this@NativeUiSnapshotReader) {
                if (closed || !active || token != generation) return
                snapshot = value
            }
            // Rendering may register a synchronous Binder callback. Never hold the reader's
            // monitor across host/client code, or that callback cannot invalidate its capture.
            if (synchronized(this@NativeUiSnapshotReader) { !closed && active && token == generation }) receive(value)
        }

        internal fun active() = active && !closed
        internal fun token() = generation
        internal fun dispatch(value: ControlUiSnapshot?, token: Long) = accept(value, token)
    }

    @Synchronized
    fun subscribe(api: IAirPodsControl, receive: (ControlUiSnapshot?) -> Unit): Subscription {
        val binder = api.asBinder()
        val entry = entries.getOrPut(binder) { Entry(api) }
        return Subscription(binder, receive).also { entry.clients.add(it); request(entry) }
    }

    private fun request(entry: Entry) {
        if (entry.clients.none { it.active() }) { entry.dirty = false; return }
        if (entry.inFlight) { entry.dirty = true; return }
        if (entry.scheduled) return
        entry.scheduled = true
        delay(Runnable { begin(entry) }, 80L)
    }

    @Synchronized
    private fun begin(entry: Entry) {
        entry.scheduled = false
        if (entry.clients.isEmpty()) { entries.remove(entry.api.asBinder()); return }
        val clients = entry.clients.filter { it.active() }.associateWith { it.token() }
        if (clients.isEmpty()) { entry.dirty = false; return }
        entry.inFlight = true
        val generation = entry.generation
        background(Runnable {
            val result = runCatching {
                val binder = entry.api.asBinder()
                val old = synchronized(this) { unsupported[binder] == true }
                if (old) legacy(entry.api) else try {
                    load(entry.api)
                } catch (_: NativeUiSnapshotTransaction.Unsupported) {
                    synchronized(this) { unsupported[binder] = true }
                    legacy(entry.api)
                }
            }
            deliver(Runnable { complete(entry, generation, clients, result) })
        })
    }

    private fun complete(entry: Entry, generation: Long, clients: Map<Subscription, Long>,
                         result: Result<ControlUiSnapshot>) {
        val valid = synchronized(this) {
            entry.inFlight = false
            val valid = generation == entry.generation &&
                (result.getOrNull()?.let { entry.order.accept(it.version) } ?: true)
            if (entry.clients.isEmpty()) entries.remove(entry.api.asBinder())
            else if (entry.dirty) { entry.dirty = false; request(entry) }
            valid
        }
        if (valid) {
            result.exceptionOrNull()?.let(error)
            clients.forEach { (client, token) ->
                runCatching { client.dispatch(result.getOrNull(), token) }.exceptionOrNull()?.let(error)
            }
        }
    }

    companion object {
        val shared: NativeUiSnapshotReader by lazy {
            val main = Handler(Looper.getMainLooper())
            val worker = Executors.newCachedThreadPool { task -> Thread(task, "HyperPods-ui-read").apply { isDaemon = true } }
            NativeUiSnapshotReader({ task, ms -> main.postDelayed(task, ms); Unit },
                { worker.execute(it) }, { main.post(it); Unit })
        }
    }
}
