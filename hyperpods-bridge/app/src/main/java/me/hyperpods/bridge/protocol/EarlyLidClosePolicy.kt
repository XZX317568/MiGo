package me.hyperpods.bridge.protocol

/**
 * Early disconnect guard for case-closed signals.
 * Supports both verified BLE lid-close advertisements (when delivered by the platform)
 * and the AACP 0x06 raw=0x03 case-sleep transition observed across 5/5 real A3049 captures
 * (~12.1s before HCI 0x13). Always requires both buds in-case, case connected, and idle media/call.
 */
internal object EarlyLidClosePolicy {
    const val MAX_HOLD_MS = 30_000L
    const val EARLY_CLOSE_HOLD_MS = 16_000L
    const val CASE_SLEEP_DEBOUNCE_MS = 500L
    const val MAX_OBS_AGE_MS = 5_000L

    /**
     * Charging, latched charging while in-case, or raw=0x03 (sleeping/disconnected bud inside case)
     * with battery already dropped to unknown. Worn (0x00 unlatched) and desk (0x02 uncharged) never qualify.
     */
    @JvmOverloads
    fun budInCase(bud: EarWearPolicy.Bud, charging: Boolean, chargingKnown: Boolean = true): Boolean =
        charging || bud.caseLatched || (bud.raw == 0x03.toByte() && !chargingKnown)

    fun caseSleepCandidate(
        sessionReady: Boolean,
        caseConnected: Boolean,
        leftBud: EarWearPolicy.Bud,
        rightBud: EarWearPolicy.Bud,
        leftCharging: Boolean,
        rightCharging: Boolean,
        leftKnown: Boolean,
        rightKnown: Boolean,
        musicActive: Boolean,
        inCall: Boolean,
    ): Boolean {
        if (!sessionReady || !caseConnected || musicActive || inCall) return false
        val anySleeping = leftBud.raw == 0x03.toByte() || rightBud.raw == 0x03.toByte()
        if (!anySleeping) return false
        return budInCase(leftBud, leftCharging, leftKnown) &&
            budInCase(rightBud, rightCharging, rightKnown)
    }

    fun evaluate(
        sameTarget: Boolean,
        sessionReady: Boolean,
        caseConnected: Boolean,
        lidOpen: Boolean,
        leftInCase: Boolean,
        rightInCase: Boolean,
        musicActive: Boolean,
        inCall: Boolean,
        observedAtMs: Long,
        nowMs: Long,
        sessionStartedAtMs: Long,
    ): String = when {
        !sameTarget -> "target"
        !sessionReady -> "not_ready"
        !caseConnected -> "no_case"
        lidOpen -> "lid_open"
        !leftInCase -> "left_out"
        !rightInCase -> "right_out"
        musicActive -> "music"
        inCall -> "call"
        observedAtMs <= 0L -> "no_ts"
        observedAtMs < sessionStartedAtMs -> "pre_session"
        nowMs - observedAtMs !in 0..MAX_OBS_AGE_MS -> "age:${nowMs - observedAtMs}"
        else -> "ok"
    }

    fun shouldDisconnect(
        sameTarget: Boolean,
        sessionReady: Boolean,
        caseConnected: Boolean,
        lidOpen: Boolean,
        leftInCase: Boolean,
        rightInCase: Boolean,
        musicActive: Boolean,
        inCall: Boolean,
        observedAtMs: Long,
        nowMs: Long,
        sessionStartedAtMs: Long,
    ): Boolean = evaluate(
        sameTarget, sessionReady, caseConnected, lidOpen, leftInCase, rightInCase,
        musicActive, inCall, observedAtMs, nowMs, sessionStartedAtMs
    ) == "ok"

    fun isHoldActive(heldAddress: String, targetAddress: String, untilMs: Long, nowMs: Long): Boolean =
        heldAddress.isNotEmpty() && heldAddress.equals(targetAddress, true) && nowMs < untilMs
}
