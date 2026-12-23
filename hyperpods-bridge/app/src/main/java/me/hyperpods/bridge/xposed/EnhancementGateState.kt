package me.hyperpods.bridge.xposed

/** A provider result started before a user change cannot undo that newer change. */
internal class EnhancementGateState {
    private var revision = 0L
    private var paused: Boolean? = null
    @Synchronized fun beginRead(): Long = revision
    /** A content notification proves that any earlier in-flight answer may be obsolete. */
    @Synchronized fun invalidateReads() { revision++ }
    @Synchronized fun acceptRead(token: Long, value: Boolean?): Boolean {
        if (token != revision) return false
        return change(value)
    }
    @Synchronized fun acceptUserState(value: Boolean): Boolean { revision++; return change(value) }
    @Synchronized fun enabled(): Boolean = paused == false
    private fun change(value: Boolean?): Boolean {
        val changed = paused != value
        paused = value
        return changed
    }
}
