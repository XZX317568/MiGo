package me.hyperpods.bridge.ui

/** One explicit connection request, including time spent waiting for the service binder. */
internal class ConnectionRecovery {
    enum class State { HIDDEN, PERMISSION, SERVICE, DISCONNECTED, STANDBY, CONNECTING, RETRY, UNSUPPORTED, UNKNOWN }

    @Volatile private var startedAt: Long? = null
    private var undispatched = false
    private var expired = false
    private var timeoutMs = TIMEOUT_MS

    val pending: Boolean get() = startedAt != null

    fun request(nowMs: Long, timeoutMs: Long = TIMEOUT_MS): Boolean {
        if (pending) return false
        this.timeoutMs = timeoutMs
        startedAt = nowMs
        undispatched = true
        expired = false
        return true
    }

    /** Consuming before IPC prevents re-entrant binding callbacks from sending twice. */
    fun takeForDispatch(): Boolean {
        if (!pending || !undispatched) return false
        undispatched = false
        return true
    }

    fun remainingMs(nowMs: Long): Long? = startedAt?.let {
        (timeoutMs - (nowMs - it).coerceAtLeast(0)).coerceAtLeast(0)
    }

    fun expire(nowMs: Long): Boolean {
        if (remainingMs(nowMs) != 0L) return false
        startedAt = null
        undispatched = false
        expired = true
        return true
    }

    fun clear() {
        startedAt = null
        undispatched = false
        expired = false
    }

    fun failed() {
        clear()
        expired = true
    }

    fun state(connected: Boolean, permissions: Boolean, serviceAvailable: Boolean, linkState: Int,
        unsupportedDevice: Boolean = false): State {
        if (connected) {
            clear()
            return State.HIDDEN
        }
        if (!permissions) return State.PERMISSION
        if (unsupportedDevice) {
            if (pending) failed()
            return State.UNSUPPORTED
        }
        if (pending) return State.CONNECTING
        if (expired) return State.RETRY
        if (!serviceAvailable) return State.SERVICE
        return when (linkState) {
            1 -> State.STANDBY
            2 -> State.DISCONNECTED
            else -> State.UNKNOWN
        }
    }

    companion object {
        const val TIMEOUT_MS = 15_000L
    }
}
