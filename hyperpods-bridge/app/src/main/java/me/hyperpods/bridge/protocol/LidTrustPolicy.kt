package me.hyperpods.bridge.protocol

/**
 * How much a lid advertisement may be trusted.
 *
 * The host learns the paired identity key (IRK) only from this app, and the key it holds can be
 * stale: a re-pair, a different pair of AirPods, or a restored backup all leave a key that no
 * longer resolves the advertised random address. Rejecting every unresolved address then locks the
 * sheet for good — no popup, no connect, and therefore no way to learn the new key.
 *
 * The rule is therefore graded instead of binary: a resolved address is the paired device; one that
 * cannot be resolved still counts as an opening when it advertises **the paired model** from within
 * a hand's width of the phone. Everything else is noise.
 */
internal enum class LidTrust {
    /** The advertised address resolves with the paired identity key: this is the paired AirPods. */
    VERIFIED,

    /** The address cannot be resolved, but it is the paired model at arm's length. */
    PROVISIONAL,

    /** Another device, or too far away to be a case opened in the hand. */
    REJECTED
}

internal object LidTrustPolicy {
    /** The host itself drops weaker advertisements in its own `saveScanResult`. */
    const val RSSI_FLOOR = -60

    /**
     * A case advertises from the hand, right next to the phone. Another person's AirPods carry the
     * same model number, so an address this app cannot verify has to at least be this close.
     */
    const val PROXIMITY_FLOOR = -55

    /**
     * @param resolved     the advertised address resolves with the paired identity key
     * @param modelMatches the advertised model equals the model stored for the paired device
     * @param rssi         advertisement RSSI in dBm
     */
    fun decide(resolved: Boolean, modelMatches: Boolean, rssi: Int): LidTrust = when {
        // The host discards these before its own logic runs; claiming one would be a phantom.
        rssi < RSSI_FLOOR -> LidTrust.REJECTED
        resolved -> LidTrust.VERIFIED
        !modelMatches -> LidTrust.REJECTED
        rssi >= PROXIMITY_FLOOR -> LidTrust.PROVISIONAL
        else -> LidTrust.REJECTED
    }
}
