package me.hyperpods.bridge.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.os.Build
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import me.hyperpods.bridge.R

/**
 * Floating iOS-style frosted glass backdrop behind the navigation bar:
 * real-time RenderEffect blur (API 31+) combined with a vertical soft fade mask
 * so scrolled content gently blurs and dissolves under the title instead of hard-clipping.
 * Falls back cleanly to a multi-stop translucent tint gradient on API 29-30 or software canvases.
 */
class NavBarGlassView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    var sourceView: View? = null
        set(value) {
            if (field !== value) {
                field = value
                invalidate()
            }
        }

    var scrollFraction: Float = 0f
        set(value) {
            val clamped = value.coerceIn(0f, 1f)
            if (kotlin.math.abs(field - clamped) > 0.001f) {
                field = clamped
                invalidate()
            }
        }

    var baseTintColor: Int = ContextCompat.getColor(context, R.color.hp_grouped_bg)
        set(value) {
            if (field != value) {
                field = value
                cachedHeight = -1
                invalidate()
            }
        }
    private val tintPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    }
    private val blurNode: RenderNode? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        RenderNode("NavBarGlassBlur").apply {
            val radiusPx = (10f * resources.displayMetrics.density).coerceAtLeast(1f)
            setRenderEffect(RenderEffect.createBlurEffect(radiusPx, radiusPx, Shader.TileMode.CLAMP))
        }
    } else null

    private var cachedHeight = -1
    private var maskShader: Shader? = null
    private var veilShader: Shader? = null
    private var fallbackShader: Shader? = null
    private var drawing = false

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun ensureShaders(h: Int) {
        if (cachedHeight == h && maskShader != null && veilShader != null) return
        cachedHeight = h
        val fh = h.toFloat().coerceAtLeast(1f)
        val isDark = ColorUtils.calculateLuminance(baseTintColor) < 0.25
        maskShader = LinearGradient(
            0f, 0f, 0f, fh,
            intArrayOf(
                Color.WHITE,
                Color.WHITE,
                Color.argb(198, 255, 255, 255),
                Color.argb(82, 255, 255, 255),
                Color.TRANSPARENT,
            ),
            floatArrayOf(0f, 0.54f, 0.74f, 0.90f, 1f),
            Shader.TileMode.CLAMP,
        )
        // Translucent frosted veil keeps the nav title crisp while letting earbuds show through.
        val veilAlphas = if (isDark) intArrayOf(140, 112, 68, 22, 0) else intArrayOf(120, 96, 58, 18, 0)
        veilShader = LinearGradient(
            0f, 0f, 0f, fh,
            intArrayOf(
                ColorUtils.setAlphaComponent(baseTintColor, veilAlphas[0]),
                ColorUtils.setAlphaComponent(baseTintColor, veilAlphas[1]),
                ColorUtils.setAlphaComponent(baseTintColor, veilAlphas[2]),
                ColorUtils.setAlphaComponent(baseTintColor, veilAlphas[3]),
                ColorUtils.setAlphaComponent(baseTintColor, veilAlphas[4]),
            ),
            floatArrayOf(0f, 0.50f, 0.70f, 0.88f, 1f),
            Shader.TileMode.CLAMP,
        )
        // Software/unsupported blur must cover the title, not merely tint text behind it.
        // Keep the same scroll ramp; only the final 26dp dissolves into the page.
        val fadeStart = ((fh - resources.getDimension(R.dimen.hp_nav_fallback_fade)) / fh).coerceIn(0.001f, 0.999f)
        fallbackShader = LinearGradient(0f, 0f, 0f, fh,
            intArrayOf(ColorUtils.setAlphaComponent(baseTintColor, 255),
                ColorUtils.setAlphaComponent(baseTintColor, 255), ColorUtils.setAlphaComponent(baseTintColor, 0)),
            floatArrayOf(0f, fadeStart, 1f), Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        if (drawing || width <= 0 || height <= 0 || scrollFraction <= 0.001f) return
        drawing = true
        try {
            ensureShaders(height)
            val progress = scrollFraction
            val layerAlpha = (progress * 255f).toInt().coerceIn(0, 255)
            val node = blurNode
            val source = sourceView
            val renderedBlur = if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                node != null &&
                source != null &&
                canvas.isHardwareAccelerated &&
                source.width > 0 &&
                source.height > 0
            ) {
                runCatching {
                    val save = canvas.saveLayerAlpha(0f, 0f, width.toFloat(), height.toFloat(), layerAlpha)
                    node.setPosition(0, 0, width, height)
                    val rc = node.beginRecording(width, height)
                    try {
                        rc.drawColor(baseTintColor)
                        source.draw(rc)
                    } finally {
                        node.endRecording()
                    }
                    canvas.drawRenderNode(node)
                    maskPaint.shader = maskShader
                    canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), maskPaint)
                    canvas.restoreToCount(save)
                    true
                }.getOrDefault(false)
            } else {
                false
            }

            // Soft tint veil preserves sharp nav-title legibility over blurred content
            // and acts as the graceful fallback when RenderEffect blur is unavailable.
            tintPaint.shader = if (renderedBlur) veilShader else fallbackShader
            tintPaint.alpha = layerAlpha
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), tintPaint)
        } finally {
            drawing = false
        }
    }

    companion object {
        /** Smooth cubic ease-out ramp over [thresholdPx] of vertical scroll. */
        internal fun fadeProgress(scrollY: Int, thresholdPx: Float): Float {
            if (scrollY <= 0 || thresholdPx <= 0f) return 0f
            val t = (scrollY.toFloat() / thresholdPx).coerceIn(0f, 1f)
            val inv = 1f - t
            return 1f - inv * inv * inv
        }
    }
}
