package me.hyperpods.bridge.protocol

import java.util.concurrent.atomic.AtomicLong

/** One bounded media-return intent; ordinary profile maintenance has no such prerequisite. */
internal data class AudioReturnRouteRequest(
    val id: Long,
    val address: String,
    val session: Long,
    val occupancy: Long,
    val startedAt: Long,
    val deadline: Long,
) {
    companion object {
        const val MAX_LIFETIME_MS = 20_000L
        private val serial = AtomicLong()
        fun create(address: String, session: Long, occupancy: Long, now: Long, deadline: Long) =
            AudioReturnRouteRequest(serial.incrementAndGet(), address.uppercase(), session, occupancy, now, deadline)
    }

    fun live(now: Long) = id > 0 && session >= 0 && occupancy >= 0 &&
        startedAt >= 0 && now >= startedAt && now < deadline &&
        deadline - startedAt in 1..MAX_LIFETIME_MS
}

/** The publisher comes from the existing authenticated device-support channel. */
internal data class AudioReturnRouteCommand(
    val request: AudioReturnRouteRequest,
    val publisher: Long,
    val select: Boolean = true,
    val enabled: Boolean = false,
    val worn: Boolean = false,
    val inCase: Boolean = false,
    val bothOut: Boolean = false,
)

/**
 * A connect may arrive after its cancel. Keep a tombstone until the request's original
 * deadline, and never let a lower generation replace a newer intent in the same session.
 */
internal class AudioReturnRouteLedger {
    private data class Scope(val address: String, val publisher: Long, val session: Long)
    private data class Entry(val command: AudioReturnRouteCommand, var revoked: Boolean, val retainUntil: Long)
    private val entries = mutableMapOf<Scope, Entry>()
    private fun scope(command: AudioReturnRouteCommand) =
        Scope(command.request.address, command.publisher, command.request.session)
    private fun prune(now: Long) { entries.entries.removeAll { it.value.retainUntil <= now } }

    @Synchronized fun admit(command: AudioReturnRouteCommand, now: Long): Boolean {
        prune(now)
        if (command.publisher < 0 || !command.request.live(now)) return false
        val key = scope(command)
        val previous = entries[key]
        if (previous != null && command.request.id <= previous.command.request.id) {
            return command.request == previous.command.request && !previous.revoked
        }
        entries[key] = Entry(command, false, maxOf(command.request.deadline, previous?.retainUntil ?: 0))
        return true
    }

    @Synchronized fun revoke(command: AudioReturnRouteCommand, now: Long) {
        prune(now)
        if (command.publisher < 0 || !command.request.live(now)) return
        val key = scope(command)
        val previous = entries[key]
        if (previous == null || command.request.id > previous.command.request.id)
            entries[key] = Entry(command, true, maxOf(command.request.deadline, previous?.retainUntil ?: 0))
        else if (command.request.id == previous.command.request.id) previous.revoked = true
    }

    @Synchronized fun current(command: AudioReturnRouteCommand, now: Long): Boolean {
        prune(now)
        if (!command.request.live(now)) return false
        val entry = entries[scope(command)] ?: return false
        return !entry.revoked && entry.command.request == command.request
    }

    @Synchronized fun revokeUnless(now: Long, keep: (AudioReturnRouteCommand) -> Boolean) {
        prune(now)
        entries.values.forEach { if (!keep(it.command)) it.revoked = true }
    }
}
