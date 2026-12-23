package me.hyperpods.bridge.ui

import me.hyperpods.bridge.xposed.NAV_SUMMARY
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * OI-K172 守卫：注入页「电池与健康」导航副标题不能对不支持的型号许诺「心率监测」。
 *
 * HRM 是 Pro 3 能力（`AirPodsModel.kt`），Pro 2 上该行会被能力过滤隐藏；而导航副标题是静态文案，
 * 2026-10-27 真机（A3049）看到副标题写「心率监测」、页内却没有该行。现在文案只允许提所有型号都有
 * 的「优化电池充电 / 充电盒提醒」。以后谁想把心率写回去，必须先证明它是全型号能力。
 */
class NavSummaryHonestyTest {

    private fun moduleDir(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/res").isDirectory) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private fun strings(relative: String): Map<String, String> {
        val f = File(moduleDir(), relative)
        assertTrue("缺资源文件：$relative", f.isFile)
        return Regex("""<string name="([^"]+)">([\s\S]*?)</string>""")
            .findAll(f.readText()).associate { it.groupValues[1] to it.groupValues[2] }
    }

    @Test
    fun advSummaryOnlyMentionsFeaturesEveryModelHas() {
        val zh = strings("src/main/res/values/strings.xml")
        val en = strings("src/main/res/values-en/strings.xml")
        val zhAdv = zh["nav_summary_adv"] ?: throw AssertionError("缺 nav_summary_adv（中文）")
        val enAdv = en["nav_summary_adv"] ?: throw AssertionError("缺 nav_summary_adv（英文）")
        assertFalse("Pro 2 没有心率监测，副标题不许写「心率」：$zhAdv", zhAdv.contains("心率"))
        assertFalse("Pro 2 has no heart-rate row: $enAdv", enAdv.contains("Heart rate", ignoreCase = true))
        assertTrue("副标题应提所有型号都有的充电盒提醒（中文）：$zhAdv", zhAdv.contains("充电盒"))
        assertTrue("英文副标题应提充电盒提醒：$enAdv", enAdv.contains("Case alert", ignoreCase = true))
    }

    @Test
    fun navSummaryStillPointsAtTheGuardedResource() {
        assertEquals("给「电池与健康」导航行选错资源了", "nav_summary_adv", NAV_SUMMARY["adv"])
    }
}