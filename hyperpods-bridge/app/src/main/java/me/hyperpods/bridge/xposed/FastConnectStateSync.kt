package me.hyperpods.bridge.xposed

/** The native dialog must not wait for a valid battery packet to learn its profile state. */
internal object FastConnectStateSync {
    fun connectionState(hfp: Int, a2dpConnected: Boolean): Int = when {
        hfp == 2 || a2dpConnected -> 2
        hfp == 1 -> 1
        else -> 0
    }

    fun shouldPromoteConnectingHint(
        state: Int, bonded: Boolean, interactive: Boolean, unlocked: Boolean,
        dialogShowing: Boolean, clientRegistered: Boolean
    ): Boolean = state == 1 && bonded && interactive && unlocked &&
        !dialogShowing && !clientRegistered

    interface Host {
        fun hasClient(): Boolean
        fun currentAddress(): String?
        fun state(address: String): Int?
        fun model(address: String): String
        fun notifyState(address: String, state: Int, model: String)
    }

    /**
     * Re-read the selected device and profiles at delivery time, including late registration.
     *
     * Only real progress is published. A client the ROM hands "not connected" paints its sheet
     * as a failed connect, and it is the ROM itself that says so at the end of an attempt; a
     * replay which says it while nothing is wrong is what leaves "连接失败" on a fresh sheet.
     */
    fun replay(host: Host) {
        if (!host.hasClient()) return
        val address = host.currentAddress() ?: return
        val state = host.state(address) ?: return
        if (state == IDLE) return
        host.notifyState(address, state, host.model(address))
    }

    /** The device is neither connecting nor connected; the ROM owns that message. */
    const val IDLE = 0
}
