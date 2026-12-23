package me.hyperpods.bridge.xposed

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import me.hyperpods.bridge.ModuleContract

/** Unknown on cold start means native host behavior. */
internal object SystemEnhancementGate {
    private val state = EnhancementGateState()
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "HyperPods-enhancement-state").apply { isDaemon = true }
    }
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
    private var app: Context? = null
    private var lastRead = -1L
    private var reading = false
    private var readAgain = false
    private var receiverRegistered = false
    private var observerRegistered = false
    private val uri get() = Uri.parse(
        "content://${ModuleContract.VENDOR_AUTHORITY}/${ModuleContract.ENHANCEMENTS_PAUSED_KEY}")

    fun enabled(): Boolean { refresh(); return state.enabled() }
    fun isEnabled(context: Context): Boolean { install(context); refresh(); return enabled() }
    fun onChanged(listener: () -> Unit) { listeners.add(listener) }

    @Synchronized fun install(context: Context) {
        if (app != null) return
        val ctx = context.applicationContext ?: context
        // Keep the read-only fallback available even when one registration is unavailable.
        app = ctx
        refresh(force = true)
    }

    private fun registerReceiver(ctx: Context): Boolean {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != ModuleContract.ENHANCEMENTS_ACTION) return
                @Suppress("DEPRECATION")
                val paused = intent.extras?.get(ModuleContract.EXTRA_PAUSED) as? Boolean ?: return
                if (state.acceptUserState(paused)) changed()
            }
        }
        val filter = IntentFilter(ModuleContract.ENHANCEMENTS_ACTION)
        return runCatching {
            if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(receiver, filter,
                ModuleContract.A2DP_CONTROL_PERMISSION, main, Context.RECEIVER_EXPORTED)
            else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                ctx.registerReceiver(receiver, filter, ModuleContract.A2DP_CONTROL_PERMISSION, main)
            }
            true
        }.getOrDefault(false)
    }

    private fun registerObserver(ctx: Context): Boolean = runCatching {
        ctx.contentResolver.registerContentObserver(uri, false, object : ContentObserver(main) {
            override fun onChange(selfChange: Boolean) {
                state.invalidateReads()
                refresh(force = true)
            }
        })
        true
    }.getOrDefault(false)

    @Synchronized private fun refresh(force: Boolean = false) {
        val ctx = app ?: return
        val now = SystemClock.elapsedRealtime()
        if (reading) { if (force) readAgain = true; return }
        if (!force && lastRead >= 0 && now - lastRead in 0 until 60_000L) return
        reading = true; lastRead = now
        val token = state.beginRead()
        val needsReceiver = !receiverRegistered
        val needsObserver = !observerRegistered
        worker.execute {
            // Registration crosses Binder too; neither host rendering nor Bluetooth hooks wait.
            val registeredReceiver = needsReceiver && registerReceiver(ctx)
            val registeredObserver = needsObserver && registerObserver(ctx)
            val paused = runCatching {
                ctx.contentResolver.query(uri, null, null, null, null)?.use {
                    val column = it.getColumnIndex("value")
                    if (!it.moveToFirst() || column < 0) null else when (it.getString(column)) {
                        "true" -> true; "false" -> false; else -> null
                    }
                }
            }.getOrNull()
            main.post {
                val repeat = synchronized(this) {
                    if (registeredReceiver) receiverRegistered = true
                    if (registeredObserver) observerRegistered = true
                    reading = false
                    readAgain.also { readAgain = false }
                }
                if (state.acceptRead(token, paused)) changed()
                if (repeat) refresh(force = true)
            }
        }
    }

    private fun changed() {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { changed() }; return }
        listeners.forEach { runCatching(it) }
    }
}
