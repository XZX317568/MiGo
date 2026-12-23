package me.hyperpods.bridge.ui

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.pow
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/** Small text is checked after alpha compositing on the surfaces that display it. */
class AppTextContrastTest {
    @Test fun supportingTextRemainsReadableOnItsActualSurfaces() {
        for (dark in listOf(false, true)) {
            val palette = Palette(dark)
            for (background in listOf("hp_card_bg", "hp_grouped_bg", "hp_segment_bg", "hp_support_page_bg")) {
                readable(palette, "secondary on $background", palette.color("hp_label2"), palette.color(background))
            }
            readable(palette, "secondary in a pressed card row", palette.color("hp_label2"),
                composite(palette.color("hp_press_highlight"), palette.color("hp_card_bg")))
            for (background in listOf("hp_support_page_bg", "hp_support_page_surface",
                "hp_support_page_channel_track", "hp_support_page_channel_selected_bg")) {
                readable(palette, "support detail on $background",
                    palette.stateColor("hp_support_secondary_text"), palette.color(background))
                readable(palette, "pressed support detail on $background",
                    palette.stateColor("hp_support_secondary_text", pressed = true),
                    composite(palette.color("hp_press_highlight"), palette.color(background)))
            }
        }
    }

    @Test fun enabledActionTextRemainsReadableWhenPressedOrFocused() {
        for (dark in listOf(false, true)) {
            val palette = Palette(dark)
            for (background in listOf("hp_card_bg", "hp_grouped_bg", "hp_segment_bg",
                "hp_support_page_bg", "hp_support_page_surface", "hp_support_page_channel_track")) {
                val base = palette.color(background)
                readable(palette, "action on $background", palette.stateColor("hp_action_text"), base)
                val highlighted = composite(palette.color("hp_press_highlight"), base)
                readable(palette, "pressed action on $background",
                    palette.stateColor("hp_action_text", pressed = true), highlighted)
                readable(palette, "focused action on $background",
                    palette.stateColor("hp_action_text", focused = true), highlighted)
            }
            for (background in listOf("hp_grouped_bg", "hp_support_page_bg")) {
                readable(palette, "navigation on $background",
                    palette.stateColor("hp_nav_tint"), palette.color(background))
                readable(palette, "pressed navigation on $background",
                    palette.stateColor("hp_nav_tint", pressed = true), palette.color(background))
            }
        }
    }

    @Test fun whitePrimaryActionsRetainContrastThroughTheirHighlight() {
        for (dark in listOf(false, true)) {
            val palette = Palette(dark)
            val primary = palette.color("hp_enhancement_primary")
            readable(palette, "primary action", 0xffffffff.toInt(), primary)
            readable(palette, "pressed primary action", 0xffffffff.toInt(),
                composite(palette.color("hp_press_highlight"), primary))
        }
    }

    @Test fun existingControlGlyphsKeepTheirNonTextContrast() {
        for (dark in listOf(false, true)) {
            val palette = Palette(dark)
            for (background in listOf("hp_card_bg", "hp_grouped_bg", "hp_segment_bg")) {
                readable(palette, "control tint on $background", palette.color("hp_tint"),
                    palette.color(background), minimum = 3.0)
            }
            readable(palette, "unselected mode glyph", palette.color("hp_segment_unselected_tint"),
                palette.color("hp_segment_bg"), minimum = 3.0)
        }
    }

    private class Palette(val dark: Boolean) {
        private val resources: File = run {
            var dir: File? = File(System.getProperty("user.dir") ?: ".")
            while (dir != null && !File(dir, "src/main/res").isDirectory) dir = dir.parentFile
            File(requireNotNull(dir) { "Module resource directory is missing" }, "src/main/res")
        }
        private val values = buildMap {
            for (folder in if (dark) listOf("values", "values-night") else listOf("values")) {
                for (file in File(resources, folder).listFiles().orEmpty().filter { it.extension == "xml" }) {
                    Regex("""<color name="([^"]+)">([^<]+)</color>""").findAll(file.readText()).forEach {
                        put(it.groupValues[1], it.groupValues[2].trim())
                    }
                }
            }
        }

        fun color(name: String): Int {
            val value = values.getValue(name)
            if (value.startsWith("@color/")) return color(value.removePrefix("@color/"))
            val digits = value.removePrefix("#")
            return (digits.toLong(16) or if (digits.length == 6) 0xff000000L else 0L).toInt()
        }

        fun stateColor(name: String, pressed: Boolean = false, focused: Boolean = false,
                       selected: Boolean = false): Int {
            val xml = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(File(resources, "color/$name.xml"))
            val nodes = xml.documentElement.getElementsByTagName("item")
            val states = mapOf("state_enabled" to true, "state_pressed" to pressed,
                "state_focused" to focused, "state_selected" to selected)
            for (index in 0 until nodes.length) {
                val item = nodes.item(index) as Element
                if (states.any { (name, active) ->
                    item.hasAttribute("android:$name") &&
                        item.getAttribute("android:$name").toBoolean() != active
                }) continue
                val result = color(item.getAttribute("android:color").removePrefix("@color/"))
                val alpha = item.getAttribute("android:alpha").toDoubleOrNull() ?: 1.0
                return (result and 0x00ffffff) or (((result ushr 24) * alpha).toInt() shl 24)
            }
            error("No enabled state in $name")
        }
    }

    private fun readable(palette: Palette, description: String, foreground: Int, background: Int,
                         minimum: Double = 4.5) {
        val foregroundLuminance = luminance(composite(foreground, background))
        val backgroundLuminance = luminance(background)
        val ratio = (maxOf(foregroundLuminance, backgroundLuminance) + .05) /
            (minOf(foregroundLuminance, backgroundLuminance) + .05)
        assertTrue("${if (palette.dark) "dark" else "light"} $description: $ratio < $minimum",
            ratio >= minimum)
    }

    private fun composite(foreground: Int, background: Int): Int {
        val alpha = foreground ushr 24
        var result = 0xff000000.toInt()
        for (shift in listOf(16, 8, 0)) {
            val channel = ((foreground ushr shift and 255) * alpha +
                (background ushr shift and 255) * (255 - alpha)) / 255
            result = result or (channel shl shift)
        }
        return result
    }

    private fun luminance(color: Int): Double = listOf(16, 8, 0).map { shift ->
        val channel = (color ushr shift and 255) / 255.0
        if (channel <= .04045) channel / 12.92 else ((channel + .055) / 1.055).pow(2.4)
    }.zip(listOf(.2126, .7152, .0722)).sumOf { (channel, weight) -> channel * weight }
}
