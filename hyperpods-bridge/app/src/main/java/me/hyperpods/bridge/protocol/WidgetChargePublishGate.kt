package me.hyperpods.bridge.protocol

/**
 * Deduplicates [WidgetChargeContract.ACTION] broadcasts so idle / disconnected
 * state refreshes do not repeatedly wake `com.miui.personalassistant` and
 * `com.miui.home` with identical cleared payloads.
 *
 * Rules:
 * - Any change in `(ready, left, right, caseCharging, artId)` always publishes
 *   (including the first clear after active or cold startup).
 * - Identical cleared (`ready == false`) payloads are suppressed even on `force`,
 *   preventing screen-on or reconnect retries from waking widget hosts to resend zeros.
 * - Identical active (`ready == true`) payloads publish when `force` is requested
 *   (e.g., screen-on reload) or when `validUntilMs` extends past the previous lease
 *   within [RENEW_LEAD_MS] of expiry so the MAML widget TTL does not lapse while live.
 */
class WidgetChargePublishGate(
    private val renewLeadMs: Long = RENEW_LEAD_MS
) {
    private data class Signature(
        val ready: Boolean,
        val left: Boolean,
        val right: Boolean,
        val caseCharging: Boolean,
        val artId: Int,
        val live: Boolean
    )

    private var lastSignature: Signature? = null
    private var lastValidUntilMs: Long = 0L

    @Synchronized
    fun shouldPublish(
        ready: Boolean,
        left: Boolean,
        right: Boolean,
        caseCharging: Boolean,
        artId: Int,
        validUntilMs: Long,
        wallNowMs: Long,
        force: Boolean = false,
        live: Boolean = true
    ): Boolean {
        val sig = Signature(ready, left, right, caseCharging, artId, live = ready && live)
        val prev = lastSignature
        if (prev != sig) {
            lastSignature = sig
            lastValidUntilMs = validUntilMs
            return true
        }
        if (!ready) return false
        if (force) {
            lastValidUntilMs = validUntilMs
            return true
        }
        // Never allow MAML to keep a previously broadcast deadline that exceeds the current TTL.
        if ((validUntilMs <= 0L && lastValidUntilMs > 0L) ||
            validUntilMs <= lastValidUntilMs - SHRINK_PUBLISH_MS
        ) {
            lastValidUntilMs = validUntilMs
            return true
        }
        if (validUntilMs > lastValidUntilMs && wallNowMs >= lastValidUntilMs - renewLeadMs) {
            lastValidUntilMs = validUntilMs
            return true
        }
        return false
    }

    @Synchronized
    fun reset() {
        lastSignature = null
        lastValidUntilMs = 0L
    }

    companion object {
        /** Renew active MAML TTL when less than 12s remain on the last broadcast lease. */
        const val RENEW_LEAD_MS = 12_000L

        /** Publish immediately if the authorized deadline shrinks by at least 1s. */
        const val SHRINK_PUBLISH_MS = 1_000L
    }
}
