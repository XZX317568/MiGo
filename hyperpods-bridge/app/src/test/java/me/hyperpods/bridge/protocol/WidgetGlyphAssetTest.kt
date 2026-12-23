package me.hyperpods.bridge.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Assume.assumeFalse
import me.hyperpods.bridge.BuildConfig
import java.io.File
import kotlin.math.abs

/** Original widgetbolt1 outlines, restored without redrawing. Rings and bolts remain ROM-owned. */
class WidgetGlyphAssetTest {
    @Test fun originalOutlineGlyphsKeepTheirShapeAndThemeContrast() {
        assumeFalse("Public widgets use system-font labels", BuildConfig.PUBLIC_ARTWORK)
        val names = listOf("hp_bud_left", "hp_bud_right", "hp_case")
            .flatMap { listOf("$it.webp", "${it}_dark.webp") }
        assertEquals(names.toSet(), WidgetPatchSpec.ICONS.map { it.first.substringAfterLast('/') }.toSet())
        val dir = File(module(), "src/main/assets/widgetpatch")
        val images = decode(names.map { File(dir, it) }).associateBy { it.name }
        for ((name, glyph) in images) {
            assertEquals(name, 110, glyph.w)
            assertEquals(name, 110, glyph.h)
            val ink = glyph.pixels.count { alpha(it) >= 128 }
            val isCase = name.startsWith("hp_case")
            assertTrue("$name must remain an outline", ink in if (isCase) 1000..1250 else 650..850)
            val box = if (isCase) intArrayOf(29, 31, 80, 78) else intArrayOf(38, 25, 70, 84)
            for (y in 0 until glyph.h) for (x in 0 until glyph.w) {
                val px = glyph.pixels[y * glyph.w + x]
                if (alpha(px) == 0) continue
                assertTrue("$name outside original ring-safe bounds", x in box[0]..box[2] && y in box[1]..box[3])
                if (alpha(px) < 128) continue
                val r = (px shr 16) and 255; val g = (px shr 8) and 255; val b = px and 255
                assertEquals("$name neutral outline", r, g)
                assertEquals("$name no coloured ring or product art", r, b)
                assertTrue("$name theme contrast", if (name.contains("_dark")) r > 240 else r < 15)
            }
            if (isCase) {
                assertClear(glyph, 55, 45) // hollow lid
                assertClear(glyph, 55, 60) // hollow lower body
                for (x in 40..68) assertTrue("lid separator", at(glyph, x, 50) >= 190)
            } else {
                val left = name.startsWith("hp_bud_left")
                assertClear(glyph, 54, 40) // hollow earpiece
                assertClear(glyph, if (left) 62 else 46, 65) // hollow stem
                assertTrue("original outward grille", at(glyph, if (left) 49 else 59, 40) >= 190)
                assertTrue("stem direction", at(glyph, if (left) 58 else 50, 65) >= 190)
                assertClear(glyph, if (left) 50 else 58, 65)
            }
        }
        for (base in listOf("hp_bud_left", "hp_bud_right", "hp_case")) {
            val light = images.getValue("$base.webp"); val dark = images.getValue("${base}_dark.webp")
            // Archived WebP alpha quantisation differs by at most two levels, not a new shape.
            for (i in light.pixels.indices) assertTrue("$base theme shape", abs(alpha(light.pixels[i]) - alpha(dark.pixels[i])) <= 2)
        }
        for (theme in listOf("", "_dark")) {
            val left = images.getValue("hp_bud_left$theme.webp")
            val right = images.getValue("hp_bud_right$theme.webp")
            var difference = 0L
            // Original outlines are centred on x=54; retain their archived subpixel rasterisation.
            for (y in 0 until 110) for (x in 0..108) difference += abs(at(left, x, y) - at(right, 108 - x, y))
            assertTrue("left/right mirror outlines", difference.toDouble() / (109 * 110) < 0.2)
        }
    }

    private fun at(glyph: Glyph, x: Int, y: Int) = alpha(glyph.pixels[y * glyph.w + x])
    private fun assertClear(glyph: Glyph, x: Int, y: Int) =
        assertTrue("${glyph.name} must stay hollow at $x,$y", at(glyph, x, y) < 5)
    private fun alpha(px: Int) = (px ushr 24) and 255

    private fun decode(files: List<File>): List<Glyph> {
        val errors = mutableListOf<String>()
        decodeWithPython(files)?.let { return it }
            ?: errors.add("python/PIL unavailable")
        decodeWithFfmpeg(files, errors)?.let { return it }
        throw AssertionError("解不开环内图标：${errors.joinToString("; ")}")
    }

    private fun decodeWithPython(files: List<File>): List<Glyph>? {
        val script = """
            import sys
            from PIL import Image
            dest = sys.argv[1]
            with open(dest, 'wb') as handle:
                for path in sys.argv[2:]:
                    image = Image.open(path).convert('RGBA')
                    width, height = image.size
                    name = path.replace('\\', '/').split('/')[-1].encode('utf-8')
                    handle.write(len(name).to_bytes(2, 'little'))
                    handle.write(name)
                    handle.write(width.to_bytes(2, 'little'))
                    handle.write(height.to_bytes(2, 'little'))
                    handle.write(image.tobytes())
            """.trimIndent()
        val candidates = buildList {
            System.getenv("HP_PYTHON")?.takeIf { it.isNotBlank() }?.let { add(listOf(it)) }
            add(listOf("py", "-3"))
            add(listOf("python3"))
            add(listOf("python"))
        }
        for (python in candidates) {
            val out = File.createTempFile("widget-glyph", ".raw")
            try {
                val process = ProcessBuilder(
                    python + listOf("-c", script, out.absolutePath) + files.map { it.absolutePath }
                ).redirectErrorStream(true).start()
                process.inputStream.bufferedReader().use { it.readText() }
                val code = process.waitFor()
                if (code == 0 && out.length() > 0) {
                    val data = out.readBytes()
                    var cursor = 0
                    val glyphs = ArrayList<Glyph>()
                    while (cursor < data.size) {
                        val nameLen = readShort(data, cursor)
                        cursor += 2
                        val name = data.copyOfRange(cursor, cursor + nameLen).decodeToString()
                        cursor += nameLen
                        val width = readShort(data, cursor)
                        cursor += 2
                        val height = readShort(data, cursor)
                        cursor += 2
                        val pixels = IntArray(width * height)
                        for (i in pixels.indices) {
                            val r = data[cursor].toInt() and 0xFF
                            val g = data[cursor + 1].toInt() and 0xFF
                            val b = data[cursor + 2].toInt() and 0xFF
                            val a = data[cursor + 3].toInt() and 0xFF
                            pixels[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
                            cursor += 4
                        }
                        glyphs.add(Glyph(name, width, height, pixels))
                    }
                    return glyphs
                }
            } catch (_: Throwable) {
            } finally {
                out.delete()
            }
        }
        return null
    }

    private fun decodeWithFfmpeg(files: List<File>, errors: MutableList<String>): List<Glyph>? {
        return try {
            files.map { file ->
                val process = ProcessBuilder(
                    "ffmpeg", "-v", "error", "-i", file.absolutePath,
                    "-f", "image2", "-vcodec", "pam", "-pix_fmt", "rgba", "-"
                ).start()
                val pamBytes = process.inputStream.readBytes()
                val stderr = process.errorStream.bufferedReader().use { it.readText() }
                val code = process.waitFor()
                if (code != 0 || pamBytes.isEmpty()) {
                    errors.add("ffmpeg(${file.name}): exit=$code $stderr")
                    return null
                }
                parsePam(file.name, pamBytes) ?: run {
                    errors.add("PAM parse failed for ${file.name}")
                    return null
                }
            }
        } catch (t: Throwable) {
            errors.add("ffmpeg: ${t.javaClass.simpleName} ${t.message}")
            null
        }
    }

    private fun parsePam(name: String, data: ByteArray): Glyph? {
        var pos = 0
        var width = -1
        var height = -1
        var depth = -1
        while (pos < data.size) {
            val nl = (pos until data.size).firstOrNull { data[it] == '\n'.code.toByte() } ?: return null
            val line = data.copyOfRange(pos, nl).decodeToString().trim()
            pos = nl + 1
            if (line == "ENDHDR") break
            when {
                line.startsWith("WIDTH ") -> width = line.removePrefix("WIDTH ").trim().toIntOrNull() ?: return null
                line.startsWith("HEIGHT ") -> height = line.removePrefix("HEIGHT ").trim().toIntOrNull() ?: return null
                line.startsWith("DEPTH ") -> depth = line.removePrefix("DEPTH ").trim().toIntOrNull() ?: return null
            }
        }
        if (width <= 0 || height <= 0 || depth != 4) return null
        val needed = width * height * 4
        if (data.size - pos < needed) return null
        val pixels = IntArray(width * height)
        var cursor = pos
        for (i in pixels.indices) {
            val r = data[cursor].toInt() and 0xFF
            val g = data[cursor + 1].toInt() and 0xFF
            val b = data[cursor + 2].toInt() and 0xFF
            val a = data[cursor + 3].toInt() and 0xFF
            pixels[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
            cursor += 4
        }
        return Glyph(name, width, height, pixels)
    }

    private fun readShort(data: ByteArray, at: Int) =
        (data[at].toInt() and 0xFF) or ((data[at + 1].toInt() and 0xFF) shl 8)

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            if (File(dir, "app/src/main/AndroidManifest.xml").isFile) return File(dir, "app")
            dir = dir.parentFile
        }
        error("找不到 app 模块")
    }

    private data class Glyph(val name: String, val w: Int, val h: Int, val pixels: IntArray)
}
