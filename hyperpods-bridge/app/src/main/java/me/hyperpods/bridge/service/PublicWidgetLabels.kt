package me.hyperpods.bridge.service

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import java.io.ByteArrayOutputStream

/** Public distribution uses system-font labels; the existing ROM owns the rings and layout. */
internal object PublicWidgetLabels {
    internal fun labelFor(asset: String): String = when (asset) {
        "widgetpatch/hp_bud_left.webp", "widgetpatch/hp_bud_left_dark.webp" -> "L"
        "widgetpatch/hp_bud_right.webp", "widgetpatch/hp_bud_right_dark.webp" -> "R"
        "widgetpatch/hp_case.webp", "widgetpatch/hp_case_dark.webp" -> "CASE"
        else -> error("Unknown public widget label")
    }

    @Suppress("DEPRECATION") // WEBP_LOSSLESS starts at API 30; this app also supports API 29.
    fun render(asset: String): ByteArray {
        val label = labelFor(asset)
        val bitmap = Bitmap.createBitmap(110, 110, Bitmap.Config.ARGB_8888)
        try {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = if (asset.endsWith("_dark.webp")) Color.WHITE else Color.BLACK
                typeface = Typeface.DEFAULT_BOLD
                textSize = if (label == "CASE") 19f else 42f
                textAlign = Paint.Align.CENTER
            }
            val metrics = paint.fontMetrics
            Canvas(bitmap).drawText(label, 55f, 55f - (metrics.ascent + metrics.descent) / 2f, paint)
            return ByteArrayOutputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.WEBP, 100, it)) { "Widget label encoding failed" }
                it.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }
}
