package me.hyperpods.bridge.xposed

import android.content.Context
import de.robv.android.xposed.XposedHelpers
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import me.hyperpods.bridge.protocol.OpeningEarReport

/** One synchronous rendering attempt. No writes to the ROM's battery or connection state. */
internal class EarlyIsland(
    private val host: Class<*>,
    private val reading: OpeningEarReport.Reading,
    private val current: () -> Boolean
) {
    private var owner: Any? = null
    private var wear = 0
    private var supplied = false
    var prepared = false
        private set

    fun enter(receiver: Any?, address: String?, wearType: Int): Boolean {
        if (owner != null || receiver == null || receiver.javaClass != host || wearType !in 1..2 ||
            !reading.address.equals(address, true) || reading.left !in 0..100 || reading.right !in 0..100 ||
            !runCatching(current).getOrDefault(false)) return false
        owner = receiver
        wear = wearType
        return true
    }

    // The inspected state=2 renderer uses only slots 1 and 3 of the native state array. Give it a
    // detached per-call view, never a paired-device record or a made-up connected flag.
    fun displayState(address: String?, context: Context?, original: Any?): Array<String>? = runCatching {
        if (owner == null || supplied || !reading.address.equals(address, true) || context == null ||
            context !== (XposedHelpers.getStaticObjectField(host, "mBluetoothHeadsetService")
                as? WeakReference<*>)?.get() || !current()) return null
        val state = when {
            original == null -> Array(10) { "-" }
            original is Array<*> && original.size == 10 && original.javaClass == Array<String>::class.java ->
                Array(10) { original[it] as? String ?: "-" }
            else -> return null
        }
        state[1] = reading.left.toString()
        state[3] = reading.right.toString()
        supplied = true
        state
    }.getOrNull()

    /** Keep Xiaomi's own low-battery colors, labels and both native videos. */
    fun accepts(receiver: Any?, args: Array<Any?>): Boolean = owner != null && owner === receiver &&
        supplied && !prepared && args.size == 10 && args[3] == wear && args[5] == 3 &&
        args[8] == "earphone_left_inear" && args[9] == "earphone_right_inear"

    fun confirm(receiver: Any?, result: Any?): Boolean = runCatching {
        if (!supplied || prepared || result == null || receiver !== owner || !current()) return false
        fun matches(side: String, level: Int): Boolean {
            val area = NativeDeviceArt.field(result, side) ?: return false
            val text = NativeDeviceArt.field(area, "textParams") ?: return false
            val icon = NativeDeviceArt.field(area, "iconParams") ?: return false
            return NativeDeviceArt.field(text, "text") == "$level%" &&
                NativeDeviceArt.field(icon, "iconFormat") == "mp4" &&
                !(NativeDeviceArt.field(icon, "iconResName") as? String).isNullOrBlank()
        }
        prepared = matches("left", reading.left) && matches("right", reading.right)
        prepared
    }.getOrDefault(false)

    companion object {
        /** Only the inspected two-ear builder has this shape. Unknown ROMs use the old flow. */
        fun supports(method: Method): Boolean = runCatching {
            val p = method.parameterTypes
            if (method.name != "getParamsForAirPods" || p.size != 10 || method.returnType.isPrimitive ||
                p[0] != Context::class.java || p[1] != Int::class.javaPrimitiveType ||
                p[2] != String::class.java || p[3] != Int::class.javaPrimitiveType ||
                p[4] != Boolean::class.javaPrimitiveType || p[5] != Int::class.javaPrimitiveType ||
                p[6] != p[7] || p[6].simpleName != "TextParams" ||
                p[8] != String::class.java || p[9] != String::class.java) return false
            true
        }.getOrDefault(false)
    }
}
