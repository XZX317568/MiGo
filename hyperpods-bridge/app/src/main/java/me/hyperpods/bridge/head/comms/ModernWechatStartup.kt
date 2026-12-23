package me.hyperpods.bridge.head.comms

/** Explicit process-local JNI entry. Call only from normal Java startup/retry work. */
internal object ModernWechatStartupApi {
    /** High 32 bits: phase (0 pending, 1 verified, 3 failed); low 32: reason. */
    @JvmStatic external fun nPreflight(packageName: String, processName: String,
        versionName: String, versionCode: Long): Long
}

internal interface ModernWechatStartupTarget {
    fun install(identity: ModernWechatInstallIdentity): Boolean
    fun fail(reason: Int)
    fun close()
}

internal interface ModernWechatStartupObserver {
    val unavailableReason: String?
    fun install(): Boolean
    fun close()
}

internal interface ModernWechatDexLease : AutoCloseable {
    /** Includes loader, DexFile/cookie identity, retained source and mapping identity. */
    fun current(): Boolean
}

/** Serialized on its caller's ordinary startup executor; native preflight never grants readiness. */
internal class ModernWechatStartup(
    private val identity: ModernWechatInstallIdentity,
    private val target: ModernWechatStartupTarget,
    private val verifyDex: () -> ModernWechatDexLease,
    private val observerFactory: () -> ModernWechatStartupObserver,
    private val preflight: (ModernWechatInstallIdentity) -> Long = {
        ModernWechatStartupApi.nPreflight(it.packageName, it.processName, it.versionName, it.versionCode)
    }
) : AutoCloseable {
    private var lease: ModernWechatDexLease? = null
    private var observer: ModernWechatStartupObserver? = null
    private var terminal = false
    private var installed = false
    var localReason: String? = "native_images_pending"
        private set

    /** False while pending or failed. Retry only pending; terminal states never reopen. */
    @Synchronized fun attempt(): Boolean {
        if (terminal) return false
        try {
            if (identity != ModernWechatInstallIdentity("com.tencent.mm", "com.tencent.mm", "8.0.77", 3160L))
                return fail(1, "host_identity_mismatch")
            val pinned = lease ?: verifyDex().also { lease = it }
            if (!pinned.current()) return fail(3, "loaded_dex_source_changed")
            if (installed) return true
            val value = preflight(identity)
            val phase = (value ushr 32).toInt()
            val reason = value.toInt()
            if (phase == ModernWechatNativeState.PENDING && reason == 0) {
                localReason = "native_images_pending"
                return false
            }
            if (phase != ModernWechatNativeState.READY || reason != 0)
                return fail(if (reason in 1..8) reason else 8, "native_preflight_rejected")
            if (!pinned.current()) return fail(3, "loaded_dex_source_changed")
            val hooks = observerFactory().also { observer = it }
            if (!hooks.install()) return fail(8, hooks.unavailableReason ?: "origin_observer_failed")
            if (!pinned.current()) return fail(3, "loaded_dex_source_changed")
            if (!target.install(identity)) return fail(8, "native_adapter_install_failed")
            installed = true
            localReason = null
            return true
        } catch (failure: ModernWechatDexException) {
            return fail(if (failure.reason in setOf("loaded_dex_profile_mismatch", "loaded_dex_source_changed", "loaded_dex_source_writable")) 3 else 8, failure.reason)
        } catch (_: Throwable) {
            return fail(8, "startup_signature_or_hook_failed")
        }
    }

    private fun fail(reason: Int, detail: String): Boolean {
        terminal = true
        localReason = detail
        // The adapter must revoke its targets before Java observation disappears.
        runCatching { target.fail(reason) }
        release()
        return false
    }

    private fun release() {
        runCatching { target.close() }
        runCatching { observer?.close() }
        observer = null
        runCatching { lease?.close() }
        lease = null
    }

    @Synchronized override fun close() {
        if (terminal) return
        terminal = true
        localReason = "startup_closed"
        release()
    }
}

internal fun ModernWechatAdapter.startup(loader: ClassLoader,
    identity: ModernWechatInstallIdentity): ModernWechatStartup = ModernWechatStartup(identity,
    object : ModernWechatStartupTarget {
        override fun install(identity: ModernWechatInstallIdentity) = this@startup.install(identity)
        override fun fail(reason: Int) = this@startup.onState(ModernWechatNativeState.FAILED, reason)
        override fun close() = this@startup.close()
    },
    verifyDex = {
        val lease = ModernWechatLoadedDex.verify(loader, ModernWechatDexProfile.entries)
        if (!bindLoadedSource { lease.current() }) {
            lease.close()
            throw ModernWechatDexException("loaded_dex_guard_already_bound")
        }
        lease
    },
    observerFactory = {
        val observer = createOriginObserver(loader)
        object : ModernWechatStartupObserver {
            override val unavailableReason get() = observer.unavailableReason
            override fun install() = observer.install()
            override fun close() = observer.close()
        }
    })

