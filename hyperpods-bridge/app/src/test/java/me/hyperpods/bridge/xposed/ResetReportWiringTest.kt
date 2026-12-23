package me.hyperpods.bridge.xposed

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-21 修（审查 `xposed.md` S4-1）：**说假话的日志**。
 *
 * **缺陷原形**：`BatteryUiInjector.watchReverts` 挂了一个 `TextWatcher`，但它的
 * `afterTextChanged` 里只有一句 `return` —— 既不报告、也不调 `callerStack()`；
 * 而同一函数末尾却打印「watching value view … for resets」，让人以为它会告诉你谁把
 * "-" 写回来了。`callerStack()` 因此是**全仓零调用**的死代码。
 *
 * 这属于本项目六大坑里的「看着有、其实不动」：日志承诺了一个不存在的能力。
 * 现在改成真的报告（同控件一次 + 全局 30s 节流）。
 */
class ResetReportWiringTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private fun code(): String =
        File(module(), "src/main/java/me/hyperpods/bridge/xposed/BatteryUiInjector.kt").readText()

    /** 按花括号配对截出 watchReverts 函数体（不能靠"下一个成员"正则，函数体里注释会误触发）。 */
    private fun watchReverts(): String {
        val src = code()
        val start = src.indexOf("private fun watchReverts(")
        assertTrue("watchReverts 必须还在（锚点漂了就更新本测试）", start >= 0)
        var depth = 0
        var seen = false
        for (k in start until src.length) {
            when (src[k]) {
                '{' -> { depth++; seen = true }
                '}' -> { depth--; if (seen && depth == 0) return src.substring(start, k + 1) }
            }
        }
        return src.substring(start)
    }

    @Test
    fun theWatcherActuallyReportsInsteadOfOnlyReturning() {
        val body = watchReverts()
        assertTrue("afterTextChanged 里必须真的判一次要不要报告", body.contains("shouldReportReset("))
        assertTrue("并且真的把栈打出去", body.contains("reportReset("))
        assertTrue(
            "栈必须在 afterTextChanged 里取（callerStack 遇到 me.hyperpods 帧就 break，" +
                "挪进被调函数会打出空串）",
            body.contains("callerStack()")
        )
        assertFalse(
            "不能再出现「算了 t 之后直接 return、什么都不做」的空实现",
            Regex("""if \(t != "-" && t != "--"\) return\s*}""").containsMatchIn(body)
        )
    }

    @Test
    fun theWatcherDoesNotPinTheView() {
        // 原有设计：监听器不得引用视图本身，否则 WeakHashMap 的键就失去意义（视图会被监听器钉住）。
        // 注意：判据必须**精确截出匿名对象那一块**再查。第一版我用
        // `object : TextWatcher \{[\s\S]*?\btv\b` 这种懒匹配，它会跑出匿名对象、
        // 把函数后面合法的 tv 用法（addTextChangedListener(tv) 等）也算进来 → 误报。
        val body = watchReverts()
        val anchor = "object : TextWatcher {"
        val start = body.indexOf(anchor)
        assertTrue("找不到 TextWatcher 匿名对象", start >= 0)
        var depth = 0
        var seen = false
        var end = -1
        for (k in start until body.length) {
            when (body[k]) {
                '{' -> { depth++; seen = true }
                '}' -> { depth--; if (seen && depth == 0) { end = k; break } }
            }
        }
        assertTrue("匿名对象没有闭合", end > start)
        val watcherObject = body.substring(start, end + 1)
        assertFalse("watcher 里不能捕获 TextView，只能捕获控件名（String）", watcherObject.contains("tv"))
        assertTrue("应当先把控件名取成 String 再捕获", body.contains("val viewName = idNameOf(tv)"))
    }

    @Test
    fun reportingIsThrottledSoItCannotFloodLogcat() {
        val src = code()
        assertTrue("必须有去重集合", src.contains("resetReported"))
        assertTrue("必须有全局间隔常量", src.contains("RESET_REPORT_MIN_INTERVAL_MS"))
        val fn = src.substringAfter("private fun shouldReportReset(").substringBefore("private fun reportReset(")
        assertTrue("同一控件只报一次", fn.contains("resetReported.add(viewName)"))
        assertTrue("两次之间要卡最小间隔", fn.contains("RESET_REPORT_MIN_INTERVAL_MS"))
    }
}
