package me.hyperpods.bridge.protocol

/** One selected device. All calls share ProtocolSession's pendingControls monitor. */
internal class OpeningProbeGate(private val policy: ControlConnectionPolicy) {
    private data class Opening(val address: String, val at: Long)
    private var latestAt = 0L
    private var pending: Opening? = null
    private var link: Opening? = null
    private var owner: Opening? = null

    /** A cancel may arrive before its request, or after control has taken the socket. */
    fun receive(address: String, at: Long, cancel: Boolean, now: Long, eligible: Boolean): Boolean {
        if (!valid(at, now)) return false
        val key = Opening(address, at)
        if (cancel) {
            latestAt = maxOf(latestAt, at)
            if (pending == key) pending = null
            if (owner != key) return false
            owner = null
            return policy.cancelOpeningProbe(now)
        }
        if (at <= latestAt) return false
        latestAt = at
        pending = key.takeIf { eligible }
        return matched(now)
    }

    /** ACL and A2DP describe the same physical link. Never date it by a later duplicate. */
    fun connected(address: String, now: Long, busy: Boolean = false): Boolean {
        if (link?.address == address) return false
        link = Opening(address, now)
        if (busy && pending?.address == address) pending = null
        return matched(now)
    }

    fun matched(now: Long): Boolean {
        val request = pending ?: return false
        val event = link ?: return false
        return event.address == request.address && event.at in request.at..now && now - request.at < WINDOW_MS
    }

    /** A hint alone is insufficient: only the worker's fresh bonded-device read can spend it. */
    fun consume(address: String, now: Long, online: Boolean?, eligible: Boolean, busy: Boolean): Boolean {
        val request = pending ?: return false
        if (address != request.address || !matched(now)) return false
        if (!eligible || busy) {
            pending = null
            return false
        }
        if (online != true) return false // profile may still be coming up
        pending = null
        if (!policy.requestOpeningProbe(now, request.at + WINDOW_MS)) return false
        owner = request
        return true
    }

    fun disconnect(now: Long) {
        link = null
        pending = null
        owner = null
        policy.cancelOpeningProbe(now)
    }

    fun owns(address: String): Boolean = owner?.address == address && policy.isOpeningProbe()

    companion object {
        private const val WINDOW_MS = 15_000L
        fun valid(at: Long, now: Long): Boolean = at > 0L && at <= now && now - at < WINDOW_MS
    }
}
