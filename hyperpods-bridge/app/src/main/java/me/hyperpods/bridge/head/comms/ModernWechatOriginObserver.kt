package me.hyperpods.bridge.head.comms

import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import java.lang.reflect.Member

/** Install only after the parent has verified the pinned native and DEX manifest. */
internal class ModernWechatOriginObserver(
    private val loader: ClassLoader,
    private val bind: (ModernWechatOriginClaim, ModernWechatOriginCall, Any, Any) -> Boolean,
    private val retire: (Long) -> Unit,
    private val native: ModernWechatOriginNative = ModernWechatOriginApi
) {
    private var tracker: ModernWechatOriginTracker? = null
    private val hooks = mutableListOf<XC_MethodHook.Unhook>()
    private var attempted = false
    @Volatile var unavailableReason: String? = "origin_observer_not_installed"
        private set
    private val frameKey = "hyperpods.modern.origin.frame"

    @Synchronized fun install(): Boolean {
        if (attempted) return unavailableReason == null
        attempted = true
        return try {
            val tracker = ModernWechatOriginTracker(native, ReflectiveModernWechatOriginLinks(loader), bind, retire)
                .also { this.tracker = it }
            val fbv = loader.loadClass("com.tencent.mm.plugin.voipmp.platform.ZIDL_ibmKH7hbMB")
                .getDeclaredMethod("ZIDL_FBV", Long::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType, Long::class.javaPrimitiveType, Long::class.javaPrimitiveType,
                    ByteArray::class.java, Array<ByteArray>::class.java, Boolean::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType)
            val constructor = loader.loadClass("vs5.g").getDeclaredConstructor(Int::class.javaPrimitiveType,
                loader.loadClass("fv4.t"), Long::class.javaPrimitiveType, Long::class.javaPrimitiveType,
                String::class.java, java.util.ArrayList::class.java)
            val renders = listOf("nt5.c0", "nt5.d0").map {
                loader.loadClass(it).getDeclaredMethod("B", loader.loadClass("bu5.a"))
            }
            require(fbv.returnType == Void.TYPE && renders.all { it.returnType == Void.TYPE })
            // Both B implementations are small enough to inline. LSPosed's public
            // caller deoptimization API preserves these actual observation points.
            val deoptimize = XposedBridge::class.java.getDeclaredMethod("deoptimizeMethod", Member::class.java)
            hook(constructor, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    tracker.constructed(param.thisObject, param.hasThrowable())
                }
            })
            renders.forEach { method ->
                hook(method, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val listener = param.args.firstOrNull() ?: return
                        tracker.rendered(param.thisObject, listener, param.hasThrowable())
                    }
                })
            }
            // Highest priority enters first and leaves last. A skipped original
            // has no actual constructor/render observation and cannot bind.
            hook(fbv, object : XC_MethodHook(PRIORITY_HIGHEST) {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    param.setObjectExtra(frameKey, tracker.enter(param.thisObject, param.args))
                }
                override fun afterHookedMethod(param: MethodHookParam) {
                    val frame = param.getObjectExtra(frameKey) as? ModernWechatOriginTracker.Frame ?: return
                    tracker.leave(frame, param.hasThrowable())
                }
            })
            // Deoptimize the caller after every observation hook is installed.
            deoptimize.invoke(null, fbv)
            unavailableReason = null
            true
        } catch (failure: Throwable) {
            unavailableReason = if (failure is NoSuchMethodException && failure.message?.contains("deoptimizeMethod") == true)
                "origin_deoptimization_unavailable" else "origin_observer_signature_or_hook_failed"
            close()
            false
        }
    }

    private fun hook(member: Member, callback: XC_MethodHook) {
        hooks += XposedBridge.hookMethod(member, callback)
    }

    @Synchronized fun close() {
        tracker?.close()
        hooks.asReversed().forEach { runCatching { it.unhook() } }
        hooks.clear()
        if (unavailableReason == null) unavailableReason = "origin_observer_closed"
    }
}
