package me.hyperpods.bridge.head.voice

import java.util.ArrayDeque
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Process-wide budget, including retired lanes whose synchronous Binder calls have not returned. */
internal class HeadVoiceWorkBudget(private val capacity: Int = 3) {
    private val lanes = ArrayList<Lane>()

    @Synchronized fun acquire(): Lane? {
        lanes.removeAll { it.terminated }
        if (lanes.size >= capacity) return null
        return Lane().also { lanes += it }
    }

    internal class Lane {
        private data class Revoke(val through: Long, val action: () -> Unit)
        private val lock = Any()
        private var closed = false
        private var producersDone = false
        private var holds = 0
        private var stopping = false
        private var revokeRunning = false
        private var pendingRevoke: Revoke? = null
        private var ackedThrough = 0L
        private var eventRunning = false
        private val pendingEvents = ArrayDeque<() -> Unit>(2)
        private var eventGeneration = 0L
        private var eventTerminal = false
        private var eventStarted = false
        private val cancellations = serial("HeadVoice-cancel")
        private val events = serial("HeadVoice-events")
        private val requests = object : ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS,
            SynchronousQueue(), { task -> Thread(task, "HeadVoice-remote").apply { isDaemon = true } }) {
            override fun terminated() = synchronized(lock) {
                producersDone = true
                stopIfDrained()
            }
        }.apply { allowCoreThreadTimeOut(true) }
        val terminated: Boolean get() = requests.isTerminated && cancellations.isTerminated && events.isTerminated

        fun request(task: () -> Unit): Boolean = synchronized(lock) {
            if (closed || stopping) false else dispatch(requests, task)
        }

        /** Keep a posted adoption/discard producer alive even if retirement precedes its callback. */
        fun holdProducer(): (() -> Unit)? = synchronized(lock) {
            if (stopping) return@synchronized null
            holds++
            val released = AtomicBoolean()
            return@synchronized {
                if (released.compareAndSet(false, true)) synchronized(lock) {
                    holds--
                    stopIfDrained()
                }
            }
        }

        /** One physical cancel and one highest pending watermark, regardless of burst size. */
        fun cancelThrough(generation: Long, task: () -> Unit): Boolean = synchronized(lock) {
            if (stopping) return@synchronized false
            if (generation <= ackedThrough) return@synchronized true
            if (generation > (pendingRevoke?.through ?: 0L)) pendingRevoke = Revoke(generation, task)
            if (!revokeRunning) {
                revokeRunning = true
                if (!dispatch(cancellations, ::drainRevokes)) { revokeRunning = false; return@synchronized false }
            }
            true
        }

        /** Keep the current session's started -> terminal sequence; replace only older sessions. */
        fun event(generation: Long, terminal: Boolean, task: () -> Unit): Boolean = synchronized(lock) {
            if (closed || stopping) return@synchronized false
            if (generation < eventGeneration) return@synchronized true
            if (generation > eventGeneration) {
                eventGeneration = generation
                eventTerminal = false
                eventStarted = false
                pendingEvents.clear()
            }
            if (eventTerminal && !terminal) return@synchronized true
            // At most two pending reports. A newer terminal may supersede an older terminal,
            // never a started report that must precede it (e.g. finished -> interrupted).
            if (terminal && pendingEvents.size == 2) pendingEvents.removeLast()
            // A session has at most one started and one terminal report. Coalesce duplicate started.
            if (!terminal && eventStarted) return@synchronized true
            if (!terminal) eventStarted = true
            pendingEvents.addLast(task)
            eventTerminal = terminal
            if (!eventRunning) {
                eventRunning = true
                if (!dispatch(events, ::drainEvents)) { eventRunning = false; return@synchronized false }
            }
            true
        }

        fun close() {
            synchronized(lock) { closed = true }
            // No interrupt/shutdownNow claim: producer completion may still enqueue compensation.
            requests.shutdown()
        }

        private fun drainRevokes() {
            while (true) {
                val next = synchronized(lock) {
                    pendingRevoke?.takeIf { it.through > ackedThrough }.also {
                        pendingRevoke = null
                        if (it == null) { revokeRunning = false; stopIfDrained() }
                    }
                } ?: return
                // A failed attempt is not an acknowledgement. Do not retry automatically, but
                // retain admission for the request producer's one late-ingress compensation.
                if (runCatching { next.action() }.isSuccess) {
                    synchronized(lock) { ackedThrough = maxOf(ackedThrough, next.through) }
                }
            }
        }

        private fun drainEvents() {
            while (true) {
                val next = synchronized(lock) {
                    pendingEvents.pollFirst().also {
                        if (it == null) { eventRunning = false; stopIfDrained() }
                    }
                } ?: return
                runCatching { next() }
            }
        }

        // Called only under lock, after both the real producer and any posted handoff finish.
        private fun stopIfDrained() {
            if (!closed || !producersDone || holds != 0 || revokeRunning || eventRunning ||
                pendingRevoke != null || pendingEvents.isNotEmpty()) return
            stopping = true
            cancellations.shutdown()
            events.shutdown()
        }

        private fun serial(name: String) = ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS,
            ArrayBlockingQueue(1), { task -> Thread(task, name).apply { isDaemon = true } })
            .apply { allowCoreThreadTimeOut(true) }

        private fun dispatch(executor: ThreadPoolExecutor, task: () -> Unit): Boolean = try {
            executor.execute { task() }
            true
        } catch (_: RejectedExecutionException) { false }
    }
}
