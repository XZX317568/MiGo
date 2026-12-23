package me.hyperpods.bridge.ui

/**
 * Owns one pending UI delivery until it runs or is superseded by a direct paint.
 *
 * A delayed task stays pending even after its deadline while the main thread is busy.
 * Immediate work may promote it once. The caller serializes this decision with queue operations.
 */
internal class NotifyCoalescer {

    private var pending = false
    private var urgent = false

    /** @return true when the caller must schedule or promote the one queued delivery. */
    fun request(immediate: Boolean = false): Boolean {
        if (pending && (urgent || !immediate)) return false
        pending = true
        urgent = immediate
        return true
    }

    /** The scheduled fan-out ran, or a direct one superseded it. */
    fun fired() {
        pending = false
        urgent = false
    }

    companion object {
        /** Two to three frames: imperceptible for a battery/status repaint, long enough to merge a burst. */
        const val WINDOW_MS = 80L
    }
}
