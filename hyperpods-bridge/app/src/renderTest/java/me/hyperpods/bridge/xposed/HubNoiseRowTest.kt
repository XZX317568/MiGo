package me.hyperpods.bridge.xposed

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File
import me.hyperpods.bridge.BuildConfig
import org.junit.Assume.assumeTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "zh-rCN-w360dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HubNoiseRowTest {
    private val tag = "hyperpods_hub_noise_row"

    @Test
    fun missingHostRowInsertsOneOrderedBarAboveMoreSettings() {
        val activity = activity()
        val card = card(activity)
        val more = moreSettings(activity, card)
        val volume = card.findViewWithTag<TextView>("volume")
        var built = 0
        val placed = HubNoiseRow.place(
            card, "噪声控制", "更多设置", "音量",
            listOf("通透", "自适应", "降噪"), tag,
        ) { context, label ->
            built++
            fakeCell(context, label).apply {
                if (label == "通透") background = ColorDrawable(0xFF112233.toInt())
            }
        }
        assertNotNull(placed)
        assertTrue(placed!!.created)
        assertEquals(3, built)
        assertEquals(card.indexOfChild(more) - 1, card.indexOfChild(placed.section))
        assertEquals(listOf("通透", "自适应", "降噪"), labelsIn(placed.section))
        val title = placed.section.getChildAt(0) as TextView
        assertEquals("噪声控制", title.text.toString())
        assertEquals(volume.textSize, title.textSize, 0.01f)
        assertEquals(volume.currentTextColor, title.currentTextColor)
        val sectionLp = placed.section.layoutParams as ViewGroup.MarginLayoutParams
        val moreLp = more.layoutParams as ViewGroup.MarginLayoutParams
        assertEquals(moreLp.topMargin, sectionLp.topMargin)
        val bar = placed.section.getChildAt(1) as LinearLayout
        val barLp = bar.layoutParams as ViewGroup.MarginLayoutParams
        assertEquals(moreLp.marginStart, barLp.marginStart)
        assertEquals(moreLp.marginEnd, barLp.marginEnd)
        assertTrue(bar.background is GradientDrawable)
        assertEquals(28f, (bar.background as GradientDrawable).cornerRadius, 0.01f)
        val cells = (0 until bar.childCount).map { bar.getChildAt(it) }
        assertTrue(cells[0].background is ColorDrawable)
        assertTrue(cells[1].background is GradientDrawable)
        assertEquals(28f, (cells[1].background as GradientDrawable).cornerRadius, 0.01f)
        val adaptiveLabel = (cells[1] as ViewGroup).getChildAt(1) as TextView
        cells[1].isSelected = true
        assertEquals(0xFF3482FF.toInt(), adaptiveLabel.currentTextColor)
        assertEquals(1, tagged(card).size)
    }

    @Test
    fun attachingAgainDoesNotAddASecondRow() {
        val activity = activity()
        val card = card(activity)
        moreSettings(activity, card)
        val first = HubNoiseRow.place(
            card, "噪声控制", "更多设置", "音量",
            listOf("通透", "自适应", "降噪"), tag,
        ) { context, label -> fakeCell(context, label) }
        val children = card.childCount
        val second = HubNoiseRow.place(
            card, "噪声控制", "更多设置", "音量",
            listOf("通透", "自适应", "降噪"), tag,
        ) { _, _ -> error("second attach must reuse the row") }
        assertSame(first!!.section, second!!.section)
        assertEquals(false, second.created)
        assertEquals(children, card.childCount)
        assertEquals(1, tagged(card).size)
    }

    @Test
    fun hostSectionRemovesTheFallbackRow() {
        val activity = activity()
        val card = card(activity)
        val more = moreSettings(activity, card)
        HubNoiseRow.place(
            card, "噪声控制", "更多设置", "音量",
            listOf("通透", "自适应", "降噪"), tag,
        ) { context, label -> fakeCell(context, label) }
        val hostTitle = TextView(activity).apply { text = "噪声控制" }
        val host = LinearLayout(activity).apply {
            addView(hostTitle)
            for (label in listOf("通透", "自适应", "降噪")) addView(fakeCell(activity, label))
        }
        card.addView(host, 0)
        assertTrue(HubNoiseRow.yieldToHost(card, tag))
        assertEquals(0, tagged(card).size)
        assertEquals(host, card.getChildAt(0))
        assertTrue(card.indexOfChild(more) >= 0)
    }

    @Test
    fun missingAnchorOrFailedCellLeavesTheCardUntouched() {
        val activity = activity()
        val bare = LinearLayout(activity).apply {
            addView(TextView(activity).apply { text = "音量" })
        }
        assertNull(
            HubNoiseRow.place(
                bare, "噪声控制", "更多设置", "音量",
                listOf("通透", "自适应", "降噪"), tag,
            ) { context, label -> fakeCell(context, label) }
        )
        assertEquals(1, bare.childCount)
        assertEquals(0, tagged(bare).size)

        val card = card(activity)
        moreSettings(activity, card)
        val before = card.childCount
        assertNull(
            HubNoiseRow.place(
                card, "噪声控制", "更多设置", "音量",
                listOf("通透", "自适应", "降噪"), tag,
            ) { _, label -> if (label == "降噪") null else fakeCell(card.context, label) }
        )
        assertEquals(before, card.childCount)
        assertEquals(0, tagged(card).size)
    }

    @Test
    fun darkCardRendersTheNoiseRowBetweenVolumeAndMoreSettings() {
        val activity = activity()
        val root = FrameLayout(activity).apply { setBackgroundColor(0xFF1A1614.toInt()) }
        val card = card(activity).apply {
            background = GradientDrawable().apply {
                cornerRadius = 28f
                setColor(0xFF2A2623.toInt())
            }
            setPadding(20, 20, 20, 20)
        }
        val slider = View(activity).apply {
            background = GradientDrawable().apply {
                cornerRadius = 16f
                setColor(0xFF3A3632.toInt())
            }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 36).apply {
                bottomMargin = 8
            }
        }
        card.addView(slider, 1)
        val more = moreSettings(activity, card)
        val placed = HubNoiseRow.place(
            card, "噪声控制", "更多设置", "音量",
            listOf("通透", "自适应", "降噪"), tag,
        ) { context, label ->
            fakeCell(context, label).apply { setPadding(0, 12, 0, 10) }
        }!!
        val bar = placed.section.getChildAt(1) as LinearLayout
        val adaptive = bar.getChildAt(1)
        adaptive.isSelected = true
        adaptive.isActivated = true
        root.addView(card, FrameLayout.LayoutParams(320, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = 20
            topMargin = 24
            rightMargin = 20
        })
        val width = 360
        val height = 520
        root.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        root.layout(0, 0, width, height)
        assertEquals(card.indexOfChild(more) - 1, card.indexOfChild(placed.section))
        assertTrue(adaptive.isSelected)
        val out = File(System.getenv("HP_RENDER_EVIDENCE_DIR")?.takeIf { it.isNotBlank() } ?: "build/render-evidence/hubrestore1").apply { mkdirs() }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bitmap))
        File(out, "noise-row.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        assertTrue(File(out, "noise-row.png").length() > 1000)
    }

    @Test
    fun publicAdaptiveIconActuallyRendersTheHostWhiteAndBlueStates() {
        assumeTrue(BuildConfig.PUBLIC_ARTWORK)
        val context = activity()
        val icon = requireNotNull(loadHubAdaptiveIcon(context, night = true))
        val independent = requireNotNull(loadHubAdaptiveIcon(context, night = true))
        icon.setBounds(12, 12, 84, 84)
        independent.setBounds(12, 12, 84, 84)
        fun assertInk(drawable: android.graphics.drawable.Drawable, expected: Int) {
            val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
            try {
                drawable.draw(Canvas(bitmap))
                val pixels = IntArray(96 * 96)
                bitmap.getPixels(pixels, 0, 96, 0, 0, 96, 96)
                val ink = pixels.filter { Color.alpha(it) == 255 }
                assertTrue("The original glyph must actually draw", ink.size > 20)
                assertTrue("Every opaque stroke follows the host palette", ink.all { it == expected })
            } finally { bitmap.recycle() }
        }
        for (selected in listOf(false, true, false)) {
            icon.state = if (selected) intArrayOf(android.R.attr.state_selected) else intArrayOf()
            assertInk(icon, if (selected) 0xff3482ff.toInt() else Color.WHITE)
            assertInk(independent, Color.WHITE)
        }
    }

    @Test
    fun adaptiveIconUsesDarkGrayTintOnLightCardsAndWhiteOnDarkCards() {
        val context = activity()
        val lightIcon = requireNotNull(loadHubAdaptiveIcon(context, night = false))
        val darkIcon = requireNotNull(loadHubAdaptiveIcon(context, night = true))
        lightIcon.setBounds(12, 12, 84, 84)
        darkIcon.setBounds(12, 12, 84, 84)
        fun drawnPixels(drawable: android.graphics.drawable.Drawable): List<Int> {
            val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
            return try {
                drawable.draw(Canvas(bitmap))
                val pixels = IntArray(96 * 96)
                bitmap.getPixels(pixels, 0, 96, 0, 0, 96, 96)
                pixels.filter { Color.alpha(it) >= 120 }
            } finally { bitmap.recycle() }
        }
        lightIcon.state = intArrayOf()
        val lightUnselected = drawnPixels(lightIcon)
        assertTrue("浅色未选中自适应图标必须绘制可见像素", lightUnselected.size > 20)
        assertTrue("浅色未选中自适应图标不能为纯白隐身", lightUnselected.none {
            Color.red(it) > 200 && Color.green(it) > 200 && Color.blue(it) > 200
        })
        lightIcon.state = intArrayOf(android.R.attr.state_selected)
        val lightSelected = drawnPixels(lightIcon)
        assertTrue("浅色选中态应为宿主蓝色", lightSelected.any { Color.blue(it) > 200 && Color.red(it) < 120 })

        darkIcon.state = intArrayOf()
        val darkUnselected = drawnPixels(darkIcon)
        assertTrue("深色未选中自适应图标保持白色可见", darkUnselected.any {
            Color.red(it) > 200 && Color.green(it) > 200 && Color.blue(it) > 200
        })
    }

    private fun activity(): Activity = Robolectric.buildActivity(Activity::class.java).setup().get()

    private fun card(activity: Activity): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        addView(TextView(activity).apply {
            tag = "volume"
            text = "音量"
            textSize = 12f
            setTextColor(0x99FFFFFF.toInt())
        })
    }

    private fun moreSettings(activity: Activity, card: LinearLayout): TextView {
        val more = TextView(activity).apply {
            text = "更多设置"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 15f
            isClickable = true
            background = GradientDrawable().apply {
                cornerRadius = 28f
                setColor(0xFF3A3632.toInt())
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                88
            ).apply {
                topMargin = 18
                marginStart = 6
                marginEnd = 10
            }
        }
        card.addView(more)
        return more
    }

    private class FakeHeadsetCard(context: android.content.Context) : LinearLayout(context) {
        init { orientation = VERTICAL }
    }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h640dp-notnight-mdpi")
    fun englishHubCardPlacesLocalizedNoiseControlWithLightSurfaceContrast() {
        val activity = activity()
        val card = FakeHeadsetCard(activity).apply {
            addView(TextView(activity).apply {
                text = "AirPods Pro 2"
                setTextColor(Color.BLACK)
            })
        }
        val more = TextView(activity).apply {
            text = "More settings"
            isClickable = true
        }
        card.addView(more)
        val labels = listOf("Transparency", "Adaptive", "Noise Cancellation")
        val placed = HubNoiseRow.place(
            card, "Noise Control", "More settings", "Volume", labels, tag
        ) { ctx, label -> fakeCell(ctx, label) }
        assertNotNull("F-11: 英文 MIUI 融合中心卡片应命中 More settings 锚点并插入补全噪声行", placed)
        assertEquals(card.indexOfChild(more) - 1, card.indexOfChild(placed!!.section))
        val header = placed.section.getChildAt(0) as TextView
        assertEquals("Noise Control", header.text.toString())
        assertEquals("F-11: 浅色模式下无 Volume 参照时补全标题应使用深色半透明文字避免隐身", 0x8A000000.toInt(), header.currentTextColor)
        val insertedLabels = collect(placed.section).filterIsInstance<TextView>()
            .map { it.text.toString() }
            .filter { it in labels }
        assertEquals(labels, insertedLabels)
    }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h640dp-night-mdpi")
    fun darkModeFallbackHeaderUsesLightTextContrast() {
        val activity = activity()
        val uiMode = activity.getSystemService(android.content.Context.UI_MODE_SERVICE) as android.app.UiModeManager
        uiMode.nightMode = android.app.UiModeManager.MODE_NIGHT_YES
        try {
            val card = FakeHeadsetCard(activity).apply {
                addView(TextView(activity).apply { text = "AirPods Pro 2" })
            }
            card.addView(TextView(activity).apply { text = "More Settings"; isClickable = true })
            val placed = HubNoiseRow.place(
                card, "Noise Control", "More settings", "Volume",
                listOf("Transparency", "Adaptive", "Noise Cancellation"), tag
            ) { ctx, label -> fakeCell(ctx, label) }
            assertNotNull(placed)
            val header = placed!!.section.getChildAt(0) as TextView
            assertEquals("Noise Control", header.text.toString())
            assertEquals("F-11: 深色模式下无 Volume 参照时补全标题应保持浅色半透明文字", 0x8AFFFFFF.toInt(), header.currentTextColor)
        } finally {
            uiMode.nightMode = android.app.UiModeManager.MODE_NIGHT_NO
        }
    }

    private fun fakeCell(context: android.content.Context, label: String): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isClickable = true
            addView(TextView(context).apply {
                text = when (label) {
                    "通透" -> "◌"
                    "自适应" -> "◉"
                    else -> "●"
                }
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
            })
            addView(TextView(context).apply {
                text = label
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                textSize = 12f
            })
        }

    private fun labelsIn(section: ViewGroup): List<String> =
        collect(section).filterIsInstance<TextView>()
            .map { it.text.toString() }
            .filter { it in listOf("通透", "自适应", "降噪") }

    private fun tagged(root: View): List<View> =
        collect(root).filter { it.tag == tag }

    private fun collect(view: View): List<View> = buildList {
        add(view)
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) addAll(collect(view.getChildAt(i)))
        }
    }
}
