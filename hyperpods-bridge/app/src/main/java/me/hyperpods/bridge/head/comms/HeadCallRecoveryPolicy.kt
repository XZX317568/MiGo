package me.hyperpods.bridge.head.comms

internal object HeadCallRecoveryPolicy {
    fun mayRestore(userInitiated: Boolean, enabled: Boolean, calls: Boolean): Boolean =
        userInitiated && (!enabled || !calls)
}
