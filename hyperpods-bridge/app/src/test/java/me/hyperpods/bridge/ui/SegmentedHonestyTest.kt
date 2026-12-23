package me.hyperpods.bridge.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/** 20261021-seghonest1：分段控件与选项行的「假成功 / 假焦点 / 裁字」。 */
class SegmentedHonestyTest {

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

    private val strings: String get() = File(module(), "src/main/res/values/strings.xml").readText()
    private val dimens: String get() = File(module(), "src/main/res/values/dimens.xml").readText()

    /** 标签不该成为第二个焦点（四段控件曾变成 8 个焦点、同名播两遍）。 */
    @Test
    fun theSegmentedLabelsAreNotASecondFocus() {
        val seg = src("IosSegmented.kt")
        val labelBlock = seg.substringAfter("val label = TextView(context, null, 0, R.style.HpText_Footnote)",)
            .substringBefore("iconRow.addView(cell)")
        assertTrue("标签要屏蔽无障碍", labelBlock.contains("importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO"))
    }

    /** 选项行必须回传"这次到底成没成"，冻结的震动不能先给。 */
    @Test
    fun selectingAnOptionReportsWhetherItWasAccepted() {
        assertTrue(src("IosOptionRow.kt").contains("var onSelected: (() -> Boolean)?"))
        val row = src("IosOptionRow.kt")
        val click = row.substringAfter("setOnClickListener {").substringBefore("onSelected?.invoke()")
        assertFalse("震动不能无条件先给", click.contains("performHapticFeedback"))
        assertTrue(strings.contains("name=\"row_choice_unavailable\""))
        val main = SourceTree.unit(SourceUnit.MAIN_ACTIVITY)
        val choice = src("IosRow.kt")
        assertTrue("不可用由共享入口判断", choice.contains("if (!isChoiceAvailable())"))
        assertTrue("不可用由共享入口提示", choice.contains("toast(R.string.row_choice_unavailable)"))
        assertTrue("写入失败保留具体原因", choice.contains("toastCode(code)"))
        assertEquals2("宿主不再用第二条提示覆盖真实失败原因", 0,
            Regex("R.string.row_choice_unavailable").findAll(main).count())
        assertEquals2("两处宿主都使用同一选择入口", 2,
            Regex("""val accepted = row\.applyChoice\(index(?:, target)?\)""").findAll(main).count())
        assertEquals2("两处宿主都遵守选择是否成功的返回值", 2,
            Regex("""if \(accepted\)""").findAll(main).count())
    }

    /** 标签行高度要能随字体放大长高（写死 38dp 会裁掉第二行）。 */
    @Test
    fun theLabelRowHeightFollowsTheFontScale() {
        assertTrue(dimens.contains("name=\"hp_segment_label_row\""))
        val seg = src("IosSegmented.kt")
        assertTrue(seg.contains("R.dimen.hp_segment_label_row"))
        assertFalse("不许再写死 38dp", seg.contains("(38 * resources.displayMetrics.density)"))
    }

    /**
     * 「了解更多…」蓝链（2026-10-24 用户口径「去掉了解更多」）连同它的整条实现一起下线：
     * hpKind="link"、IosRow.Kind.LINK、action:hearing_learn_more、外跳 URL 与 toast 都不该留。
     * 只删布局不删枚举，会让 link 变成一条没人用、却仍被当成基线行的死通道。
     */
    @Test
    fun theRemovedLearnMoreLinkStaysRemoved() {
        val ui = module().resolve("src/main")
        val layouts = File(ui, "res/layout").listFiles { f -> f.extension == "xml" }!!
            .joinToString("\n") { it.readText() }
        assertFalse("布局里不该再有 hpKind=\"link\"", layouts.contains("app:hpKind=\"link\""))
        assertFalse("IosRow 不该再保留 LINK 种类", src("IosRow.kt").contains("LINK"))
        assertFalse("attrs.xml 不该再声明 link 枚举", File(ui, "res/values/attrs.xml").readText().contains("name=\"link\""))
        assertFalse("action 通道不该再留着 hearing_learn_more", src("AppFeature.kt").contains("hearing_learn_more"))
        val main = SourceTree.unit(SourceUnit.MAIN_ACTIVITY)
        assertFalse("MainActivity 不该再有外跳链接的处理分支", main.contains("hearing_learn_more"))
        assertFalse("不再外跳，就不需要浏览器兜底文案", strings.contains("name=\"toast_no_browser\""))
        assertFalse("不再外跳，就不需要「了解更多…」这条串", strings.contains("name=\"learn_more\""))
    }

    /** 手指按着的时候不许把格子置灰（否则 UP 被丢掉）。 */
    @Test
    fun aPressedCellIsNotDisabledMidGesture() {
        assertTrue(src("IosSegmented.kt").contains("if (view.isPressed) continue"))
    }

    @Test
    fun horizontalModeLabelsCannotWrapAndSettingsStagesTheStrengthReveal() {
        val seg = src("IosSegmented.kt")
        assertTrue("横向模式标签必须用单行布局，不能只靠 maxLines 请求", seg.contains("label.setSingleLine(true)"))
        assertTrue("纵向窄屏仍要允许完整标签换行", seg.contains("label.setSingleLine(false)"))
        assertTrue("Settings 的蓝环图标要等几何展开过半后再让位给强度滑块",
            seg.contains("HOST_STRENGTH_REVEAL_START = 0.55f"))
        assertTrue("后段交叉淡入要平滑，不能线性硬切", seg.contains("progress * progress * (3f - 2f * progress)"))
    }

    @Test
    fun unknownStrengthIsSpokenByTheSelectedModeWithoutExposingAPlaceholderEditor() {
        val seg = src("IosSegmented.kt")
        assertTrue(seg.contains("selected && (modePending || modeFailure != null || strengthUnknown)"))
        assertTrue(seg.contains("context.getString(R.string.adaptive_strength_unknown)"))
        assertTrue(seg.contains("val fraction = if (strengthUnknown) 0f else adaptiveFraction"))
        assertTrue(seg.contains("editor.isEnabled = !strengthUnknown && isEnabled"))
        assertTrue("stacked layout must not expose an unread strength slider",
            seg.contains("isEnabled && !strengthUnknown"))
    }

    private fun assertEquals2(message: String, expected: Int, actual: Int) {
        org.junit.Assert.assertEquals(message, expected, actual)
    }
}
