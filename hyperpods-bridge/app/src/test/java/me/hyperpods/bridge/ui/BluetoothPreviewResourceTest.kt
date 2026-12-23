package me.hyperpods.bridge.ui

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import me.hyperpods.bridge.BuildConfig
import org.w3c.dom.Element

class BluetoothPreviewResourceTest {
    private fun main(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            File(dir, "src/main").takeIf { File(it, "res").isDirectory }?.let { return it }
            dir = dir.parentFile
        }
        error("Module root missing")
    }

    private fun entries(path: String): List<Element> {
        val root = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(main(), path)).documentElement
        return (0 until root.childNodes.length).mapNotNull { root.childNodes.item(it) as? Element }
    }

    @Test fun previewHasNoDeviceOrPaymentSideEffects() {
        val source = listOf("BluetoothPreviewView.kt", "SystemSurfacePreviewView.kt")
            .joinToString("\n") { File(main(), "java/me/hyperpods/bridge/ui/$it").readText() }
        assertFalse("Local UI only", Regex("HpControlBus|ListeningRowSource|SharedPreferences|EntitlementStore|Intent\\(|bindService|sendBroadcast|WebView|URLConnection|OkHttp").containsMatchIn(source))
        assertTrue(source.contains("onSupport?.invoke()"))
        assertTrue(source.contains("R.drawable.hp_bluetooth_preview"))
        assertTrue(source.contains("adjustViewBounds = true"))
        assertEquals("Only the support action is interactive", 1, Regex("setOnClickListener").findAll(source).count())
        assertFalse(source.contains("savePreviewState"))
        assertFalse(source.contains("restorePreviewState"))
        assertFalse(source.contains("selectMode"))
        assertFalse(source.contains("expandCategory"))
        assertFalse("No ellipsis or fixed text height", Regex("maxLines\\s*=|ellipsize\\s*=|setTextSize\\(").containsMatchIn(source))
    }

    @Test fun previewCopyIsCompleteAndTruthfulInBothLanguages() {
        val zh = entries("res/values/strings_bluetooth_preview.xml")
        val en = entries("res/values-en/strings_bluetooth_preview.xml")
        assertEquals(zh.filter { it.getAttribute("translatable") != "false" }.map { it.getAttribute("name") }.toSet(),
            en.map { it.getAttribute("name") }.toSet())
        for (set in listOf(zh, en)) {
            assertEquals("Unique names", set.size, set.map { it.getAttribute("name") }.toSet().size)
            for (entry in set) {
                assertTrue(entry.textContent.isNotBlank())
                assertFalse(Regex("诚信|honou?r[- ](?:system|support|payment|based)|GPS|iCloud|Find My network", RegexOption.IGNORE_CASE).containsMatchIn(entry.textContent))
            }
        }
        val copy = zh.associate { it.getAttribute("name") to it.textContent }
        assertTrue(copy.getValue("bt_preview_demo").contains("电量为示例"))
        assertTrue(copy.getValue("bt_preview_intro").contains("图标原位展开"))
        assertTrue(copy.getValue("bt_preview_picture_description").contains("强度滑块"))
        assertTrue(copy.getValue("bt_preview_picture_description").contains("关闭选项收起"))
        assertTrue(copy.getValue("bt_preview_picture_description").contains("65%"))
        assertTrue(copy.getValue("bt_preview_slider_description").contains("图片不可操作"))
        assertEquals("模式与强度，\\n一处完成。", copy.getValue("bt_preview_headline"))
        assertTrue(copy.getValue("bt_preview_compatibility").contains("LSPosed"))
        assertFalse("No trial instructions in a static picture page", zh.any { it.textContent.contains("点按体验") })
    }

    @Test fun nativePaletteAndStaticPicturesCoverBothLanguagesAndAppearances() {
        val light = entries("res/values/styles_bluetooth_preview.xml").filter { it.tagName == "color" }.map { it.getAttribute("name") }.toSet()
        val dark = entries("res/values-night/colors_bluetooth_preview.xml").map { it.getAttribute("name") }.toSet()
        assertEquals(light, dark)
        for (folder in listOf("drawable-xxhdpi", "drawable-night-xxhdpi", "drawable-en-xxhdpi", "drawable-en-night-xxhdpi")) {
            for (name in listOf("hp_bluetooth_preview", "hp_adaptive_preview")) {
                if (BuildConfig.PUBLIC_ARTWORK) {
                    val res = File(main().parentFile.parentFile, "build/generated/publicArtwork/res")
                    val alias = File(res, "$folder/$name.xml")
                    assertTrue("Public source uses a framework resource", alias.readText().contains("@android:drawable/"))
                    assertFalse(File(res, "$folder/$name.png").exists())
                    continue
                }
                val file = File(main(), "res/$folder/$name.png")
                assertTrue("Picture must be bundled: $folder/$name", file.isFile)
                java.io.DataInputStream(file.inputStream()).use { png ->
                    assertEquals("PNG signature", 0x89504e470d0a1a0aUL.toLong(), png.readLong())
                    assertEquals(13, png.readInt())
                    assertEquals("IHDR", 0x49484452, png.readInt())
                    val width = png.readInt()
                    assertEquals("High-resolution 400dp picture", 1200, width)
                    val height = png.readInt()
                    if (name == "hp_bluetooth_preview") assertTrue(height > width)
                    else assertTrue("The home page shows the wide native control detail", height in 250..450)
                }
            }
        }
    }

    @Test fun bothPagesAndTheExportDoNotLoadOfficialDevicePictures() {
        for (name in listOf("SystemEnhancementsView.kt", "BluetoothPreviewView.kt", "SystemSurfacePreviewView.kt")) {
            val source = File(main(), "java/me/hyperpods/bridge/ui/$name").readText()
            assertFalse("No direct or fallback official device art: $name",
                Regex("AppleDeviceArt|R\\.drawable\\.(?:pair_|airpods_)").containsMatchIn(source))
        }
        assertFalse("Withdrawn illustration has no optional loader",
            File(main(), "java/me/hyperpods/bridge/ui/SupportArtwork.kt").exists())
        val exporter = File(main().parentFile, "renderTest/java/me/hyperpods/bridge/ui/BluetoothPreviewArtworkTest.kt").readText()
        assertFalse("No official picture embedded inside the PNG", exporter.contains("AppleDeviceArt"))
        assertTrue("Export uses the production in-icon control", exporter.contains("IosAdaptiveStrengthControl"))
        assertTrue(exporter.contains("save(\"hp_adaptive_preview\", expanded)"))
    }
}
