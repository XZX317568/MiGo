package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.AirPodsResult

/** Restores a legacy Off restriction only for an explicit, live Off request. */
internal object OffModePermission {
    fun ensure(allowed: Boolean, enable: () -> Int, sameSession: () -> Boolean): Int {
        if (!sameSession()) return AirPodsResult.ERR_NOT_CONNECTED
        if (!allowed) {
            val code = enable()
            if (code != AirPodsResult.OK) return code
        }
        return if (sameSession()) AirPodsResult.OK else AirPodsResult.ERR_NOT_CONNECTED
    }
}
