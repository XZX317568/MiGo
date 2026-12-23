package me.hyperpods.bridge.protocol

import java.util.Locale

/** A request from HyperPods itself, never a veto on system or user Bluetooth calls. */
internal data class ProfileCommand @JvmOverloads constructor(
    val policy: Int, val disconnect: Boolean, val connect: Boolean,
    val automatic: Boolean = false, val epoch: Long = 0L,
    val targetGeneration: Long = 0L, val disconnectGeneration: Long = 0L,
    val returnRoute: AudioReturnRouteCommand? = null
)
internal data class ProfilePlan(val policy: Int?, val disconnect: Boolean, val connect: Boolean)

internal object ProfileCommandPolicy {
    fun plan(state: Int, currentPolicy: Int?, command: ProfileCommand): ProfilePlan {
        val desired = command.policy.takeIf { it == 0 || it == 100 }
        // When linked but policy is unreadable, reasserting ALLOWED can itself reconnect.
        val change = desired?.takeIf {
            it != currentPolicy && !(it == 100 && currentPolicy == null && state != 0)
        }
        return ProfilePlan(
            policy = change,
            // Android's policy setter already initiates its corresponding transition.
            disconnect = command.disconnect && state in 1..2 && change != 0,
            connect = command.connect && !command.disconnect && command.policy == 100 &&
                state == 0 && change != 100
        )
    }
}

/** One outstanding proxy acquisition per device/profile; the latest user intent wins. */
internal class ProfileCommandQueue {
    private data class Key(val address: String, val profile: Int)
    private data class Entry(val ticket: Long, var command: ProfileCommand)
    private val entries = mutableMapOf<Key, Entry>()
    private var nextTicket = 0L
    private fun key(address: String, profile: Int) = Key(address.uppercase(Locale.ROOT), profile)

    @Synchronized
    fun offer(address: String, profile: Int, command: ProfileCommand): Long? {
        val key = key(address, profile)
        entries[key]?.let {
            // A watchdog retry must not overwrite a pending explicit user/app decision.
            if (!command.automatic || it.command.automatic) it.command = command
            return null
        }
        val ticket = ++nextTicket
        entries[key] = Entry(ticket, command)
        return ticket
    }

    /** A late callback/timeout cannot consume a newer request for the same key. */
    @Synchronized
    fun take(address: String, profile: Int, ticket: Long): ProfileCommand? {
        val key = key(address, profile)
        val entry = entries[key]?.takeIf { it.ticket == ticket } ?: return null
        entries.remove(key)
        return entry.command
    }
}
