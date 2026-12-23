package me.hyperpods.bridge.protocol

/**
 * Whether a battery reading should go out, as a pure decision (see [FastConnectBattery.publish]).
 *
 * Split out for two reasons: the sender must distinguish "nothing to say" from "could not send"
 * (it used to return a bare boolean for both), and the repeat window has to be measured on the
 * monotonic clock — a wall-clock jump must not silence the channel or flood it.
 */
internal enum class BatteryPublishDecision {
    /** The reading went out on the wire. */
    SENT,

    /** Same numbers inside the keep-alive window: nothing new for the host, nothing lost either. */
    SUPPRESSED,

    /** No address or no usable slot: there is no reading to publish. */
    INVALID,

    /** The broadcast itself failed (process shutting down, platform refusing the send). */
    FAILED
}

internal object FastConnectBatteryPolicy {
    fun signature(address: String, left: Int, right: Int, caseBattery: Int, charge: Int): String =
        "$address|$left|$right|$caseBattery|$charge"

    /**
     * @param nowMs monotonic milliseconds (`SystemClock.elapsedRealtime`)
     * @param lastSentAtMs when the last successful send happened, same clock
     */
    fun decide(
        address: String?,
        left: Int,
        right: Int,
        caseBattery: Int,
        charge: Int,
        lastSignature: String?,
        lastSentAtMs: Long,
        nowMs: Long
    ): BatteryPublishDecision {
        if (address.isNullOrEmpty()) return BatteryPublishDecision.INVALID
        if (!FastConnectBattery.hasReading(left, right, caseBattery)) return BatteryPublishDecision.INVALID
        val current = signature(address, left, right, caseBattery, charge)
        if (current == lastSignature && nowMs - lastSentAtMs < BatteryPushPolicy.KEEPALIVE_MS) {
            return BatteryPublishDecision.SUPPRESSED
        }
        return BatteryPublishDecision.SENT
    }
}
