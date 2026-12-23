package me.hyperpods.bridge.xposed

import android.content.Context

/**
 * The ROM's unlock and connection messages also call the final island host directly.
 * A battery-only opening therefore owns one synchronous call, not just the helper entry.
 */
internal object LidIslandPresentation {
    private class Grant(
        val support: DeviceSupportRegistry.Lease,
        val current: () -> Boolean,
        var consumed: Boolean = false
    )
    private val scope = ThreadLocal<Grant>()

    /** Xiaomi's notification API reflects into the host on this same thread. */
    fun <T> withOpening(support: DeviceSupportRegistry.Lease, current: () -> Boolean, block: () -> T): T {
        val previous = scope.get()
        scope.set(Grant(support, current))
        try {
            return block()
        } finally {
            if (previous == null) scope.remove() else scope.set(previous)
        }
    }

    fun suppressBattery(context: Context, address: String?): Boolean {
        val grant = scope.get()
        if (grant != null && grant.support.address.equals(address, true)) {
            if (grant.consumed) return true
            // Consume before entering the ROM: a nested/repeated call cannot restart its video.
            grant.consumed = true
            return !DeviceSupport.isCurrentEnhanced(grant.support) ||
                !runCatching(grant.current).getOrDefault(false)
        }
        if (DeviceSupport.enhancedLease(address) == null) return false
        // With the native popup enabled, its normal connected/battery follow-up still belongs
        // to the ROM. Otherwise only the opening's fresh battery delivery may start that video.
        return !LidPopupSetting.enabled(context)
    }
}
