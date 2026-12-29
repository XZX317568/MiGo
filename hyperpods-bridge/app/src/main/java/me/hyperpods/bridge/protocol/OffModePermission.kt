package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.AirPodsResult

/** Restores a legacy Off restriction only for an explicit, live Off request. */
internal object OffModePermission {
    fun ensure(allowed: Boolean?, enable: () -> Int, sameSession: () -> Boolean): Int {
        if (!sameSession()) return AirPodsResult.ERR_NOT_CONNECTED
        // Only an explicit true report proves Off is allowed. Unread (write-only firmware such
        // as A3049 0x34) or remembered state must restore permission on the live session:
        // otherwise a headset that still carries allow_off=false silently ignores the mode write.
        if (allowed != true) {
            val code = enable()
            if (code != AirPodsResult.OK) return code
        }
        return if (sameSession()) AirPodsResult.OK else AirPodsResult.ERR_NOT_CONNECTED
    }
}
