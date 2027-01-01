package me.hyperpods.bridge.widget

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 20261022-widgetnative1：电池小组件对齐小米原生「设备电量」观感。
 *
 * 真机 2026-10-22 对比：原生是深色胶囊 + 粗环 + 环内浅色图标；
 * 我们原来是浅色底 + 细环 + 图标默认 invisible（断连时被设成 INVISIBLE）→ 看着像"四个空心圆点"。
 */
class WidgetNativeStyleTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private fun res(rel: String): String = File(module(), "src/main/res/" + rel).readText()

    /** 电池小组件要用深色底。 */
    @Test
    fun theBatteryWidgetUsesTheDarkPill() {
        assertTrue(res("layout/widget_airpods_battery.xml").contains("@drawable/widget_pill_bg_dark"))
        assertTrue("深色底应是近黑", res("drawable/widget_pill_bg_dark.xml").contains("#FF1C1C1E"))
    }

    /** 环要够粗、图标要够大（对齐原生观感）。 */
    @Test
    fun theRingsAreNativeSized() {
        val layout = res("layout/widget_airpods_battery.xml")
        assertTrue("环 42dp", layout.contains("android:layout_width=\"42dp\""))
        // 图标要够饱满：接受 18–24dp 区间（当前 22dp），不把具体数值写死
        val iconSizes = Regex("android:layout_width=\"(\\d+)dp\"").findAll(layout)
            .map { it.groupValues[1].toInt() }.filter { it in 18..24 }.count()
        assertTrue("图标应在 18–24dp（命中 $iconSizes 处）", iconSizes >= 4)
        assertTrue("图标默认可见", !layout.contains("invisible"))
        val ring = res("drawable/widget_ring_progress.xml")
        verifyGeometry(ring, 3)
        verifyGeometry(res("drawable/widget_ring_empty.xml"), 1)
        assertTrue("原生绿", ring.contains("#FF3DDC5B"))
        assertTrue("深灰底", ring.contains("#FF3A3A3C"))
    }

    private fun verifyGeometry(xml: String, expectedLayers: Int) {
        val document = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(org.xml.sax.InputSource(java.io.StringReader(xml)))
        val shapes = document.getElementsByTagName("shape")
        val rings = (0 until shapes.length).map { shapes.item(it) as org.w3c.dom.Element }
            .filter { it.getAttribute("android:shape") == "ring" }
        org.junit.Assert.assertEquals("Every track/progress/empty ring is covered", expectedLayers, rings.size)
        for (shape in rings) {
            fun dimension(name: String, ratio: String): Float = shape.getAttribute("android:$name")
                .takeIf { it.endsWith("dp") }?.removeSuffix("dp")?.toFloat()
                ?: (42f / shape.getAttribute("android:$ratio").toFloat())
            val inner = dimension("innerRadius", "innerRadiusRatio")
            val thickness = dimension("thickness", "thicknessRatio")
            org.junit.Assert.assertEquals("12dp inner radius", 12f, inner, .02f)
            org.junit.Assert.assertEquals("9dp native thickness", 9f, thickness, .02f)
            assertTrue("22dp icon fits in the central opening", inner * 2 >= 22f)
            assertTrue("Outer radius stays within the 42dp View", inner + thickness <= 21.02f)
        }
    }

    /** 深底上图标必须是浅色，否则看不见。 */
    @Test
    fun theIconsAreLightForTheDarkPill() {
        for (f in listOf("widget_ic_earbud.xml", "widget_ic_case.xml", "widget_ic_phone.xml")) {
            val s = res("drawable/" + f)
            assertTrue("$f 应使用浅色描边", s.contains("#FFF5F5F7"))
            assertTrue("$f 不应再是深色", !s.contains("#FF1C1C1E"))
        }
    }
}
