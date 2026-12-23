package me.hyperpods.bridge.protocol

/**
 * One remembered "connect this device" request per shown sheet.
 *
 * Native connection work starts alongside sheet loading, without waiting for its UI callback.
 * Repeated callbacks cannot consume the same opening twice. A request that is never collected
 * expires; closing or replacing its opening cancels it.
 */
internal class LidConnectRequest(private val windowMs: Long) {
    private var address: String? = null
    private var deadline = 0L

    @Synchronized fun cancel() { address = null; deadline = 0L }

    @Synchronized fun remember(address: String, now: Long) {
        this.address = address
        deadline = now + windowMs
    }

    /** @return the device to connect, once per remembered request, and null when it has expired */
    @Synchronized fun take(now: Long): String? {
        val pending = address ?: return null
        val limit = deadline
        address = null
        deadline = 0
        return if (now <= limit) pending else null
    }
}
