package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.AirPodsResult

/** Restores a legacy Off restriction only for an explicit, live Off request. */
internal object OffModePermission {
    fun ensure(allowed: Boolean?, enable: () -> Int, sameSession: () -> Boolean): Int {
        if (!sameSession()) return AirPodsResult.ERR_NOT_CONNECTED
        // An explicit Off action restores a known false restriction; unread state (write-only
        // firmware such as A3049 0x34) defaults to allowed without sending an extra 0x34 write.
        if (allowed == null) return AirPodsResult.OK
        if (!allowed) {
            val code = enable()
            if (code != AirPodsResult.OK) return code
        }
        return if (sameSession()) AirPodsResult.OK else AirPodsResult.ERR_NOT_CONNECTED
    }
}
