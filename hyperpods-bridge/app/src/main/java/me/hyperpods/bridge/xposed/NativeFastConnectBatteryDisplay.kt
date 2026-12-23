package me.hyperpods.bridge.xposed

import android.view.View
import android.widget.TextView
import android.util.Log
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import java.util.WeakHashMap

/** The native sheet must distinguish a missing reading from a measured empty battery. */
internal object NativeFastConnectBatteryDisplay {
    const val MODEL = "com.android.bluetooth.ble.app.fastconnect.airpods.AirPodsInfo"
    const val CONTROLLER = "com.android.bluetooth.ble.app.fastconnect.airpods.MiuiAirPodsFastConnectController"
    private const val OWNER = "HyperPods/SheetBattery"
    private data class Label(val support: DeviceSupportRegistry.Lease, val text: CharSequence)
    private data class Defaults(val support: DeviceSupportRegistry.Lease, val values: Map<String, Int>)
    private val labels = WeakHashMap<TextView, Label>()
    private val defaults = WeakHashMap<Any, Defaults>()
    private var listening = false

    @Synchronized
    private fun listen() {
        if (listening) return
        listening = true
        DeviceSupport.onChanged {
            val labelSnapshot = synchronized(labels) { labels.entries.map { it.key to it.value } }
            labelSnapshot.forEach { (view, saved) ->
                if (!DeviceSupport.isCurrentEnhanced(saved.support)) restore(view)
            }
            val defaultSnapshot = synchronized(defaults) { defaults.entries.map { it.key to it.value } }
            defaultSnapshot.forEach { (info, saved) ->
                if (!DeviceSupport.isCurrentEnhanced(saved.support)) {
                    saved.values.forEach { (name, before) -> runCatching {
                        if (XposedHelpers.getIntField(info, name) == -1) XposedHelpers.setIntField(info, name, before)
                    } }
                    synchronized(defaults) { defaults.remove(info) }
                }
            }
        }
    }

    private fun restore(view: TextView) {
        val saved = synchronized(labels) { labels.remove(view) } ?: return
        if (view.text.toString() == "—") view.text = saved.text
    }

    fun install(type: Class<*>) {
        listen()
        if (type.name == MODEL) {
            // The String constructor only assigns the address; Java's default 0 is not a report.
            // Parcel constructors and every later real report (including 0%) remain untouched.
            HookRegistration.hookMethod(OWNER, type.getDeclaredConstructor(String::class.java),
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) = NativeFastConnectRepair.safely {
                        if (param.hasThrowable()) return@safely
                        val support = DeviceSupport.enhancedLease(param.args[0] as? String) ?: return@safely
                        val names = listOf("leftBattery", "rightBattery", "boxBattery")
                        synchronized(defaults) {
                            defaults[param.thisObject] = Defaults(support, names.associateWith {
                                XposedHelpers.getIntField(param.thisObject, it)
                            })
                        }
                        for (name in names) {
                            XposedHelpers.setIntField(param.thisObject, name, -1)
                        }
                    }
                })
        } else if (type.name == CONTROLLER) {
            // Xiaomi owns the sheet's images and animation callbacks. Replacing a drawable
            // here detaches its ImageView callback while the native battery layout waits for
            // that animation to finish. Only correct unknown percentage labels below.
            HookRegistration.findAndHookMethod(OWNER, type, "setConnectSuccessLayoutDetail", View::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) = NativeFastConnectRepair.safely {
                        if (param.hasThrowable()) return@safely
                        val root = param.args[0] as? View ?: return@safely
                        DeviceSupport.install(root.context)
                        val info = XposedHelpers.getObjectField(param.thisObject, "mAirPodsInfo") ?: return@safely
                        val support = DeviceSupport.enhancedLease(DeviceSupport.target(info)) ?: return@safely
                        val ids = XposedHelpers.findClass("com.xiaomi.bluetooth.peripheral.R\$id", type.classLoader)
                        val connected = XposedHelpers.getIntField(info, "connectState") == 2
                        for ((field, names) in slots) {
                            // ROM also hardcodes 0% in a non-connected provider state. Do not
                            // promote it to connected merely to display a cached percentage.
                            for (name in names) {
                                val id = XposedHelpers.getStaticIntField(ids, name)
                                val label = root.findViewById<TextView>(id) ?: continue
                                restore(label)
                                if (connected && XposedHelpers.getIntField(info, field) >= 0) continue
                                synchronized(labels) { labels[label] = Label(support, label.text) }
                                showUnknown(label)
                            }
                        }
                    }
                })
        }
        Log.i(OWNER, "native battery display hooked ${type.simpleName} build=${FeatureUiInjector.BUILD_MARK}")
    }

    // These are the native percentage labels, not the earbud/case name or connection status.
    private val slots = listOf(
        "leftBattery" to listOf("textViewHeadsetLBatteryPercent", "textViewHeadsetBatteryPercent"),
        "rightBattery" to listOf("textViewHeadsetRBatteryPercent"),
        "boxBattery" to listOf("textViewBoxBatteryPercent")
    )

    internal fun showUnknown(label: TextView?) {
        label?.text = "—"
    }
}
