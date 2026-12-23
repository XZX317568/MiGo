package me.hyperpods.bridge.protocol.routing

/** Connection is not permission to select a media output. No profile disconnection is needed. */
internal class WearRoutePolicy(private val now: () -> Long = { System.nanoTime() / 1_000_000L }) {
    @Volatile var target: String = ""
        private set
    private var enabled = true
    private var worn = false
    private var peerHolds = false
    private var manualChoice = false
    private var manualAllowsTarget = false
    private var deferred = false
    private var bothOut = false
    private var returnIntent: Any? = null
    private var intentEpoch = 0L
    private var returnEpoch = -1L
    private var returnDeadline = Long.MIN_VALUE
    private var returnAllowed = false
    @Volatile private var headsetCall = false
    private var findId: String? = null
    private var findDeadline = Long.MIN_VALUE
    @Volatile var selectionEpoch = 0L
        private set

    private fun invalidateSelection() {
        selectionEpoch++
        intentEpoch++
        returnAllowed = false
    }

    /**
     * A new control lease revokes observations and queued work, not the user's output
     * choice or a release we still owe within the same connected A2DP session.
     * The host must establish that physical continuity before retaining either intent.
     */
    @Synchronized fun controlChanged(retainIntent: Boolean) {
        invalidateSelection()
        findId = null
        findDeadline = Long.MIN_VALUE
        enabled = true
        worn = false
        bothOut = false
        peerHolds = true
        headsetCall = false
        if (!retainIntent) {
            target = ""
            manualChoice = false
            manualAllowsTarget = false
            deferred = false
        }
    }

    @Synchronized fun update(address: String, detection: Boolean, stableWorn: Boolean, peer: Boolean,
        caseConfirmed: Boolean = false, removalConfirmed: Boolean = false, call: Boolean = false): Boolean {
        if (target != address) {
            invalidateSelection()
            findId = null
            findDeadline = Long.MIN_VALUE
            target = address
            manualChoice = false
            manualAllowsTarget = false
            deferred = false
            bothOut = false
        }
        if (call && !headsetCall) {
            selectionEpoch++
            findId = null
            findDeadline = Long.MIN_VALUE
        }
        headsetCall = call
        val nextOut = caseConfirmed || removalConfirmed
        if (bothOut != nextOut || worn != stableWorn || enabled != detection) selectionEpoch++
        if (!bothOut && nextOut) {
            returnAllowed = false
            // Removal ends an old headphone override, but preserves a deliberate phone choice.
            if (manualAllowsTarget) { manualChoice = false; manualAllowsTarget = false }
            deferred = true
        }
        enabled = detection
        worn = stableWorn
        peerHolds = peer
        bothOut = nextOut
        return canSelectDeferred(address)
    }

    @Synchronized fun shouldReleaseToPhone(address: String): Boolean =
        address == target && !headsetCall && enabled && bothOut && !worn && !(manualChoice && manualAllowsTarget) &&
            !hasReturnChoice() && !hasFindRoute(address)

    @Synchronized fun canSelectDeferred(address: String): Boolean =
        address == target && !headsetCall && !hasFindRoute(address) && deferred && !manualChoice && !peerHolds && (!enabled || worn)

    @Synchronized fun blockAutomatic(address: String): Boolean {
        if (address != target) return false
        if (hasFindRoute(address)) return false
        if (hasReturnChoice()) return false
        if (manualChoice) return !manualAllowsTarget
        if (!peerHolds && (!enabled || worn)) return false
        deferred = true
        return true
    }

    /** An output-picker decision, including phone/another headset, wins for this connection. */
    @Synchronized fun selectedManually(address: String?) {
        invalidateSelection()
        findId = null
        findDeadline = Long.MIN_VALUE
        manualChoice = true
        manualAllowsTarget = address == target
        deferred = false
    }

    /** Temporarily allow/select this target for Find tone playback without inventing a picker override. */
    @Synchronized fun findSelectionCurrent(address: String, id: String): Boolean =
        !headsetCall && findId == id && hasFindRoute(address)

    @Synchronized fun beginFindRoute(address: String, id: String, deadline: Long): Boolean {
        if (headsetCall) return false
        if (target.isEmpty()) target = address
        if (target != address) return false
        selectionEpoch++
        findId = id
        findDeadline = deadline
        return true
    }

    @Synchronized fun renewFindRoute(address: String, id: String, deadline: Long): Boolean {
        if (headsetCall || findId != id || !hasFindRoute(address)) return false
        findDeadline = deadline
        return true
    }

    @Synchronized fun endFindRoute(address: String, id: String, expiredOnly: Boolean = false): Boolean {
        if (target != address || findId != id || (expiredOnly && now() < findDeadline)) return false
        findId = null
        findDeadline = Long.MIN_VALUE
        selectionEpoch++
        return shouldReleaseToPhone(address)
    }

    private fun hasFindRoute(address: String): Boolean =
        findId != null && address == target && now() < findDeadline

    /**
     * A return temporarily permits this target, without inventing a permanent picker decision.
     * Retries keep the first selection epoch and must not replay their old wear snapshot.
     */
    @Synchronized fun beginReturn(intent: Any, address: String, detection: Boolean, stableWorn: Boolean,
        caseConfirmed: Boolean, removalConfirmed: Boolean, deadline: Long): Boolean {
        if (headsetCall && address == target) return false
        if (returnIntent == intent) return hasReturnChoice()
        update(address, detection, stableWorn, if (target == address) peerHolds else false,
            caseConfirmed, removalConfirmed)
        invalidateSelection()
        returnIntent = intent
        returnEpoch = intentEpoch
        returnDeadline = deadline
        returnAllowed = true
        return true
    }

    /** Unknown/new requests still need admission by the route ledger. A known invalidated one cannot restart. */
    @Synchronized fun permitsReturn(intent: Any): Boolean = returnIntent != intent || hasReturnChoice()

    @Synchronized fun cancelReturn(intent: Any? = null) {
        if ((intent == null || returnIntent == intent) && returnAllowed) invalidateSelection()
    }

    private fun hasReturnChoice() = returnAllowed && returnEpoch == intentEpoch && now() < returnDeadline

    @Synchronized fun activated(epoch: Long = selectionEpoch, explicit: Boolean = false) {
        if (!explicit && epoch == selectionEpoch && !hasFindRoute(target)) deferred = false
    }
    @Synchronized fun disconnected(address: String) {
        if (target != address) return
        invalidateSelection()
        findId = null
        findDeadline = Long.MIN_VALUE
        worn = false
        bothOut = false
        headsetCall = false
        manualChoice = false
        manualAllowsTarget = false
        deferred = false
    }
}
