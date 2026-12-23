package me.hyperpods.bridge.head.comms

import me.hyperpods.bridge.head.HeadReplyAuthorization

/** One authorization attempt per exact target, independent of the later send claim/commit. */
internal class HeadReplyPreparation {
    private enum class State { NEW, PENDING, ALLOWED, DENIED, REVOKED }
    private var state = State.NEW

    @Synchronized fun begin(): Boolean {
        if (state != State.NEW) return false
        state = State.PENDING
        return true
    }
    @Synchronized fun complete(result: HeadReplyAuthorization): Boolean {
        if (state != State.PENDING) return false
        state = if (result == HeadReplyAuthorization.ALLOWED) State.ALLOWED else State.DENIED
        return true
    }
    @Synchronized fun authorized(): Boolean = state == State.ALLOWED
    @Synchronized fun cancel() { state = State.REVOKED }
}
