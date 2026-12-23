package me.hyperpods.bridge.head.voice

/** A hook callback stays inert until the entire native contract has installed successfully. */
internal class HeadVoiceHookInstallation {
    @Volatile var ready = false
        private set
    private val undo = ArrayList<() -> Unit>()
    private var attempted = false

    fun install(steps: HeadVoiceHookInstallation.() -> Unit) {
        check(!attempted)
        attempted = true
        try {
            steps()
            ready = true
        } catch (failure: Throwable) {
            rollback()
            throw failure
        }
    }

    fun own(remove: () -> Unit) {
        check(attempted && !ready)
        undo += remove
    }

    fun rollback() {
        // Disable first: a callback already entering a failed/unhooked method must remain inert.
        ready = false
        undo.asReversed().forEach { remove -> runCatching(remove) }
        undo.clear()
    }
}
