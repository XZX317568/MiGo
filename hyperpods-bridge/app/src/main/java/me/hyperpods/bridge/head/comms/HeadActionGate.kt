package me.hyperpods.bridge.head.comms

/** Claim consumes a request; commit is the later native entry decision. Neither can be retried. */
internal class HeadActionGate {
    private var valid = true
    private var submitted = false
    private var committed = false
    @Synchronized fun available(): Boolean = valid && !submitted
    @Synchronized fun claim(): Boolean {
        if (!available()) return false
        submitted = true
        return true
    }
    @Synchronized fun invalidate() { valid = false }
    @Synchronized fun revoked(): Boolean = !valid
    /** Race only this short decision against cancellation, never hold the lock over native work. */
    @Synchronized fun tryCommit(): Boolean {
        if (!valid || !submitted || committed) return false
        committed = true
        return true
    }
}
