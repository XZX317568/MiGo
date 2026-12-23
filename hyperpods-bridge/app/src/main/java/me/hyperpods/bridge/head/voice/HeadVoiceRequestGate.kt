package me.hyperpods.bridge.head.voice

/** Binder ingress ownership, including requests still waiting for the host main thread. */
internal class HeadVoiceRequestGate {
    class Ticket internal constructor(val connection: String, val id: String, val generation: Long, val nativeId: String)
    private var connection = ""
    private var highestGeneration = 0L
    private var sequence = 0L
    private var current: Ticket? = null

    @Synchronized fun connect(token: String) {
        connection = token
        highestGeneration = 0L
        current = null
    }

    @Synchronized fun offer(token: String, id: String, generation: Long): Ticket? {
        if (token.isEmpty() || token != connection || id.isBlank() || id.length > 128 || generation <= highestGeneration) return null
        highestGeneration = generation
        return Ticket(token, id, generation, "head-native-${++sequence}").also { current = it }
    }

    @Synchronized fun matches(ticket: Ticket): Boolean = current === ticket && connection == ticket.connection

    @Synchronized fun cancel(token: String, id: String, generation: Long): Ticket? {
        if (token.isEmpty() || token != connection || id.isBlank() || id.length > 128 || generation <= 0) return null
        // A cancellation can reach us before its queued start. Never revive that generation.
        highestGeneration = maxOf(highestGeneration, generation)
        // A higher revoke covers older active speech as well as delayed ingress. The id is
        // validated above, but generations are connection-wide, not scoped to one session id.
        val old = current?.takeIf { it.generation <= generation } ?: return null
        current = null
        return old
    }

    @Synchronized fun revoke(): Ticket? = current.also { current = null }

    @Synchronized fun disconnect(token: String): Ticket? {
        if (token != connection) return null
        connection = ""
        return revoke()
    }
}
