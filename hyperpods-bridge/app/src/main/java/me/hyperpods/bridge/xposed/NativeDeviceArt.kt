package me.hyperpods.bridge.xposed

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import de.robv.android.xposed.XposedHelpers
import java.util.WeakHashMap
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.ui.AppleDeviceArt

/** Settings/hub product pictures; Xiaomi's fast-connect sheet keeps its native animated assets. */
internal object NativeDeviceArt {
    private const val TAG = "HyperPods/DeviceArt"
    private val ownedRoots = WeakHashMap<View, Pair<DeviceSupportRegistry.Lease, Set<String>>>()
    private var watching = false
    private fun watch(root: View) {
        DeviceSupport.install(root.context)
        if (watching) return
        watching = true
        DeviceSupport.onChanged {
            ownedRoots.entries.toList().filter { !DeviceSupport.isCurrentEnhanced(it.value.first) }.forEach {
                restore(it.key, it.value.second); ownedRoots.remove(it.key)
            }
        }
    }
    private val settingsTargets = WeakHashMap<View, String>()
    private data class PaintState(val resource: Int?, val drawable: android.graphics.drawable.Drawable?,
        val original: android.graphics.drawable.Drawable?, val tint: android.content.res.ColorStateList?,
        val filter: android.graphics.ColorFilter?, val scale: ImageView.ScaleType)
    private val painted = WeakHashMap<ImageView, PaintState>()
    private val hidden = WeakHashMap<View, Int>()
    // Verified in java-master.apk airpodslayout.xml. No fast-connect image slots are owned here.
    internal val settingsSlots = setOf("tic")
    private val hubSlots = setOf("device_item")
    internal fun numberFor(address: String?): String? = DeviceSupport.enhancedLease(address)?.model

    /** Called only inside the signature-permission protected battery receiver. */
    fun remember(address: String, number: String) {
        // Battery/model broadcasts cannot create authority; only DeviceSupportChannel can.
        if (DeviceSupport.enhancedLease(address)?.model != number) return
    }

    fun settings(root: View, controller: Any?, api: IAirPodsControl,
        verified: DeviceSupportRegistry.Lease? = null) = safely {
        watch(root)
        val address = DeviceSupport.target(controller)
        if (controller != null) {
            if (address == null) settingsTargets.remove(root) else settingsTargets[root] = address
        }
        val target = settingsTargets[root] ?: run { restore(root, settingsSlots); return@safely }
        val support = DeviceSupport.enhancedLease(target)
        // Callers that just read and validated the same snapshot on a worker pass it in as
        // [verified]; skip the duplicate synchronous Binder read only for that exact lease.
        val trusted = support != null && verified != null && support == verified &&
            DeviceSupport.isCurrentEnhanced(support)
        // A settings page for another paired device must not borrow the active AirPods' picture.
        if (support == null || (verified != null && !trusted) ||
            (verified == null && DeviceSupport.snapshot(api, support) == null)) {
            restore(root, settingsSlots)
            return@safely
        }
        ownedRoots[root] = support to settingsSlots
        apply(root, support.model, settingsSlots)
    }

    /** A hub can contain other headphones. Its native controller must name the exact target. */
    fun hub(root: View, api: IAirPodsControl, verified: DeviceSupportRegistry.Lease? = null) = safely {
        watch(root)
        val support = DeviceSupport.enhancedLease(NativeHubArt.targetAddress(root))
        // The mode mirror can reuse its accepted capture; standalone callers still read live.
        // Both paths recheck authority and target after any service call, before painting.
        if (support == null || (verified != null && verified != support) ||
            (verified == null && DeviceSupport.snapshot(api, support) == null) ||
            !DeviceSupport.isCurrentEnhanced(support) || NativeHubArt.targetAddress(root) != support.address) {
            restoreHub(root)
            return@safely
        }
        val labels = descendants(root).filterIsInstance<android.widget.TextView>().filter {
            entry(it) == "headset_device_name"
        }
        if (labels.size != 1) { restoreHub(root); return@safely }
        val label = labels.single()
        // The native title layout owns device_item. Never walk all generic device_icon slots.
        var candidate: View? = label.parent as? View
        while (candidate != null) {
            if (descendants(candidate).any { it is ImageView && entry(it) == "device_item" }) {
                // Keep the current title's drawable, but restore slots from a recycled layout.
                restore(root, hubSlots, candidate)
                ownedRoots[root] = support to hubSlots
                apply(candidate, support.model, hubSlots)
                return@safely
            }
            if (candidate === root) break
            candidate = candidate.parent as? View
        }
        restoreHub(root)
    }

    internal fun restoreHub(root: View) { ownedRoots.remove(root); restore(root, hubSlots) }

    /** Narrow slot allowlists are reusable by actual ROM replay tests. Repaint after host updates. */
    internal fun apply(root: View, number: String, products: Set<String>, cases: Set<String> = emptySet()) {
        val art = AppleDeviceArt.of(number)
        if (art == null || !me.hyperpods.bridge.protocol.AirPodsModels.isKnown(number)) {
            restore(root, products + cases)
            return
        }
        fun visit(view: View) {
            val name = entry(view)
            if (name == "imageViewBoxLayout") {
                if (!AppleDeviceArt.hasCaseBattery(number)) {
                    if (!hidden.containsKey(view)) hidden[view] = view.visibility
                    view.visibility = View.GONE
                } else hidden.remove(view)?.let { view.visibility = it }
            }
            if (view is ImageView && name != null) {
                if (name in products || name in cases) {
                    val resource = if (name in cases) art?.case ?: art?.product else art?.product
                    val displayed = resource
                    val previous = painted[view]
                    if (previous == null || previous.resource != displayed || previous.drawable !== view.drawable) {
                        val drawable = AppleDeviceArt.drawable(view.context, displayed)
                        val baseline = previous?.takeIf { it.drawable === view.drawable }
                        val state = PaintState(displayed, drawable, if (baseline != null) baseline.original else view.drawable,
                            if (baseline != null) baseline.tint else view.imageTintList,
                            if (baseline != null) baseline.filter else view.colorFilter,
                            baseline?.scale ?: view.scaleType)
                        view.imageTintList = null
                        view.clearColorFilter()
                        view.scaleType = ImageView.ScaleType.FIT_CENTER
                        view.setImageDrawable(drawable)
                        painted[view] = state
                    }
                    // Host repaint can alter styling without replacing our drawable.
                    if (view.imageTintList != null) view.imageTintList = null
                    if (view.colorFilter != null) view.clearColorFilter()
                    if (view.scaleType != ImageView.ScaleType.FIT_CENTER) view.scaleType = ImageView.ScaleType.FIT_CENTER
                }
            }
            if (view is ViewGroup) for (i in 0 until view.childCount) visit(view.getChildAt(i))
        }
        visit(root)
    }

    /** A recycled card no longer owned by our device must return to its own host picture. */
    internal fun restore(root: View, products: Set<String>) = restore(root, products, null)

    private fun restore(root: View, products: Set<String>, keep: View?) {
        val views = descendants(root, keep)
        for (view in views) hidden.remove(view)?.let { view.visibility = it }
        for (view in views.filterIsInstance<ImageView>()) {
            if (entry(view) !in products) continue
            val state = painted.remove(view) ?: continue
            if (view.drawable !== state.drawable) continue // host already supplied its new device
            view.setImageDrawable(state.original)
            view.imageTintList = state.tint
            view.colorFilter = state.filter
            view.scaleType = state.scale
        }
    }

    private fun entry(view: View): String? {
        val id = view.id
        if (id == View.NO_ID || id == 0) return null
        return runCatching { view.resources.getResourceEntryName(id) }.getOrNull()
    }
    private fun descendants(view: View, except: View? = null): List<View> {
        val out = ArrayList<View>(16)
        fun collect(node: View) {
            if (node === except) return
            out.add(node)
            if (node is ViewGroup) {
                for (i in 0 until node.childCount) collect(node.getChildAt(i))
            }
        }
        collect(view)
        return out
    }

    internal fun field(target: Any, name: String): Any? = runCatching {
        XposedHelpers.getObjectField(target, name)
    }.getOrNull()
    private fun safely(action: () -> Unit) {
        runCatching(action).onFailure { android.util.Log.w(TAG, "product art: ${it.javaClass.simpleName}") }
    }
}
