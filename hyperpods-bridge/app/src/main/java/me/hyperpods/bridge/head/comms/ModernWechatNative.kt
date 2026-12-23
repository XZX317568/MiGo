package me.hyperpods.bridge.head.comms

/** The JNI-facing callbacks are invoked on the native WeChat execution thread. */
internal interface ModernWechatNativeReceiver {
    fun accountSnapshot(): ModernWechatAccountIdentity?
    fun onIncoming(handle: Long, accountGeneration: Long, username: String)
    fun probe(handle: Long, first: Boolean): Boolean
    fun onResult(handle: Long, outcome: Int)
    fun onRetired(handle: Long)
    fun onUnavailable(reasonCode: Int)
    fun onState(phase: Int, reasonCode: Int)

    /** Called synchronously by nBegin after native identity checks. A true result
     * may mean original subcall confirmation is pending; retain the same ticket
     * until later enterDispatch, cancellation or timeout. No commit is implied. */
    fun dispatch(handle: Long, action: Int, isSubCall: Boolean, secondBoolean: Boolean): Boolean
}

internal data class ModernWechatNativeState(val phase: Int, val reasonCode: Int) {
    val ready: Boolean get() = phase == READY && reasonCode == 0
    companion object {
        const val PENDING = 0
        const val READY = 1
        const val DISABLED = 2
        const val FAILED = 3
    }
}

internal class ModernWechatAccountIdentity(val generation: Long, val username: String) {
    override fun toString(): String = "ModernWechatAccountIdentity"
}

internal data class ModernWechatInstallIdentity(
    val packageName: String,
    val processName: String,
    val versionName: String,
    val versionCode: Long
)

/**
 * Exact native boundary owned by libhyperpods_wechat_owned.so. All methods are
 * process-local; handles are opaque invitation generations and must never be
 * persisted, broadcast or put in preferences.
 */
internal interface ModernWechatNativeEngine {
    fun install(identity: ModernWechatInstallIdentity, receiver: ModernWechatNativeReceiver): Boolean
    fun isLive(handle: Long): Boolean
    /** Must synchronously call receiver.dispatch before returning. */
    fun begin(handle: Long, action: Int): Boolean
    fun cancel(handle: Long)
    fun drainCancellation()
    fun enterDispatch(handle: Long, nativeHandler: Long, action: Int, callback: Any): Boolean
    fun exitDispatch(handle: Long)
    fun earlyCompletion(handle: Long)
    fun close()
}

/** JNI implementation. The native side validates package/process/version/build IDs. */
internal object ModernWechatJniEngine : ModernWechatNativeEngine {
    override fun install(identity: ModernWechatInstallIdentity, receiver: ModernWechatNativeReceiver): Boolean =
        ModernWechatNativeApi.nInstall(identity.packageName, identity.processName,
            identity.versionName, identity.versionCode, receiver) != 0L
    override fun isLive(handle: Long): Boolean = ModernWechatNativeApi.nIsLive(handle)
    override fun begin(handle: Long, action: Int): Boolean = ModernWechatNativeApi.nBegin(handle, action)
    override fun cancel(handle: Long) = ModernWechatNativeApi.nCancel(handle)
    override fun drainCancellation() = ModernWechatNativeApi.nDrainCancellation()
    override fun enterDispatch(handle: Long, nativeHandler: Long, action: Int, callback: Any): Boolean =
        ModernWechatNativeApi.nEnterDispatch(handle, nativeHandler, action, callback)
    override fun exitDispatch(handle: Long) = ModernWechatNativeApi.nExitDispatch(handle)
    override fun earlyCompletion(handle: Long) = ModernWechatNativeApi.nEarlyCompletion(handle)
    override fun close() = ModernWechatNativeApi.nClose()
}

/** Native methods deliberately live in one object so the parent can register a stable JNI table. */
internal object ModernWechatNativeApi {
    @JvmStatic external fun nInstall(
        packageName: String,
        processName: String,
        versionName: String,
        versionCode: Long,
        receiver: ModernWechatNativeReceiver
    ): Long
    @JvmStatic external fun nIsLive(handle: Long): Boolean
    @JvmStatic external fun nBegin(handle: Long, action: Int): Boolean
    @JvmStatic external fun nCancel(handle: Long)
    @JvmStatic external fun nDrainCancellation()
    @JvmStatic external fun nEnterDispatch(handle: Long, nativeHandler: Long, action: Int, callback: Any): Boolean
    @JvmStatic external fun nExitDispatch(handle: Long)
    @JvmStatic external fun nEarlyCompletion(handle: Long)
    @JvmStatic external fun nClose()
}

/** Exact command119 preparation; high32 is observed/admitted, low32 is the
 * unchanged native int result. A zero low word alone never grants acceptance. */
internal object ModernWechatPreparationApi {
    @JvmStatic external fun nTrafficPreparation(handle: Long, handler: Long, proxy: Any,
        bytes: java.nio.ByteBuffer): Long
}


