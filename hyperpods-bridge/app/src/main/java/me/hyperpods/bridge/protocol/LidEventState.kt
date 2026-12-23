package me.hyperpods.bridge.protocol

/** One opening belongs to one host and one paired target, across all asynchronous work. */
internal class LidEventState {
    data class Event(val owner: Any, val address: String, val generation: Long,
                     val source: String, val verified: Boolean,
                     val requestId: String = java.util.UUID.randomUUID().toString())
    private var generation = 0L
    private var current: Event? = null
    private var pending: Pair<Event, Long>? = null

    @Synchronized fun open(owner: Any, address: String, source: String, verified: Boolean): Event {
        cancel()
        return Event(owner, address, generation, source, verified).also { current = it }
    }
    @Synchronized fun valid(event: Event, owner: Any, address: String?): Boolean {
        if (current != event || event.owner !== owner) return false
        if (!event.address.equals(address, true)) { cancel(); return false }
        return true
    }

    @Synchronized fun close(owner: Any, source: String, verified: Boolean): Boolean {
        val event = current ?: return false
        if (event.owner !== owner || !(verified || (!event.verified && event.source == source))) return false
        cancel()
        return true
    }
    @Synchronized fun cancel() { generation++; current = null; pending = null }
    @Synchronized fun hasOpeningFor(address: String): Boolean =
        current?.address?.equals(address, ignoreCase = true) == true
    @Synchronized fun destroy(owner: Any): Boolean {
        if (current?.owner !== owner) return false
        cancel(); return true
    }
    @Synchronized fun defer(event: Event, deadline: Long) {
        if (current == event) pending = event to deadline
    }
    @Synchronized fun resume(owner: Any, address: String?, now: Long): Event? {
        val (event, deadline) = pending ?: return null
        if (event.owner !== owner) return null
        pending = null
        return event.takeIf { now <= deadline && valid(it, owner, address) }
    }
}
