package me.hyperpods.bridge.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.View
import me.hyperpods.bridge.R

/** Generic artwork only: an offline page has neither a known model nor live device state. */
internal class OfflineFeatureArt(context: Context, private val page: String) : View(context) {
    private val tint = context.getColor(when (page) {
        "calls", "find", "battery" -> R.color.hp_green
        "eq" -> R.color.hp_indigo
        "gestures" -> R.color.hp_teal
        "a11y" -> R.color.hp_ic_a11y
        "sounds" -> R.color.hp_eq_curve
        else -> R.color.hp_gray
    })
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = tint
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val wash = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = RadialGradient(0f, 0f, 1f, tint, tint and 0x00ffffff, Shader.TileMode.CLAMP)
    }
    private val path = Path()
    private val leftBud = if (page == "battery") null else AppleDeviceArt.drawable(context, R.drawable.pair_pro2_left)
    private val rightBud = when (page) {
        "sounds", "eq", "gestures", "a11y", "calls", "battery" -> null
        else -> AppleDeviceArt.drawable(context, R.drawable.pair_pro2_right)
    }
    private val case = when (page) {
        "battery", "device", "version" -> AppleDeviceArt.drawable(context, R.drawable.pair_pro2_case)?.apply {
            // Neutralise the green LED baked into the case photograph.
            colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
        }
        else -> null
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onDraw(canvas: Canvas) {
        val unit = minOf(width / 240f, height / 128f, resources.displayMetrics.density)
        val checkpoint = canvas.save()
        canvas.translate(width / 2f, height / 2f)
        canvas.scale(unit, unit)
        canvas.translate(-120f, -64f)
        canvas.drawFeature()
        canvas.restoreToCount(checkpoint)
    }

    private fun Canvas.drawFeature() {
        when (page) {
            "sounds" -> soundWaves()
            "eq" -> equalizer()
            "gestures" -> touch()
            "a11y" -> metronome()
            "calls" -> voice()
            "find" -> radar()
            "battery" -> chargingCase()
            "device", "version" -> {
                glow(120f, 72f, 108f, 50f, 30)
                product(leftBud, 46f, 67f, 52f)
                product(rightBud, 89f, 67f, 52f)
                product(case, 165f, 64f, 68f)
            }
            else -> {
                glow(120f, 65f, 92f, 58f, 32)
                product(leftBud, 86f, 69f, 78f, -12f)
                product(rightBud, 154f, 59f, 78f, 12f)
            }
        }
    }

    private fun Canvas.product(image: Drawable?, x: Float, y: Float, h: Float, tilt: Float = 0f) {
        if (image == null) return
        val w = image.intrinsicWidth
        val height = image.intrinsicHeight
        val checkpoint = save()
        translate(x, y)
        rotate(tilt)
        scale(h / height, h / height)
        translate(-w / 2f, -height / 2f)
        image.setBounds(0, 0, w, height)
        image.draw(this)
        restoreToCount(checkpoint)
    }

    private fun Canvas.glow(x: Float, y: Float, rx: Float, ry: Float, alpha: Int) {
        val checkpoint = save()
        translate(x, y)
        scale(rx, ry)
        wash.alpha = alpha
        drawCircle(0f, 0f, 1f, wash)
        restoreToCount(checkpoint)
    }

    private fun ink(weight: Float, opacity: Int = 220): Paint {
        pen.style = if (weight == 0f) Paint.Style.FILL else Paint.Style.STROKE
        pen.strokeWidth = weight
        pen.alpha = opacity
        return pen
    }

    private fun Canvas.soundWaves() {
        glow(120f, 64f, 110f, 52f, 44)
        // The same crest passes behind the earbud at three different amplitudes.
        path.rewind()
        path.moveTo(12f, 0f)
        path.cubicTo(34f, 0f, 36f, -23f, 55f, -23f)
        path.cubicTo(75f, -23f, 75f, 26f, 97f, 26f)
        path.cubicTo(121f, 26f, 126f, -30f, 148f, -30f)
        path.cubicTo(169f, -30f, 171f, 19f, 188f, 19f)
        path.cubicTo(204f, 19f, 208f, 0f, 228f, 0f)
        val checkpoint = save()
        translate(0f, 64f)
        drawPath(path, ink(2f, 196))
        scale(1f, -.74f)
        drawPath(path, ink(1.8f, 112))
        scale(1f, -.52f)
        drawPath(path, ink(2f, 80))
        restoreToCount(checkpoint)
        product(leftBud, 117f, 64f, 86f, -17f)
    }

    private fun Canvas.equalizer() {
        glow(138f, 64f, 88f, 56f, 32)
        product(leftBud, 78f, 64f, 82f, -12f)
        for (i in 0..4) {
            val x = 128f + 16f * i
            val y = when (i) {
                0 -> 66f
                1 -> 48f
                2 -> 59f
                3 -> 78f
                else -> 54f
            }
            drawLine(x, 38f, x, y - 7f, ink(2.3f, 62))
            drawLine(x, y + 7f, x, 90f, ink(2.3f, 146))
            drawCircle(x, y, 4.2f, ink(0f))
        }
    }

    private fun Canvas.touch() {
        glow(112f, 77f, 62f, 50f, 48)
        product(leftBud, 93f, 61f, 88f, -8f)
        // Leave the near side of the ripples open for the fingertip.
        drawArc(85f, 50f, 139f, 104f, 47f, 282f, false, ink(1.2f, 68))
        drawArc(95f, 60f, 129f, 94f, 58f, 258f, false, ink(1.6f, 145))
        drawCircle(112f, 77f, 3.4f, ink(0f))
        path.rewind()
        path.moveTo(184f, 78f)
        path.cubicTo(170f, 67f, 159f, 64f, 144f, 66f)
        path.lineTo(126f, 69f)
        path.cubicTo(116f, 71f, 117f, 84f, 127f, 84f)
        path.lineTo(148f, 84f)
        path.cubicTo(145f, 89f, 147f, 94f, 152f, 97f)
        path.lineTo(168f, 106f)
        drawPath(path, ink(2.2f))
    }

    private fun Canvas.metronome() {
        glow(145f, 64f, 78f, 57f, 34)
        product(leftBud, 80f, 64f, 82f, -12f)
        path.rewind()
        path.moveTo(151f, 40f)
        path.quadTo(154f, 31f, 157f, 40f)
        path.lineTo(176f, 89f)
        path.quadTo(178f, 94f, 172f, 94f)
        path.lineTo(136f, 94f)
        path.quadTo(130f, 94f, 132f, 89f)
        path.close()
        drawPath(path, ink(2.1f, 170))
        drawLine(154f, 82f, 185f, 40f, ink(2.6f))
        drawCircle(154f, 82f, 3.3f, ink(0f))
        drawLine(174f, 55f, 177f, 51f, ink(7.5f))
        drawArc(101f, 29f, 207f, 135f, -77f, 17f, false, ink(1.6f, 112))
    }

    private fun Canvas.voice() {
        glow(141f, 73f, 87f, 48f, 42)
        product(leftBud, 79f, 63f, 84f, -19f)
        for (i in 0..12) {
            val x = 116f + i * 7f
            val amplitude = when (i) {
                1, 5, 10 -> 5f
                2, 8 -> 14f
                3 -> 24f
                4, 9 -> 10f
                7 -> 19f
                else -> 1f
            }
            drawLine(x, 74f - amplitude, x, 74f + amplitude, ink(3.6f, if (amplitude > 1f) 225 else 115))
        }
    }

    private fun Canvas.radar() {
        glow(120f, 64f, 60f, 60f, 55)
        drawCircle(120f, 64f, 58f, ink(1f, 56))
        drawCircle(120f, 64f, 44f, ink(1.3f, 100))
        drawCircle(120f, 64f, 30f, ink(1.6f, 160))
        drawArc(62f, 6f, 178f, 122f, -62f, 40f, false, ink(2.5f))
        product(leftBud, 98f, 69f, 55f, -12f)
        product(rightBud, 142f, 59f, 55f, 12f)
    }

    private fun Canvas.chargingCase() {
        glow(162f, 63f, 55f, 54f, 48)
        product(case, 97f, 65f, 76f)
        path.rewind()
        path.moveTo(182f, 39f)
        path.lineTo(160f, 67f)
        path.lineTo(174f, 67f)
        path.lineTo(169f, 88f)
        path.lineTo(192f, 59f)
        path.lineTo(177f, 59f)
        path.close()
        drawPath(path, ink(0f, 228))
    }
}
