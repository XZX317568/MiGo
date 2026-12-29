package me.hyperpods.bridge.ui

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import java.io.File
import java.time.Duration
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.NoiseMode
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowChoreographer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "zh-rCN-w400dp-h800dp-mdpi", application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class AppleModeRenderTest {
    @Before fun useExplicitFrameClock() {
        // PAUSED looper alone still auto-advances one millisecond on each vsync request.
        // Let these tests drive both animation frames and the 200ms sampling clock.
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
    }

    private fun advanceTimeBy(durationMs: Long) {
        val deadline = SystemClock.uptimeMillis() + durationMs
        while (SystemClock.uptimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(
                minOf(16L, deadline - SystemClock.uptimeMillis()), TimeUnit.MILLISECONDS)
        }
        assertEquals("only explicit frame steps advance the test clock", deadline, SystemClock.uptimeMillis())
    }

    private fun awaitWriter() {
        val writer = IosAdaptiveStrengthControl::class.java.getDeclaredField("WRITER")
            .apply { isAccessible = true }.get(null) as ExecutorService
        repeat(2) { writer.submit {}.get(5, TimeUnit.SECONDS) }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private class Source : ListeningRowSource, AdaptiveStrengthSource {
        @Volatile var mode = NoiseMode.TRANSPARENCY
        @Volatile var connected = true
        @Volatile var progress = 50
        var strengthUnknown = false
        var modePending = false
        var offAvailable = true
        var offActionAllowed = true
        var modeWrites = 0
        @Volatile var strengthWrites = 0
        override val strength: AdaptiveStrengthSource = this
        override fun state() = ListeningRowState(connected, true, true, mode,
            strengthUnknown = strengthUnknown, modePending = modePending,
            offAvailable = offAvailable, offActionAllowed = offActionAllowed)
        override fun select(mode: Int): Boolean { this.mode = mode; modeWrites++; return true }
        override fun active() = connected && mode == NoiseMode.ADAPTIVE
        override fun value() = progress
        override fun session() = 1L to "isolated-render"
        override fun write(value: Int): Int { progress = value; strengthWrites++; return 0 }
    }
    @Test fun renderAndExerciseTheActualSharedWidget() = render("day")

    @Test @Config(qualifiers = "zh-rCN-w400dp-h800dp-night-mdpi")
    fun renderAndExerciseDarkWidget() = render("night")

    @Test fun settingsUsesHostIconsWithoutACrossCellOutline() = render("host-day", true)

    @Test @Config(qualifiers = "zh-rCN-w400dp-h800dp-night-mdpi")
    fun settingsDarkUsesHostIconsWithoutACrossCellOutline() = render("host-night", true)

    @Test fun unreadOffPermissionKeepsNativeSlotVisibleButRejectsTap() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val source = Source().apply {
            mode = NoiseMode.TRANSPARENCY
            offActionAllowed = false
            offAvailable = true
        }
        try {
            val root = FrameLayout(activity)
            val row = IosSegmented(activity).apply { useExternalSource(source) }
            root.addView(row, FrameLayout.LayoutParams(360, FrameLayout.LayoutParams.WRAP_CONTENT))
            activity.setContentView(root)
            root.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            root.layout(0, 0, 360, root.measuredHeight)
            val off = (row.getChildAt(0) as FrameLayout).getChildAt(1)
            assertTrue(off.isShown)
            assertFalse(off.isEnabled)
            assertFalse(off.isClickable)
            assertTrue(androidx.core.view.ViewCompat.getStateDescription(off).toString().contains(
                activity.getString(me.hyperpods.bridge.R.string.off_mode_permission_unread)))
            val time = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(time, time + action, action, 30f, 24f, 0)
                row.dispatchTouchEvent(event)
                event.recycle()
            }
            assertEquals(NoiseMode.TRANSPARENCY, source.mode)
            assertEquals(0, source.modeWrites)
        } finally {
            controller.close()
        }
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h800dp-mdpi")
    fun narrowNativeRowsKeepSelectionAndAdaptiveGesturesInTheirOwnGroup() = exerciseNarrowRow(true)

    @Test @Config(qualifiers = "en-rUS-w320dp-h900dp-mdpi")
    fun narrowLargeTextAppKeepsWordsTargetsAndAdaptiveGesturesReadable() = exerciseNarrowRow(false)

    @Test @Config(qualifiers = "en-rUS-w320dp-h900dp-night-mdpi")
    fun narrowLargeTextDarkAppKeepsWordsTargetsAndAdaptiveGesturesReadable() = exerciseNarrowRow(false, true)

    @Test fun horizontalModeLabelsStayDecorativeAcrossAdaptiveAndReconnect() {
        for (host in listOf(false, true)) {
            val controller = Robolectric.buildActivity(Activity::class.java).setup()
            val activity = controller.get()
            val source = Source()
            val row = IosSegmented(activity).apply {
                if (host) useHostAppearance(object : ListeningRowAppearance {
                    override fun icon(mode: Int, selected: Boolean) =
                        android.graphics.drawable.ColorDrawable(android.graphics.Color.BLUE)
                    override fun labelColor(selected: Boolean) = android.graphics.Color.BLACK
                    override val textSize = 13f
                    override val typeface = android.graphics.Typeface.DEFAULT
                })
                useExternalSource(source)
            }
            val root = FrameLayout(activity).apply {
                addView(row, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT))
            }
            fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup)
                (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
            fun layout() {
                root.measure(View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(1350, View.MeasureSpec.AT_MOST))
                root.layout(0, 0, 1200, root.measuredHeight)
            }
            val offName = activity.getString(me.hyperpods.bridge.R.string.mode_off)
            try {
                activity.setContentView(root)
                advanceTimeBy(16)
                layout()
                fun labelsRemainDecorative() {
                    val labels = descendants(row).filterIsInstance<TextView>().filter {
                        it.parent === row.getChildAt(1)
                    }
                    assertEquals("wide layout uses the separate native/App label row", 4, labels.size)
                    val labelRow = row.getChildAt(1)
                    // A collapsed Off label can have zero width and no TextView.layout.
                    val visible = labels.filter { it.isShown && it.width > 0 }
                    assertTrue(visible.size >= 3)
                    val textHeight = visible.maxOf {
                        requireNotNull(it.layout).height + it.compoundPaddingTop + it.compoundPaddingBottom
                    }
                    assertEquals("bounded height must not stretch WRAP_CONTENT labels",
                        maxOf(labelRow.minimumHeight, textHeight) + labelRow.paddingTop + labelRow.paddingBottom,
                        labelRow.height)
                    labels.forEach { label ->
                        assertEquals("a mode label must not become a second accessibility target: ${label.text}",
                            View.IMPORTANT_FOR_ACCESSIBILITY_NO, label.importantForAccessibility)
                    }
                    val offLabel = labels.single { it.text.toString() == offName }
                    assertFalse("Off must also have one keyboard target", offLabel.isFocusable)
                }
                labelsRemainDecorative()
                val offCell = descendants(row).single { it.contentDescription?.toString() == offName }
                assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO, offCell.importantForAccessibility)
                assertTrue(offCell.isEnabled)

                source.mode = NoiseMode.ADAPTIVE
                row.refresh(); advanceTimeBy(400); layout()
                labelsRemainDecorative()
                assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS,
                    offCell.importantForAccessibility)

                if (host) {
                    val editor = descendants(row).filterIsInstance<IosAdaptiveStrengthControl>().single()
                    source.modePending = true
                    row.refresh(); advanceTimeBy(400); layout()
                    val height = row.measuredHeight
                    assertEquals("pending keeps the ordinary editor appearance", 1f, editor.alpha, 0f)
                    assertNotNull("the focused adaptive editor keeps its pending description",
                        androidx.core.view.ViewCompat.getStateDescription(editor))
                    row.refresh(); row.refresh(); layout()
                    assertEquals("refresh keeps the ordinary editor appearance", 1f, editor.alpha, 0f)
                    source.modePending = false
                    row.refresh(); layout()
                    assertEquals(1f, editor.alpha, 0f)
                    assertNull(androidx.core.view.ViewCompat.getStateDescription(editor))
                    assertEquals(height, row.measuredHeight)
                }

                source.connected = false
                row.refresh(); advanceTimeBy(400); layout()
                labelsRemainDecorative()

                source.connected = true
                source.mode = NoiseMode.NOISE_CANCELLATION
                row.refresh(); advanceTimeBy(400); layout()
                labelsRemainDecorative()
                assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO, offCell.importantForAccessibility)
                assertTrue(offCell.isEnabled)
                val offLabel = descendants(row).filterIsInstance<TextView>()
                    .single { it.text.toString() == offName }
                offLabel.performClick()
                assertEquals("the decorative label keeps its ordinary touch action",
                    NoiseMode.OFF, source.mode)
                assertEquals(1, source.modeWrites)
            } finally {
                controller.close()
            }
        }
    }

    private fun exerciseNarrowRow(host: Boolean, dark: Boolean = false) {
        if (!host) org.robolectric.RuntimeEnvironment.setFontScale(1.8f)
        val activityController = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = activityController.get()
        val source = Source()
        val row = IosSegmented(activity).apply {
            if (host) useHostAppearance(object : ListeningRowAppearance {
                override fun icon(mode: Int, selected: Boolean) = android.graphics.drawable.ColorDrawable(
                    if (selected) 0xFF0D84FF.toInt() else 0xFF777777.toInt())
                override fun labelColor(selected: Boolean) = if (selected) 0xFF0D84FF.toInt() else 0xFF777777.toInt()
                override val textSize = 32f
                override val typeface = android.graphics.Typeface.DEFAULT
            })
            useExternalSource(source)
            // 生产同形接线（NativeAdaptiveStrength.kt:116）：宿主页的暂时性提示走真实横幅。
            if (host) onHostTransientStatus = { text -> ModeStatusBanner.show(this, text) }
        }
        val renderRoot = FrameLayout(activity).apply {
            setPadding(16, 16, 16, 16)
            setBackgroundColor(if (dark) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
            addView(row, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        try {
            activity.setContentView(renderRoot)
            // With the explicit frame clock, setup() leaves the first ViewRoot traversal pending.
            // Attach the real window before dispatching input or testing the strength editor.
            advanceTimeBy(16)
            assertTrue("the native row must be attached before receiving input", row.isAttachedToWindow)
            fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup)
                (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
            fun layout(width: Int = 288) {
                renderRoot.measure(View.MeasureSpec.makeMeasureSpec(width + 32, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                renderRoot.layout(0, 0, width + 32, renderRoot.measuredHeight)
            }
            fun cell(label: Int) = descendants(row).single {
                it.contentDescription?.toString() == activity.getString(label)
            } as FrameLayout
            fun modeLabel(label: Int) = descendants(row).filterIsInstance<TextView>().single {
                it.text.toString() == activity.getString(label)
            }
            fun capture(name: String) {
                if (host) return
                val directory = System.getenv("HP_RENDER_EVIDENCE_DIR") ?: return
                val file = File(directory, "app-narrow-large-${if (dark) "dark-" else ""}$name.png")
                assertFalse(file.exists()); file.parentFile.mkdirs()
                val bitmap = Bitmap.createBitmap(renderRoot.width, renderRoot.height, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                renderRoot.draw(canvas)
                file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            }
            /** 横幅挂在 decorView 上，只画 renderRoot 会把它裁掉：另出一张含横幅的根。 */
            fun captureBanner(name: String) {
                if (host) return
                val directory = System.getenv("HP_RENDER_EVIDENCE_DIR") ?: return
                val decor = activity.window.decorView
                assertTrue("the evidence decor must have positive dimensions", decor.width > 0 && decor.height > 0)
                val file = File(directory, "app-narrow-large-${if (dark) "dark-" else ""}$name.png")
                assertFalse(file.exists()); file.parentFile.mkdirs()
                val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
                decor.draw(Canvas(bitmap))
                file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                bitmap.recycle()
                val saved = requireNotNull(android.graphics.BitmapFactory.decodeFile(file.absolutePath))
                try {
                    assertEquals("saved PNG must use the real decor width", decor.width, saved.width)
                    assertEquals("saved PNG must use the real decor height", decor.height, saved.height)
                } finally { saved.recycle() }
            }
            fun readableTargets() {
                val labels = listOf(me.hyperpods.bridge.R.string.mode_off, me.hyperpods.bridge.R.string.mode_transparency,
                    me.hyperpods.bridge.R.string.mode_adaptive, me.hyperpods.bridge.R.string.mode_anc)
                for (id in labels) {
                    val target = cell(id)
                    if (!target.isShown) continue
                    val label = modeLabel(id)
                    val text = label.text.toString()
                    assertNotNull(label.layout)
                    assertEquals(text.length, label.layout.getLineEnd(label.layout.lineCount - 1))
                    assertTrue("all mode lines fit their label", label.height >= label.layout.height)
                    for (line in 0 until label.layout.lineCount - 1) {
                        val end = label.layout.getLineEnd(line)
                        assertTrue("mode words must not be split: $text",
                            text[end - 1].isWhitespace() || text.getOrNull(end)?.isWhitespace() == true)
                    }
                }
                for (id in labels) {
                    val target = cell(id)
                    if (!target.isShown) continue
                    assertSame("the readable label shares its complete mode target", target, modeLabel(id).parent)
                    assertTrue("mode target has at least 48dp height", target.height >= 48 * row.resources.displayMetrics.density)
                    assertTrue("mode target has at least 48dp width", target.width >= 48 * row.resources.displayMetrics.density)
                }
                if (!host) {
                    val highlight = (row.getChildAt(0) as ViewGroup).getChildAt(0)
                    val selected = labels.map(::cell).singleOrNull { it.isShown && it.isSelected }
                    if (selected == null) assertEquals(0f, highlight.alpha)
                    else {
                        val origin = IntArray(2)
                        highlight.getLocationOnScreen(origin)
                        val bounds = android.graphics.Rect(origin[0], origin[1],
                            origin[0] + highlight.width, origin[1] + highlight.height)
                        selected.getLocationOnScreen(origin)
                        val target = android.graphics.Rect(origin[0], origin[1],
                            origin[0] + selected.width, origin[1] + selected.height)
                        assertTrue("visible selection $bounds stays within target $target", target.contains(bounds))
                        assertEquals(1f, highlight.alpha)
                        val selectedLabel = (0 until selected.childCount).map { selected.getChildAt(it) }
                            .filterIsInstance<TextView>().first()
                        val background = androidx.core.content.ContextCompat.getColor(activity,
                            me.hyperpods.bridge.R.color.hp_segment_thumb)
                        assertTrue("selected mode label stays legible against its capsule",
                            androidx.core.graphics.ColorUtils.calculateContrast(selectedLabel.currentTextColor, background) >= 4.5)
                    }
                }
            }
            fun tap(view: View, expectedMode: Int, requireHandled: Boolean = true) {
                assertTrue("the native label must be attached before receiving input", view.isAttachedToWindow)
                val label = (view as TextView).text
                val point = android.graphics.Rect(0, 0, view.width, view.height)
                row.offsetDescendantRectToMyCoords(view, point)
                val time = android.os.SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(time, time + action, action,
                        point.exactCenterX(), point.exactCenterY(), 0)
                    try {
                        val handled = row.dispatchTouchEvent(event)
                        if (requireHandled) assertTrue("label touch must reach its mode", handled)
                    }
                    finally { event.recycle() }
                }
                // Reparenting during manual measure schedules a traversal barrier. A real frame
                // releases the queued PerformClick; current-time idle alone cannot do that.
                advanceTimeBy(16)
                assertEquals("label touch result: $label", expectedMode, source.mode)
                layout()
            }
            layout()
            readableTargets()
            capture("transparency")
            for (id in listOf(me.hyperpods.bridge.R.string.mode_off, me.hyperpods.bridge.R.string.mode_transparency,
                me.hyperpods.bridge.R.string.mode_adaptive, me.hyperpods.bridge.R.string.mode_anc)) {
                val target = cell(id)
                assertSame("stacked labels share the native mode target", target,
                    modeLabel(id).parent)
            }
            val adaptive = cell(me.hyperpods.bridge.R.string.mode_adaptive)
            tap(modeLabel(me.hyperpods.bridge.R.string.mode_adaptive), NoiseMode.ADAPTIVE)
            assertEquals(NoiseMode.ADAPTIVE, source.mode)
            assertTrue(adaptive.isSelected)
            assertEquals(View.INVISIBLE, cell(me.hyperpods.bridge.R.string.mode_off).visibility)
            val editor = descendants(adaptive).filterIsInstance<IosAdaptiveStrengthControl>().single()
            assertTrue(editor.isShown)
            assertEquals(adaptive.width, editor.width)
            readableTargets()
            capture("adaptive")
            val originalBounds = android.graphics.Rect(editor.left, editor.top, editor.right, editor.bottom)
            val time = android.os.SystemClock.uptimeMillis()
            fun touch(action: Int, x: Float) {
                val event = MotionEvent.obtain(time, time + 20, action, x, editor.height / 2f, 0)
                editor.dispatchTouchEvent(event); event.recycle()
            }
            touch(MotionEvent.ACTION_DOWN, editor.width / 2f)
            touch(MotionEvent.ACTION_MOVE, editor.width * .7f)
            awaitWriter()
            val intermediate = editor.progress
            assertTrue(intermediate in 51..99)
            assertEquals(1, source.strengthWrites)
            assertEquals(intermediate, source.progress)
            source.progress = 35
            row.refresh(); layout()
            assertEquals("remote readback cannot rearrange an active native gesture", originalBounds,
                android.graphics.Rect(editor.left, editor.top, editor.right, editor.bottom))
            assertEquals("remote readback cannot move the active thumb", intermediate, editor.progress)
            touch(MotionEvent.ACTION_MOVE, editor.width.toFloat())
            touch(MotionEvent.ACTION_UP, editor.width.toFloat())
            awaitWriter()
            assertEquals(100, source.progress)
            assertEquals("one intermediate sample and one final value", 2, source.strengthWrites)
            tap(modeLabel(me.hyperpods.bridge.R.string.mode_anc), NoiseMode.NOISE_CANCELLATION)
            assertEquals(NoiseMode.NOISE_CANCELLATION, source.mode)
            assertFalse(editor.isShown)
            assertTrue(cell(me.hyperpods.bridge.R.string.mode_off).isShown)
            assertEquals(2, source.modeWrites)
            source.mode = -1; row.refresh(); layout()
            assertTrue("unknown mode has no selected target", descendants(row).none { it.isSelected })
            if (!host) assertEquals(0f, (row.getChildAt(0) as ViewGroup).getChildAt(0).alpha)
            readableTargets(); capture("unknown-mode")
            source.mode = NoiseMode.ADAPTIVE
            source.strengthUnknown = true
            val unknownBannerShownAt = SystemClock.uptimeMillis()
            row.refresh(); layout()
            assertFalse("unread strength must not expose a zero-value editor", editor.isShown)
            if (!host) assertEquals("hidden editor must keep the selected pill visible",
                1f, (row.getChildAt(0) as ViewGroup).getChildAt(0).alpha)
            val unknownCopy = activity.getString(me.hyperpods.bridge.R.string.adaptive_strength_unknown)
            // 反向网：模式行里不得再有常驻状态小字（旧页脚已被顶部横幅取代）。
            assertTrue("the row must not keep a permanent unknown-strength footer",
                descendants(row).filterIsInstance<TextView>().none {
                    it.isShown && it.text.toString() == unknownCopy
                })
            // 正向网：真实横幅（overlay root 里由生产创建的那个 TextView）必须可见且整句排得下。
            advanceTimeBy(216)
            BannerScope.fit(activity, renderRoot.width)
            val overlayParent = BannerScope.overlayParentOf(row)
            assertSame("the mounted fixture must use the actual decor overlay", activity.window.decorView, overlayParent)
            val banner = BannerScope.bannersIn(overlayParent).singleOrNull { it.text.toString() == unknownCopy }
            assertNotNull("unknown strength must surface as a real banner; visible=${BannerScope.texts(activity)}",
                banner)
            assertTrue("the banner must actually be shown", banner!!.isShown)
            val bannerLayout = requireNotNull(banner.layout)
            assertEquals("the whole sentence must be laid out", unknownCopy.length,
                bannerLayout.getLineEnd(bannerLayout.lineCount - 1))
            for (line in 0 until bannerLayout.lineCount) {
                assertEquals("the banner must not ellipsize", 0, bannerLayout.getEllipsisCount(line))
            }
            assertTrue("all banner lines must fit the parent-laid-out content height",
                banner.height - banner.paddingTop - banner.paddingBottom >= bannerLayout.height)
            BannerScope.assertRendered(activity, row, banner, unknownBannerShownAt)
            readableTargets(); capture("unknown-strength"); captureBanner("unknown-strength-banner")
            source.connected = false; source.strengthUnknown = false; row.refresh(); layout()
            assertFalse(editor.isShown)
            assertTrue("disconnected mode targets cannot dispatch", descendants(row).filter {
                it.contentDescription?.toString() in listOf(
                    activity.getString(me.hyperpods.bridge.R.string.mode_transparency),
                    activity.getString(me.hyperpods.bridge.R.string.mode_adaptive),
                    activity.getString(me.hyperpods.bridge.R.string.mode_anc))
            }.all { !it.isEnabled && !it.isClickable })
            readableTargets(); capture("disabled")
            tap(modeLabel(me.hyperpods.bridge.R.string.mode_anc), NoiseMode.ADAPTIVE, requireHandled = false)
            assertEquals("disabled actual label touches do not issue mode commands", 2, source.modeWrites)
            source.connected = true; source.mode = NoiseMode.NOISE_CANCELLATION; row.refresh(); layout()
            layout(1600)
            assertSame("a wider viewport restores the original horizontal label row", row.getChildAt(1),
                modeLabel(me.hyperpods.bridge.R.string.mode_transparency).parent)
            layout()
            assertSame("returning to narrow width restores grouped labels", adaptive,
                modeLabel(me.hyperpods.bridge.R.string.mode_adaptive).parent)
        } finally {
            activityController.close()
            org.robolectric.RuntimeEnvironment.setFontScale(1f)
        }
    }

    private fun render(theme: String, host: Boolean = false) {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val source = Source()
        val root = FrameLayout(activity)
        val row = IosSegmented(activity).apply {
            if (host) useHostAppearance(object : ListeningRowAppearance {
                // Preview fixture for the host-provided drawable seam. Production takes
                // the host's on/off resources for the current display selection.
                override fun icon(mode: Int, selected: Boolean): android.graphics.drawable.Drawable {
                    val icon = androidx.core.content.ContextCompat.getDrawable(activity, when (mode) {
                        NoiseMode.OFF -> me.hyperpods.bridge.R.drawable.ic_mode_off
                        NoiseMode.TRANSPARENCY -> me.hyperpods.bridge.R.drawable.hp_ios_mode_transparency
                        NoiseMode.NOISE_CANCELLATION -> me.hyperpods.bridge.R.drawable.hp_ios_mode_anc
                        else -> me.hyperpods.bridge.R.drawable.hp_ios_mode_adaptive
                    })!!.mutate().apply {
                        colorFilter = android.graphics.PorterDuffColorFilter(
                            if (theme.endsWith("night")) 0xFFB8B8BA.toInt() else 0xFF77777A.toInt(),
                            android.graphics.PorterDuff.Mode.SRC_IN)
                    }
                    val disc = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(if (theme.endsWith("night")) 0xFF424242.toInt() else 0xFFE8E8E8.toInt())
                    }
                    return LayerDrawable(arrayOf(disc, icon)).apply { setLayerInset(1, 12, 12, 12, 12) }
                }
                override fun labelColor(selected: Boolean) = if (selected) 0xFF0D84FF.toInt() else 0xFF8C93B0.toInt()
                override val textSize = 13f
                override val typeface = android.graphics.Typeface.DEFAULT
            })
            useExternalSource(source)
        }
        root.addView(row, FrameLayout.LayoutParams(360, FrameLayout.LayoutParams.WRAP_CONTENT))
        activity.setContentView(root)
        val evidence = System.getenv("HP_RENDER_EVIDENCE_DIR")?.let(::File) ?: File("build/native-render-evidence")
        val out = File(evidence, "native-mode/$theme").apply { mkdirs() }
        fun layout() {
            root.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(160, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, 360, 160)
        }
        fun capture(name: String): Bitmap {
            layout()
            val bitmap = Bitmap.createBitmap(360, row.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.drawColor(if (host && theme.endsWith("night")) 0xFF222222.toInt()
                else if (theme.endsWith("night")) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
            row.draw(canvas)
            File(out, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            return bitmap
        }
        fun settle() { advanceTimeBy(500); layout() }
        fun tap(x: Float, animate: String? = null) {
            val time = android.os.SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(time, time + action, action, x, 24f, 0)
                row.dispatchTouchEvent(event); event.recycle()
            }
            if (animate != null) repeat(10) { frame ->
                advanceTimeBy(40)
                capture("$animate-${frame.toString().padStart(2, '0')}")
            }
            settle()
        }
        capture("01-transparency")
        assertTrue(row.isShown)
        if (host) {
            val icons = row.getChildAt(0) as FrameLayout
            assertNull("System row must not have the App capsule background", icons.background)
            assertEquals(View.GONE, icons.getChildAt(0).visibility)
            assertNotNull((icons.getChildAt(1) as FrameLayout).getChildAt(0).background ?: ( 
                (icons.getChildAt(1) as FrameLayout).getChildAt(0) as android.widget.ImageView).drawable)
        }
        tap(225f, "expand")
        assertEquals(NoiseMode.ADAPTIVE, source.mode)
        capture("02-adaptive-center")
        val icons = row.getChildAt(0) as FrameLayout
        val off = icons.getChildAt(1)
        assertEquals(0, off.width)
        assertEquals(View.INVISIBLE, off.visibility)
        assertFalse(off.isClickable)
        assertFalse(off.isEnabled)
        assertFalse(off.isFocusable)
        assertEquals(3, (1 until icons.childCount).count { icons.getChildAt(it).visibility == View.VISIBLE })
        // Tapping the former Off position must now select Transparency, never Off.
        tap(30f)
        assertEquals(NoiseMode.TRANSPARENCY, source.mode)
        assertTrue(off.isShown && off.isClickable && off.isEnabled)
        assertEquals(4, (1 until icons.childCount).count { icons.getChildAt(it).visibility == View.VISIBLE })
        tap(225f)
        assertEquals(NoiseMode.ADAPTIVE, source.mode)
        source.progress = 0; row.refresh(); capture("03-adaptive-left")
        source.progress = 100; row.refresh()
        val restingRight = capture("04-adaptive-right")
        tap(320f, "collapse")
        assertEquals(NoiseMode.NOISE_CANCELLATION, source.mode)
        capture("05-anc-four-restored")
        assertEquals(4, source.modeWrites)
        assertEquals("Layout/capture must not write strength", 0, source.strengthWrites)
        // Real horizontal drag, not a synthetic change to the source value.
        tap(225f)
        source.progress = 50; row.refresh(); settle()
        val editor = ((row.getChildAt(0) as FrameLayout).getChildAt(3) as FrameLayout)
            .getChildAt(1) as IosAdaptiveStrengthControl
        assertTrue(editor.isShown)
        val restingCenter = capture("06-before-press")
        val t = android.os.SystemClock.uptimeMillis()
        fun touch(action: Int, x: Float) {
            val event = MotionEvent.obtain(t, t + 20, action, x, 24f, 0)
            editor.dispatchTouchEvent(event); event.recycle()
        }
        touch(MotionEvent.ACTION_DOWN, editor.width / 2f)
        repeat(8) { frame ->
            advanceTimeBy(16)
            capture("press-${frame.toString().padStart(2, '0')}")
        }
        val heldCenter = capture("06-pressed-center")
        assertFalse("Holding must visibly lift the thumb", restingCenter.sameAs(heldCenter))
        assertEquals("Holding without movement must not change strength", 0, source.strengthWrites)
        val dragStartedAt = android.os.SystemClock.uptimeMillis()
        repeat(10) { frame ->
            touch(MotionEvent.ACTION_MOVE, editor.width / 2f + editor.width / 2f * (frame + 1) / 10)
            if (frame == 0) {
                // The first sample is asynchronous; deliver it before later samples can coalesce.
                awaitWriter()
                assertEquals("first movement sends immediately", 1, source.strengthWrites)
                assertEquals(editor.progress, source.progress)
            }
            advanceTimeBy(16)
            capture("drag-${frame.toString().padStart(2, '0')}")
        }
        capture("07-drag-right")
        touch(MotionEvent.ACTION_MOVE, editor.width * 2f)
        capture("08-elastic-edge")
        assertEquals(100, editor.progress)
        assertEquals(160L, android.os.SystemClock.uptimeMillis() - dragStartedAt)
        awaitWriter()
        assertEquals("no second sample before the 200ms interval", 1, source.strengthWrites)
        touch(MotionEvent.ACTION_UP, editor.width.toFloat())
        awaitWriter()
        val writesAtRelease = source.strengthWrites
        assertEquals("one immediate sample and one exact final value", 2, writesAtRelease)
        assertEquals(100, source.progress)
        repeat(10) { frame ->
            advanceTimeBy(32)
            capture("release-${frame.toString().padStart(2, '0')}")
        }
        val releasedRight = capture("09-released-right")
        awaitWriter()
        assertTrue("After release the original resting appearance must return", restingRight.sameAs(releasedRight))
        assertEquals(100, source.progress)
        assertEquals("Release animation must not send another command", writesAtRelease, source.strengthWrites)
        touch(MotionEvent.ACTION_DOWN, editor.width / 2f)
        advanceTimeBy(140)
        assertFalse("Holding at an endpoint must also lift the thumb", restingRight.sameAs(capture("10-pressed-right")))
        touch(MotionEvent.ACTION_CANCEL, 0f)
        settle()
        awaitWriter()
        assertTrue("Cancel must restore the original thumb", restingRight.sameAs(capture("11-cancel-restored")))
        assertEquals(writesAtRelease, source.strengthWrites)
        source.connected = false; row.refresh(); tap(225f)
        assertEquals(5, source.modeWrites)
        activity.finish()
    }
}

