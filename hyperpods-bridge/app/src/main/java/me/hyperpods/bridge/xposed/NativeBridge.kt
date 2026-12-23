package me.hyperpods.bridge.xposed

/**
 * JNI to [libl2c_fcr_hook.so] — VendorID spoof (act as Apple 0x004C) for multipoint.
 */
object NativeBridge {
    external fun setSdpHook(enabled: Boolean)

    /** True only after the Bluetooth stack accepted a rewrite under the current preference. */
    external fun isSdpRewriteApplied(): Boolean

    /** Process-local notification; the listener posts work off the Bluetooth stack thread. */
    external fun setSdpStateListener(listener: Runnable)

    /**
     * Re-try hooking already-loaded [libbluetooth_jni.so].
     * @return true if [BTA_DmSetLocalDiRecord] was hooked
     */
    external fun installHooksNow(): Boolean
}
