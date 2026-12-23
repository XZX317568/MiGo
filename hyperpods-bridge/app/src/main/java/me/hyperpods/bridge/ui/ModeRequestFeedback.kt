package me.hyperpods.bridge.ui

import me.hyperpods.bridge.ListeningModePresentation

/** Feedback belongs to an App request, never to a status left over from opening the page. */
internal class ModeRequestFeedback {
    enum class Failure { UNCONFIRMED, SEND_FAILED }
    private var target: Int? = null
    private var failure: Failure? = null

    @Synchronized
    fun requested(mode: Int, accepted: Boolean) {
        target = mode.takeIf { accepted }
        failure = null
    }

    @Synchronized
    fun observe(connected: Boolean, reported: Int, status: String?) {
        if (!connected) { clear(); return }
        val requested = target ?: return
        val next = when (status) {
            ListeningModePresentation.UNCONFIRMED_STATUS -> Failure.UNCONFIRMED
            ListeningModePresentation.SEND_FAILED_STATUS -> Failure.SEND_FAILED
            else -> null
        }
        if (next != null) {
            failure = next
            target = null
        } else if (reported == requested && status?.startsWith("Changing noise mode:") != true) {
            target = null
        }
    }

    @Synchronized
    fun takeFailure(): Failure? = failure.also { failure = null }

    @Synchronized
    fun clear() {
        target = null
        failure = null
    }
}
