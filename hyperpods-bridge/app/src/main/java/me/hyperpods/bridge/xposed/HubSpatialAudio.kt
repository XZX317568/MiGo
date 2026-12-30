package me.hyperpods.bridge.xposed

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.Spatializer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Toast
import java.lang.ref.WeakReference
import java.lang.reflect.Proxy
import java.util.concurrent.Executor

internal enum class HubSpatialMode { IMMERSIVE, TRACKED, OFF }
internal data class HubSpatialState(val mode: HubSpatialMode?, val writable: Boolean,
    val trackingSupported: Boolean, val reason: String? = null)

/** Real system renderer contract; unrelated to MiGo's recognition-only head-gesture sensors. */
internal interface HubSpatialEngine {
    fun read(): HubSpatialState
    fun write(mode: HubSpatialMode)
    fun observe(changed: () -> Unit): () -> Unit
}

/** Runs in the Milink host UID. Never changes permissions, audio routes or the module protocol. */
internal class AndroidHubSpatialEngine(private val context: Context, private val address: String) : HubSpatialEngine {
    private val audio = requireNotNull(context.getSystemService(AudioManager::class.java))
    private val media = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
    private fun permission() = context.checkSelfPermission("android.permission.MODIFY_DEFAULT_AUDIO_EFFECTS") == PackageManager.PERMISSION_GRANTED
    @androidx.annotation.RequiresApi(32)
    private fun spatializer(): Spatializer = audio.spatializer
    @androidx.annotation.RequiresApi(32)
    private fun invoke(name: String, vararg args: Any?): Any? {
        val engine = spatializer()
        val method = engine.javaClass.methods.single { it.name == name && it.parameterCount == args.size }
        return method.invoke(engine, *args)
    }
    private fun target(): AudioDeviceInfo? {
        if (Build.VERSION.SDK_INT < 33) return null
        return audio.getAudioDevicesForAttributes(media).singleOrNull {
            it.address.equals(address, true) && it.type in setOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET)
        }
    }
    private fun attributes(device: AudioDeviceInfo): Any {
        val cls = Class.forName("android.media.AudioDeviceAttributes")
        return cls.getConstructor(AudioDeviceInfo::class.java).newInstance(device)
    }
    override fun read(): HubSpatialState {
        if (Build.VERSION.SDK_INT < 33) return HubSpatialState(null, false, false, "此系统不支持可核实的空间音频控制")
        if (!permission()) return HubSpatialState(null, false, false, "宿主缺少空间音频控制权限")
        return try {
            val device = target() ?: return HubSpatialState(null, false, false, "媒体输出未在此耳机上")
            val spatial = spatializer()
            val mode = if (!spatial.isEnabled) HubSpatialMode.OFF else
                if ((invoke("getHeadTrackingMode") as Int) > 0) HubSpatialMode.TRACKED else HubSpatialMode.IMMERSIVE
            val available = invoke("isAvailableForDevice", attributes(device)) as Boolean
            val modes = invoke("getSupportedHeadTrackingModes") as List<*>
            val tracker = modes.contains(1) && (invoke("hasHeadTracker", attributes(device)) as Boolean)
            HubSpatialState(mode, available, tracker,
                if (!available) "系统空间音频引擎不支持此耳机" else if (!tracker) "系统未提供此耳机的头部追踪器" else null)
        } catch (e: ReflectiveOperationException) {
            HubSpatialState(null, false, false, "宿主空间音频接口不可用：${e.cause?.javaClass?.simpleName ?: e.javaClass.simpleName}")
        } catch (e: SecurityException) {
            HubSpatialState(null, false, false, "宿主空间音频调用被系统拒绝")
        }
    }
    override fun write(mode: HubSpatialMode) {
        if (Build.VERSION.SDK_INT < 33) throw UnsupportedOperationException("此系统不支持可核实的空间音频控制")
        val state = read()
        check(state.writable && (mode != HubSpatialMode.TRACKED || state.trackingSupported)) { state.reason ?: "空间音频不可用" }
        if (mode == HubSpatialMode.OFF) invoke("setEnabled", false)
        else {
            val modes = invoke("getSupportedHeadTrackingModes") as List<*>
            if (modes.isNotEmpty()) invoke("setDesiredHeadTrackingMode", if (mode == HubSpatialMode.TRACKED) 1 else -1)
            invoke("setEnabled", true)
        }
    }
    override fun observe(changed: () -> Unit): () -> Unit {
        val handler = Handler(Looper.getMainLooper())
        val routes = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = changed()
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = changed()
        }
        audio.registerAudioDeviceCallback(routes, handler)
        val removers = mutableListOf<() -> Unit>({ audio.unregisterAudioDeviceCallback(routes) })
        if (Build.VERSION.SDK_INT >= 33 && permission()) {
            val executor = Executor { handler.post(it) }
            val spatial = spatializer()
            val state = object : Spatializer.OnSpatializerStateChangedListener {
                override fun onSpatializerEnabledChanged(s: Spatializer, enabled: Boolean) = changed()
                override fun onSpatializerAvailableChanged(s: Spatializer, available: Boolean) = changed()
            }
            try {
                spatial.addOnSpatializerStateChangedListener(executor, state)
                removers += { spatial.removeOnSpatializerStateChangedListener(state) }
                for (suffix in listOf("HeadTrackingModeChanged", "HeadTrackerAvailable")) {
                    val type = Class.forName("android.media.Spatializer\$On${suffix}Listener")
                    val proxy = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { self, method, args ->
                        when (method.name) {
                            "hashCode" -> System.identityHashCode(self)
                            "equals" -> self === args?.firstOrNull()
                            "toString" -> "MiGoHubSpatialListener"
                            else -> { changed(); null }
                        }
                    }
                    spatial.javaClass.getMethod("addOn${suffix}Listener", Executor::class.java, type).invoke(spatial, executor, proxy)
                    removers += { spatial.javaClass.getMethod("removeOn${suffix}Listener", type).invoke(spatial, proxy) }
                }
            } catch (e: Exception) {
                removers.asReversed().forEach { it() }
                throw IllegalStateException("空间音频状态监听不可用", e)
            }
        }
        return { removers.asReversed().forEach { it() } }
    }
}

/** Selection always comes from readback. An accepted setter does not light up a segment. */
internal class HubSpatialAudio(root: View, cells: List<View>, private val engine: HubSpatialEngine,
    private val owns: () -> Boolean) {
    private val rootRef = WeakReference(root)
    private val cells = cells.map(::WeakReference)
    private val handler = Handler(Looper.getMainLooper())
    private var unsubscribe: (() -> Unit)? = null
    private var pending: HubSpatialMode? = null
    private var closed = false
    private val refreshTask = Runnable { refresh() }
    private val confirm = Runnable {
        val requested = pending ?: return@Runnable
        pending = null
        if (!closed && owns()) {
            if (engine.read().mode != requested) message("空间音频未生效，请检查系统能力与播放内容")
            refresh()
        }
    }
    private val visibility = PageVisibilityWake(refresh = { start() }, hidden = { stop() })
    init {
        this.cells.forEachIndexed { i, ref -> ref.get()?.setOnClickListener { select(HubSpatialMode.entries[i]) } }
        visibility.observe(root); refresh()
    }
    fun refresh() {
        if (closed || !owns()) return
        visibility.resume()
        val state = engine.read()
        cells.forEachIndexed { i, ref -> ref.get()?.let { cell ->
            val mode = HubSpatialMode.entries[i]
            cell.isEnabled = state.writable && (mode != HubSpatialMode.TRACKED || state.trackingSupported)
            cell.alpha = if (cell.isEnabled || mode == state.mode) 1f else 0.45f
            NativeHubControlCard.selectCell(cell, mode == state.mode)
            androidx.core.view.ViewCompat.setStateDescription(cell,
                if (pending == mode && state.mode != mode) "正在等待系统确认" else if (!cell.isEnabled) state.reason else null)
        } }
        if (state.mode == pending) { pending = null; handler.removeCallbacks(confirm) }
    }
    private fun select(mode: HubSpatialMode) {
        if (closed || !owns()) return
        try {
            engine.write(mode); pending = mode
            refresh(); handler.removeCallbacks(confirm)
            if (pending != null) handler.postDelayed(confirm, 2000)
        } catch (e: Exception) {
            pending = null; message(e.cause?.message ?: e.message ?: "空间音频控制失败"); refresh()
        }
    }
    private fun message(text: String) { rootRef.get()?.let { Toast.makeText(it.context, text, Toast.LENGTH_SHORT).show() } }
    private fun start() {
        if (closed || unsubscribe != null || !owns()) return
        try { unsubscribe = engine.observe { handler.removeCallbacks(refreshTask); handler.post(refreshTask) } }
        catch (e: Exception) { message(e.message ?: "空间音频监听失败") }
    }
    private fun stop() { unsubscribe?.invoke(); unsubscribe = null; handler.removeCallbacks(refreshTask); handler.removeCallbacks(confirm); pending = null }
    fun close() { if (!closed) { closed = true; stop(); visibility.clear(); cells.forEach { it.get()?.setOnClickListener(null) } } }
}
