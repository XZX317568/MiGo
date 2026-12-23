package me.hyperpods.bridge.xposed

import android.bluetooth.BluetoothDevice
import android.content.Context
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import me.hyperpods.bridge.protocol.OpeningEarReport
import me.hyperpods.bridge.ui.AppleDeviceArt

/** ROM BluetoothExtension.apk: showConnectToastForAirPods -> getParamsForAirPods -> ViewArea. */
internal object NativeIslandArt {
    const val HOST = "com.android.bluetooth.ble.app.MiuiBluetoothNotification"
    private const val TAG = "HyperPods/IslandArt"
    private data class Request(val address: String?, val state: Int, val traced: Boolean,
                               val early: EarlyIsland? = null)
    private val earlyScope = ThreadLocal<EarlyIsland>()
    @Volatile private var earlyHost: Class<*>? = null

    /** The ROM wrapper synchronously builds its two labels on this thread. A void return
     * alone is not enough to consume the normal post-handshake presentation. */
    fun withOpeningEars(reading: OpeningEarReport.Reading, current: () -> Boolean, show: () -> Unit): Boolean {
        val host = earlyHost ?: return false
        if (earlyScope.get() != null || target.get() != null || !current()) return false
        val attempt = EarlyIsland(host, reading, current)
        earlyScope.set(attempt)
        try {
            show()
            return attempt.prepared
        } finally {
            earlyScope.remove()
        }
    }

    private val target = ThreadLocal<Request?>()
    private val previous = ThreadLocal.withInitial { mutableListOf<Request?>() }

    @Suppress("MissingPermission")
    fun install(type: Class<*>) {
        val show = type.getDeclaredMethod("showConnectToastForAirPods", Int::class.javaPrimitiveType,
            BluetoothDevice::class.java, Int::class.javaPrimitiveType)
        HookRegistration.hookMethod(TAG, show, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                previous.get()!!.add(target.get())
                val address = runCatching { (param.args[1] as? BluetoothDevice)?.address }.getOrNull()
                val state = param.args[0] as Int
                val context = runCatching { XposedHelpers.getObjectField(param.thisObject, "mContext") }
                    .getOrNull() as? Context
                val early = earlyScope.get()?.takeIf { state == 2 }
                val hint = if (state == 1) LidConnectingIsland.claim(address, param.thisObject) else null
                val failure = state == 0 && context != null && LidConnectingIsland.owns(address)
                val traced = me.hyperpods.bridge.BuildConfig.DEBUG &&
                    (failure || hint != null || early != null || DeviceSupport.enhancedLease(address) != null)
                target.set(Request(address, state, traced, early))
                val blocked = if (failure) runCatching {
                    LidConnectingIsland.deferFailure(param.thisObject, param.args[1] as BluetoothDevice, param.args[2] as Int)
                }.getOrDefault(false) else if (hint != null) !hint else if (early != null) {
                    context == null || !early.enter(param.thisObject, address, param.args[2] as Int)
                } else state == 2 && context != null && LidIslandPresentation.suppressBattery(context, address)
                if (traced && context != null && address != null) {
                    NativeLidTrace.entry(param.thisObject, context, address, state,
                        param.args[2] as Int, blocked)
                }
                if (blocked) {
                        // Unlock and already-queued success messages bypass the helper hook.
                        // Stop them before native battery lookup, video setup and notification.
                        param.result = null
                }
            }
            override fun afterHookedMethod(param: MethodHookParam) {
                val stack = previous.get()!!
                target.set(stack.removeAt(stack.lastIndex))
            }
        })
        val builders = type.declaredMethods.filter { it.name == "getParamsForAirPods" }
        for (method in builders) {
            HookRegistration.hookMethod(TAG, method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val early = target.get()?.early ?: return
                    if (!early.accepts(param.thisObject, param.args)) param.result = null
                }
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.hasThrowable()) return
                    val early = target.get()?.early
                    if (early != null && !early.confirm(param.thisObject, param.result)) {
                        param.result = null
                        return
                    }
                    if (target.get()?.traced == true) {
                        (param.args.firstOrNull() as? Context)?.let {
                            if (target.get()?.state == 1) {
                                NativeLidTrace.record(it, "connecting_params", "prepared=" + (param.result != null))
                            } else if (target.get()?.state == 0) {
                                NativeLidTrace.record(it, "failure_params", "prepared=" + (param.result != null))
                            } else NativeLidTrace.params(it, param.result)
                        }
                    }
                    // State 2 uses the ROM's video_text_text_video template. Static product
                    // pictures break that contract; keep its raw/mp4 URIs and animation intact.
                    if (target.get()?.state == 2 || target.get()?.state == 1 &&
                        LidConnectingIsland.owns(target.get()?.address)) return
                    runCatching {
                        val context = param.args.firstOrNull() as? Context ?: return@runCatching
                        if (!SystemEnhancementGate.isEnabled(context)) return@runCatching
                        val number = NativeDeviceArt.numberFor(target.get()?.address) ?: return@runCatching
                        replace(param.result ?: return@runCatching, number)
                    }.onFailure { android.util.Log.w(TAG, "island art: ${it.javaClass.simpleName}") }
                }
            })
        }
        // An empty AirpodsModel after disconnect is normal. Scope the display-only read
        // to one synchronous state=2 call; no other caller, device or thread is changed.
        if (builders.size != 1 || !EarlyIsland.supports(builders.single())) return
        runCatching {
            val reader = try {
                // OS4.0.4.0.XOLCNXM: the state=2 branch reads these before building mode=3.
                Class.forName("com.android.bluetooth.ble.app.offlinefind.OfflineFindProvider", false, type.classLoader)
                    .getDeclaredMethod("getAirPodsState", String::class.java, Context::class.java)
            } catch (_: ReflectiveOperationException) {
                // Older extension builds use the same ten fields under a shortened name.
                Class.forName("y0.j", false, type.classLoader)
                    .getDeclaredMethod("h", String::class.java, Context::class.java)
            }
            if (!java.lang.reflect.Modifier.isStatic(reader.modifiers) ||
                reader.returnType != Array<String>::class.java) return@runCatching
            HookRegistration.hookMethod(TAG, reader, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val early = target.get()?.early ?: return
                    if (param.hasThrowable()) return
                    val state = early.displayState(param.args[0] as? String, param.args[1] as? Context, param.result)
                    if (state != null) param.result = state
                }
            })
            earlyHost = type
            android.util.Log.i(TAG, "early reader ready build=${FeatureUiInjector.BUILD_MARK} method=${reader.name}")
        }.onFailure { android.util.Log.i(TAG, "Using admitted island: ${it.javaClass.simpleName}") }
    }

    /** Keep the host's text, colors, state and one/two-area layout; replace pictures only. */
    internal fun replace(params: Any, number: String) {
        // The ROM decodes these URI bytes according to iconFormat. Public artwork is XML,
        // so retain the ROM's original pictures instead of advertising a vector URI as PNG.
        if (me.hyperpods.bridge.BuildConfig.PUBLIC_ARTWORK) return
        val art = AppleDeviceArt.of(number) ?: return
        val uri = "android.resource://${me.hyperpods.bridge.BuildConfig.APPLICATION_ID}/${art.product}"
        for (side in listOf("left", "right")) {
            val area = NativeDeviceArt.field(params, side) ?: continue
            val icon = NativeDeviceArt.field(area, "iconParams") ?: continue
            // Resolve all fields before touching this icon. Unknown ROM shape stays unchanged.
            val fields = listOf("iconResName", "iconType", "iconFormat", "category").map {
                icon.javaClass.getDeclaredField(it).apply { isAccessible = true }
            }
            fields[0].set(icon, uri)
            fields[1].set(icon, 0) // URI, as in the ROM's own raw/resource icons
            fields[2].set(icon, if (art.jpeg) "jpg" else "png")
            fields[3].set(icon, "drawable")
        }
    }
}
