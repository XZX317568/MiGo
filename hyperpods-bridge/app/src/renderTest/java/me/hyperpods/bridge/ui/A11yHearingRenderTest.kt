package me.hyperpods.bridge.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import java.io.File
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * Incomplete health workflows remain reachable in Experiments with model gating.
 * The shared header/footer must follow the combined HRM and hearing card: Pro 2
 * retains hearing controls even though HRM is hidden; AirPods 4 hides the whole group.
 * Existing light/dark/narrow-large rendering remains useful for the relocated controls.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "zh-rCN-w400dp-h800dp-mdpi",
    application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class A11yHearingRenderTest {

    @After
    fun resetBus() {
        HpControlBus.attach(null)
        RuntimeEnvironment.setFontScale(1f)
    }

    @Test
    fun lightPageKeepsTheHearingRowsAndDropsLearnMore() =
        onExperimentsPage(Pro3Activity::class.java, "pro3-light", 400, 1f, ::assertFullHearingCard)

    @Test
    @Config(qualifiers = "zh-rCN-w400dp-h800dp-night-mdpi")
    fun darkPageKeepsTheHearingRowsAndDropsLearnMore() =
        onExperimentsPage(Pro3Activity::class.java, "pro3-dark", 400, 1f, ::assertFullHearingCard)

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    fun smallScreenLargeTextKeepsTheFooterReadable() =
        onExperimentsPage(Pro3Activity::class.java, "pro3-small-large-text", 320, 1.8f, ::assertFullHearingCard)

    /** 用户自己那台（A3049）：没有听力保护，小标题仍跟着有内容的听力健康卡。 */
    @Test
    fun pro2KeepsTheHeaderAboveTheRemainingRow() =
        onExperimentsPage(Pro2Activity::class.java, "pro2-light", 400, 1f) { activity, page ->
            assertFalse("Pro 2 没有心率，实验传感器行应收起",
                shown(rowTitled(page, activity.getString(R.string.experimental_hrm_title)), page))
            assertTrue("听力辅助行还在", shown(rowTitled(page, activity.getString(R.string.row_hearing_aid)), page))
            assertTrue("小标题还在（卡里仍有支持的功能）", shown(hearingHeader(activity, page), page))
            assertNoEmptyCard(page)
        }

    /** 没有这些听力能力的型号：整张卡收起时，小标题与脚注必须一起收起（不留孤零零的标题）。 */
    @Test
    fun airPods4FoldsTheWholeHearingCardWithItsHeader() =
        onExperimentsPage(AirPods4Activity::class.java, "airpods4-light", 400, 1f) { activity, page ->
            assertFalse("心率实验行应收起", shown(rowTitled(page, activity.getString(R.string.experimental_hrm_title)), page))
            assertFalse("听力辅助行应收起", shown(rowTitled(page, activity.getString(R.string.row_hearing_aid)), page))
            assertFalse("卡收起后小标题不能单独留着", shown(hearingHeader(activity, page), page))
            val footer = activity.getString(R.string.experimental_health_detail)
            assertFalse("卡收起后脚注不能单独留着",
                descendants(page).filterIsInstance<TextView>().any { it.text.toString() == footer && shown(it, page) })
            assertNoEmptyCard(page)
        }

    private fun assertFullHearingCard(activity: MainActivity, page: View) {
        val labels = descendants(page).filterIsInstance<IosRow>().map { it.titleText().toString() }
        assertFalse("普通听力保护保留在无障碍页", labels.contains(activity.getString(R.string.row_ppe)))
        assertFalse("普通对话增强保留在无障碍页", labels.contains(activity.getString(R.string.row_hearing_assist)))
        assertTrue("心率实验入口还在", labels.contains(activity.getString(R.string.experimental_hrm_title)))
        assertTrue("听力辅助入口还在", labels.contains(activity.getString(R.string.row_hearing_aid)))
        assertTrue("页里不该再有「了解更多…」", labels.none { it.contains("了解更多") })

        val visibleTexts = descendants(page).filterIsInstance<TextView>().filter { it.text.isNotBlank() && shown(it, page) }
        val footerText = activity.getString(R.string.experimental_health_detail)
        assertTrue("听力健康脚注还在", visibleTexts.any { it.text.toString() == footerText })
        assertEquals("脚注是页末最后一段", footerText, visibleTexts.last().text.toString())

        val header = hearingHeader(activity, page)
        assertTrue("「听力健康」小标题应可见", shown(header, page))
        val order = descendants(page)
        val sensorRow = rowTitled(page, activity.getString(R.string.experimental_hrm_title))
        val aidRow = rowTitled(page, activity.getString(R.string.row_hearing_aid))
        for (row in listOf(sensorRow, aidRow)) {
            assertTrue("Pro 3 支持的实验入口应可见：${row.titleText()}", shown(row, page))
        }
        assertTrue("健康实验应在同一张卡内", sensorRow.parent is IosCard)
        assertEquals(sensorRow.parent, aidRow.parent)
        val sensor = order.indexOf(sensorRow)
        val aid = order.indexOf(aidRow)
        val at = order.indexOf(header)
        assertTrue("小标题应在健康实验卡之前（header=$at sensor=$sensor）", at in 0 until sensor)
        assertTrue("心率与助听实验顺序稳定", sensor < aid)
        assertNoEmptyCard(page)
    }

    private fun onExperimentsPage(
        type: Class<out FixtureActivity>, name: String, width: Int, fontScale: Float,
        check: (MainActivity, View) -> Unit
    ) {
        RuntimeEnvironment.setFontScale(fontScale)
        HpControlBus.attach(null)
        val controller = Robolectric.buildActivity(type).setup()
        val activity = controller.get()
        try {
            activity.openPage("experiments")
            shadowOf(Looper.getMainLooper()).idleFor(400, TimeUnit.MILLISECONDS)
            val title = activity.findViewById<TextView>(R.id.tvNavTitle).text.toString()
            assertEquals("应停在实验功能页", activity.getString(R.string.product_experiments_title), title)

            val page = activity.findViewById<ViewGroup>(R.id.pageContainer).getChildAt(0)
            // 大字体整页更高；截图要能看到页末的听力健康段，不能把内容截在中间
            val height = if (width == 320) 2600 else 1600
            page.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
            )
            page.layout(0, 0, width, height)
            check(activity, page)
            capture(page, name, width, height)
        } finally {
            controller.close()
        }
    }

    private fun capture(page: View, name: String, width: Int, height: Int) {
        val out = System.getenv("HP_RENDER_EVIDENCE_DIR")?.let { File(it).apply { mkdirs() } } ?: return
        val output = File(out, "experimental-health-$name.png")
        assertFalse("evidence must not overwrite an earlier run: $output", output.exists())
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            page.draw(Canvas(bitmap))
            output.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
    }

    /**
     * 真 Activity 生命周期，只把 AIDL 换成一台连着的 AirPods（型号决定哪些行会被能力过滤收起）。
     * ⚠ 字段别叫 modelNumber / modelName：在下面的匿名 IAirPodsControl.Default 里，这两个名字会先解析成
     * 它自己的 Java getter（合成属性），等于 getModelName() 返回自己 —— 编译期报递归，运行时会无限递归。
     */
    open class FixtureActivity(private val fixtureNumber: String, private val fixtureName: String) : MainActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_HyperPodsBridge)
            super.onCreate(savedInstanceState)
        }

        private val fixture by lazy {
            object : IAirPodsControl.Default() {
                override fun isConnected() = true
                override fun isCaseConnected() = true
                override fun getLinkState() = 0
                override fun getDeviceName() = fixtureName
                override fun getModelNumber() = fixtureNumber
                override fun getModelName() = fixtureName
                override fun getFirmwareVersion() = "9A348"
                override fun getSerialNumber() = ""
                override fun getConnectedDeviceAddress() = "00:00:00:00:00:01"
                override fun getNoiseMode() = 1
                override fun getBatteryLeft() = 93
                override fun getBatteryRight() = 96
                override fun getBatteryCase() = 68
                override fun getStatusMessage() = ""
            }
        }

        override fun previewControl(): IAirPodsControl = fixture
        override fun requestAppState(requestId: String) = Unit
    }

    class Pro3Activity : FixtureActivity("A3063", "AirPods Pro 3")
    class Pro2Activity : FixtureActivity("A3049", "AirPods Pro 2")
    class AirPods4Activity : FixtureActivity("A3053", "AirPods 4")

    private fun hearingHeader(activity: MainActivity, page: View): TextView {
        val text = activity.getString(R.string.experimental_health_title)
        return descendants(page).filterIsInstance<TextView>().firstOrNull { it.tag == "hp_header" && it.text.toString() == text }
            ?: throw AssertionError("页里找不到「$text」小标题（tag=hp_header）")
    }

    private fun rowTitled(page: View, title: String): IosRow =
        descendants(page).filterIsInstance<IosRow>().firstOrNull { it.titleText().toString() == title }
            ?: throw AssertionError("页里找不到「$title」这一行")

    /** 自己和到页根为止的每一层都 VISIBLE —— 卡收起时，卡里的行自己仍是 VISIBLE，只看自己会误判。 */
    private fun shown(view: View, page: View): Boolean {
        var v: View? = view
        while (v != null) {
            if (v.visibility != View.VISIBLE) return false
            if (v === page) return true
            v = v.parent as? View
        }
        return false
    }

    /** 可见的卡里必须还有可见的叶子（只数 childCount 时，一张全是 GONE 行的卡也会算"不空"）。 */
    private fun assertNoEmptyCard(page: View) {
        val empty = descendants(page).filterIsInstance<IosCard>().filter { shown(it, page) && !hasVisibleLeaf(it) }
        assertTrue("不能留下空卡片：${empty.size} 张", empty.isEmpty())
    }

    private fun hasVisibleLeaf(view: View): Boolean = when {
        view.visibility != View.VISIBLE -> false
        view is ViewGroup -> (0 until view.childCount).any { hasVisibleLeaf(view.getChildAt(it)) }
        else -> true
    }

    private fun descendants(view: View): List<View> = buildList {
        add(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) addAll(descendants(view.getChildAt(index)))
    }
}
