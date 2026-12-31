package me.hyperpods.bridge.xposed

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.SeekBar
import de.robv.android.xposed.XposedHelpers
import java.lang.ref.WeakReference
import me.hyperpods.bridge.R

/** The source is the media stream, not SeekBar's (possibly percentage-based) host range. */
internal data class HubVolumeState(val volume: Int, val min: Int, val max: Int, val muted: Boolean) {
    val fraction: Float get() = if (muted || max <= min) 0f else
        (volume - min).coerceIn(0, max - min).toFloat() / (max - min)
    val glyph: Int get() = when {
        muted || volume <= min || max <= min -> 0
        (volume - min).toLong() * 3 <= (max - min).toLong() -> 1
        (volume - min).toLong() * 3 <= (max - min).toLong() * 2 -> 2
        else -> 3
    }
}

/** Draw-only overlay. Touch, keyboard, accessibility and the host's listener stay on its SeekBar. */
internal class HubVolumeFace(context: Context, module: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val clip = Path()
    private val icons = intArrayOf(R.drawable.hp_hub_volume_mute, R.drawable.hp_hub_volume_low,
        R.drawable.hp_hub_volume_mid, R.drawable.hp_hub_volume_high).map {
        requireNotNull(module.getDrawable(it)).mutate()
    }
    var state = HubVolumeState(0, 0, 0, true)
        set(value) { if (field != value) { field = value; invalidate() } }

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO; isClickable = false }
    override fun onDraw(canvas: Canvas) {
        val d = resources.displayMetrics.density
        val trackHeight = 20 * d
        rect.set(0f, (height - trackHeight) / 2, width.toFloat(), (height + trackHeight) / 2)
        clip.reset(); clip.addRoundRect(rect, trackHeight / 2, trackHeight / 2, Path.Direction.CW)
        paint.color = 0x30FFFFFF
        canvas.drawRoundRect(rect, trackHeight / 2, trackHeight / 2, paint)
        val icon = icons[state.glyph]
        val size = (22 * d).toInt()
        val x = if (layoutDirection == LAYOUT_DIRECTION_RTL) width - (12 * d).toInt() - size else (12 * d).toInt()
        val y = (height - size) / 2
        icon.setBounds(x, y, x + size, y + size)
        icon.setTint(Color.WHITE); icon.draw(canvas)
        canvas.save(); canvas.clipPath(clip)
        val fill = width * state.fraction
        if (layoutDirection == LAYOUT_DIRECTION_RTL) canvas.clipRect(width - fill, 0f, width.toFloat(), height.toFloat())
        else canvas.clipRect(0f, 0f, fill, height.toFloat())
        paint.color = Color.WHITE; canvas.drawRect(rect, paint)
        icon.setTint(0xFF565858.toInt()); icon.draw(canvas)
        canvas.restore()
    }
}

/** A visible card owns exactly one removable observation; no service, poller or permission change. */
internal class HubMediaVolume(root: View, slider: SeekBar, face: HubVolumeFace) {
    private val rootRef = WeakReference(root)
    private val sliderRef = WeakReference(slider)
    private val faceRef = WeakReference(face)
    private val context = root.context.applicationContext ?: root.context
    private val audio = requireNotNull(context.getSystemService(AudioManager::class.java))
    private val handler = Handler(Looper.getMainLooper())
    private var observing = false
    private var closed = false
    private var synchronizing = false
    private var original = listener(slider)
    private val thumb = slider.thumb
    private val progressDrawable = slider.progressDrawable
    private val background = slider.background
    private val padding = intArrayOf(slider.paddingLeft, slider.paddingTop, slider.paddingRight, slider.paddingBottom)
    private val thumbOffset = slider.thumbOffset
    private val tick = slider.tickMark
    private val update = Runnable { sync() }
    private val observer = object : ContentObserver(handler) { override fun onChange(selfChange: Boolean) = requestSync() }
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            val stream = intent?.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1) ?: -1
            if (stream == -1 || stream == AudioManager.STREAM_MUSIC) requestSync()
        }
    }
    private val wrapper = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
            // A readback repaint is not a new host write. Native host updates still delegate.
            if (!synchronizing) original?.onProgressChanged(bar, progress, fromUser)
            if (fromUser && !closed) {
                if (original == null) try {
                    val min = audio.getStreamMinVolume(AudioManager.STREAM_MUSIC)
                    val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    val fraction = if (bar.max <= bar.min) 0f else
                        (progress - bar.min).coerceIn(0, bar.max - bar.min).toFloat() / (bar.max - bar.min)
                    audio.setStreamVolume(AudioManager.STREAM_MUSIC, min + (fraction * (max - min)).toInt(), 0)
                }
                catch (e: SecurityException) {
                    android.util.Log.w("HyperPods/HubVolume", "Host media volume write denied", e)
                    android.widget.Toast.makeText(context, "系统拒绝音量调节", android.widget.Toast.LENGTH_SHORT).show()
                }
                // Read what was actually applied, including safe/fixed-volume restrictions.
                requestSync()
            }
        }
        override fun onStartTrackingTouch(bar: SeekBar) { original?.onStartTrackingTouch(bar) }
        override fun onStopTrackingTouch(bar: SeekBar) { original?.onStopTrackingTouch(bar); requestSync() }
    }
    private val visibility = PageVisibilityWake(refresh = { start() }, hidden = { stop() })

    init {
        try { style(slider); slider.setOnSeekBarChangeListener(wrapper); visibility.observe(root); sync() }
        catch (e: RuntimeException) { close(); throw e }
    }

    private fun style(bar: SeekBar) {
        bar.thumb = null; bar.tickMark = null; bar.progressDrawable = ColorDrawable(Color.TRANSPARENT)
        bar.background = null; bar.setPadding(0, 0, 0, 0); bar.thumbOffset = 0
    }
    fun refresh() {
        if (closed) return
        val bar = sliderRef.get() ?: return
        // The ROM may reinstall its listener during setHeadsetInfo. Keep that new callback too.
        val live = listener(bar)
        if (live !== wrapper) { original = live; bar.setOnSeekBarChangeListener(wrapper) }
        style(bar); visibility.resume(); sync()
    }
    fun sync() {
        if (closed) return
        val bar = sliderRef.get() ?: return
        val min = audio.getStreamMinVolume(AudioManager.STREAM_MUSIC)
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val value = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        val state = HubVolumeState(value, min, max, audio.isStreamMute(AudioManager.STREAM_MUSIC))
        faceRef.get()?.state = state
        // Never borrow the stream's range, even without a listener: the ROM may install one later.
        // Both our fallback writes and readback map through the host's live, valid range.
        val actualFraction = if (max <= min) 0f else (value - min).coerceIn(0, max - min).toFloat() / (max - min)
        val position = bar.min + (actualFraction * (bar.max - bar.min)).toInt()
        if (bar.progress != position) {
            synchronizing = true
            try { bar.progress = position } finally { synchronizing = false }
        }
    }
    private fun requestSync() { if (!closed) { handler.removeCallbacks(update); handler.post(update) } }
    private fun start() {
        if (closed || observing) return
        try {
            val filter = IntentFilter("android.media.VOLUME_CHANGED_ACTION").apply { addAction("android.media.STREAM_MUTE_CHANGED_ACTION") }
            if (android.os.Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            else context.registerReceiver(receiver, filter)
            observing = true
            context.contentResolver.registerContentObserver(Settings.System.CONTENT_URI, true, observer)
            sync()
        } catch (e: RuntimeException) {
            runCatching { stop() }.onFailure { android.util.Log.w("HyperPods/HubVolume", "Volume observation cleanup failed", it) }
            android.util.Log.w("HyperPods/HubVolume", "Volume observation unavailable", e)
        }
    }
    private fun stop() {
        handler.removeCallbacks(update)
        if (!observing) return
        observing = false
        try { context.unregisterReceiver(receiver) }
        finally { context.contentResolver.unregisterContentObserver(observer) }
    }
    fun close() {
        if (closed) return
        closed = true
        try { stop() } finally {
            visibility.clear()
            sliderRef.get()?.let { bar ->
                if (listener(bar) === wrapper) bar.setOnSeekBarChangeListener(original)
                bar.thumb = thumb; bar.tickMark = tick; bar.progressDrawable = progressDrawable; bar.background = background
                bar.setPadding(padding[0], padding[1], padding[2], padding[3]); bar.thumbOffset = thumbOffset
            }
            original = null
        }
    }
    private fun listener(bar: SeekBar): SeekBar.OnSeekBarChangeListener? =
        XposedHelpers.getObjectField(bar, "mOnSeekBarChangeListener") as? SeekBar.OnSeekBarChangeListener
}
