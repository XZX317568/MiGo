package me.hyperpods.bridge.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path

/** The two portraits in the 300 × 160 onboarding diagram. Positive yaw looks right. */
internal class HeadGestureIllustration(private val ink: Int, private val paper: Int, private val accent: Int) {
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()

    fun draw(canvas: Canvas, pitch: Float, yaw: Float) = with(canvas) {
        val profile = save()
        rotate(16f * pitch, 64f, 87f)
        path.rewind()
        // Counter the rotation at the base of the neck to keep the shoulders level.
        path.moveTo(46f + 6f * pitch, 107f + 5f * pitch)
        path.quadTo(53f + 4f * pitch, 105f + 3f * pitch, 53f, 91f)
        path.cubicTo(53f, 85f, 37f, 81f, 37f, 59f)
        path.cubicTo(37f, 40f, 49f, 30f, 66f, 30f)
        path.cubicTo(84f, 30f, 94f, 41f, 94f, 56f)
        path.cubicTo(94f, 61f, 97f, 64f, 100f, 69f)
        path.quadTo(102f, 72f, 98f, 73f)
        path.lineTo(94f, 74f)
        path.lineTo(93f, 84f)
        path.quadTo(92f, 94f, 80f, 92f)
        path.lineTo(76f, 91f)
        path.quadTo(75f + 4f * pitch, 104f - 3f * pitch, 83f + 5f * pitch, 107f - 6f * pitch)
        outline()
        path.rewind()
        path.moveTo(94f, 80f)
        path.quadTo(90f, 81f, 87f, 79f)
        stroke(1.6f)
        eye(85f, 59f)
        ear(63f, 67f, 1f)
        restoreToCount(profile)

        // The chin follows the turn less than the nose. The two ear openings stay on the temples.
        val front = save()
        translate(225f, 0f)
        val chin = 4f * yaw
        path.rewind()
        path.moveTo(-19f, 107f)
        path.quadTo(-12f, 104f, -12f, 92f)
        path.lineTo(12f, 92f)
        path.quadTo(12f, 104f, 19f, 107f)
        outline()
        path.rewind()
        path.moveTo(0f, 34f)
        path.cubicTo(18f, 34f, 26f, 46f, 26f, 62f)
        path.cubicTo(26f, 83f, 14f + chin, 97f, chin, 97f)
        path.cubicTo(-14f + chin, 97f, -26f, 83f, -26f, 62f)
        path.cubicTo(-26f, 46f, -18f, 34f, 0f, 34f)
        outline()
        val face = 7f * yaw
        val spacing = 10f - yaw * yaw
        eye(face - spacing, 62f)
        eye(face + spacing, 62f)
        path.rewind()
        path.moveTo(face, 67f)
        path.quadTo(face + 3f * yaw, 72f, face + 3f * yaw, 73f)
        path.quadTo(face + 3f * yaw, 75f, face, 75f)
        stroke(1.6f)
        path.rewind()
        path.moveTo(face - 5f, 82f)
        path.quadTo(face, 85f, face + 5f, 82f)
        stroke(1.6f)
        val temples = 27.5f - 1.25f * yaw * yaw
        ear(-temples + 2.5f * yaw, 68f, .82f + .16f * yaw)
        ear(temples + 2.5f * yaw, 68f, -.82f + .16f * yaw)
        restoreToCount(front)

        path.rewind()
        path.moveTo(110f, 37f)
        path.quadTo(125f, 54f, 117f, 76f)
        path.moveTo(113f, 68f); path.lineTo(117f, 76f); path.lineTo(125f, 72f)
        path.moveTo(201f, 21f); path.lineTo(249f, 21f)
        path.moveTo(207f, 16f); path.lineTo(201f, 21f); path.lineTo(207f, 26f)
        path.moveTo(243f, 16f); path.lineTo(249f, 21f); path.lineTo(243f, 26f)
        stroke(2.2f, accent)
    }

    /** Local origin is the ear canal. The rim and the stem share one transform, mirrored on the right. */
    private fun Canvas.ear(x: Float, y: Float, width: Float) {
        val checkpoint = save()
        translate(x, y)
        scale(width, 1f)
        path.rewind()
        path.moveTo(1.5f, -6f)
        path.cubicTo(-2f, -11f, -10f, -9f, -9f, -1f)
        path.cubicTo(-8.5f, 4f, -6f, 9f, -2f, 8f)
        outline(1.65f)
        path.rewind()
        path.moveTo(-1.5f, 3.5f)
        path.cubicTo(-6.5f, 2f, -5.5f, -4f, -.5f, -4f)
        path.cubicTo(3f, -4f, 4.5f, -1f, 3f, 1.5f)
        path.lineTo(5.5f, 11f)
        path.cubicTo(6.2f, 14f, 2f, 15f, 1.2f, 12f)
        path.close()
        // Leave a paper-thin gap where the stem crosses the jaw.
        stroke(4.6f, paper)
        outline(1.7f)
        restoreToCount(checkpoint)
    }

    private fun Canvas.eye(x: Float, y: Float) {
        path.rewind()
        path.moveTo(x, y - 1f); path.lineTo(x, y + 1f)
        stroke(2.6f)
    }

    private fun Canvas.outline(weight: Float = 1.9f) {
        pen.style = Paint.Style.FILL
        pen.color = paper
        drawPath(path, pen)
        stroke(weight)
    }

    private fun Canvas.stroke(weight: Float, color: Int = ink) {
        pen.style = Paint.Style.STROKE
        pen.strokeWidth = weight
        pen.color = color
        drawPath(path, pen)
    }
}
