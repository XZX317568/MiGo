package me.hyperpods.bridge.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.Shader
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.widget.ImageView
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.PathParser
import androidx.core.view.doOnPreDraw
import me.hyperpods.bridge.R
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** One disposable, non-interactive layer above the live page. All art uses the same 100-unit grid. */
internal class MiGoLaunchView(
    context: Context,
    home: View?,
    private val heroTarget: View? = null,
    private val onFinish: () -> Unit,
) : View(context) {
    private val blue = context.getColor(R.color.ic_launcher_background)
    private val surface = context.getColor(R.color.hp_grouped_bg)
    private val navy = context.getColor(R.color.migo_lid)
    private val grilleBlue = context.getColor(R.color.migo_grille)
    private val ice = 0xffacffff.toInt()
    private val lid = art(R.string.migo_lid_path)
    private val ear = art(R.string.migo_ear_path)
    private val grille = art(R.string.migo_grille_path)
    private val front = art(R.string.migo_front_path)
    private fun art(id: Int) = requireNotNull(PathParser.createPathFromPathData(context.getString(id)))

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = RadialGradient(0f, 0f, 1f, ice, 0x00acffff, Shader.TileMode.CLAMP)
    }
    private val mask = Path()
    private val stem = Path()
    private val origin = IntArray(2)
    private val location = IntArray(2)
    private val visible = Rect()
    private val dp = resources.displayMetrics.density
    private var startUnit = 1.44f * dp
    private var offsetX = 0f
    private var offsetY = 0f
    private var time = 0f
    private var ready = false
    private var finished = false
    private var full = false
    private var singleTarget = false
    val coversControls: Boolean get() = time < when {
        full -> 770f
        singleTarget -> 700f
        else -> 480f
    }
    private val images = arrayOf(R.id.heroProductImage, R.id.heroRightImage, R.id.heroCaseImage)
        .mapNotNull { home?.findViewById<ImageView>(it) }
    private val clock = ValueAnimator.ofFloat(0f, 1f).apply {
        interpolator = LinearInterpolator()
        addUpdateListener {
            time = it.animatedFraction * it.duration
            invalidate()
        }
        addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) = finishLaunch()
        })
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        doOnPreDraw {
            ready = true
            // Warm starts and some launchers provide no platform splash to transfer.
            if (Build.VERSION.SDK_INT < 31 || hasWindowFocus()) startClock()
        }
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus && ready) startClock()
    }

    fun handoff(icon: View?) {
        if (finished) return
        if (icon != null && icon.width > 0 && icon.height > 0 && isLaidOut) {
            icon.getLocationInWindow(location)
            getLocationInWindow(origin)
            offsetX = location[0] - origin[0] + (icon.width - width) / 2f
            offsetY = location[1] - origin[1] + (icon.height - height) / 2f
            startUnit = min(icon.width, icon.height) / 200f
        }
        // A late platform callback must never rewind a visible launch.
        startClock()
    }

    private fun startClock() {
        if (finished || clock.isStarted) return
        full = images.size == 3 && images.all {
            it.drawable != null && it.isShown && it.getGlobalVisibleRect(visible) && it.transitionAlpha == 1f
        }
        singleTarget = !full && heroTarget != null &&
            heroTarget.isAttachedToWindow &&
            heroTarget.isShown && heroTarget.width > 0 && heroTarget.height > 0 &&
            heroTarget.getGlobalVisibleRect(visible) && heroTarget.transitionAlpha == 1f
        // draw() below reuses these exact views at the moving centers. Suppress their normal
        // parent pass only; leave their layout, drawable, alpha and page transitions intact.
        if (full) images.forEach { it.transitionAlpha = 0f }
        if (singleTarget) heroTarget?.transitionAlpha = 0f
        clock.duration = when {
            full -> 900L
            singleTarget -> 820L
            else -> 520L
        }
        clock.start()
    }

    fun finishLaunch() = finish(remove = true)

    private fun finish(remove: Boolean) {
        if (finished) return
        finished = true
        clock.cancel()
        if (full) images.forEach { it.transitionAlpha = 1f }
        if (singleTarget) heroTarget?.transitionAlpha = 1f
        onFinish()
        if (remove) (parent as? ViewGroup)?.removeView(this)
    }

    override fun onDetachedFromWindow() {
        finish(remove = false)
        super.onDetachedFromWindow()
    }

    private fun ease(from: Int, to: Int, value: Float = time): Float {
        val t = ((value - from) / (to - from)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    override fun onDraw(canvas: Canvas) {
        if (finished) return
        getLocationInWindow(origin)
        val settle = ease(0, 260)
        val press = 1f - .045f * ease(0, 85) + .071f * ease(85, 195) - .026f * ease(195, 300)
        val unit = (startUnit + (1.44f * dp - startUnit) * settle) * press
        val cx = width / 2f + offsetX * (1f - settle)
        val cy = height / 2f + offsetY * (1f - settle)
        val dashY = cy + 12.3f * unit
        val reveal = when {
            full -> ease(350, 750)
            singleTarget -> ease(310, 700)
            else -> ease(190, 520)
        }
        // Reveal the page colour first, then its controls once the moving objects clear them.
        if ((full || singleTarget) && reveal > 0f && time < (if (full) 850f else 780f)) {
            paint.color = surface
            paint.alpha = (255f * (1f - ease(if (full) 595 else 540, if (full) 850 else 780))).toInt()
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
        }
        if (reveal == 0f) {
            canvas.drawColor(blue)
        } else if (reveal < 1f) {
            val radius = hypot(max(cx, width - cx), max(dashY, height - dashY))
            mask.rewind()
            mask.fillType = Path.FillType.EVEN_ODD
            mask.addRect(0f, 0f, width.toFloat(), height.toFloat(), Path.Direction.CW)
            mask.addCircle(cx, dashY, radius * reveal, Path.Direction.CW)
            paint.color = blue
            canvas.drawPath(mask, paint)
        }
        val pulse = ease(0, 100) * (1f - ease(120, 195))
        val wave = ease(20, 405)
        canvas.save()
        canvas.translate(cx, dashY)
        canvas.scale(unit, unit)
        paint.color = ice
        paint.alpha = (75 * ease(10, 100) * (1f - wave)).toInt()
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2.2f - wave
        canvas.drawCircle(0f, 0f, 5f + 72f * wave, paint)
        paint.style = Paint.Style.FILL
        canvas.restore()

        val fade = when {
            full -> ease(535, 710)
            singleTarget -> ease(450, 650)
            else -> ease(175, 350)
        }
        val productAlpha = if (full) ease(480, 665) else 0f
        val heroAlpha = if (singleTarget) ease(410, 630) else 0f
        val fold = if (full) ease(224, 400) else 0f
        val flight = if (full) ease(300, 780) else 0f
        // Single-target handoff: fly the launching emblem directly into the onboarding hero slot.
        if (singleTarget && heroTarget != null && heroTarget.isAttachedToWindow &&
            heroTarget.width > 0 && heroTarget.height > 0
        ) {
            val travel = ease(300, 760)
            val arc = 4f * travel * (1f - travel)
            heroTarget.getLocationInWindow(location)
            val tx = location[0] - origin[0] + heroTarget.width / 2f
            val ty = location[1] - origin[1] + heroTarget.height / 2f
            val hx = cx + (tx - cx) * travel
            val hy = cy + (ty - cy) * travel - 24f * dp * arc
            if (heroAlpha > 0f) {
                canvas.save()
                canvas.translate(hx, hy)
                val hScale = .68f + .32f * ease(410, 740)
                canvas.scale(hScale, hScale)
                canvas.translate(-heroTarget.width / 2f, -heroTarget.height / 2f)
                if (heroAlpha < 1f) {
                    canvas.saveLayerAlpha(0f, 0f, heroTarget.width.toFloat(), heroTarget.height.toFloat(),
                        (255 * heroAlpha).toInt())
                }
                heroTarget.draw(canvas)
                if (heroAlpha < 1f) canvas.restore()
                canvas.restore()
            }
            // Also nudge the vector emblem toward the same target while it fades out.
            if (fade < 1f) {
                val ex = cx + (tx - cx) * travel
                val ey = cy + (ty - cy) * travel - 24f * dp * arc
                canvas.save()
                canvas.translate(ex - cx, ey - cy)
                drawEmblem(canvas, cx, cy, unit * (1f - .14f * travel), fold, flight, pulse, fade)
                canvas.restore()
            }
            return
        }
        drawEmblem(canvas, cx, cy, unit, fold, flight, pulse, fade)
        if (!full) return
        // Full 3-piece home handoff continues below.
        for (i in 0..2) {
            val side = if (i == 0) -1f else 1f
            val lift = if (i == 2) 0f else ease(90 + 35 * i, 355 + 35 * i)
            val travel = when (i) {
                1 -> ease(335, 780)
                2 -> ease(350, 805)
                else -> flight
            }
            val arc = 4f * travel * (1f - travel)
            val image = images[i]
            var x = cx + if (i == 2) 0f else side * (15.5f + 13f * lift) * unit
            var y = cy + (if (i == 2) 15.5f - 8f * fold else -17.35f - 39f * lift) * unit
            image.getLocationInWindow(location)
            x += (location[0] - origin[0] + image.width / 2f - x) * travel
            y += (location[1] - origin[1] + image.height / 2f - y) * travel
            x += side * (if (i == 2) 24f else 10f) * dp * arc
            y -= (if (i == 2) 12f else 30f) * dp * arc
            canvas.save()
            canvas.translate(x, y)
            if (productAlpha > 0f) drawProduct(canvas, image, productAlpha)
            if (fade >= 1f) {
                canvas.restore()
                continue
            }
            val scale = unit * (if (i == 2) 1f + .06f * travel else 1f + .41f * travel)
            canvas.scale(scale, scale)
            if (i == 2) {
                canvas.translate(-50f, -65.5f + 8f * fold)
                val outside = ease(312, 400)
                if (outside > 0f) {
                    canvas.save()
                    canvas.translate(0f, 48.6f)
                    canvas.scale(1f, .52f * outside)
                    canvas.translate(0f, -45f)
                    white(canvas, lid, fade)
                    canvas.restore()
                }
                white(canvas, front, fade)
                val light = (pulse + .55f * ease(100, 185)).coerceAtMost(1f)
                canvas.translate(50f, 62.3f)
                canvas.save()
                canvas.scale(12f, 8f)
                glow.alpha = (230 * light * (1f - fade)).toInt()
                canvas.drawCircle(0f, 0f, 1f, glow)
                canvas.restore()
                val half = 4.5f + 2.5f * pulse
                paint.color = ColorUtils.blendARGB(blue, ice, light * (1f - flight))
                paint.alpha = (255 * (1f - fade)).toInt()
                canvas.drawRoundRect(-half, -2.3f, half, 2.3f, 2.3f, 2.3f, paint)
            } else {
                canvas.rotate(side * 16f * lift * (1f - travel))
                canvas.scale(-side, 1f)
                canvas.translate(-34.5f, -32.65f - 6f * lift)
                stem.set(ear)
                if (lift > 0f) {
                    val bottom = 45f + 12f * lift
                    stem.moveTo(35.2f, 44.9f)
                    stem.lineTo(35.2f, bottom)
                    stem.quadTo(40.8f, bottom + 5f * lift, 46.4f, bottom)
                    stem.lineTo(46.4f, 44.9f)
                    stem.close()
                }
                white(canvas, stem, fade)
                fill(canvas, grille, grilleBlue, 1f - fade)
            }
            canvas.restore()
        }
    }

    private fun drawEmblem(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        unit: Float,
        fold: Float,
        flight: Float,
        pulse: Float,
        fade: Float,
    ) {
        if (fade >= 1f) return
        // The inside recedes behind the buds. The outside then travels with the case.
        val inside = 1f - ease(0, 1, fold * 2f)
        if (inside > 0f) {
            canvas.save()
            canvas.translate(cx, cy - 5f * inside * unit)
            canvas.scale(unit, unit * inside)
            canvas.translate(-50f, -45f)
            fill(canvas, lid, navy, 1f - fade)
            canvas.restore()
        }
        if (full) return
        for (i in 0..2) {
            val side = if (i == 0) -1f else 1f
            val x = cx + if (i == 2) 0f else side * 15.5f * unit
            val y = cy + (if (i == 2) 15.5f else -17.35f) * unit
            canvas.save()
            canvas.translate(x, y)
            canvas.scale(unit, unit)
            if (i == 2) {
                canvas.translate(-50f, -65.5f)
                white(canvas, front, fade)
                val light = (pulse + .55f * ease(100, 185)).coerceAtMost(1f)
                canvas.translate(50f, 62.3f)
                canvas.save()
                canvas.scale(12f, 8f)
                glow.alpha = (230 * light * (1f - fade)).toInt()
                canvas.drawCircle(0f, 0f, 1f, glow)
                canvas.restore()
                val half = 4.5f + 2.5f * pulse
                paint.color = ColorUtils.blendARGB(blue, ice, light * (1f - flight))
                paint.alpha = (255 * (1f - fade)).toInt()
                canvas.drawRoundRect(-half, -2.3f, half, 2.3f, 2.3f, 2.3f, paint)
            } else {
                canvas.scale(-side, 1f)
                canvas.translate(-34.5f, -32.65f)
                white(canvas, ear, fade)
                fill(canvas, grille, grilleBlue, 1f - fade)
            }
            canvas.restore()
        }
    }

    private fun white(canvas: Canvas, path: Path, fade: Float) {
        val edge = when {
            full -> ease(340, 480)
            singleTarget -> ease(300, 440)
            else -> ease(150, 250)
        }
        // A thin cool rim keeps the silhouette readable while the light page opens behind it.
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2f
        paint.strokeJoin = Paint.Join.ROUND
        fill(canvas, path, navy, .45f * edge * (1f - fade))
        paint.style = Paint.Style.FILL
        fill(canvas, path, Color.WHITE, 1f - fade)
    }

    private fun fill(canvas: Canvas, path: Path, color: Int, opacity: Float) {
        paint.color = color
        paint.alpha = (255 * opacity).toInt()
        canvas.drawPath(path, paint)
    }

    private fun drawProduct(canvas: Canvas, image: ImageView, fade: Float) {
        canvas.save()
        val scale = .65f + .35f * ease(480, 780)
        canvas.scale(scale, scale)
        canvas.translate(-image.width / 2f, -image.height / 2f)
        if (fade < 1f) canvas.saveLayerAlpha(0f, 0f, image.width.toFloat(), image.height.toFloat(), (255 * fade).toInt())
        image.draw(canvas)
        if (fade < 1f) canvas.restore()
        canvas.restore()
    }
}
