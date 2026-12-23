package me.hyperpods.bridge.xposed

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import me.hyperpods.bridge.service.PeerIslandPreferences

/** Read at publication/change only. Bluetooth's main thread never waits for the App provider. */
internal class PeerIslandSetting(
    private val context: Context,
    private val changed: (Boolean?) -> Unit
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val executor = executorForTest ?: worker
    private var generation = 0L
    @Volatile private var closed = false
    private var observing = false
    private val observer = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) {
            if (closed) return
            // Withdraw first, before a queued provider result or broadcast can repaint the island.
            changed(null)
            refresh()
        }
    }

    fun refresh() {
        if (closed) return
        val request = ++generation
        executor.execute {
            if (closed) return@execute
            if (!observing) observing = runCatching {
                context.contentResolver.registerContentObserver(PeerIslandPreferences.uri, false, observer)
                true
            }.getOrDefault(false)
            val enabled = runCatching {
                context.contentResolver.query(PeerIslandPreferences.uri, null, null, null, null)?.use {
                    val column = it.getColumnIndex("value")
                    it.moveToFirst() && column >= 0 && it.getString(column) == "true"
                } == true
            }.getOrDefault(false)
            main.post { if (!closed && request == generation) changed(enabled) }
        }
    }

    override fun close() {
        closed = true
        generation++
        executor.execute {
            if (observing) runCatching { context.contentResolver.unregisterContentObserver(observer) }
            observing = false
        }
    }

    companion object {
        private val worker = Executors.newSingleThreadExecutor { task ->
            Thread(task, "HyperPods-peer-island-setting").apply { isDaemon = true }
        }
        internal var executorForTest: Executor? = null
    }
}
