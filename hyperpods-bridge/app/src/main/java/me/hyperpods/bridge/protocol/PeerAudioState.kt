package me.hyperpods.bridge.protocol

/** Live headset evidence only. All access uses SessionState.pendingControls. */
internal class PeerAudioState {
    var occupancy = "unknown"; private set
    var peer = ""; private set
    var name = ""
    var generation = 0L; private set
    var phase = "idle"; private set
    var localCall = false
    var localAudioUnavailable = false
    var reportSequence = 0L; private set
    // The first report in an uninterrupted local interval identifies the route read.
    // Repeated positive reports must not invalidate an in-flight Bluetooth reply.
    private var localOwner = false
    var localEvidence = 0L; private set
    var requestSequence = 0L; private set
    var requestId = 0L; private set
    var requestWasUserInitiated = true; private set
    var deadline = 0L; private set
    var interruption: String? = null
    var interruptionAttempted = false
    val remote get() = occupancy == "remote_media" || occupancy == "remote_call"
    val visible get() = remote || phase == "requesting" || phase == "confirmed" || phase == "failed"
    val canReturn get() = !localCall && !localAudioUnavailable && phase != "requesting" && phase != "confirmed" &&
        (occupancy == "remote_media" || (phase == "failed" && occupancy != "remote_call"))

    private fun noteLocalEvidence() {
        if (localEvidence == 0L) localEvidence = reportSequence
    }

    private fun clearLocalEvidence() {
        localOwner = false
        localEvidence = 0L
    }

    fun reset() {
        generation++; requestId++; occupancy = "unknown"; peer = ""; name = ""
        phase = "idle"; clearLocalEvidence()
        interruption = null; interruptionAttempted = false
        localCall = false
        localAudioUnavailable = false
    }

    fun source(mac: String?, type: String, local: String) {
        reportSequence++
        val known = !mac.isNullOrEmpty() && local.isNotEmpty() && type != "none"
        val isLocal = known && mac.equals(local, true)
        if (known && !isLocal) {
            clearLocalEvidence()
            if (peer.isEmpty() || !peer.equals(mac, true) || phase == "confirmed") {
                generation++; requestId++; phase = "idle"; name = ""
                interruption = null; interruptionAttempted = false
            }
            peer = mac!!
            occupancy = if (type == "call") "remote_call" else "remote_media"
            if (type == "call" && phase == "requesting") cancel()
        } else {
            // NONE ends playback evidence, not an independently reported local owner.
            if (type == "call") clearLocalEvidence()
            else if (isLocal) noteLocalEvidence()
            else if (!localOwner) localEvidence = 0L
            if (phase == "requesting" || phase == "failed") {
                occupancy = if (isLocal) "local" else "unknown"
                return
            }
            if (phase == "confirmed" && isLocal) return
            if (remote) generation++
            occupancy = if (isLocal) "local" else "unknown"
            peer = ""; name = ""; phase = "idle"
            interruption = null
        }
    }

    fun ownership(owns: Boolean) {
        reportSequence++
        if (owns) {
            localOwner = true
            noteLocalEvidence()
        } else clearLocalEvidence()
    }

    /** An unreadable local mode ends the authority of already rendered/queued return actions. */
    fun invalidateLocalAudio() {
        generation++; requestId++
        clearLocalEvidence()
        if (phase == "requesting" || phase == "confirmed") phase = "idle"
    }

    fun reconcileLocal(evidence: Long): Boolean {
        if (phase == "requesting" || localCall || localAudioUnavailable || occupancy == "remote_call" ||
            evidence <= 0 || evidence != localEvidence ||
            (phase == "failed" && localEvidence <= requestSequence)) return false
        reset()
        occupancy = "local"
        return true
    }

    fun begin(now: Long, requireRemote: Boolean = true, userInitiated: Boolean = true): Long? {
        // Legacy callers can restore an unknown/local route. They still require a new
        // headset report after this point, so a cached OWNS bit cannot complete them.
        if (localCall || localAudioUnavailable || occupancy == "remote_call" || phase == "requesting" || phase == "confirmed" ||
            (requireRemote && !canReturn)) return null
        requestId++; requestSequence = reportSequence; clearLocalEvidence()
        requestWasUserInitiated = userInitiated
        deadline = now + 20_000; phase = "requesting"
        return requestId
    }

    fun confirm(id: Long, activeRoute: Boolean, now: Long): Boolean {
        if (id != requestId || phase != "requesting" || now >= deadline || localCall || localAudioUnavailable ||
            occupancy == "remote_call" || localEvidence <= requestSequence || !activeRoute) return false
        occupancy = "local"; phase = "confirmed"
        return true
    }

    /** A playback/call/policy boundary withdraws intent; it is not a failed user command. */
    fun cancel() { requestId++; phase = "idle" }

    /** Automatic work still reports its diagnostic result, without an unsolicited retry island. */
    fun fail() { requestId++; phase = if (requestWasUserInitiated) "failed" else "idle" }
    fun finish(id: Long) { if (id == requestId && phase == "confirmed") reset() }
}
