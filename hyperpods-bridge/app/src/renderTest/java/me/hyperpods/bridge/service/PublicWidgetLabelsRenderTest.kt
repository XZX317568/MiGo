package me.hyperpods.bridge.service

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PublicWidgetLabelsRenderTest {
    @Test fun labelsStayReadableInsideOfficialRingsInBothThemes() {
        val sheet = Bitmap.createBitmap(330, 220, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(sheet)
        for ((row, dark) in listOf(false, true).withIndex()) {
            for ((column, name) in listOf("hp_bud_left", "hp_bud_right", "hp_case").withIndex()) {
                val bytes = PublicWidgetLabels.render("widgetpatch/$name${if (dark) "_dark" else ""}.webp")
                val bitmap = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
                try {
                    assertEquals(110, bitmap.width)
                    assertEquals(110, bitmap.height)
                    var visible = 0
                    for (y in 0 until 110) for (x in 0 until 110) {
                        val pixel = bitmap.getPixel(x, y)
                        if (Color.alpha(pixel) < 128) continue
                        visible++
                        assertTrue("Label fits inside the ring", x in 20..90 && y in 25..85)
                        assertTrue("Theme contrast", if (dark) Color.red(pixel) >= 240 else Color.red(pixel) <= 15)
                    }
                    assertTrue("Text must be visible", visible > 80)
                    canvas.save()
                    canvas.clipRect(column * 110, row * 110, (column + 1) * 110, (row + 1) * 110)
                    canvas.drawColor(if (dark) Color.rgb(32, 32, 32) else Color.WHITE)
                    canvas.drawBitmap(bitmap, column * 110f, row * 110f, null)
                    canvas.restore()
                } finally { bitmap.recycle() }
            }
        }
        try {
            val file = File("build/reports/public-artwork/widget-labels.png")
            file.parentFile.mkdirs()
            file.outputStream().use { sheet.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally { sheet.recycle() }
    }
}
