package me.hyperpods.bridge.ui

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/**
 * 20261021-dispatchcoverage1：**[AppFeature.NAMED] 里的每个名字都必须真的有分派分支**。
 *
 * 为什么需要：布局里写 `app:hpFeature="switch:xxx"` 只是字符串，`AppFeatureTest` 只保证"能解析"，
 * 解析成功但 `IosRow` 的 `readBoolOf`/`writeBoolOf` 没写对应分支时，走的是兜底 `else -> fallback/-1`：
 * 行照常显示、点了不报错、**什么都不发生** —— 典型"看着有、其实不动"。
 * 这个测试把"加名字"和"加分支"绑在一起。
 */
class DispatchCoverageTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private val row: String
        get() = File(module(), "src/main/java/me/hyperpods/bridge/ui/IosRow.kt").readText()

    private val main: String
        get() = SourceTree.unit(SourceUnit.MAIN_ACTIVITY)

    private fun body(src: String, from: String, to: String): String {
        val start = src.indexOf(from)
        assertTrue("找不到 $from", start >= 0)
        val end = src.indexOf(to, start + from.length)
        assertTrue("找不到 $from 之后的 $to", end > start)
        return src.substring(start, end)
    }

    /** 每个固定开关都要有读、写两条分派（只有读没写 = 点了不动；只有写没读 = 显示永远错）。 */
    @Test
    fun everyNamedSwitchIsBothReadAndWritten() {
        val read = body(row, "private fun readBoolValue(target: AppFeature?", "private fun readBoolOf(")
        val write = body(row, "private fun switchCommand(", "private fun readSlider()")
        val scoped = File(module(), "src/main/java/me/hyperpods/bridge/backend/ScopedBooleanEditCodec.kt").readText()
        val readLabels = Regex("\"([^\"]+)\"(?=\\s*(?:,\\s*\"[^\"]+\")*\\s*->)")
            .findAll(read).map { it.groupValues[1] }.toSet()
        for (name in AppFeature.SWITCHES) {
            assertTrue("switch:$name 没有读分支", name in readLabels)
            assertTrue("switch:$name 没有写分支", write.contains("\"$name\"") || scoped.contains("\"$name\""))
        }
    }

    /** 每个滑杆都要有读、写两条分派。 */
    @Test
    fun everySliderIsBothReadAndWritten() {
        val read = body(row, "private fun readSlider()", "private fun writeSlider(")
        val write = body(row, "private fun writeSlider(value: Int,", "private fun readInfoText()")
        for (name in AppFeature.SLIDERS) {
            assertTrue("slider:$name 没有读分支", read.contains("\"$name\" ->"))
            assertTrue("slider:$name 没有写分支", write.contains("\"$name\" ->"))
        }
    }

    /** 每个具名选项都要有读、写两条分派。 */
    @Test
    fun everyNamedChoiceIsBothReadAndWritten() {
        val read = body(row, "fun choiceIndex(): Int = when (val f = feature)", "fun isChoiceAvailable()")
        val write = body(row, "fun applyChoice(index: Int", "if (code != 0) {")
        for (name in AppFeature.CHOICES) {
            assertTrue("choice:$name 没有读分支", read.contains("\"$name\" ->"))
            assertTrue("choice:$name 没有写分支", write.contains("\"$name\" ->"))
        }
    }

    /**
     * 每个动作行都要在 `runRowAction` 里有分支（否则点了没反应）。
     *
     * 动作在 `when` 里是拿 `ACTION_<大写>` 常量比的，不是字符串字面量 —— 所以这里同时验
     * 「常量存在且值对得上」和「when 里有这个常量」两件事。
     */
    @Test
    fun everyActionHasAHandler() {
        val action = body(main, "override fun runRowAction(action: String, row: IosRow)", "    /**")
        for (name in AppFeature.ACTIONS) {
            val constant = "ACTION_" + name.uppercase()
            assertTrue(
                "action:$name 没有常量声明（期望 private const val $constant = \"$name\"）",
                main.contains("const val $constant = \"$name\"")
            )
            assertTrue("action:$name 在 runRowAction 里没有分支", action.contains("$constant ->"))
        }
    }

    /** 重命名不属于 action（它走 hpDialog），别再往 ACTIONS 里塞。 */
    @Test
    fun renameIsNotAnAction() {
        assertTrue("rename 应走 hpDialog", !AppFeature.ACTIONS.contains("rename"))
        assertTrue(main.contains("const val DIALOG_RENAME") || row.contains("const val DIALOG_RENAME = \"rename\""))
    }

    @Test
    fun nativeHeadGestureEntryDispatchesToItsNativeEditor() {
        val source = File(module(), "src/main/java/me/hyperpods/bridge/xposed/NativeFeaturePageSession.kt").readText()
        assertTrue(source.contains("KEY_HEAD_GESTURES -> headGestureEditor.show(ctx, screen)"))
        val preferences = File(module(), "src/main/java/me/hyperpods/bridge/xposed/NativeFeaturePreferences.kt").readText()
        assertTrue(preferences.contains("onAction(KEY_HEAD_GESTURES, uiCtx(ctx), screen)"))
    }
}
