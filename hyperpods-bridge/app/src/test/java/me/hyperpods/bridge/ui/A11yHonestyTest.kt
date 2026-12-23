package me.hyperpods.bridge.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/** 20261021-a11y1：自绘控件的读屏可达性。 */
class A11yHonestyTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private fun src(rel: String): String =
        File(module(), "src/main/java/me/hyperpods/bridge/ui/" + rel).readText()

    private val strings: String
        get() = File(module(), "src/main/res/values/strings.xml").readText()

    /** 读屏用户没有物理键盘：没有"切换频段"动作就只能改低频。 */
    @Test
    fun theEqCurveCanSwitchBandsWithoutAKeyboard() {
        val eq = src("IosEqGraph.kt")
        assertTrue(eq.contains("switchBandAction"))
        assertTrue(eq.contains("info.addAction(switchBandAction)"))
        assertTrue("换档后要念出当前档位", eq.contains("R.string.a11y_eq_band"))
        assertTrue(strings.contains("name=\"a11y_eq_band\""))
    }

    /** 停用的曲线不能报成"可调的 SeekBar"。 */
    @Test
    fun aDisabledCurveIsAnnouncedAsDisabled() {
        assertTrue(src("IosEqGraph.kt").contains("info.isEnabled = false"))
    }

    /** 拖动中途被 detach 时要取消，否则 setBands 会一直早退。 */
    @Test
    fun detachingCancelsAnInFlightDrag() {
        val eq = src("IosEqGraph.kt")
        val detach = eq.substringAfter("override fun onDetachedFromWindow").substringBefore("override fun onKeyDown")
        assertTrue(detach.contains("cancelDrag()"))
    }

    /** 状态被别处改掉要播报；置灰的开关不能报可点。 */
    @Test
    fun theSwitchReportsChangesAndItsDisabledState() {
        val sw = src("IosSwitch.kt")
        assertTrue(sw.contains("TYPE_WINDOW_CONTENT_CHANGED"))
        assertTrue(sw.contains("info.isClickable = isEnabled"))
        assertTrue(sw.contains("info.isEnabled = isEnabled"))
    }

    @Test
    fun anUnreadSwitchIsNotAnnouncedAsAConfirmedUncheckedSwitch() {
        val row = src("IosRow.kt")
        assertTrue(row.contains("info.isCheckable = switchValueKnown"))
        assertTrue(row.contains("info.isClickable = actionable"))
        assertTrue(row.contains("if (switchValueKnown) \"android.widget.Switch\" else \"android.view.View\""))
        assertTrue(row.contains("if (!switchValueKnown) context.getString(R.string.device_info_unread)"))
        assertTrue(row.contains("(!switchValueKnown || !isEnabled)) return false"))
        assertTrue(row.contains("R.string.a11y_switch_on else R.string.a11y_switch_off"))
    }

    /** 充电态必须有文本出口。 */
    @Test
    fun chargingIsSpokenNotJustDrawn() {
        val view = src("IosBatteryView.kt")
        assertTrue(view.contains("private fun updateA11yDescription()"))
        assertTrue(view.contains("R.string.a11y_battery_charging"))
        assertTrue(strings.contains("name=\"a11y_battery_charging\""))
        val main = SourceTree.unit(SourceUnit.MAIN_ACTIVITY)
        assertTrue("主页头图要把标签喂给控件", main.contains("a11yLabel = getString(R.string.app_battery_left)"))
    }
}