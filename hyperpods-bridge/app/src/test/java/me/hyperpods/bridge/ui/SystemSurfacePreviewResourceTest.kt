package me.hyperpods.bridge.ui

import java.io.DataInputStream
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import me.hyperpods.bridge.BuildConfig
import org.w3c.dom.Element
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

class SystemSurfacePreviewResourceTest {
    private fun main(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            File(dir, "src/main").takeIf { File(it, "res").isDirectory }?.let { return it }
            dir = dir.parentFile
        }
        error("Module root missing")
    }
    private fun text(path: String) = File(main(), path).readText()
    private fun copy(path: String): Map<String, String> {
        val root = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(main(), path)).documentElement
        return (0 until root.childNodes.length).mapNotNull { root.childNodes.item(it) as? Element }
            .associate { it.getAttribute("name") to it.textContent }
    }
    @Test fun previewsAreInertAndUseOneSupportAction() {
        val source = text("java/me/hyperpods/bridge/ui/SystemSurfacePreviewView.kt")
        assertFalse(Regex("HpControlBus|EntitlementStore|sendBroadcast|bindService|WebView|Intent\\(").containsMatchIn(source))
        assertEquals(1, Regex("setOnClickListener").findAll(source).count())
        assertTrue(source.contains("isClickable = false"))
        assertTrue(source.contains("adjustViewBounds = true"))
        assertTrue(source.contains("onSupport?.invoke()"))
        assertTrue(source.contains("R.drawable.hp_native_battery_preview"))
        assertFalse(source.contains("R.drawable.hp_hub_preview"))
        assertFalse(Regex("maxLines|ellipsize").containsMatchIn(source))
    }
    @Test fun onlyTheOfficialBatteryWidgetIsPromoted() {
        val support = text("java/me/hyperpods/bridge/ui/SystemEnhancementsView.kt")
        assertFalse(support.contains("\"app_widgets\""))
        for (route in listOf("native_battery_preview")) {
            assertTrue(support.contains("\"$route\""))
            assertTrue(APP_PAGE_SOURCE.containsKey(route))
            assertTrue(File(main(), "res/layout/page_$route.xml").isFile)
            assertTrue(SourceTree.unit(SourceUnit.MAIN_ACTIVITY).contains("\"$route\" to R.layout.page_$route"))
        }
        assertFalse(SystemEnhancementCatalog.coreItemKeys.contains("app_widgets"))
        assertFalse("Withdraw inaccurate hub picture", support.contains("\"hub_preview\""))
        assertFalse(SourceTree.unit(SourceUnit.MAIN_ACTIVITY).contains("\"hub_preview\""))
        assertFalse(File(main(), "res/layout/page_hub_preview.xml").exists())
    }
    @Test fun bilingualCopyNamesTheOfficialSurfaceAndStatesSamples() {
        val zh = copy("res/values/strings_system_surface_preview.xml")
        val en = copy("res/values-en/strings_system_surface_preview.xml")
        assertEquals(zh.keys, en.keys)
        assertTrue((zh.values + en.values).all { it.isNotBlank() })
        assertTrue(zh.getValue("native_battery_preview_intro").contains("系统官方"))
        assertTrue(zh.getValue("native_battery_preview_caption").contains("2×2"))
        assertTrue(zh.getValue("native_battery_preview_description").contains("示例"))
        assertFalse(Regex("诚信|试玩|官方认证|officially certified", RegexOption.IGNORE_CASE).containsMatchIn((zh.values + en.values).joinToString()))
    }
    @Test fun fourStaticPicturesAreBundledForEachSurface() {
        for (folder in listOf("drawable-xxhdpi", "drawable-night-xxhdpi", "drawable-en-xxhdpi", "drawable-en-night-xxhdpi")) {
            for (name in listOf("hp_native_battery_preview")) {
                if (BuildConfig.PUBLIC_ARTWORK) {
                    val res = File(main().parentFile.parentFile, "build/generated/publicArtwork/res")
                    val alias = File(res, "$folder/$name.xml")
                    assertTrue("Public source uses a framework resource", alias.readText().contains("@android:drawable/"))
                    assertFalse(File(res, "$folder/$name.png").exists())
                    continue
                }
                DataInputStream(File(main(), "res/$folder/$name.png").inputStream()).use {
                    assertEquals(0x89504e470d0a1a0aUL.toLong(), it.readLong())
                    assertEquals(13, it.readInt())
                    assertEquals(0x49484452, it.readInt())
                    assertEquals(1200, it.readInt())
                    assertTrue(it.readInt() in 1100..1800)
                }
            }
        }
    }
    @Test fun exportersAndRenderRegressionRemainOptInAndUseOfficialGeometry() {
        val render = File(main().parentFile, "renderTest/java/me/hyperpods/bridge/ui")
        val export = File(render, "SystemSurfaceArtworkTest.kt").readText()
        assertTrue(export.contains("296f / 440f"))
        assertTrue(export.contains("widgetpatch/"))
        assertFalse(Regex("AppleDeviceArt|R\\.drawable\\.pair_|AirPodsBatteryWidgetProvider").containsMatchIn(export))
        val replay = File(render, "SystemSurfacePreviewRenderTest.kt").readText()
        assertTrue(replay.contains("controller.recreate()"))
        assertTrue(replay.contains("picture.performClick()"))
        assertTrue(replay.contains("Support action reachable"))
    }
}
