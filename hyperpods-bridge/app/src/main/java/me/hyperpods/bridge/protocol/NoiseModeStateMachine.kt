package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.NoiseMode

/**
 * Single source of truth for listening-mode intent and acknowledgements.
 *
 * The headset may report a temporary Transparency state while Conversation Awareness is active,
 * or may deliver an old status packet after a newer user write.  This class keeps those two
 * concepts separate: [desiredMode] is the user's choice, [confirmedMode] is the last *wire* value,
 * and [temporaryTransparency] describes an acoustic override that must not steal the UI row.
 *
 * Write policy (2026-10-11 mode-loop fix): a request is created **only** by [request] — i.e. by an
 * explicit user action.  A headset report can never create a request or bump [generation];
 * [onReport] merely tells the caller what the packet meant.  A request also carries one fixed
 * [Pending.deadline]: old/repeated reports cannot extend it, so the
 * pending window can never be kept alive by a report storm.
 */
internal class NoiseModeStateMachine(
    private val pendingTimeoutMs: Long = 4000L
) {
    /** What a headset report means, and — crucially — whether it may cause a write. */
    enum class Report {
        /** Our own request was acknowledged: the pending window closes. */
        CONFIRMED,
        /** Nothing was in flight; the headset genuinely changed mode (stem / peer / restore). */
        ADOPTED,
        /** A Transparency during a real Conversation Awareness detection. */
        TEMPORARY_TRANSPARENCY,
        /** An old packet that must be ignored — never re-sent, never a new generation. */
        STALE
    }

    data class Pending(
        val generation: Long,
        val mode: Int,
        val requestedAt: Long,
        val sentAt: Long,
        /** Fixed at request time; repeated reports must never move this. */
        val deadline: Long
    )

    @Volatile var desiredMode: Int = NoiseMode.OFF
        private set
    @Volatile var confirmedMode: Int = -1
        private set
    @Volatile var temporaryTransparency: Boolean = false
        private set
    @Volatile var pending: Pending? = null
        private set
    private var conversationActive = false

    /**
     * Bumped only by [request]. A report that arrives with no request in flight can never start a
     * new generation, which is what made the old reassert threads re-arm each other forever.
     */
    @Volatile var generation: Long = 0L
        private set

    @Synchronized fun setInitial(mode: Int) {
        require(mode in NoiseMode.OFF..NoiseMode.ADAPTIVE)
        desiredMode = mode
        confirmedMode = -1 // A stored preference is not a headset acknowledgement.
        temporaryTransparency = false
        conversationActive = false
        pending = null
    }

    /** Starts a new user request. Every older acknowledgement becomes stale. */
    @Synchronized fun request(mode: Int, now: Long): Pending {
        require(mode in NoiseMode.OFF..NoiseMode.ADAPTIVE)
        generation++
        desiredMode = mode
        temporaryTransparency = false
        return Pending(generation, mode, now, 0L, now + pendingTimeoutMs).also { pending = it }
    }

    /** Records the one wire write associated with the current request. */
    @Synchronized fun markSent(now: Long): Pending? = pending?.let {
        it.copy(sentAt = now).also { updated -> pending = updated }
    }

    /**
     * Applies a headset report and classifies it. Never writes, never extends the pending window,
     * never bumps [generation]. [Report.STALE] is an old packet (or temporary CA Transparency)
     * that must not overwrite the latest user request nor trigger a recursive write.
     */
    @Synchronized fun onReport(reported: Int, now: Long, adoptIntent: Boolean = true): Report {
        if (reported !in NoiseMode.OFF..NoiseMode.ADAPTIVE) return Report.STALE
        // Fixed-timeout release: an unacknowledged request expires on its own schedule and is
        // never kept alive by a later packet.
        pending?.let { if (now >= it.deadline) pending = null }
        val p = pending
        if (p != null) {
            if (reported == p.mode) {
                confirmedMode = reported
                temporaryTransparency = false
                pending = null
                return Report.CONFIRMED
            }
            // The wire value is still truth, but this packet is stale with respect to the request.
            // Record it, do NOT re-send, do NOT touch the deadline, do NOT bump the generation.
            confirmedMode = reported
            temporaryTransparency = conversationActive && reported == NoiseMode.TRANSPARENCY &&
                desiredMode != NoiseMode.TRANSPARENCY
            return Report.STALE
        }
        confirmedMode = reported
        if (conversationActive && reported == NoiseMode.TRANSPARENCY && desiredMode != NoiseMode.TRANSPARENCY) {
            temporaryTransparency = true
            return Report.TEMPORARY_TRANSPARENCY
        }
        temporaryTransparency = false
        // A raw case/idle report remains physical truth. It must not replace the user's
        // intent before the caller's wear gate has accepted it.
        if (!adoptIntent) return Report.STALE
        desiredMode = reported
        return Report.ADOPTED
    }

    /** Boolean view of [onReport], kept so callers that only need "accepted or not" stay simple. */
    fun observe(reported: Int, now: Long): Boolean = onReport(reported, now) != Report.STALE

    /** Only real CA detection sets this flag; a Transparency mode packet is not speech evidence. */
    @Synchronized fun onConversationDetection(active: Boolean) {
        conversationActive = active
        temporaryTransparency = active && confirmedMode == NoiseMode.TRANSPARENCY &&
            desiredMode != NoiseMode.TRANSPARENCY
    }

    /** Releases a request that never read back inside [pendingTimeoutMs]. True when it released. */
    @Synchronized fun expirePending(now: Long): Boolean {
        val p = pending ?: return false
        if (now < p.deadline) return false
        pending = null
        return true
    }

    /** A failed send restores the preceding intent, including an earlier accepted write's deadline. */
    @Synchronized fun rejectRequest(requestGeneration: Long, previousMode: Int, previousPending: Pending?) {
        // A real acknowledgement or a newer request must not be undone by this send's result.
        if (pending?.generation != requestGeneration) return
        desiredMode = previousMode
        pending = previousPending
        temporaryTransparency = conversationActive && confirmedMode == NoiseMode.TRANSPARENCY &&
            desiredMode != NoiseMode.TRANSPARENCY
    }

    /**
     * Releases the pending request on link loss. Never touches [desiredMode] or
     * [confirmedMode]: the intent stays the user's, the physical truth stays whatever the wire
     * last said.
     */
    @Synchronized fun releasePending() {
        pending = null
    }

    @Synchronized fun displayMode(): Int =
        if (temporaryTransparency && desiredMode != NoiseMode.TRANSPARENCY) desiredMode else confirmedMode

    @Synchronized fun disconnect() {
        pending = null
        confirmedMode = -1
        temporaryTransparency = false
        conversationActive = false
    }
}
