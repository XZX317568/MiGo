package me.hyperpods.bridge.xposed

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import com.miui.circulate.world.headset.ui.HeadsetSelectItemView
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.io.File
import java.time.Duration
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "zh-rCN-w360dp-h720dp-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NativeHubControlCardTest {
    private val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
    private val audio = activity.applicationContext.getSystemService(AudioManager::class.java)
    private val address = "00:11:22:33:44:55"
    private val mounts = mutableListOf<NativeHubCardMount>()
    private val roots = mutableListOf<View>()
    private val owners = mutableListOf<Any>()
    private var noise = 3
    private val commands = mutableListOf<Int>()
    private inner class Api : IAirPodsControl.Default() {
        private val binder: android.os.IBinder by lazy { android.os.Binder().apply {
            attachInterface(this@Api, NativeUiSnapshotTransaction.DESCRIPTOR)
        } }
        override fun asBinder(): android.os.IBinder = binder
        override fun getUiSnapshot() = ControlUiSnapshotCodec.encode(snapshot())
        override fun setExtendedConfigJson(json: String): Int {
            val edit = org.json.JSONObject(json)
            if (edit.getString("address") != address || edit.getLong("session") != 7L) return AirPodsResult.ERR_NOT_READY
            commands += edit.getInt("mode"); noise = edit.getInt("mode"); return AirPodsResult.OK
        }
    }
    private val api = Api()
    private fun snapshot(name: String = "MiGo 离线样本", number: String = "A3049") = ControlUiSnapshot(7,
        android.os.SystemClock.elapsedRealtime(), address, true, 0,
        textValues = mapOf("device_name" to name, "model_name" to "AirPods Pro 2", "model_number" to number),
        booleanValues = mapOf("enhancement_entitled" to true, "enhancements_paused" to false, "battery_left_charging" to true),
        intValues = mapOf("noise_mode" to noise, "battery_left" to 63, "battery_right" to 81, "battery_case" to -1))
    private fun idle(ms: Long = 0) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun field(name: String) = CirculateInjector::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun call(name: String, vararg args: Any?) = CirculateInjector::class.java.declaredMethods.single { it.name == name }
        .apply { isAccessible = true }.invoke(CirculateInjector, *args)

    /** Known ROM id roles; all contents are actual Android views and packaged module drawables. */
    private val hostContext: Context by lazy {
        val base = activity.resources
        val aliases = object : Resources(base.assets, base.displayMetrics, base.configuration) {
            override fun getResourceEntryName(id: Int) = when (id) {
                R.id.heroProductImage -> "device_item"
                R.id.batteryLeft -> "headset_device_name"
                else -> super.getResourceEntryName(id)
            }
        }
        object : ContextWrapper(activity) {
            override fun getResources() = aliases
            override fun getPackageName() = "com.milink.service"
        }
    }
    private data class Sample(val card: LinearLayout, val slider: SeekBar, val ring: TextView, val box: View,
        val more: TextView, val modes: List<Pair<String, View>>)
    private fun sample(context: Context = hostContext, seekBar: SeekBar = SeekBar(context)): Sample {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0x88538F9B.toInt(), 0x88787974.toInt())).apply {
                cornerRadius = 36f; setStroke(1, 0x66E9FFFF)
            }
        }
        val title = TextView(context).apply { id = R.id.batteryLeft; text = "旧宿主标题" }
        val hero = android.widget.ImageView(context).apply { id = R.id.heroProductImage; setImageResource(R.drawable.pair_pro2) }
        val box = android.widget.ImageView(context).apply { tag = "large_case"; setImageResource(R.drawable.pair_pro2_case) }
        card.addView(title); card.addView(hero, LinearLayout.LayoutParams(96, 96)); card.addView(box, LinearLayout.LayoutParams(96, 96))
        val ring = TextView(context).apply { text = "响铃查找"; setOnClickListener { error("Removed find sound must never execute") } }
        card.addView(ring)
        card.addView(TextView(context).apply { text = "开启空间音频" })
        card.addView(TextView(context).apply { text = "音量" })
        val slider = seekBar.apply { max = 100 }
        card.addView(slider)
        val modes = listOf("通透", "自适应", "降噪").map { label -> label to HeadsetSelectItemView(context).apply { A.text = label; isClickable = true } }
        val section = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(context).apply { text = "噪声控制" })
            val bar = LinearLayout(context)
            modes.forEach { bar.addView(it.second, LinearLayout.LayoutParams(0, 60, 1f)) }
            addView(bar)
        }
        card.addView(section)
        val more = TextView(context).apply { text = "更多设置"; isClickable = true }
        card.addView(more)
        return Sample(card, slider, ring, box, more, modes)
    }
    private fun show(sample: Sample) {
        val screen = FrameLayout(activity).apply { setBackgroundColor(0xFF174954.toInt()) }
        screen.addView(sample.card, FrameLayout.LayoutParams(320, -2).apply { leftMargin = 20; topMargin = 24 })
        activity.setContentView(screen)
    }
    private fun mount(sample: Sample, engine: HubSpatialEngine = FakeSpatial()): NativeHubCardMount {
        if (sample.card.parent == null) show(sample)
        return requireNotNull(NativeHubCardMount.create(sample.card, snapshot(), sample.modes, { true }, engine)).also { mounts += it }
    }
    private fun body(sample: Sample) = requireNotNull(sample.card.findViewWithTag<NativeHubControlCard>(NativeHubControlCard.TAG))
    private fun texts(root: View) = NativeHubControlCard.walk(root).filterIsInstance<TextView>().map { it.text.toString() }
    private fun listener(bar: SeekBar) = XposedHelpers.getObjectField(bar, "mOnSeekBarChangeListener") as SeekBar.OnSeekBarChangeListener
    private data class HostStyle(val textGravity: Int?, val fontPadding: Boolean?,
        val groupGravity: Int?, val duplicateParentState: Boolean)
    private fun styles(s: Sample) = NativeHubControlCard.walk(s.card).associateWith { view ->
        HostStyle((view as? TextView)?.gravity, (view as? TextView)?.includeFontPadding,
            (view as? LinearLayout)?.gravity, view.isDuplicateParentStateEnabled)
    }
    private fun nonDefaultStyles(s: Sample): Map<View, HostStyle> {
        NativeHubControlCard.walk(s.card).forEach { view ->
            if (view is TextView) { view.gravity = Gravity.END or Gravity.TOP; view.includeFontPadding = true }
            if (view is LinearLayout) view.gravity = Gravity.START or Gravity.BOTTOM
            view.isDuplicateParentStateEnabled = false
        }
        return styles(s)
    }
    private fun assertStyles(expected: Map<View, HostStyle>, s: Sample) {
        assertEquals("Every original host View must regain its own style", expected, styles(s))
    }
    private fun render(view: View, filename: String, width: Int = 320, height: Int? = null) {
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height ?: 700, if (height == null) View.MeasureSpec.AT_MOST else View.MeasureSpec.EXACTLY))
        view.layout(0, 0, width, view.measuredHeight)
        NativeHubControlCard.walk(view).forEach { it.invalidate() }
        idle(32) // Let Android consume invalidations before reading its actual native display lists.
        val bitmap = Bitmap.createBitmap(width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        NativeHubControlCard.walk(view).filterIsInstance<HubVolumeFace>().singleOrNull()?.let { face ->
            var x = face.left; var y = face.top; var parent = face.parent as? View
            while (parent != null && parent !== view) { x += parent.left; y += parent.top; parent = parent.parent as? View }
            for (fraction in listOf(0.25f, 0.75f)) {
                val pixel = bitmap.getPixel(x + (face.width * fraction).toInt(), y + face.height / 2)
                val white = Color.red(pixel) > 235 && Color.green(pixel) > 235 && Color.blue(pixel) > 235
                assertEquals("$filename fill at $fraction must show actual media state ${face.state}", fraction < face.state.fraction, white)
            }
        }
        val out = File(System.getenv("HP_RENDER_EVIDENCE_DIR") ?: "build/render-evidence/hubui1").apply { mkdirs() }
        File(out, filename).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
    }
    private class FakeSpatial : HubSpatialEngine {
        var state = HubSpatialState(HubSpatialMode.IMMERSIVE, true, true)
        val writes = mutableListOf<HubSpatialMode>()
        var callback: (() -> Unit)? = null
        var subscriptions = 0
        var observeAttempts = 0
        var removals = 0
        var reads = 0
        var observeFailure: Throwable? = null
        var readFailure: RuntimeException? = null
        var removeFailure: RuntimeException? = null
        override fun read(): HubSpatialState { reads++; readFailure?.let { throw it }; return state }
        override fun write(mode: HubSpatialMode) { writes += mode }
        override fun observe(changed: () -> Unit): () -> Unit {
            observeAttempts++; observeFailure?.let { throw it }
            callback = changed; subscriptions++; return {
            callback = null; subscriptions--; removals++; removeFailure?.let { throw it }
        } }
    }

    @After fun release() {
        mounts.forEach { it.close() }
        roots.forEach { call("withdraw", it) }
        @Suppress("UNCHECKED_CAST")
        val recoveries = field("watchedRoots").get(null) as MutableMap<View, HubRowRecovery>
        roots.forEach { recoveries.remove(it)?.onViewDetachedFromWindow(it) }
        field("control").set(null, null)
        activity.setContentView(View(activity)); activity.finish()
    }

    @Test fun expandedCardHasReferenceOrderNoLargeCaseNoFindSoundAndRealHeader() {
        val s = sample(); var moreClicked = false; var hostTag: Any = Any(); s.more.tag = hostTag
        s.more.setOnClickListener { assertSame(hostTag, it.tag); moreClicked = true }
        val originalOrder = (0 until s.card.childCount).map { s.card.getChildAt(it) }
        val m = mount(s); val b = body(s)
        assertEquals(listOf("hub_device_name", null, null, "hub_volume", "hub_noise_section", "hub_spatial_section", "hub_more_settings"),
            (0 until b.childCount).map { b.getChildAt(it).tag })
        assertTrue(texts(b).containsAll(listOf("MiGo 离线样本", "63%", "81%", "–", "沉浸声", "头部追踪", "关闭")))
        assertFalse(texts(b).contains("响铃查找")); assertFalse(texts(b).contains("开启空间音频"))
        assertNull(s.box.parent); assertFalse(s.ring.hasOnClickListeners())
        assertEquals(1, NativeHubControlCard.walk(b).count { it.tag == "hub_product_pair" })
        s.more.performClick(); assertTrue(moreClicked)
        hostTag = Any(); s.more.tag = hostTag // A host refresh may update its live device object.
        m.show(snapshot("更新设备名")); assertTrue(texts(b).contains("更新设备名"))
        m.close(); assertSame(s.card, s.box.parent); assertSame(s.card, s.more.parent)
        assertSame(hostTag, s.more.tag)
        assertEquals(originalOrder, (0 until s.card.childCount).map { s.card.getChildAt(it) })
    }

    @Test fun closeAndRemountRestoreActualNonDefaultHostStylesWithoutTouchingOtherCards() {
        val s = sample(); val expected = nonDefaultStyles(s)
        val other = sample(); val otherStyles = nonDefaultStyles(other)
        show(s); render(s.card, "host-before.png")
        repeat(2) { cycle ->
            val m = mount(s); idle()
            assertEquals(Gravity.CENTER, s.more.gravity)
            s.modes.forEach { (_, view) ->
                val cell = view as HeadsetSelectItemView
                assertEquals(Gravity.CENTER, cell.gravity); assertEquals(Gravity.CENTER, cell.A.gravity)
                assertFalse(cell.A.includeFontPadding)
                assertTrue(cell.A.isDuplicateParentStateEnabled); assertTrue(cell.z.isDuplicateParentStateEnabled)
            }
            m.show(snapshot("刷新后设备名")); idle()
            assertTrue(texts(body(s)).contains("刷新后设备名"))
            assertStyles(otherStyles, other)
            m.close(); idle(); assertStyles(expected, s); assertStyles(otherStyles, other)
            render(s.card, "host-closed-$cycle.png")
        }
    }

    @Test fun volumeUsesRealRangeMuteAndChainsHostDraggingAndSystemChanges() {
        shadowOf(audio).setStreamMaxVolume(80); audio.setStreamVolume(AudioManager.STREAM_MUSIC, 40, 0)
        val s = sample(); var changed = 0; var starts = 0; var stops = 0
        val host = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, value: Int, user: Boolean) { changed++; if (user) audio.setStreamVolume(AudioManager.STREAM_MUSIC, value * 80 / 100, 0) }
            override fun onStartTrackingTouch(bar: SeekBar) { starts++ }
            override fun onStopTrackingTouch(bar: SeekBar) { stops++ }
        }
        s.slider.setOnSeekBarChangeListener(host)
        val m = mount(s); idle(); val b = body(s)
        assertEquals(100, s.slider.max); assertEquals(50, s.slider.progress); assertEquals(2, b.volumeFace.state.glyph)
        assertEquals("Readback must not replay the host's write callback", 0, changed)
        val chain = listener(s.slider); chain.onStartTrackingTouch(s.slider)
        chain.onProgressChanged(s.slider, 100, true); chain.onStopTrackingTouch(s.slider); idle()
        assertEquals(80, audio.getStreamVolume(AudioManager.STREAM_MUSIC)); assertEquals(3, b.volumeFace.state.glyph)
        assertEquals(1, starts); assertEquals(1, stops); assertTrue(changed > 0)
        s.card.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(700, View.MeasureSpec.AT_MOST))
        s.card.layout(0, 0, 320, s.card.measuredHeight)
        val track = s.slider.parent as ViewGroup
        assertTrue(track.width > 100)
        val down = android.os.SystemClock.uptimeMillis()
        for ((i, action) in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_MOVE, android.view.MotionEvent.ACTION_UP).withIndex()) {
            val event = android.view.MotionEvent.obtain(down, down + i * 10,
                action, track.width * if (i == 0) 0.1f else 0.8f, track.height / 2f, 0)
            try { assertTrue("The native volume track must accept dragging", track.dispatchTouchEvent(event)) }
            finally { event.recycle() }
        }
        idle()
        assertEquals(2, starts); assertEquals(2, stops)
        assertTrue(audio.getStreamVolume(AudioManager.STREAM_MUSIC) in 60..66)
        assertEquals(3, b.volumeFace.state.glyph)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 12, 0)
        activity.sendBroadcast(Intent("android.media.VOLUME_CHANGED_ACTION").putExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", AudioManager.STREAM_MUSIC)
            .putExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", 79))
        idle(); assertEquals(1, b.volumeFace.state.glyph); assertEquals(15, s.slider.progress)
        shadowOf(audio).setIsStreamMute(AudioManager.STREAM_MUSIC, true)
        activity.sendBroadcast(Intent("android.media.STREAM_MUTE_CHANGED_ACTION")); idle()
        assertEquals(0, b.volumeFace.state.glyph); assertEquals(0f, b.volumeFace.state.fraction, 0f)
        m.close(); assertSame(host, listener(s.slider))
        val stale = b.volumeFace.state; audio.setStreamVolume(AudioManager.STREAM_MUSIC, 70, 0)
        activity.sendBroadcast(Intent("android.media.VOLUME_CHANGED_ACTION")); idle(); assertEquals(stale, b.volumeFace.state)
    }

    @Test fun spatialSegmentsWaitForReadbackTrackExternalChangesAndRelease() {
        val engine = FakeSpatial(); val s = sample(); val m = mount(s, engine); idle()
        val cells = body(s).spatialCells
        assertEquals(1, engine.subscriptions); assertTrue(cells[0].isSelected)
        cells[1].performClick(); assertEquals(listOf(HubSpatialMode.TRACKED), engine.writes)
        assertTrue("An accepted write is not a successful mode", cells[0].isSelected); assertFalse(cells[1].isSelected)
        engine.state = HubSpatialState(HubSpatialMode.TRACKED, true, true); engine.callback!!(); idle()
        assertTrue(cells[1].isSelected)
        cells[0].performClick(); assertEquals(HubSpatialMode.IMMERSIVE, engine.writes.last())
        assertTrue("Immersive also waits for real readback", cells[1].isSelected)
        engine.state = HubSpatialState(HubSpatialMode.OFF, true, false, "系统没有耳机追踪器"); engine.callback!!(); idle()
        assertTrue(cells[2].isSelected); assertFalse(cells[1].isEnabled)
        cells[2].performClick(); assertEquals(HubSpatialMode.OFF, engine.writes.last())
        s.card.visibility = View.GONE; s.card.viewTreeObserver.dispatchOnGlobalLayout(); idle()
        assertEquals(0, engine.subscriptions)
        s.card.visibility = View.VISIBLE; s.card.viewTreeObserver.dispatchOnGlobalLayout(); idle()
        assertEquals(1, engine.subscriptions)
        m.close(); assertEquals(0, engine.subscriptions); assertNull(engine.callback)
    }

    private fun replayFailedObservation(failure: Throwable) {
        ShadowToast.reset()
        val engine = FakeSpatial().apply { observeFailure = failure }
        val s = sample(); var moreClicks = 0; s.more.setOnClickListener { moreClicks++ }
        val m = mount(s, engine); idle(); val cells = body(s).spatialCells
        assertEquals(1, engine.observeAttempts); assertEquals(1, ShadowToast.shownToastCount())
        assertEquals(failure.message, ShadowToast.getTextOfLatestToast())
        val initialReads = engine.reads
        repeat(12) { index ->
            val mode = HubSpatialMode.entries[index % 3]
            engine.state = HubSpatialState(mode, true, true)
            m.show(snapshot("同屏刷新 $index")); idle(1600)
            assertTrue(cells[index % 3].isSelected)
            assertEquals(1, cells.count { it.isSelected })
            assertEquals(1, engine.observeAttempts); assertEquals(1, ShadowToast.shownToastCount())
            assertEquals(0, engine.subscriptions); assertNull(engine.callback)
        }
        assertTrue("Polling must still read static spatial state", engine.reads >= initialReads + 12)
        assertTrue(texts(body(s)).contains("同屏刷新 11"))
        s.more.performClick(); assertEquals(1, moreClicks)
        s.modes.last().second.isSelected = true; m.show(snapshot()); idle()
        assertTrue(s.modes.last().second.isSelected)
        shadowOf(audio).setStreamMaxVolume(80); audio.setStreamVolume(AudioManager.STREAM_MUSIC, 40, 0)
        activity.sendBroadcast(Intent("android.media.VOLUME_CHANGED_ACTION")); idle()
        assertEquals(0.5f, body(s).volumeFace.state.fraction, 0.001f)
        fun reopen() {
            s.card.visibility = View.GONE; s.card.viewTreeObserver.dispatchOnGlobalLayout(); idle()
            assertEquals(0, engine.subscriptions); assertNull(engine.callback)
            s.card.visibility = View.VISIBLE; s.card.viewTreeObserver.dispatchOnGlobalLayout(); idle()
        }
        reopen() // A still-missing ROM interface gets one new chance, not an endless retry loop.
        repeat(4) { m.show(snapshot()); idle(1600) }
        assertEquals(2, engine.observeAttempts); assertEquals(2, ShadowToast.shownToastCount())
        engine.observeFailure = null
        m.show(snapshot()); idle(); assertEquals(2, engine.observeAttempts)
        reopen() // A later visible period may recover normally.
        assertEquals(3, engine.observeAttempts); assertEquals(1, engine.subscriptions)
        repeat(4) { m.show(snapshot()); idle(1600) }
        assertEquals(3, engine.observeAttempts); assertEquals(1, engine.subscriptions)
        assertEquals(2, ShadowToast.shownToastCount())
        engine.state = HubSpatialState(HubSpatialMode.TRACKED, true, true); engine.callback!!(); idle()
        assertTrue(cells[1].isSelected)
        m.close(); idle()
        assertEquals(0, engine.subscriptions); assertNull(engine.callback); assertEquals(1, engine.removals)
        val readsAtClose = engine.reads
        m.show(snapshot()); idle(3000)
        assertEquals(readsAtClose, engine.reads); assertEquals(3, engine.observeAttempts)
        assertEquals(2, ShadowToast.shownToastCount())
    }

    @Test fun missingObservationInterfaceRetriesOnlyAfterVisibilityEdgeAndRecovers() {
        replayFailedObservation(NoSuchMethodException("ROM spatial listener missing"))
    }

    @Test fun brokenObservationLinkageRetriesOnlyAfterVisibilityEdgeAndRecovers() {
        replayFailedObservation(NoClassDefFoundError("ROM spatial listener class missing"))
    }

    @Test fun listenerlessPercentageSliderReturnsToNativeWithoutReadbackWrites() {
        shadowOf(audio).setStreamMaxVolume(80); audio.setStreamVolume(AudioManager.STREAM_MUSIC, 40, 0)
        val s = sample(); val thumb = s.slider.thumb; val progressDrawable = s.slider.progressDrawable
        val m = mount(s); idle()
        assertEquals(40, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
        m.close(); idle()
        assertEquals(0, s.slider.min); assertEquals(100, s.slider.max); assertEquals(50, s.slider.progress)
        assertNull(XposedHelpers.getObjectField(s.slider, "mOnSeekBarChangeListener"))
        assertSame(thumb, s.slider.thumb); assertSame(progressDrawable, s.slider.progressDrawable)
        assertEquals("Closing must not write the media stream", 40, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
        val next = mount(s); idle()
        listener(s.slider).onProgressChanged(s.slider, s.slider.max, true); idle()
        assertEquals(80, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
        next.close(); assertEquals(100, s.slider.max); assertEquals(100, s.slider.progress)
    }

    @Test fun hostReinstalledListenerAndRangeSurviveRefreshAndWithdrawal() {
        shadowOf(audio).setStreamMaxVolume(80); audio.setStreamVolume(AudioManager.STREAM_MUSIC, 40, 0)
        val s = sample(); val m = mount(s); idle(); var changes = 0
        val host = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, value: Int, user: Boolean) { changes++ }
            override fun onStartTrackingTouch(bar: SeekBar) = Unit
            override fun onStopTrackingTouch(bar: SeekBar) = Unit
        }
        s.slider.setOnSeekBarChangeListener(host); s.slider.min = 10; s.slider.max = 210
        changes = 0; m.show(snapshot()); idle()
        assertEquals("Readback must not call a newly installed host listener", 0, changes)
        assertEquals(110, s.slider.progress)
        m.close(); assertSame(host, listener(s.slider)); assertEquals(10, s.slider.min); assertEquals(210, s.slider.max)
        s.slider.progress = 150; assertEquals(1, changes)
        assertEquals(40, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
    }

    @Test fun missingSpatialDrawableRollsBackPartlyMovedHostViewsAndCallbacks() {
        val base = activity.resources
        val resources = object : Resources(base.assets, base.displayMetrics, base.configuration) {
            override fun getDrawable(id: Int, theme: Theme?): android.graphics.drawable.Drawable {
                if (id == R.drawable.hp_hub_spatial_tracking) throw Resources.NotFoundException("Injected missing spatial drawable")
                return super.getDrawable(id, theme)
            }
        }
        val module = object : ContextWrapper(activity) {
            override fun getResources() = resources
        }
        val context = object : ContextWrapper(hostContext) {
            override fun createPackageContext(name: String, flags: Int): Context = module
        }
        val s = sample(context); val expected = nonDefaultStyles(s); show(s)
        val order = (0 until s.card.childCount).map { s.card.getChildAt(it) }
        val parents = s.modes.map { it.second.parent }; val params = s.modes.map { it.second.layoutParams }
        var clicks = 0; s.more.setOnClickListener { clicks++ }; val tag = Any(); s.more.tag = tag
        assertNull(NativeHubCardMount.create(s.card, snapshot(), s.modes, { true }, FakeSpatial()))
        idle(); assertEquals(order, (0 until s.card.childCount).map { s.card.getChildAt(it) })
        assertStyles(expected, s)
        s.modes.forEachIndexed { i, pair -> assertSame(parents[i], pair.second.parent); assertSame(params[i], pair.second.layoutParams) }
        assertTrue(s.ring.hasOnClickListeners()); s.more.performClick(); assertEquals(1, clicks); assertSame(tag, s.more.tag)
        assertNull(s.card.findViewWithTag<View>(NativeHubControlCard.TAG))
    }

    @Test fun failedInitialVolumeRepaintRestoresHostAndLeavesNoQueuedListener() {
        shadowOf(audio).setStreamMaxVolume(80); audio.setStreamVolume(AudioManager.STREAM_MUSIC, 40, 0)
        val slider = object : SeekBar(hostContext) {
            var fail = false
            override fun setProgress(value: Int) {
                if (fail) { fail = false; throw IllegalStateException("Injected initial volume repaint failure") }
                super.setProgress(value)
            }
        }
        val s = sample(seekBar = slider); val expected = nonDefaultStyles(s); show(s)
        val order = (0 until s.card.childCount).map { s.card.getChildAt(it) }
        val thumb = slider.thumb; val engine = FakeSpatial(); slider.fail = true
        assertNull(NativeHubCardMount.create(s.card, snapshot(), s.modes, { true }, engine))
        idle(3000)
        assertEquals(order, (0 until s.card.childCount).map { s.card.getChildAt(it) })
        assertStyles(expected, s)
        assertEquals(100, slider.max); assertSame(thumb, slider.thumb)
        assertNull(XposedHelpers.getObjectField(slider, "mOnSeekBarChangeListener"))
        assertEquals(0, engine.subscriptions); assertTrue(s.ring.hasOnClickListeners())
        assertEquals(40, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
        val next = mount(s, engine); idle(); assertEquals(1, engine.subscriptions); next.close()
        assertStyles(expected, s)
    }

    @Test fun spatialReadFailureDisablesOnlySpatialCellsAndRecoversOnReadback() {
        val engine = FakeSpatial().apply { readFailure = IllegalArgumentException("Ambiguous ROM method") }
        val s = sample(); val m = mount(s, engine); idle(); val cells = body(s).spatialCells
        assertTrue(cells.all { !it.isEnabled && !it.isSelected })
        s.modes.last().second.isSelected = true; m.show(snapshot()); assertTrue(s.modes.last().second.isSelected)
        engine.readFailure = null; engine.callback!!(); idle()
        assertTrue(cells[0].isSelected); assertTrue(cells[1].isEnabled)
    }

    @Test fun spatialRemovalFailureStillRestoresOriginalHostAndCanRemount() {
        val s = sample(); val order = (0 until s.card.childCount).map { s.card.getChildAt(it) }
        val engine = FakeSpatial().apply { removeFailure = IllegalStateException("ROM unregister failed") }
        val m = mount(s, engine); idle(); m.close(); idle()
        assertEquals(0, engine.subscriptions); assertEquals(order, (0 until s.card.childCount).map { s.card.getChildAt(it) })
        assertTrue(s.ring.hasOnClickListeners()); assertNull(s.card.findViewWithTag<View>(NativeHubControlCard.TAG))
        engine.removeFailure = null; val next = mount(s, engine); idle(); assertEquals(1, engine.subscriptions); next.close()
    }

    @Test fun realWindowHookMountsRebuildsAndKeepsNoiseBinderCallbacks() {
        SystemEnhancementGateFixture.enable(activity); SupportLeaseFixture.resetHost(); SupportLeaseFixture.grant(address)
        field("control").set(null, api)
        (field("installed").get(null) as java.util.concurrent.atomic.AtomicBoolean).set(false)
        CirculateInjector.install()
        val s = sample(); show(s); roots += s.card
        class Properties { fun getString(key: String, default: String) = if (key == "bluetooth_mac") address else default }
        class Device(@JvmField val deviceProperties: Properties)
        val owner = xe.t(s.card, Device(Properties())); owners += owner; NativeHubArt.refresh(s.card, owner, api)
        val method = Class.forName("android.view.WindowManagerImpl").getDeclaredMethod("addView", View::class.java, ViewGroup.LayoutParams::class.java)
        assertTrue("The production Service addView hook must be installed", XposedBridge.hooks.containsKey(method))
        XposedBridge.invokeHookedWithOriginal(method, activity.getSystemService(Context.WINDOW_SERVICE),
            arrayOf(s.card, WindowManager.LayoutParams().apply { type = WindowManager.LayoutParams::class.java.getField("TYPE_STATUS_BAR_SUB_PANEL").getInt(null) })) { _, _ -> null }
        idle(300)
        val first = body(s)
        val adaptive = (s.modes[1].second as HeadsetSelectItemView).z
        val effectiveIcon = adaptive.drawable
        adaptive.setImageResource(R.drawable.ic_mode_anc) // What the ROM's setToolIcon repaint does.
        call("applyCellIcon", hostContext, "自适应", s.modes[1].second)
        assertSame("Host repaint must restore the effective native adaptive selector", effectiveIcon, adaptive.drawable)
        s.modes.last().second.performClick(); assertEquals(1, commands.last())
        noise = 2; idle(1600); call("mirrorOnce", s.card); assertTrue(s.modes.first().second.isSelected)
        // ROM replaces the body with a fresh view tree. Existing root recovery must use those slots.
        val replacement = sample()
        s.card.removeAllViews()
        while (replacement.card.childCount > 0) {
            val child = replacement.card.getChildAt(0); replacement.card.removeView(child); s.card.addView(child)
        }
        call("attachTo", s.card, hostContext, "host-refresh")
        val next = body(s); assertNotSame(first, next)
        assertFalse(texts(s.card).contains("响铃查找")); assertFalse(texts(s.card).contains("开启空间音频"))
        assertNull(replacement.box.parent); assertFalse(replacement.ring.hasOnClickListeners())
        replacement.modes.last().second.performClick(); assertEquals(1, commands.last())
        call("attachTo", s.card, hostContext, "again")
        assertSame(next, body(s))
        call("withdraw", s.card)
        assertNull(s.card.findViewWithTag<View>(NativeHubControlCard.TAG))
        assertTrue("A rebuilt other-device card keeps its original find-sound listener", replacement.ring.hasOnClickListeners())
    }

    @Test fun actualViewsRenderFourVolumeStatesAndAdaptiveBothStatesWithoutGeometryShift() {
        shadowOf(audio).setStreamMaxVolume(80)
        val s = sample(); val m = mount(s); idle()
        val b = body(s)
        var geometry: List<Int>? = null
        for ((name, value) in listOf("mute" to 0, "low" to 10, "mid" to 40, "high" to 80)) {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, value, 0)
            shadowOf(audio).setIsStreamMute(AudioManager.STREAM_MUSIC, name == "mute")
            noise = if (name == "low") 2 else 3
            s.modes.forEach { (label, cell) -> NativeHubControlCard.selectCell(cell, NoiseRowLabels.modeFor(label) == noise) }
            m.show(snapshot())
            val expected = listOf("mute", "low", "mid", "high").indexOf(name)
            assertEquals("$name actual media state=${b.volumeFace.state}", expected, b.volumeFace.state.glyph)
            assertEquals(if (name == "mute") 0f else value / 80f, b.volumeFace.state.fraction, 0.001f)
            render(s.card.parent as View, "card-$name.png", 360, 700)
            val frame = listOf(b.volumeFace.left, b.volumeFace.top, b.volumeFace.width, b.volumeFace.height,
                s.modes[1].second.left, s.modes[1].second.top, s.modes[1].second.width, s.modes[1].second.height)
            if (geometry == null) geometry = frame else assertEquals(geometry, frame)
            assertTrue("The full body must fit this native sample", s.card.height in 540..680)
        }
        val module = activity
        for (selected in listOf(false, true)) {
            val glyph = requireNotNull(loadHubAdaptiveIcon(module, true)).apply { state = if (selected) intArrayOf(android.R.attr.state_selected) else intArrayOf() }
            val image = android.widget.ImageView(activity).apply { setImageDrawable(glyph); isSelected = selected; setBackgroundColor(0xFF365C66.toInt()) }
            image.measure(View.MeasureSpec.makeMeasureSpec(140, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(140, View.MeasureSpec.EXACTLY)); image.layout(0, 0, 140, 140)
            // render() intentionally exercises the drawable on an Android ImageView, not a re-drawn symbol.
            render(image, "adaptive-${if (selected) "on" else "off"}.png", 140, 140)
        }
    }
}
