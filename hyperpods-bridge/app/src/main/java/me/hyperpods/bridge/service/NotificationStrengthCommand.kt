package me.hyperpods.bridge.service

import me.hyperpods.bridge.backend.ControlUiSnapshot

/** Same-UID notification action; public Binder methods and transaction numbers stay unchanged. */
internal object NotificationStrengthCommand {
    const val ACTION = "me.hyperpods.bridge.action.NOTIFICATION_STRENGTH"
    const val EXTRA_VALUE = "strength"
    val stops = listOf(0, 25, 50, 75, 100)

    data class Accepted(val session: Long, val address: String, val value: Int, val baselineSequence: Long) {
        fun appliesTo(snapshot: ControlUiSnapshot): Boolean = snapshot.connected &&
            // Modern snapshots already carry the latest accepted operation from every
            // entry. This legacy notification-only cache must never override that owner.
            !snapshot.textValues.containsKey("setting_adaptive_strength_state") &&
            snapshot.sessionId == session && address.equals(snapshot.deviceAddress, true) &&
            (snapshot.textValues["strength_sequence"]?.toLongOrNull() ?: 0L) <= baselineSequence
    }

    fun accepted(snapshot: ControlUiSnapshot, value: Int) = Accepted(snapshot.sessionId,
        snapshot.deviceAddress, value, snapshot.textValues["strength_sequence"]?.toLongOrNull() ?: 0L)
}
