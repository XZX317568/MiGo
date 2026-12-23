package me.hyperpods.bridge.xposed

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import me.hyperpods.bridge.IAirPodsControl

/** milink2.apk xe.t owns l:root, q:CirculateDeviceInfo, m:HeadsetInfoView. */
internal object NativeHubArt {
    private const val TAG = "HyperPods/HubArt"
    private data class Target(val owner: WeakReference<Any>, val field: String?, val slots: Set<String>,
        val infoMethod: String? = null, val addressField: String? = null)
    private val targets = WeakHashMap<View, Target>()
    private val ticks = WeakHashMap<View, ArtWatch>()
    private val handler = Handler(Looper.getMainLooper())
    private val slots = setOf("headset_icon")
    private val listSlots = setOf("ivItem")
    private var supportListener: (() -> Unit)? = null
    private val installedLoaders = java.util.Collections.synchronizedSet(java.util.Collections.newSetFromMap(WeakHashMap<ClassLoader, Boolean>()))

    fun install(loader: ClassLoader, api: () -> IAirPodsControl?, bind: (Context) -> Unit) {
        if (supportListener != null && installedLoaders.contains(loader)) return
        if (supportListener == null) installedLoaders.clear()
        installedLoaders.add(loader)
        installDetail(loader)
        if (supportListener == null) supportListener = DeviceSupport.onChanged {
            targets.toMap().forEach { (root, target) ->
                ticks[root]?.close()
                NativeDeviceArt.restore(root, target.slots)
                // Identity-only detail windows have no artwork slots to repair.
                if (target.slots.isNotEmpty()) watch(root, api, bind)
            }
        }
        val type = XposedHelpers.findClass("xe.t", loader)
        // Each method was checked in this ROM's dex; no generic ImageView/resource interception.
        for (method in type.declaredMethods.filter { it.name in setOf("v", "a0", "h0", "Z") }) {
            HookRegistration.hookMethod(TAG, method, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.hasThrowable()) return
                    runCatching {
                        val owner = param.thisObject
                        val root = NativeDeviceArt.field(owner, "l") as? View ?: return@runCatching
                        targets[root] = Target(WeakReference(owner), "q", slots)
                        refresh(root, owner, api())
                        watch(root, api, bind)
                    }.onFailure { android.util.Log.w(TAG, "hub art: ${it.javaClass.simpleName}") }
                }
            })
        }
        val icon = XposedHelpers.findClass("com.miui.circulate.world.headset.ui.HeadsetInfoView", loader)
        for (method in icon.declaredMethods.filter { it.name == "setHeadsetInfo" }) {
            HookRegistration.hookMethod(TAG, method, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.hasThrowable()) return
                    val view = param.thisObject as? View ?: return
                    var parent: View? = view
                    while (parent != null) {
                        val root = parent
                        val target = targets[root]
                        if (target != null) {
                            runCatching { refreshTarget(root, target, api()) }
                            return
                        }
                        parent = parent.parent as? View
                    }
                }
            })
        }
        // The device chooser uses a recycled RecyclerView holder, not HeadsetInfoView.
        runCatching {
            val holder = XposedHelpers.findClass("com.miui.circulate.world.view.ball.a0\$b", loader)
            for (method in holder.declaredMethods.filter { it.name == "f" && it.parameterCount == 3 }) {
                HookRegistration.hookMethod(TAG, method, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.hasThrowable()) return
                        runCatching {
                            val root = NativeDeviceArt.field(param.thisObject, "itemView") as? View ?: return@runCatching
                            val model = param.args[0]
                            if (model?.javaClass?.name == "com.miui.circulate.world.ui.devicelist.v") {
                                val target = Target(WeakReference(model), "b", listSlots)
                                targets[root] = target
                                refreshTarget(root, target, api())
                                watch(root, api, bind)
                            } else {
                                ticks[root]?.close()
                                targets.remove(root)
                                NativeDeviceArt.restore(root, listSlots)
                            }
                        }.onFailure { android.util.Log.w(TAG, "list art: ${it.javaClass.simpleName}") }
                    }
                })
            }
        }.onFailure { android.util.Log.d(TAG, "list art hook unavailable: ${it.javaClass.simpleName}") }
        installBall(loader, api, bind)
    }

    /**
     * ROM 18.2.2.1 expands a separate HeadSetsDetail window, outside xe.t's chooser root.
     * Construction precedes device binding; resolve the getter only when the card is used.
     * Its HeadsetDeviceInfo.mac identifies the earphones; attached CirculateDeviceInfo does not.
     * Keep its weak identity across detach; CirculateInjector's window watcher withdraws controls.
     */
    private fun installDetail(loader: ClassLoader) {
        runCatching {
            val detail = XposedHelpers.findClass("com.miui.circulateplus.world.headset.HeadSetsDetail", loader)
            for (constructor in detail.declaredConstructors) {
                HookRegistration.hookMethod(TAG, constructor, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.hasThrowable()) return
                        val root = param.thisObject as? View ?: return
                        targets[root] = Target(WeakReference(root), null, emptySet(), "getHeadsetDeviceInfo", "mac")
                        NativeHubTrace.record(root, "identity-hook", "constructed")
                    }
                })
            }
        }.onFailure { android.util.Log.d(TAG, "detail identity hook unavailable: ${it.javaClass.simpleName}") }
    }

    /** ue.z.s0 selects this Ball2's icon from k.c():CirculateDeviceInfo in the saved ROM. */
    private fun installBall(loader: ClassLoader, api: () -> IAirPodsControl?, bind: (Context) -> Unit) {
        runCatching {
            val controller = XposedHelpers.findClass("ue.z", loader)
            for (method in controller.declaredMethods.filter { it.name == "s0" && it.parameterCount == 0 }) {
                HookRegistration.hookMethod(TAG, method, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.hasThrowable()) return
                        runCatching {
                            val root = NativeDeviceArt.field(param.thisObject, "j") as? View ?: return@runCatching
                            val target = Target(WeakReference(param.thisObject), "k", setOf("icon"), "c")
                            targets[root] = target
                            refreshTarget(root, target, api())
                            watch(root, api, bind)
                        }.onFailure { android.util.Log.w(TAG, "ball art: ${it.javaClass.simpleName}") }
                    }
                })
            }
            val ball = XposedHelpers.findClass("com.miui.circulate.world.view.ball.Ball2", loader)
            for (method in ball.declaredMethods.filter { it.name == "setIcon" && it.parameterCount == 1 }) {
                HookRegistration.hookMethod(TAG, method, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.hasThrowable()) return
                        val root = param.thisObject as? View ?: return
                        targets[root]?.let { target -> runCatching { refreshTarget(root, target, api()) } }
                    }
                })
            }
        }.onFailure { android.util.Log.d(TAG, "ball art hook unavailable: ${it.javaClass.simpleName}") }
    }

    internal fun address(info: Any?): String? {
        val properties = info?.let { NativeDeviceArt.field(it, "deviceProperties") } ?: return null
        return runCatching {
            (XposedHelpers.callMethod(properties, "getString", "bluetooth_mac", "") as? String)
                ?.uppercase()?.takeIf(android.bluetooth.BluetoothAdapter::checkBluetoothAddress)
        }.getOrNull()
    }

    internal fun refresh(root: View, owner: Any, api: IAirPodsControl?) {
        targets[root] = Target(WeakReference(owner), "q", slots)
        refreshTarget(root, Target(WeakReference(owner), "q", slots), api)
    }

    internal fun targetAddress(view: View): String? {
        var root: View? = view
        while (root != null) {
            val target = targets[root]
            if (target != null) return targetAddress(target)
            root = root.parent as? View
        }
        val descendants = targets.entries.filter { (candidate, _) ->
            var parent: View? = candidate
            while (parent != null && parent !== view) parent = parent.parent as? View
            parent === view
        }
        val addresses = descendants.mapNotNull { targetAddress(it.value) }.distinct()
        NativeHubTrace.record(view, "targets", "candidates=${descendants.size} distinct=${addresses.size}")
        return addresses.singleOrNull()
    }

    private fun targetAddress(binding: Target): String? {
        val owner = binding.owner.get()
        val info = owner?.let {
            if (binding.field == null) owner else NativeDeviceArt.field(owner, binding.field)
        }
        val device = if (binding.infoMethod != null && info != null)
            runCatching { XposedHelpers.callMethod(info, binding.infoMethod) }.getOrNull() else info
        val raw = if (binding.addressField != null && device != null)
            NativeDeviceArt.field(device, binding.addressField) as? String else null
        // A missing headset MAC must fail closed, never borrow the attached device or active headset.
        val address = if (binding.addressField != null)
            raw?.uppercase()?.takeIf(android.bluetooth.BluetoothAdapter::checkBluetoothAddress)
        else address(device)
        if (me.hyperpods.bridge.BuildConfig.DEBUG && owner is View && binding.field == null) {
            NativeHubTrace.record(owner, "identity",
                "headset=${device != null} macPresent=${!raw.isNullOrEmpty()} address=${address != null}")
        }
        return address
    }

    private fun refreshTarget(root: View, binding: Target, api: IAirPodsControl?) {
        DeviceSupport.install(root.context)
        val target = targetAddress(binding)
        val support = if (SystemEnhancementGate.isEnabled(root.context))
            DeviceSupport.enhancedLease(target) else null
        val number = if (DeviceSupport.snapshot(api, support) != null &&
            DeviceSupport.isCurrentEnhanced(support)) support?.model else null
        if (number == null) NativeDeviceArt.restore(root, binding.slots)
        else NativeDeviceArt.apply(root, number, binding.slots)
    }

    private fun watch(root: View, api: () -> IAirPodsControl?, bind: (Context) -> Unit) {
        val support = DeviceSupport.enhancedLease(targetAddress(root))
        val current = ticks[root]
        if (support != null && current?.support == support) return
        current?.close()
        if (support == null) return
        val watch = ArtWatch(root, support, api, bind)
        ticks[root] = watch
        watch.start(root)
    }

    /** One visible repair loop owns both its task and its removable view observers. */
    private class ArtWatch(root: View, val support: DeviceSupportRegistry.Lease,
        private val api: () -> IAirPodsControl?, private val bind: (Context) -> Unit) : Runnable {
        private val weak = WeakReference(root)
        private val wake: PageVisibilityWake = PageVisibilityWake(
            refresh = { handler.removeCallbacks(this); run() },
            hidden = { handler.removeCallbacks(this) })

        fun start(root: View) = wake.observe(root)

        fun close() {
            handler.removeCallbacks(this)
            wake.clear()
            weak.get()?.let { if (ticks[it] === this) ticks.remove(it) }
        }

        override fun run() {
            val view = weak.get() ?: run { close(); return }
            if (ticks[view] !== this) { close(); return }
            if (!DeviceSupport.isCurrentEnhanced(support) || targetAddress(view) != support.address) {
                close()
                targets[view]?.let { NativeDeviceArt.restore(view, it.slots) }
                return
            }
            if (!view.isAttachedToWindow || !view.isShown || view.windowVisibility != View.VISIBLE) {
                wake.resume() // Record an unreported window hide so the next show can wake us.
                return
            }
            runCatching {
                val channel = api()
                if (channel == null) bind(view.context)
                targets[view]?.let { refreshTarget(view, it, channel) }
            }
            if (ticks[view] === this) handler.postDelayed(this, 5_000L)
        }
    }
}
