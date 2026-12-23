package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.AirPodsResult

/** Preserve offline preferences, but never commit a connected write that failed. */
internal inline fun commitSetting(connected: Boolean, send: () -> Boolean, save: () -> Unit): Int {
    if (connected && !runCatching { send() }.getOrDefault(false)) return AirPodsResult.ERR_PROTOCOL
    save()
    return AirPodsResult.OK
}
