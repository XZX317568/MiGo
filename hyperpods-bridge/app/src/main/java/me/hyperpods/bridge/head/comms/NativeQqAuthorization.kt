package me.hyperpods.bridge.head.comms

import android.content.Context
import android.content.Intent
import android.os.Bundle
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/** Observes QQ's original success branch. It never reads a pattern/password or changes lock state. */
internal class NativeQqAuthorization(private val runtime: NativeCommsRuntime, private val account: NativeQqAccount) {
    private val loader = runtime.loader
    private val util = "com.tencent.mobileqq.gesturelock.BaseGesturePWDUtil"
    private val activity = "com.tencent.mobileqq.activity.GesturePWDUnlockActivity"
    private val generation = AtomicLong()
    private class Attempt(val activity: Any, val binding: NativeQqAccount.Binding, val generation: Long) {
        var nativeSuccess = false
    }
    private val attempt = ThreadLocal<Attempt>()
    @Volatile private var proof: Attempt? = null
    @Volatile private var pending = false
    @Volatile private var failed = false
    val revoked = CopyOnWriteArrayList<() -> Unit>()

    private fun invalidate(pendingValue: Boolean? = null, failedValue: Boolean? = null) {
        synchronized(this) {
            pendingValue?.let { pending = it }; failedValue?.let { failed = it }
            generation.incrementAndGet(); proof = null
        }
        revoked.forEach { runCatching(it) }
    }

    fun install() {
        check(contract())
        account.revoked.add { invalidate(false, false) }
        runtime.configured.add { invalidate() }
        XposedHelpers.findAndHookMethod(util, loader, "setGestureLocking", Context::class.java,
            Boolean::class.javaPrimitiveType, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (param.args[1] == true) invalidate(pendingValue = true)
                }
                override fun afterHookedMethod(param: MethodHookParam) {
                    val current = attempt.get() ?: return
                    if (!param.hasThrowable() && param.args[0] === current.activity && param.args[1] == false &&
                        current.generation == generation.get()) current.nativeSuccess = true
                }
            })
        XposedHelpers.findAndHookMethod(util, loader, "setAppForground", Context::class.java,
            Boolean::class.javaPrimitiveType, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) { if (param.args[1] == false) invalidate() }
            })
        val locking = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) { invalidate(pendingValue = true) }
        }
        XposedHelpers.findAndHookMethod("com.tencent.mobileqq.app.QBaseActivity", loader, "startUnlockActivity", locking)
        XposedHelpers.findAndHookMethod(activity, loader, "doOnCreate", Bundle::class.java, locking)
        listOf("unLockFailed", "onUnlockFailedOutRange").forEach { name ->
            check(XposedBridge.hookAllMethods(XposedHelpers.findClass(activity, loader), name, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) { invalidate(true, true) }
            }).isNotEmpty())
        }
        val settingsChanged = object : XC_MethodHook() {
            // Do not inspect password or pattern arguments, including when QQ changes its password.
            override fun beforeHookedMethod(param: MethodHookParam) { invalidate() }
        }
        listOf("setGesturePWD", "setGesturePWDMode", "clearGestureData").forEach { name ->
            check(XposedBridge.hookAllMethods(XposedHelpers.findClass(util, loader), name, settingsChanged).isNotEmpty())
        }
        XposedHelpers.findAndHookMethod("com.tencent.mobileqq.gesturelock.GesturePWDUtils", loader, "setGesturePWDState",
            Context::class.java, String::class.java, Int::class.javaPrimitiveType, settingsChanged)
        XposedHelpers.findAndHookMethod("com.tencent.mobileqq.app.lifecycle.a", loader, "a", Context::class.java,
            Intent::class.java, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if ((param.args[1] as? Intent)?.action == Intent.ACTION_SCREEN_OFF) invalidate()
                }
            })
        XposedHelpers.findAndHookMethod(activity, loader, "onPatternDetected", List::class.java, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                param.setObjectExtra("hyperpods_qq_previous_auth", attempt.get())
                attempt.remove()
                // Deliberately do not access the List argument.
                runCatching {
                    if (!contract()) return
                    val owner = NativeQqReflect.field(param.thisObject, "app") ?: return
                    val binding = account.capture(owner) ?: return
                    attempt.set(Attempt(param.thisObject, binding, generation.get()))
                }
            }
            override fun afterHookedMethod(param: MethodHookParam) {
                val current = attempt.get()
                try {
                    if (current == null || current.activity !== param.thisObject || param.hasThrowable() ||
                        !current.nativeSuccess || current.generation != generation.get() || !contract() ||
                        !current.binding.valid() || NativeQqReflect.field(param.thisObject, "app") !== current.binding.owner ||
                        state("getGestureLocking") != false) return
                    synchronized(this@NativeQqAuthorization) {
                        if (current.generation == generation.get()) { failed = false; pending = false; proof = current }
                    }
                } catch (_: Throwable) { invalidate() }
                finally {
                    val previous = param.getObjectExtra("hyperpods_qq_previous_auth") as? Attempt
                    if (previous == null) attempt.remove() else attempt.set(previous)
                }
            }
        })
    }

    private fun state(name: String, vararg args: Any?): Any? =
        NativeQqReflect.static(loader, util, name, runtime.context, *args)

    /** Passive QQ-only check. The system action pass query is owned by NativeCommsRuntime. */
    fun status(binding: NativeQqAccount.Binding): Int = runCatching {
        val epoch = generation.get()
        if (!binding.valid()) return HeadCommsProtocol.AUTH_EXPIRED
        if (!contract()) return HeadCommsProtocol.AUTH_UNAVAILABLE
        val mode = state("getGesturePWDMode", binding.uin) as? Int ?: return HeadCommsProtocol.AUTH_UNAVAILABLE
        val configured = state("getGesturePWDState", binding.uin) as? Int ?: return HeadCommsProtocol.AUTH_UNAVAILABLE
        val locked = state("getGestureLocking") as? Boolean ?: return HeadCommsProtocol.AUTH_UNAVAILABLE
        if (mode !in setOf(20, 21) || configured !in 0..2) return HeadCommsProtocol.AUTH_UNAVAILABLE
        if (locked || pending || failed) return HeadCommsProtocol.AUTH_QQ_UNLOCK_REQUIRED
        if (mode == 21 && configured == 2) {
            val success = proof
            if (success == null || success.generation != generation.get() || success.binding.owner !== binding.owner ||
                success.binding.epoch != binding.epoch || !success.binding.valid() || state("getAppForground") != true)
                return HeadCommsProtocol.AUTH_QQ_UNLOCK_REQUIRED
        }
        if (epoch != generation.get()) HeadCommsProtocol.AUTH_EXPIRED else HeadCommsProtocol.AUTH_ALLOWED
    }.getOrDefault(HeadCommsProtocol.AUTH_UNAVAILABLE)

    private fun contract() = listOf(
        activity to intArrayOf(3, 8),
        "com.tencent.mobileqq.app.QBaseActivity" to intArrayOf(40),
        "com.tencent.mobileqq.app.lifecycle.BaseActivityLifecycleCallbackImpl" to intArrayOf(8, 10),
        "com.tencent.mobileqq.app.lifecycle.a" to intArrayOf(7),
    ).all { (name, ids) -> NativeQqReflect.patchFree(loader, name, *ids) }
}
