package me.hyperpods.bridge.xposed

import android.content.Context
import android.os.Process
import android.os.SystemClock
import android.view.View
import java.util.WeakHashMap
import java.util.concurrent.Executors
import me.hyperpods.bridge.BuildConfig

/** Bounded debug evidence for ROMs without useful logcat. No device identifiers or values. */
internal object NativeHubTrace {
    private val seen = WeakHashMap<View, MutableMap<String, String>>()
    private val events = ArrayDeque<String>()
    private val writer = Executors.newSingleThreadExecutor { task ->
        Thread(task, "HyperPods-HubTrace").apply { isDaemon = true }
    }

    fun record(root: View, event: String, state: String) {
        if (!BuildConfig.DEBUG) return
        runCatching {
            val previous = seen.getOrPut(root) { mutableMapOf() }
            if (previous.put(event, state) == state) return
            val context = root.context.applicationContext ?: root.context
            val line = "uptime=${SystemClock.elapsedRealtime()} root=${System.identityHashCode(root)} " +
                "class=${root.javaClass.name} $event $state"
            writer.execute {
                runCatching {
                    events.addLast(line)
                    while (events.size > 48) events.removeFirst()
                    context.getSharedPreferences("hyperpods_hub_trace", Context.MODE_PRIVATE).edit()
                        .putString("build", FeatureUiInjector.BUILD_MARK)
                        .putInt("pid", Process.myPid())
                        .putString("events", events.joinToString("\n"))
                        .apply()
                }
            }
        }
    }
}
