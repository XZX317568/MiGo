package me.hyperpods.bridge.ui

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.widget.NestedScrollView
import java.io.File
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.R
import me.hyperpods.bridge.service.CaseBatteryAlertPreferences
import me.hyperpods.bridge.service.LidPopupPreferences
import me.hyperpods.bridge.service.LidIslandPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 「电池与健康」页的充电盒低电量提醒：真渲染 + 真点击 + 真偏好。
 *
 * 前提：没有连接、型号未知（`HpControlBus.attach(null)`）。这正是方案要求
 * 「未连接、型号未知时仍可查看和修改」的场景，也是普通单测证明不了的部分：
 * 行会不会被收起、开关是不是真的可点、放大字体下文案会不会被截断。
 *
 * 运行：`.\gradlew.bat :app:testDebugUnitTest -PhpUiRender --tests "me.hyperpods.bridge.ui.BatteryPageRenderTest"`
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "zh-rCN-w400dp-h800dp-mdpi",
    application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BatteryPageRenderTest {

    @After
    fun resetBus() {
        HpControlBus.attach(null)
        RuntimeEnvironment.setFontScale(1f)
        CaseBatteryAlertPreferences.setEnabled(RuntimeEnvironment.getApplication(), true)
        LidPopupPreferences.preferences(RuntimeEnvironment.getApplication()).edit()
            .remove(LidPopupPreferences.FEATURE_ID).remove(LidIslandPreferences.FEATURE_ID).commit()
    }

    class HostActivity : Activity()

    private fun title(): String = RuntimeEnvironment.getApplication()
        .getString(R.string.row_case_low_battery_alert)

    private fun subtitle(): String = RuntimeEnvironment.getApplication()
        .getString(R.string.row_case_low_battery_alert_sub)

    @Test
    fun lightPageRendersTheLocalSwitchEnabledWhileDisconnected() = render(400, 1f, "light")

    @Test
    @Config(qualifiers = "zh-rCN-w400dp-h800dp-night-mdpi")
    fun darkPageRendersTheLocalSwitchEnabledWhileDisconnected() = render(400, 1f, "dark")

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    fun smallScreenLargeTextKeepsTheCopyReadable() = render(320, 2.0f, "small-large-text")

    @Test @Config(qualifiers = "en-w400dp-h800dp-notnight-mdpi")
    fun englishLight() = render(400, 1f, "en-light")

    @Test @Config(qualifiers = "en-w400dp-h800dp-night-mdpi")
    fun englishDark() = render(400, 1f, "en-dark")

    @Test @Config(qualifiers = "en-w320dp-h640dp-night-mdpi")
    fun englishLargeText() = render(320, 2f, "en-large-dark")

    @Test fun popupDefaultsOffAndPersistsAcrossPageRecreationWhileDisconnected() {
        HpControlBus.attach(null)
        val controller = Robolectric.buildActivity(HostActivity::class.java).setup()
        val activity = controller.get().apply { setTheme(R.style.Theme_HyperPodsBridge) }
        fun inflate(): IosSwitch {
            val page = activity.layoutInflater.inflate(R.layout.page_presentation, null)
            activity.setContentView(page); layout(page, 400, 800)
            val row = descendants(page).filterIsInstance<IosRow>().single { it.rowFeatureName() == LidPopupPreferences.FEATURE_ID }
            assertTrue(row.isShown && row.isEnabled)
            return descendants(row).filterIsInstance<IosSwitch>().single()
        }
        try {
            val toggle = inflate()
            assertFalse(LidPopupPreferences.enabled(activity)); assertFalse(toggle.isChecked)
            assertTrue(toggle.performClick())
            assertTrue(LidPopupPreferences.enabled(activity))
            assertTrue(inflate().isChecked)
            LidPopupPreferences.setEnabled(activity, false)
            assertFalse(inflate().isChecked)
        } finally { controller.close() }
    }

    @Test
    fun tappingTheSwitchPersistsTheLocalPreference() {
        HpControlBus.attach(null)
        RuntimeEnvironment.setFontScale(1f)
        val controller = Robolectric.buildActivity(HostActivity::class.java).setup()
        val activity = controller.get()
        activity.setTheme(R.style.Theme_HyperPodsBridge)
        try {
            val page = activity.layoutInflater.inflate(R.layout.page_battery, null) as NestedScrollView
            activity.setContentView(page)
            layout(page, 400, 800)
            val row = localRow(page)
            val switch = descendants(row).filterIsInstance<IosSwitch>().single()
            val prefs = RuntimeEnvironment.getApplication()
            assertTrue("默认开启", CaseBatteryAlertPreferences.enabled(prefs))
            assertTrue("开关视觉与偏好一致", switch.isChecked)
            assertTrue("断连时开关必须可点", switch.isEnabled)

            assertTrue(switch.performClick())
            shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
            assertFalse("点一下就该真的关掉（写本地偏好，不发设备命令）", CaseBatteryAlertPreferences.enabled(prefs))
            assertFalse(switch.isChecked)

            assertTrue(switch.performClick())
            shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
            assertTrue(CaseBatteryAlertPreferences.enabled(prefs))
            assertTrue(switch.isChecked)
        } finally {
            controller.close()
        }
    }

    @Test fun islandDefaultsOnAndPersistsAcrossPageRecreationWhileDisconnected() {
        HpControlBus.attach(null)
        val controller = Robolectric.buildActivity(HostActivity::class.java).setup()
        val activity = controller.get().apply { setTheme(R.style.Theme_HyperPodsBridge) }
        fun inflate(): IosSwitch {
            val page = activity.layoutInflater.inflate(R.layout.page_presentation, null)
            activity.setContentView(page); layout(page, 400, 800)
            val row = descendants(page).filterIsInstance<IosRow>().single { it.rowFeatureName() == LidIslandPreferences.FEATURE_ID }
            assertTrue(row.isShown && row.isEnabled)
            return descendants(row).filterIsInstance<IosSwitch>().single()
        }
        try {
            val toggle = inflate()
            assertTrue(LidIslandPreferences.enabled(activity)); assertTrue(toggle.isChecked)
            assertTrue(toggle.performClick())
            assertFalse(LidIslandPreferences.enabled(activity))
            assertFalse(inflate().isChecked)
            LidIslandPreferences.setEnabled(activity, true)
            assertTrue(inflate().isChecked)
        } finally { controller.close() }
    }

    private fun render(width: Int, fontScale: Float, name: String) {
        HpControlBus.attach(null)
        RuntimeEnvironment.setFontScale(fontScale)
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        activity.setTheme(R.style.Theme_HyperPodsBridge)
        try {
            val page = activity.layoutInflater.inflate(R.layout.page_battery, null) as NestedScrollView
            val height = if (width == 320) 640 else 800
            val frame = FrameLayout(activity).apply {
                setBackgroundColor(ContextCompat.getColor(activity, R.color.hp_grouped_bg))
                addView(page, FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            }
            activity.setContentView(frame)
            // Apply the same section binding as the real Activity, including empty headers.
            MainActivity::class.java.getDeclaredMethod("applySectionVisibility", View::class.java)
                .apply { isAccessible = true }
                .invoke(Robolectric.buildActivity(MainActivity::class.java).get(), page)
            layout(frame, width, height)
            shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
            layout(frame, width, height)

            val row = localRow(page)
            assertEquals("本地开关必须可见（未连接、型号未知也一样）", View.VISIBLE, row.visibility)
            val switch = descendants(row).filterIsInstance<IosSwitch>().single()
            assertTrue("本地开关必须可点", switch.isEnabled)
            assertTrue("默认开启", switch.isChecked)

            assertFalse("电池页不能再混入开盖显示开关", descendants(page).filterIsInstance<IosRow>()
                .any { it.rowFeatureName() in setOf(LidPopupPreferences.FEATURE_ID, LidIslandPreferences.FEATURE_ID) })
            val texts = descendants(row).filterIsInstance<TextView>().filter { it.isShown && it.text.isNotBlank() }
            assertTrue("必须原样显示标题「${title()}」", texts.any { it.text.toString() == title() })
            assertTrue("必须原样显示说明「${subtitle()}」", texts.any { it.text.toString() == subtitle() })

            // 断连 + 型号未知：两条设备开关收起；本行所在的那张卡必须还在，别留下空壳。
            val deviceRows = descendants(page).filterIsInstance<IosRow>()
                .filter { it !== row }
            assertTrue("设备开关在未连接/型号未知时必须收起", deviceRows.all { it.visibility == View.GONE })
            val card = (row.parent as ViewGroup)
            assertEquals("本地设置那张卡必须显示", View.VISIBLE, card.visibility)

            assertEquals("字体缩放配置必须生效", fontScale,
                activity.resources.configuration.fontScale, 0.01f)
            for (text in texts) {
                val textLayout = text.layout
                assertNotNull("文本必须完成布局：${text.text}", textLayout)
                for (line in 0 until textLayout.lineCount) {
                    assertEquals("不截断文案：${text.text}", 0, textLayout.getEllipsisCount(line))
                    assertTrue("文字不得横向溢出：${text.text}; line=$line width=${textLayout.getLineWidth(line)} visible=${textLayout.getLineMax(line)} available=${text.width - text.compoundPaddingLeft - text.compoundPaddingRight}",
                        textLayout.getLineMax(line) <=
                            text.width - text.compoundPaddingLeft - text.compoundPaddingRight + 1f)
                }
                assertTrue("大字体下内容不得纵向裁切：${text.text}",
                    textLayout.height <= text.height - text.compoundPaddingTop - text.compoundPaddingBottom)
            }

            val out = File(System.getenv("HP_RENDER_EVIDENCE_DIR") ?: "../work/popupisland1-evidence", name).apply { mkdirs() }
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            frame.draw(Canvas(bitmap))
            File(out, "battery-page.png").outputStream().use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            bitmap.recycle()

            // The same defaults and rendering contract now belong to System Display.
            val displayPage = activity.layoutInflater.inflate(R.layout.page_presentation, null) as NestedScrollView
            val displayFrame = FrameLayout(activity).apply {
                setBackgroundColor(ContextCompat.getColor(activity, R.color.hp_grouped_bg))
                addView(displayPage, FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            }
            activity.setContentView(displayFrame)
            MainActivity::class.java.getDeclaredMethod("applySectionVisibility", View::class.java)
                .apply { isAccessible = true }
                .invoke(Robolectric.buildActivity(MainActivity::class.java).get(), displayPage)
            layout(displayFrame, width, height)
            shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
            layout(displayFrame, width, height)
            val popup = descendants(displayPage).filterIsInstance<IosRow>()
                .single { it.rowFeatureName() == LidPopupPreferences.FEATURE_ID }
            val island = descendants(displayPage).filterIsInstance<IosRow>()
                .single { it.rowFeatureName() == LidIslandPreferences.FEATURE_ID }
            assertTrue(island.isShown && island.isEnabled)
            assertTrue(descendants(island).filterIsInstance<IosSwitch>().single().isChecked)
            assertTrue(popup.isShown && popup.isEnabled)
            assertFalse(descendants(popup).filterIsInstance<IosSwitch>().single().isChecked)
            val popupPosition = IntArray(2).also { popup.getLocationOnScreen(it) }
            val islandPosition = IntArray(2).also { island.getLocationOnScreen(it) }
            assertTrue("同一显示卡内先弹窗后超级岛", popupPosition[1] < islandPosition[1])
            val displayTexts = (descendants(popup) + descendants(island)).filterIsInstance<TextView>()
                .filter { it.isShown && it.text.isNotBlank() }
            assertTrue(displayTexts.any { it.text.toString() == activity.getString(R.string.row_lid_island) })
            assertTrue(displayTexts.any { it.text.toString() == activity.getString(R.string.row_lid_island_sub) })
            assertTrue(displayTexts.any { it.text.toString() == activity.getString(R.string.row_lid_popup) })
            assertTrue(displayTexts.any { it.text.toString() == activity.getString(R.string.row_lid_popup_sub) })
            for (text in displayTexts) {
                val textLayout = text.layout
                assertNotNull("文本必须完成布局：${text.text}", textLayout)
                for (line in 0 until textLayout.lineCount) {
                    assertEquals("不截断文案：${text.text}", 0, textLayout.getEllipsisCount(line))
                    assertTrue("文字不得横向溢出：${text.text}", textLayout.getLineMax(line) <=
                        text.width - text.compoundPaddingLeft - text.compoundPaddingRight + 1f)
                }
                assertTrue("大字体下内容不得纵向裁切：${text.text}",
                    textLayout.height <= text.height - text.compoundPaddingTop - text.compoundPaddingBottom)
            }
            val displayBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                displayFrame.draw(Canvas(displayBitmap))
                File(out, "system-display-page.png").outputStream().use {
                    assertTrue(displayBitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            } finally { displayBitmap.recycle() }
        } finally {
            controller.close()
        }
    }

    private fun layout(page: View, width: Int, height: Int) {
        page.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        page.layout(0, 0, width, height)
    }

    private fun localRow(root: View): IosRow {
        val title = title()
        val label = descendants(root).filterIsInstance<TextView>()
            .first { it.text.toString() == title }
        var row: View? = label
        while (row != null && row !is IosRow) row = row.parent as? View
        return row as? IosRow ?: throw AssertionError("标题「$title」外面没有 IosRow")
    }

    private fun descendants(view: View): List<View> = buildList {
        add(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) addAll(descendants(view.getChildAt(index)))
    }
}
