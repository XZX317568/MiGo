package me.hyperpods.bridge.xposed

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import me.hyperpods.bridge.ModuleContract
import me.hyperpods.bridge.service.HostEvidenceReport

/** A real WidgetProvider query reached our hook. No claim about widget artwork or user acceptance. */
internal object WidgetHostEvidenceReporter {
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "HyperPods-widget-evidence").apply { isDaemon = true }
    }
    private var lastAttempt = -1L
    private var pending = false
    @Synchronized fun queried(context: Context, wired: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (pending || (lastAttempt >= 0 && now - lastAttempt in 0 until 60_000L)) return
        lastAttempt = now; pending = true
        val app = context.applicationContext ?: context
        worker.execute {
            try {
                if (SystemEnhancementGate.enabled()) runCatching {
                    app.contentResolver.call(Uri.parse("content://${ModuleContract.APPLICATION_ID}.host-evidence"),
                        "report_widget", null, Bundle().apply {
                            putBoolean("wired", wired); putLong("observed", now)
                            putString(HostEvidenceReport.MODULE_VERSION, HostEvidenceReport.MODULE_IDENTITY)
                        })
                }
            } finally { synchronized(this) { pending = false } }
        }
    }
}
