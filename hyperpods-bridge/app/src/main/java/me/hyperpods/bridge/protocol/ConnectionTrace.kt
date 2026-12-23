package me.hyperpods.bridge.protocol

/** Bounded, process-local diagnostic events. No timers, payloads, names or device addresses. */
internal class ConnectionTrace {
    private val events = ArrayDeque<String>()

    fun recordEvent(uptimeMs: Long, loop: Long, session: Long, event: String) {
        // Wall time is diagnostic-only; connection decisions use monotonic uptime.
        record(System.currentTimeMillis(), uptimeMs, loop, session, event)
    }

    @Synchronized fun record(wallMs: Long, uptimeMs: Long, loop: Long, session: Long, event: String) {
        if (events.size == 48) events.removeFirst()
        events.addLast("wall=$wallMs uptime=$uptimeMs loop=$loop session=$session $event")
    }

    @Synchronized fun snapshot(): List<String> = events.toList()
}
