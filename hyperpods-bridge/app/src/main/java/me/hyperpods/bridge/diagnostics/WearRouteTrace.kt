package me.hyperpods.bridge.diagnostics

import android.content.Context
import android.os.Process
import android.os.SystemClock
import me.hyperpods.bridge.BuildConfig
import me.hyperpods.bridge.xposed.FeatureUiInjector
import java.util.concurrent.Executors

/** Debug-only changed-state evidence; never records addresses, names or media content. */
internal object WearRouteTrace {
    private const val LIMIT = 96
    private val latest = mutableMapOf<String, String>()
    private val events = ArrayDeque<String>()
    private val writer by lazy {
        Executors.newSingleThreadExecutor { work ->
            Thread(work, "HyperPods-WearTrace").apply { isDaemon = true }
        }
    }

    @Synchronized fun record(context: Context, stage: String, detail: String) {
        if (!BuildConfig.DEBUG) return
        runCatching {
            if (latest[stage] == detail) return
            latest[stage] = detail
            val app = context.applicationContext ?: context
            val wall = System.currentTimeMillis()
            val line = "wall=$wall uptime=${SystemClock.elapsedRealtime()} $stage $detail"
            writer.execute {
                runCatching {
                    events.addLast(line)
                    while (events.size > LIMIT) events.removeFirst()
                    app.getSharedPreferences("hyperpods_wear_trace", Context.MODE_PRIVATE).edit()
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
}
