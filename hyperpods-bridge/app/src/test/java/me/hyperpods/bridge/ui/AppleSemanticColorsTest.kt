package me.hyperpods.bridge.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 背景、原色与装饰沿用 Apple 公开语义色，避免对文字的修正意外改变模式图标和插图。
 * 次要文字与动作文字的可读性由 AppTextContrastTest 按实际合成背景检查，
 * 不再把低对比度的浅色 secondaryLabel 固定成验收值。
 */
class AppleSemanticColorsTest {

    private fun moduleDir(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/res").isDirectory) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private fun palette(sub: String): Map<String, String> {
        val f = File(moduleDir(), "src/main/res/" + sub + "/colors.xml")
        assertTrue("缺色板文件：" + f.path, f.isFile)
        return Regex("""<color name="([^"]+)">([^<]+)</color>""")
            .findAll(f.readText())
            .associate { it.groupValues[1] to it.groupValues[2].trim() }
    }

    /** 语义名 → (浅色, 深色)，值取 Apple 公开的 system 色板。 */
    private val semantic = mapOf(
        "hp_grouped_bg" to ("#F2F2F7" to "#000000"),        // systemGroupedBackground
        "hp_card_bg" to ("#FFFFFF" to "#1C1C1E"),           // secondarySystemGroupedBackground
        "hp_label" to ("#000000" to "#FFFFFF"),             // label
        "hp_label3" to ("#4D3C3C43" to "#4DEBEBF5"),        // tertiaryLabel   .3
        "hp_separator" to ("#4A3C3C43" to "#A6545458"),     // separator       rgba(60,60,67,.29) / rgba(84,84,88,.65)
        "hp_tint" to ("#007AFF" to "#0A84FF"),              // systemBlue
        "hp_green" to ("#34C759" to "#30D158"),             // systemGreen
        "hp_red" to ("#FF3B30" to "#FF453A"),               // systemRed
        "hp_orange" to ("#FF9500" to "#FF9F0A"),            // systemOrange
        "hp_yellow" to ("#FFCC00" to "#FFD60A"),            // systemYellow
        "hp_purple" to ("#AF52DE" to "#BF5AF2"),            // systemPurple
        "hp_teal" to ("#30B0C7" to "#40C8E0"),              // systemTeal
        "hp_indigo" to ("#5856D6" to "#5E5CE6"),            // systemIndigo
        "hp_gray" to ("#8E8E93" to "#8E8E93"),              // systemGray（深浅同值）
        "hp_gray4" to ("#D1D1D6" to "#3A3A3C"),             // systemGray4
        "hp_switch_on" to ("#34C759" to "#30D158")          // 开着 = systemGreen
    )

    @Test
    fun lightAndDarkMatchAppleSemanticValues() {
        val light = palette("values")
        val dark = palette("values-night")
        val bad = ArrayList<String>()
        for ((name, pair) in semantic) {
            if (light[name] != pair.first) bad += name + " 浅色应 " + pair.first + "，实际 " + light[name]
            if (dark[name] != pair.second) bad += name + " 深色应 " + pair.second + "，实际 " + dark[name]
        }
        assertEquals("语义色必须与 Apple 公开色板一致：" + bad, emptyList<String>(), bad)
    }

    @Test
    fun bothPalettesDefineTheSameNames() {
        val light = palette("values").keys.filter { it.startsWith("hp_") }.toSet()
        val dark = palette("values-night").keys.filter { it.startsWith("hp_") }.toSet()
        assertEquals("两套色板名字必须一一对应（缺一个就会在深色下露浅色值）", light, dark)
    }
}
