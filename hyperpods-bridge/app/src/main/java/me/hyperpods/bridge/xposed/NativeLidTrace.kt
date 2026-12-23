package me.hyperpods.bridge.xposed

import android.content.Context
import android.os.Process
import android.os.SystemClock
import de.robv.android.xposed.XposedHelpers
import me.hyperpods.bridge.BuildConfig
import java.lang.ref.WeakReference
import java.util.concurrent.Executors

/**
 * Debug-only evidence at the native boundary, where logcat may be disabled by the ROM.
 * No polling, images, device names, addresses, protocol packets or connection changes.
 */
internal object NativeLidTrace {
    private const val PREFS = "hyperpods_island_trace"
    private const val LIMIT = 48
    private val writer = Executors.newSingleThreadExecutor { job ->
        Thread(job, "HyperPods-IslandTrace").apply { isDaemon = true }
    }
    private val events = ArrayDeque<String>()
    private val stateFormat = Regex("(?:-|\\d{1,5})(?:\\|(?:-|\\d{1,5})){5}")

    fun record(context: Context, stage: String, detail: String = "") {
        if (!BuildConfig.DEBUG) return
        runCatching {
            val app = context.applicationContext ?: context
            val wall = System.currentTimeMillis()
            val line = "wall=$wall uptime=${SystemClock.elapsedRealtime()} $stage $detail"
            // All preference loading/writing is off the native display and scan threads.
            writer.execute {
                runCatching {
                    events.addLast(line)
                    while (events.size > LIMIT) events.removeFirst()
                    app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                        .putString("build", FeatureUiInjector.BUILD_MARK)
                        .putString("host", app.packageName)
                        .putInt("pid", Process.myPid())
                        .putLong("observed_at", wall)
                        .putString("events", events.joinToString("\n"))
                        .apply()
                }
            }
        }
    }

    fun entry(host: Any, context: Context, address: String, state: Int, wearType: Int, blocked: Boolean) {
        if (!BuildConfig.DEBUG) return
        runCatching {
            // This is the exact context used by the inspected ROM's y0.j.h reader.
            val source = (runCatching {
                XposedHelpers.getStaticObjectField(host.javaClass, "mBluetoothHeadsetService")
            }.getOrNull() as? WeakReference<*>)?.get() as? Context
            val raw = source?.getSharedPreferences("AirpodsModel", Context.MODE_PRIVATE)
                ?.getString("$address-state", null)
            val snapshot = when {
                source == null -> "source_unavailable"
                raw == null -> "missing"
                stateFormat.matches(raw) -> raw
                else -> "unrecognized"
            }
            record(context, "native_entry", "state=$state wearType=$wearType blocked=$blocked nativeState=$snapshot")
        }
    }

    fun params(context: Context, result: Any?) {
        if (!BuildConfig.DEBUG) return
        runCatching {
            if (result == null) {
                record(context, "native_params", "result=null")
                return
            }
            fun area(side: String): String {
                val area = NativeDeviceArt.field(result, side) ?: return "$side=absent"
                val text = NativeDeviceArt.field(area, "textParams")
                val content = text?.let { NativeDeviceArt.field(it, "text") } as? String
                // Connection hints can contain names. Only retain battery percentages.
                val value = when {
                    text == null -> "none"
                    content != null && Regex("(?:100|[0-9]{1,2})%").matches(content) -> content
                    else -> "other"
                }
                val icon = NativeDeviceArt.field(area, "iconParams")
                val uri = icon?.let { NativeDeviceArt.field(it, "iconResName") } as? String
                val format = icon?.let { NativeDeviceArt.field(it, "iconFormat") } as? String
                val resource = uri?.substringAfterLast('/')?.takeIf {
                    Regex("[A-Za-z0-9_.-]{1,80}").matches(it)
                } ?: if (icon == null) "none" else "unknown"
                val kind = format?.takeIf { it in setOf("mp4", "png", "jpg", "webp") } ?: "unknown"
                return "$side=$value icon=$resource format=$kind"
            }
            record(context, "native_params", "${area("left")} ${area("right")}")
        }
    }
}
