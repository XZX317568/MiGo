package me.hyperpods.bridge.head.voice

/** One native dialog and one capture stream; late finals can never become a new reply. */
internal class HeadAsrLifecycle(val dialog: String) {
    private var closed = false
    private var captureEnded = false
    @Synchronized fun live() = !closed
    @Synchronized fun endCapture(): Boolean {
        if (closed || captureEnded) return false
        captureEnded = true
        return true
    }
    @Synchronized fun capturing() = !closed && !captureEnded
    @Synchronized fun finish(eventDialog: String, final: Boolean): Boolean {
        if (closed || !final || eventDialog != dialog) return false
        closed = true
        captureEnded = true
        return true
    }
    @Synchronized fun cancel(): Boolean {
        if (closed) return false
        closed = true
        captureEnded = true
        return true
    }
}
