package me.hyperpods.bridge.ui

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-20 审查 S3-1：均衡器曲线的无障碍支持。
 *
 * **缺陷原形**：`IosEqGraph` 是纯自绘 View —— 没有 contentDescription、不可聚焦、
 * 没有 RangeInfo、没有键盘入口。TalkBack 用户进入均衡器页只能听到三个文字标签，
 * 曲线本身既读不出当前值也改不了。而同页的强度滑杆（`IosAdaptiveStrengthControl`）
 * 早就把这一套做全了，说明这是遗漏而不是有意取舍。
 *
 * 本工程无 androidTest / 无 Robolectric，所以钉源码结构（既有做法，
 * 参见 `WidgetSurfaceTest` / `NavigationDirectoryTest`）。
 */
class EqGraphAccessibilityTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private fun graph(): String =
        File(module(), "src/main/java/me/hyperpods/bridge/ui/IosEqGraph.kt").readText()

    @Test
    fun theCurveReportsItsThreeBandsToScreenReaders() {
        val code = graph()
        assertTrue("必须可聚焦，否则读屏根本进不来", code.contains("isFocusable = true"))
        assertTrue(
            "必须显式声明对无障碍重要（自绘 View 默认可能被判为无意义）",
            code.contains("IMPORTANT_FOR_ACCESSIBILITY_YES")
        )
        assertTrue("开场必须生成描述", code.contains("updateA11yDescription()"))
        assertTrue(
            "服务端回报的值也要刷新描述（否则别处改了 EQ，读屏还在念旧值）",
            code.contains("setBands(") && code.substringAfter("fun setBands(").contains("updateA11yDescription()")
        )
        assertTrue(
            "文本里必须含三条频段与三个数值",
            code.contains("labels[0], bands[0], labels[1], bands[1], labels[2], bands[2]")
        )
    }

    @Test
    fun theCurveIsAdjustableWithoutTouch() {
        val code = graph()
        assertTrue("要报成 SeekBar，读屏才有增减话术", code.contains("android.widget.SeekBar::class.java.name"))
        assertTrue("要有 RangeInfo", code.contains("RangeInfo.obtain("))
        assertTrue("范围是 0..100", code.contains("0f, 100f, bands[a11yBand].toFloat()"))
        assertTrue("要有 set-progress 动作", code.contains("ACTION_SET_PROGRESS"))
        assertTrue("要能前进/后退", code.contains("ACTION_SCROLL_FORWARD") && code.contains("ACTION_SCROLL_BACKWARD"))
        assertTrue("必须处理无障碍动作", code.contains("override fun performAccessibilityAction("))
        assertTrue("键盘也要能改", code.contains("override fun onKeyDown("))
        assertTrue("上下键改值", code.contains("KEYCODE_DPAD_UP") && code.contains("KEYCODE_DPAD_DOWN"))
        assertTrue("左右键换频段", code.contains("KEYCODE_DPAD_LEFT") && code.contains("KEYCODE_DPAD_RIGHT"))
        // 2026-10-21：读屏用户没有物理键盘，DPAD 事件会被 TalkBack 吃掉 —— 必须有"切换频段"动作入口，
        // 否则 a11yBand 永远停在 0，中/高频完全不可达。
        assertTrue("要有切换频段的动作", code.contains("switchBandAction"))
        assertTrue("动作要加进节点", code.contains("info.addAction(switchBandAction)"))
        assertTrue("换档后要播报当前档位", code.contains("R.string.a11y_eq_band"))
    }

    @Test
    fun accessibilityWritesGoThroughTheSameCommitPathAsFingers() {
        val code = graph()
        val setBand = code.substringAfter("private fun setBand(band: Int, value: Int): Boolean {")
            .substringBefore("override fun onKeyDown")
        assertTrue(
            "无障碍改写必须走 onBandCommitted（与抬手同一条写入路径），不能另开一条",
            setBand.contains("onBandCommitted?.invoke(")
        )
        assertFalse(
            "不得在无障碍路径里直接调 onBandChanged（那条是每台阶回调，不负责提交）",
            setBand.contains("onBandChanged")
        )
        assertTrue(
            "必须清掉节流状态，否则紧接着的手指拖动会被误判",
            setBand.contains("throttle.reset()") && setBand.contains("lastSubmitted = null")
        )
        assertTrue("值要夹在 0..100", setBand.contains("coerceIn(0, 100)"))
    }

    @Test
    fun theDisabledGraphIsNotAdvertisedAsAdjustable() {
        val code = graph()
        val node = code.substringAfter("override fun onInitializeAccessibilityNodeInfo")
            .substringBefore("override fun performAccessibilityAction")
        assertTrue(
            "关掉「自定义」时不该告诉读屏可以调（与视觉上的变灰一致）",
            node.contains("if (!graphEnabled)") && node.contains("info.isEnabled = false")
        )
        val action = code.substringAfter("override fun performAccessibilityAction")
        assertTrue(
            "动作入口也要按 graphEnabled 短路",
            action.contains("if (!graphEnabled) return super.performAccessibilityAction")
        )
    }

    @Test
    fun theSummaryStringExistsAndHasSixPlaceholders() {
        val strings = File(module(), "src/main/res/values/strings.xml").readText()
        val line = strings.lines().firstOrNull { it.contains("name=\"a11y_eq_summary\"") }
        assertTrue("必须有 a11y_eq_summary 字符串", line != null)
        for (i in 1..6) {
            assertTrue("必须含第 " + i + " 个占位符", line!!.contains("%" + i))
        }
        assertFalse("占位符写错成 $ 会导致格式化异常", line!!.contains("$1$"))
    }
}
