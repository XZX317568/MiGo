package me.hyperpods.bridge.xposed

import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "zh-rCN", application = android.app.Application::class)
class HubTwoModeRowTest {
    @Test fun studio3ReusesTwoNativeCellsAndRestoresTheOriginalProfile() {
        ModuleStrings.resetForTest()
        val context = RuntimeEnvironment.getApplication()
        val root = LinearLayout(context)
        val cells = listOf("通透", "自适应", "降噪").map { label ->
            val cell = TextView(context).apply { text = label }
            root.addView(cell); label to cell as View
        }
        val two = HubTwoModeRow.apply(cells, null)
        assertEquals(listOf("关闭", "降噪"), two.map { it.first })
        assertEquals(View.GONE, cells[1].second.visibility)
        assertEquals(two, HubTwoModeRow.cells(root))
        assertEquals("关闭", HubTwoModeRow.forcedLabel(cells[0].second))
        assertTrue(HubTwoModeRow.has(root))
        val clicked = mutableListOf<String>()
        two.forEach { (label, cell) -> cell.setOnClickListener { clicked += label }; cell.performClick() }
        assertEquals(listOf("关闭", "降噪"), clicked)
        HubTwoModeRow.restore(root)
        assertFalse(HubTwoModeRow.has(root))
        assertEquals(listOf("通透", "自适应", "降噪"), cells.map { (it.second as TextView).text.toString() })
        assertTrue(cells.all { it.second.visibility == View.VISIBLE })
    }

    @Test @Config(qualifiers = "en-rUS")
    fun studio3UsesLocalizedEnglishLabelsInEnglishLocale() {
        ModuleStrings.resetForTest()
        val context = RuntimeEnvironment.getApplication()
        val root = LinearLayout(context)
        val cells = listOf("Transparency", "Adaptive", "Noise Cancellation").map { label ->
            val cell = TextView(context).apply { text = label }
            root.addView(cell); label to cell as View
        }
        val two = HubTwoModeRow.apply(cells, null)
        assertEquals(listOf("Off", "Noise Cancellation"), two.map { it.first })
        assertEquals("Off", HubTwoModeRow.forcedLabel(cells[0].second))
        assertEquals("Noise Cancellation", HubTwoModeRow.forcedLabel(cells[2].second))
        HubTwoModeRow.restore(root)
        assertFalse(HubTwoModeRow.has(root))
    }
}
