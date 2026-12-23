package me.hyperpods.bridge.service

import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.NoiseMode

/**
 * Service-owned identity for one user click, shared by App, Settings and hub callers.
 *
 * A disconnected click may be retried with the same token. A retry is not a new click:
 * another valid click, an accepted request, or an uncertain failure revokes that permission.
 * The registry lives with one service, so an old caller cannot resume a retry after restart.
 */
internal class NoiseIntentRegistry {
    private var currentToken: String? = null
    private var currentMode = -1
    private var retryAllowed = false

    @Synchronized
    fun submit(mode: Int, token: String?, retry: Boolean, operation: () -> Int): Int {
        if (mode !in NoiseMode.OFF..NoiseMode.ADAPTIVE || token.isNullOrBlank() || token.length > 128) {
            return AirPodsResult.ERR_INVALID_ARG
        }
        if (retry) {
            if (token != currentToken || mode != currentMode || !retryAllowed) {
                return AirPodsResult.ERR_NOT_READY
            }
        } else {
            // A duplicated initial IPC is not another authorization to write.
            if (token == currentToken) return AirPodsResult.ERR_NOT_READY
            currentToken = token
            currentMode = mode
        }
        // An exception leaves delivery uncertain. Only an explicit disconnected result
        // below grants another attempt; neither a timeout nor an accepted write does.
        retryAllowed = false
        val result = operation()
        retryAllowed = result == AirPodsResult.ERR_NOT_CONNECTED
        return result
    }

    @Synchronized
    fun isCurrent(token: String?): Boolean = token != null && token == currentToken

    /** Keep validation and dispatch in the same order as new clicks. */
    @Synchronized
    fun <T> withCurrent(token: String?, operation: () -> T): T? =
        if (isCurrent(token)) operation() else null

    @Synchronized
    fun clear() {
        currentToken = null
        currentMode = -1
        retryAllowed = false
    }
}
