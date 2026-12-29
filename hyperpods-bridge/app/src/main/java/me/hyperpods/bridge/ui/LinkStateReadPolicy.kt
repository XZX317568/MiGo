package me.hyperpods.bridge.ui

import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.protocol.LinkState

/** App-only interpretation of the unchanged AIDL 0/1/2 link-state codes. */
internal object LinkStateReadPolicy {

    /** UI-only sentinel. Never send this in place of the AIDL 0 / 1 / 2 state codes. */
    const val UNKNOWN = ControlUiSnapshot.UNREAD_LINK_STATE

    /**
     * A stopped bridge keeps its existing 0 sentinel; callers also receive bridgeStarted and
     * must check it before interpreting that code. A missing, failed, or unknown read is UNKNOWN.
     */
    fun resolve(bridgeStarted: Boolean, readState: Int?): Int = when {
        !bridgeStarted -> LinkState.CONTROL_READY.code()
        readState != null && readState in 0..2 -> readState
        else -> UNKNOWN
    }
}
