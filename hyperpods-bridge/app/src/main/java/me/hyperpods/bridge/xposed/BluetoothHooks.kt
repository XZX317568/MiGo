package me.hyperpods.bridge.xposed

import android.os.Handler
import android.os.Looper
import android.util.Log
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import java.io.File

/**
 * Load [libl2c_fcr_hook.so] into the Bluetooth process and enable Apple VendorID spoof.
 * Required for AirPods multi-device (phone + iPad) connectivity.
 *
 * Same technique as LibrePods KotlinModule: System.load from module APK lib path.
 */
object BluetoothHooks {

    private const val TAG = "HyperPods/BtHook"
    private const val SO = "libl2c_fcr_hook.so"
    /** Actual install result in this host process; loading JNI is not this evidence. */
    @Volatile private var vendorHookInstalled = false
    @Volatile private var vendorPreferenceApplied: Boolean? = null
    private val vendorPreference = VendorPreferenceState()
    private val vendorWorker = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "HyperPods-vendor-pref").apply { isDaemon = true }
    }
    private val vendorWaitLock = Object()
    private var vendorObserverInstalled = false
    private var unlockReceiverInstalled = false
    private var enhancementListenerInstalled = false
    private var nativeStateListenerInstalled = false
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val stateNoticePending = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun notifyRuntimeChanged() {
        if (!stateNoticePending.compareAndSet(false, true)) return
        main.post {
            stateNoticePending.set(false)
            BluetoothA2dpBridge.notifyRuntimeCapabilitiesChanged()
        }
    }

    @Synchronized private fun observeNativeState() {
        if (nativeStateListenerInstalled) return
        NativeBridge.setSdpStateListener(Runnable { notifyRuntimeChanged() })
        nativeStateListenerInstalled = true
    }
    internal val vendorHookReady: Boolean get() = SystemEnhancementGate.enabled() && vendorHookInstalled &&
        vendorPreferenceApplied == true && runCatching { NativeBridge.isSdpRewriteApplied() }.getOrDefault(false)

    @Synchronized internal fun applyVendorPreference(enabled: Boolean?) {
        vendorPreference.seed(enabled)
        applyEffectiveVendorPreference()
    }

    @Synchronized private fun applyEffectiveVendorPreference() {
        val enabled = vendorPreference.enabled() && SystemEnhancementGate.enabled()
        NativeBridge.setSdpHook(enabled)
        vendorPreferenceApplied = enabled
        notifyRuntimeChanged()
    }

    @Synchronized private fun observeEnhancementState(app: android.content.Context) {
        SystemEnhancementGate.install(app)
        if (!enhancementListenerInstalled) {
            enhancementListenerInstalled = true
            SystemEnhancementGate.onChanged { applyEffectiveVendorPreference() }
        }
        applyEffectiveVendorPreference()
    }


    /**
     * OI-C10：有界重试装 VendorID hook（1s/4s/12s，最多 4 次尝试）。
     *
     * 成功就停；到上限仍失败才如实打「NOT ready」，不再假装一次失败等于永久结果。
     */
    /** 只让第一条重试链跑（唯一入口是 HyperPodsModule；幂等闸仍保留防重复调度）。 */
    private val retryChainStarted = java.util.concurrent.atomic.AtomicBoolean(false)

    internal fun installVendorHookWithRetry(attempt: Int = 0) {
        if (attempt == 0 && !retryChainStarted.compareAndSet(false, true)) {
            XposedBridge.log("$TAG: native hook retry already running — skip duplicate entry")
            return
        }
        val hooked = runCatching { NativeBridge.installHooksNow() }
            .onFailure { XposedBridge.log("$TAG: installHooksNow failed: ${it.message}") }
            .getOrDefault(false)
        vendorHookInstalled = hooked
        runCatching { observeNativeState() }
            .onFailure { XposedBridge.log("$TAG: native state listener unavailable: ${it.javaClass.simpleName}") }
        notifyRuntimeChanged()
        if (hooked) {
            XposedBridge.log("$TAG: VendorID hook INSTALLED (BTA_DmSetLocalDiRecord, attempt=$attempt)")
            return
        }
        val delay = NativeHookRetryPolicy.delayFor(attempt)
        if (delay == null) {
            retryChainStarted.set(false)
            XposedBridge.log(
                "$TAG: VendorID hook NOT ready after ${NativeHookRetryPolicy.attempts()} attempts — " +
                    "reboot or ensure LSPosed native_init (double-device needs Apple DID spoof)"
            )
            return
        }
        XposedBridge.log("$TAG: VendorID hook not loaded yet — retry in ${delay}ms (attempt=${attempt + 1})")
        Handler(Looper.getMainLooper()).postDelayed({ installVendorHookWithRetry(attempt + 1) }, delay)
    }

    /** A readable module preference is evidence; an unreadable preference stays unknown. */
    internal fun readVendorPref(): Boolean? {
        for (pkg in MODULE_PACKAGES) {
            val value = runCatching {
                val prefs = XSharedPreferences(pkg, PREFS_NAME)
                if (!prefs.contains(KEY_VENDOR_SPOOF)) null
                else prefs.getBoolean(KEY_VENDOR_SPOOF, true)
            }.getOrNull()
            if (value != null) {
                XposedBridge.log("$TAG: vendor_id_spoof=$value (XSharedPreferences/$pkg)")
                return value
            }
        }
        val userId = android.os.Process.myUid() / 100000
        val candidates = buildList {
            for (pkg in MODULE_PACKAGES) {
                add("/data/user/$userId/$pkg/shared_prefs/$PREFS_NAME.xml")
                if (userId == 0) add("/data/data/$pkg/shared_prefs/$PREFS_NAME.xml")
            }
        }
        return try {
            for (p in candidates) {
                val f = File(p)
                if (!f.canRead()) continue
                val m = Regex("""name="$KEY_VENDOR_SPOOF"\s+value="(true|false)"""").find(f.readText())
                if (m != null) {
                    val v = m.groupValues[1] == "true"
                    XposedBridge.log("$TAG: vendor_id_spoof=$v (file $p)")
                    return v
                }
            }
            XposedBridge.log("$TAG: vendor preference unreadable; waiting for provider")
            null
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: vendor preference unavailable: ${t.javaClass.simpleName}")
            null
        }
    }

    private const val PREFS_NAME = "hyperpods_session"
    private const val KEY_VENDOR_SPOOF = "vendor_id_spoof"
    // A second installed build must not authorize this module with its older
    // preference. This identity stays ours inside the Bluetooth host process.
    internal val MODULE_PACKAGES = listOf(me.hyperpods.bridge.ModuleContract.APPLICATION_ID)

    internal fun isProfileHost(packageName: String): Boolean =
        packageName == "com.android.bluetooth" || packageName == "com.google.android.bluetooth"

    internal val VENDOR_PREF_RETRY_DELAYS_MS = longArrayOf(
        600L, 1_000L, 2_000L, 4_000L, 8_000L, 15_000L, 30_000L, 60_000L
    )

    /** Provider I/O never runs on the Bluetooth startup or stack thread. */
    internal fun applyVendorPrefFromAppAsync(@Suppress("UNUSED_PARAMETER") fallback: Boolean?) {
        val token = vendorPreference.beginRead()
        synchronized(vendorWaitLock) { vendorWaitLock.notifyAll() }
        applyEffectiveVendorPreference()
        vendorWorker.execute {
            for (attempt in 0..VENDOR_PREF_RETRY_DELAYS_MS.size) {
                if (!vendorPreference.current(token)) return@execute
                try {
                    val app = currentApplication()
                    if (app != null) {
                        observeEnhancementState(app)
                        observeVendorPreference(app)
                        observeUserUnlock(app)
                        val value = queryVendorPref(app)
                        if (value != null && vendorPreference.accept(token, value)) {
                            applyEffectiveVendorPreference()
                            XposedBridge.log("$TAG: vendor preference confirmed=$value attempt=${attempt + 1}")
                            return@execute
                        }
                    }
                } catch (t: Throwable) {
                    XposedBridge.log("$TAG: vendor provider unavailable: ${t.javaClass.simpleName}")
                }
                val delayMs = VENDOR_PREF_RETRY_DELAYS_MS.getOrNull(attempt) ?: break
                try {
                    synchronized(vendorWaitLock) {
                        if (!vendorPreference.current(token)) return@execute
                        vendorWaitLock.wait(delayMs)
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return@execute
                }
            }
            if (vendorPreference.current(token)) {
                XposedBridge.log("$TAG: vendor preference unconfirmed after backoff; waiting for unlock/change")
            }
        }
    }

    @Synchronized private fun observeUserUnlock(app: android.content.Context) {
        if (unlockReceiverInstalled) return
        val filter = android.content.IntentFilter().apply {
            addAction(android.content.Intent.ACTION_USER_UNLOCKED)
            addAction(android.content.Intent.ACTION_BOOT_COMPLETED)
        }
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: android.content.Context?, intent: android.content.Intent?) {
                if (!vendorPreference.confirmed()) {
                    XposedBridge.log("$TAG: re-checking vendor preference on ${intent?.action}")
                    applyVendorPrefFromAppAsync(null)
                }
            }
        }
        val registered = runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(receiver, filter, android.content.Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                app.registerReceiver(receiver, filter)
            }
            true
        }.getOrDefault(false)
        unlockReceiverInstalled = registered
    }

    @Synchronized private fun observeVendorPreference(app: android.content.Context) {
        if (vendorObserverInstalled) return
        var registered = false
        for (pkg in MODULE_PACKAGES) {
            val uri = android.net.Uri.parse("content://$pkg.vendor/$KEY_VENDOR_SPOOF")
            runCatching {
                app.contentResolver.registerContentObserver(uri, false,
                    object : android.database.ContentObserver(Handler(Looper.getMainLooper())) {
                        override fun onChange(selfChange: Boolean) {
                            applyVendorPrefFromAppAsync(null)
                        }
                    })
                registered = true
            }
        }
        vendorObserverInstalled = registered
    }

    private fun currentApplication(): android.content.Context? = try {
        Class.forName("android.app.ActivityThread")
            .getMethod("currentApplication")
            .invoke(null) as? android.content.Context
    } catch (_: Throwable) {
        null
    }

    /** 只读取本模块的 authority；只认白名单键（provider 侧也会再挡一次）。 */
    private fun queryVendorPref(app: android.content.Context): Boolean? {
        for (pkg in MODULE_PACKAGES) {
            val uri = android.net.Uri.parse("content://$pkg.vendor/$KEY_VENDOR_SPOOF")
            val cursor = try {
                app.contentResolver.query(uri, null, null, null, null)
            } catch (_: Throwable) {
                null
            } ?: continue
            cursor.use {
                if (!it.moveToFirst()) return@use
                when (it.getString(0)) {
                    "true" -> return true
                    "false" -> return false
                }
            }
        }
        return null
    }

}
