package me.hyperpods.bridge.xposed

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import de.robv.android.xposed.XposedHelpers
import me.hyperpods.bridge.service.LidIslandPreferences
import me.hyperpods.bridge.service.LidPopupPreferences
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/** Cached choices for Bluetooth/render callbacks; provider work never runs on their caller. */
internal object LidPopupSetting {
    private const val WATCH = "hyperpods.lidPopupSetting"
    private const val REFRESH_MS = 60_000L
    private val keys = listOf(LidPopupPreferences.FEATURE_ID, LidIslandPreferences.FEATURE_ID)
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "HyperPods-lid-settings").apply { isDaemon = true }
    }
    internal var refreshExecutorForTest: Executor? = null
    private class Value(var enabled: Boolean = false, var generation: Long = 0, var read: Boolean = false)
    private class State(val context: Context) {
        val values = keys.associateWith { Value() }
        val observers = LinkedHashMap<String, ContentObserver>()
        val watches = ArrayList<Watch>()
        var reading = false
        var again = false
        var lastRead = -1L
        var ready = false
        @Volatile var edited = false
    }
    private class Watch(val state: State, val helper: Any, val handler: Handler,
                        val removeAccessListener: () -> Unit)
    private var current: State? = null

    fun enabled(context: Context?): Boolean = read(context, LidPopupPreferences.FEATURE_ID)

    /** Returns the cached preference without blocking if already read; null means unread. */
    fun cachedEnabled(context: Context?): Boolean? {
        if (context == null) return null
        val app = context.applicationContext ?: context
        return synchronized(this) {
            val state = current?.takeIf { it.context === app } ?: return null
            val value = state.values[LidPopupPreferences.FEATURE_ID] ?: return null
            if (value.read) value.enabled else null
        }
    }

    /** Remembered identity may suppress sheets, but never grants a connection/control lease. */
    fun suppressKnownTarget(context: Context?, address: String?): Boolean =
        context != null && DeviceSupport.isSupported(address) && !enabled(context)

    fun islandEnabled(context: Context?): Boolean = context != null &&
        SystemEnhancementGate.isEnabled(context) &&
        read(context, LidIslandPreferences.FEATURE_ID)

    private fun read(context: Context?, key: String): Boolean {
        if (context == null) return false
        val state = state(context)
        refresh(state)
        return synchronized(this) { current === state && state.values.getValue(key).enabled }
    }

    private fun state(context: Context): State {
        val app = context.applicationContext ?: context
        var retired: State? = null
        val state = synchronized(this) {
            current?.takeIf { it.context === app } ?: State(app).also {
                retired = current
                current = it
            }
        }
        retired?.let(::dispose)
        return state
    }

    private fun execute(task: Runnable) = (refreshExecutorForTest ?: worker).execute(task)

    private fun refresh(state: State, force: Boolean = false) {
        val tokens: Map<String, Long>
        val missing: List<Pair<String, String>>
        synchronized(this) {
            if (current !== state) return
            if (state.reading) { if (force) state.again = true; return }
            val now = SystemClock.elapsedRealtime()
            if (!force && state.lastRead >= 0 && now - state.lastRead in 0 until REFRESH_MS) return
            state.reading = true
            state.lastRead = now
            tokens = state.values.mapValues { it.value.generation }
            missing = BluetoothHooks.MODULE_PACKAGES.flatMap { pkg -> keys.map { pkg to it } }
                .filter { (pkg, key) -> uri(pkg, key).toString() !in state.observers }
        }
        execute {
            val registered = LinkedHashMap<String, ContentObserver>()
            for ((pkg, key) in missing) {
                val address = uri(pkg, key)
                val observer = object : ContentObserver(main) {
                    override fun onChange(selfChange: Boolean) = invalidate(state, key)
                }
                try {
                    state.context.contentResolver.registerContentObserver(address, false, observer)
                    registered[address.toString()] = observer
                } catch (failure: Exception) {
                    Log.w("HyperPods/LidPopup", "lid observer unavailable for $pkg/$key", failure)
                }
            }
            val values = keys.associateWith { query(state.context, it) }
            main.post {
                val changed = ArrayList<Pair<String, Boolean>>()
                var retired = false
                var again = false
                var firstRead = false
                synchronized(this) {
                    if (current !== state) {
                        retired = true
                    } else {
                        state.observers.putAll(registered)
                        state.reading = false
                        for ((key, value) in values) {
                            val cached = state.values.getValue(key)
                            if (cached.generation != tokens.getValue(key)) continue
                            if (cached.enabled != value) changed += key to value
                            cached.enabled = value
                            cached.read = true
                        }
                        firstRead = !state.ready && state.values.values.all { it.read }
                        if (firstRead) state.ready = true
                        again = state.again
                        state.again = false
                    }
                }
                if (retired) unregister(state, registered.values.toList())
                else {
                    changed.forEach { (key, value) -> notify(state, key, value) }
                    if (firstRead && !state.edited) {
                        val watches = synchronized(this) { state.watches.toList() }
                        watches.forEach { watch -> watch.handler.post {
                            if (!state.edited &&
                                XposedHelpers.getAdditionalInstanceField(watch.helper, WATCH) === watch)
                                AirPodsLidTrigger.onPreferencesReady(watch.helper)
                        } }
                    }
                    if (registered.isNotEmpty())
                        Log.i("HyperPods/LidPopup", "popup setting observer ready build=${FeatureUiInjector.BUILD_MARK}")
                    if (again) refresh(state, force = true)
                }
            }
        }
    }

    private fun invalidate(state: State, key: String) {
        val changed = synchronized(this) {
            if (current !== state) return
            state.edited = true
            val value = state.values.getValue(key)
            value.generation++
            value.read = false
            value.enabled.also { value.enabled = false }
        }
        // Unknown after an edit is immediately closed; a slow old read cannot re-enable it.
        if (changed) notify(state, key, false)
        refresh(state, force = true)
    }

    private fun query(context: Context, key: String): Boolean {
        for (pkg in BluetoothHooks.MODULE_PACKAGES) {
            try {
                context.contentResolver.query(uri(pkg, key), null, null, null, null)?.use {
                    if (it.moveToFirst()) return it.getString(0).toBoolean()
                }
            } catch (_: Exception) { }
        }
        return false
    }

    private fun notify(state: State, key: String, value: Boolean) {
        val watches = synchronized(this) {
            if (current !== state) return
            state.watches.toList()
        }
        watches.forEach { watch ->
            watch.handler.post {
                if (XposedHelpers.getAdditionalInstanceField(watch.helper, WATCH) !== watch) return@post
                if (key == LidPopupPreferences.FEATURE_ID)
                    AirPodsLidTrigger.onPopupPreferenceChanged(watch.helper, value)
                else AirPodsLidTrigger.onIslandPreferenceChanged(watch.helper,
                    value && SystemEnhancementGate.isEnabled(state.context))
            }
        }
    }

    fun install(helper: Any, context: Context, handler: Handler) {
        if (XposedHelpers.getAdditionalInstanceField(helper, WATCH) != null) return
        val state = state(context)
        lateinit var watch: Watch
        val remove: () -> Unit = {}
        watch = Watch(state, helper, handler, remove)
        XposedHelpers.setAdditionalInstanceField(helper, WATCH, watch)
        synchronized(this) { state.watches.add(watch) }
        refresh(state)
    }

    fun uninstall(helper: Any) {
        val watch = XposedHelpers.removeAdditionalInstanceField(helper, WATCH) as? Watch ?: return
        watch.removeAccessListener()
        val shouldDispose = synchronized(this) {
            watch.state.watches.remove(watch)
            (current === watch.state && watch.state.watches.isEmpty()).also {
                if (it) current = null
            }
        }
        if (shouldDispose) dispose(watch.state)
    }

    private fun dispose(state: State) {
        val observers = synchronized(this) { state.observers.values.toList().also { state.observers.clear() } }
        val watches = synchronized(this) { state.watches.toList().also { state.watches.clear() } }
        watches.forEach { watch ->
            watch.removeAccessListener()
            if (XposedHelpers.getAdditionalInstanceField(watch.helper, WATCH) === watch)
                XposedHelpers.removeAdditionalInstanceField(watch.helper, WATCH)
        }
        unregister(state, observers)
    }

    private fun unregister(state: State, observers: List<ContentObserver>) {
        if (observers.isEmpty()) return
        execute {
            observers.forEach { observer ->
                runCatching { state.context.contentResolver.unregisterContentObserver(observer) }
            }
        }
    }

    internal fun resetForTest() {
        val retired = synchronized(this) { current.also { current = null } }
        retired?.let(::dispose)
        refreshExecutorForTest = null
    }

    private fun uri(pkg: String, key: String) = Uri.parse("content://$pkg.vendor/$key")
}
