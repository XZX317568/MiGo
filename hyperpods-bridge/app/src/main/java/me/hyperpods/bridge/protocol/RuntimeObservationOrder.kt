package me.hyperpods.bridge.protocol

/** Per-watch ordering. The caller serializes access with its session monitor. */
internal class RuntimeObservationOrder {
    private var sequence = 0L
    fun accept(next: Long): Boolean {
        if (next <= sequence) return false
        sequence = next
        return true
    }
}

/** One bounded host subscriber; replacement and cancellation cannot revive an older watch. */
internal class RuntimeSubscriberSlot<T> {
    data class Entry<T>(val token: String, val registeredAt: Long, val receiver: T)
    var current: Entry<T>? = null
        private set
    private var latestRequest = -1L
    private var sequence = 0L

    fun subscribe(token: String, sentAt: Long, receiver: T): Boolean {
        if (token.isBlank() || sentAt <= latestRequest) return false
        latestRequest = sentAt
        if (current?.token != token) sequence = 0
        current = Entry(token, sentAt, receiver)
        return true
    }

    fun unsubscribe(token: String, sentAt: Long) {
        if (sentAt <= latestRequest) return
        latestRequest = sentAt
        if (current?.token == token) current = null
    }

    fun nextSequence(): Long = ++sequence
}
