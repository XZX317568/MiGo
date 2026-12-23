package me.hyperpods.bridge.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import me.hyperpods.bridge.R
import me.hyperpods.bridge.ui.OnboardingFeatureControls.Feature
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/** A local illustration, not a view of the device. Binding the same page never restarts it. */
internal class OnboardingFeaturePreview(context: Context) : LinearLayout(context) {
    private val heading = TextView(context, null, 0, R.style.HpText_OnboardingProgress)
    private val story = TextView(context, null, 0, R.style.HpText_OnboardingDetail)
    private val art = PreviewArt(context)
    private var bound: Feature? = null
    private var pendingPlay = false
    private var player: ValueAnimator? = null

    init {
        orientation = VERTICAL
        tag = "onboarding-feature-preview"
        visibility = GONE
        art.id = View.generateViewId()
        art.tag = "onboarding-preview-art"
        art.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        art.isScreenReaderFocusable = true
        // The whole scene is read once, not once per label, animation frame or battery value.
        heading.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        story.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(heading, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(ImageButton(context).apply {
                tag = "onboarding-preview-replay"
                contentDescription = context.getString(R.string.onboarding_preview_replay)
                tooltipText = contentDescription
                accessibilityTraversalAfter = art.id
                setImageResource(R.drawable.hp_ios_ic_replay)
                imageTintList = ColorStateList.valueOf(context.getColor(R.color.hp_text_tint))
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(dp(13), dp(13), dp(13), dp(13))
                val selectable = TypedValue()
                if (context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, selectable, true)) {
                    setBackgroundResource(selectable.resourceId)
                }
                isSoundEffectsEnabled = false
                setOnClickListener { replay() }
            }, LayoutParams(dp(48), dp(48)))
        }, row())
        addView(art, row())
        addView(story, row().apply { topMargin = dp(10) })
    }

    fun bind(feature: Feature) {
        if (bound == feature) return
        stopAtPoster()
        bound = feature
        art.feature = feature
        val (name, caption) = when (feature) {
            Feature.ADAPTIVE_VOLUME -> R.string.row_adaptive_volume to R.string.onboarding_preview_volume_story
            Feature.HEAD_GESTURES -> R.string.head_title to R.string.onboarding_preview_head_story
            Feature.LID_ISLAND -> R.string.row_lid_island to R.string.onboarding_preview_island_story
            Feature.LID_POPUP -> R.string.row_lid_popup to R.string.onboarding_preview_popup_story
            Feature.MULTI_DEVICE -> R.string.multi_device_daily_title to R.string.onboarding_preview_multi_story
            Feature.CONVERSATION -> R.string.row_conversation to R.string.onboarding_preview_conversation_story
        }
        heading.text = context.getString(R.string.onboarding_preview_heading, context.getString(name))
        story.text = when (feature) {
            Feature.LID_ISLAND -> context.getString(caption, art.sampleLeft)
            Feature.LID_POPUP -> context.getString(caption, art.sampleLeft, art.sampleRight, art.sampleCase)
            else -> context.getString(caption)
        }
        art.contentDescription = context.getString(R.string.onboarding_preview_spoken, heading.text, story.text)
        visibility = VISIBLE
        replay()
    }

    /** A single pass; before attachment or with reduced motion the informative poster is visible. */
    fun replay() {
        if (bound == null) return
        stopAtPoster()
        pendingPlay = ValueAnimator.areAnimatorsEnabled()
        playIfVisible()
    }

    /** Call when leaving a feature page. Reusing this view requires bind() again. */
    fun leave() {
        stopAtPoster()
        bound = null
        art.feature = null
        art.contentDescription = null
        visibility = GONE
    }

    private fun playIfVisible() {
        if (!pendingPlay || bound == null || !isAttachedToWindow || !isShown || windowVisibility != VISIBLE) return
        pendingPlay = false
        if (!ValueAnimator.areAnimatorsEnabled()) return
        art.frame = 0f
        val oneShot = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 3200L
            interpolator = LinearInterpolator()
            addUpdateListener { art.frame = it.animatedValue as Float }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (player === animation) {
                        player = null
                        if (!ValueAnimator.areAnimatorsEnabled()) art.frame = POSTER
                    }
                }
            })
        }
        player = oneShot
        oneShot.start()
    }

    private fun stopAtPoster() {
        pendingPlay = false
        player?.apply { removeAllUpdateListeners(); removeAllListeners(); cancel() }
        player = null
        if (bound != null) art.frame = POSTER
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        playIfVisible()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE) playIfVisible() else if (player != null) stopAtPoster()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) playIfVisible() else if (player != null) stopAtPoster()
    }

    override fun onDetachedFromWindow() {
        stopAtPoster()
        super.onDetachedFromWindow()
    }

    private fun row() = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
    private fun dp(value: Int) = (resources.displayMetrics.density * value).roundToInt()
}

// The same frame is useful without motion: the island is expanded, the card is in place,
// both gesture mappings are visible, and speech has turned the music down.
private const val POSTER = .56f
private const val W = 300f
private const val H = 160f

private class PreviewArt(context: Context) : View(context) {
    var feature: Feature? = null
        set(value) { field = value; invalidate() }
    var frame = POSTER
        set(value) { field = value; invalidate() }
    private val leftLevel = 86
    val sampleLeft = context.getString(R.string.app_battery_percent, leftLevel)
    val sampleRight = context.getString(R.string.app_battery_percent, 84)
    val sampleCase = context.getString(R.string.app_battery_percent, 72)

    private val brush = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val paper = context.getColor(R.color.hp_card_bg)
    private val fieldColor = context.getColor(R.color.hp_segment_bg)
    private val ink = context.getColor(R.color.hp_label)
    private val muted = context.getColor(R.color.hp_label2)
    private val hairline = context.getColor(R.color.hp_separator)
    private val track = context.getColor(R.color.hp_slider_track_bg)
    private val blue = context.getColor(R.color.hp_tint)
    private val green = context.getColor(R.color.hp_green)
    private val teal = context.getColor(R.color.hp_teal)
    private val orange = context.getColor(R.color.hp_orange)
    private val gestures by lazy { HeadGestureIllustration(ink, paper, blue) }
    private val waveHeights = floatArrayOf(.28f, .52f, .83f, .46f, .71f, 1f, .68f, .39f, .85f, .59f, .31f)
    private val productName = context.getString(R.string.bt_preview_device)
    private val ambient = context.getString(R.string.onboarding_preview_environment)
    private val volume = context.getString(R.string.row_volume)
    private val nod = context.getString(R.string.onboarding_preview_nod)
    private val shake = context.getString(R.string.onboarding_preview_shake)
    private val voice = context.getString(R.string.onboarding_preview_voice)
    private val music = context.getString(R.string.onboarding_preview_music)
    private val phone = context.getString(R.string.public_preview_phone)
    private val tabletLabel = context.getString(R.string.onboarding_preview_tablet)
    private val islandStroke = context.getColor(R.color.hp_banner_stroke)
    private val batteryLabels = arrayOf(context.getString(R.string.lid_popup_left),
        context.getString(R.string.lid_popup_right), context.getString(R.string.lid_popup_case))
    private val batteryValues = arrayOf(sampleLeft, sampleRight, sampleCase)

    // Catalogue lookup is a fixed example, never a lookup of a paired device. It uses the same
    // cropped product art (or the public build's replacement) as the rest of the app.
    private val model = checkNotNull(AppleDeviceArt.of("A3049"))
    private val leftBud by lazy { AppleDeviceArt.drawable(context, model.left) }
    private val rightBud by lazy { AppleDeviceArt.drawable(context, model.right) }
    private val product by lazy { AppleDeviceArt.drawable(context, model.product) }
    private val caseArt by lazy { AppleDeviceArt.drawable(context, model.case) }

    init {
        background = GradientDrawable().apply {
            setColor(fieldColor)
            cornerRadius = resources.getDimension(R.dimen.hp_card_radius)
        }
        clipToOutline = true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val density = resources.displayMetrics.density
        val w = resolveSize((W * density).roundToInt(), widthMeasureSpec)
        val h = (minOf(w / W, 1.25f * density) * H).roundToInt()
        setMeasuredDimension(w, resolveSize(h, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val scale = minOf(width / W, height / H)
        if (scale <= 0f) return
        val save = canvas.save()
        canvas.translate((width - W * scale) / 2f, (height - H * scale) / 2f)
        canvas.scale(scale, scale)
        canvas.clipRect(0f, 0f, W, H)
        when (feature) {
            Feature.ADAPTIVE_VOLUME -> canvas.adaptiveVolume()
            Feature.HEAD_GESTURES -> canvas.headGestures()
            Feature.LID_ISLAND -> canvas.island()
            Feature.LID_POPUP -> canvas.popup()
            Feature.MULTI_DEVICE -> canvas.multiDevice()
            Feature.CONVERSATION -> canvas.conversation()
            null -> Unit
        }
        canvas.restoreToCount(save)
    }

    private fun Canvas.adaptiveVolume() {
        val noise = ease(.12f, .57f)
        val level = ease(.27f, .75f)
        image(leftBud, 20f, 44f, 53f, 71f)
        image(rightBud, 52f, 56f, 43f, 57f)
        line(107f, 32f, 107f, 129f, track, 1f)
        label(ambient, 124f, 33f, 12f, muted)
        wave(126f, 275f, 60f, 4f + 16f * noise, teal)
        label(volume, 124f, 101f, 12f, muted)
        box(124f, 113f, 277f, 124f, 5.5f, track)
        box(124f, 113f, 172f + 62f * level, 124f, 5.5f, blue)
    }

    private fun Canvas.headGestures() {
        val pitch = ease(.07f, .25f) - ease(.25f, .43f)
        val yaw = ease(.56f, .66f) - 2f * ease(.66f, .85f) + ease(.85f, .95f)
        line(150f, 21f, 150f, 137f, track, 1f)
        gestures.draw(this, pitch, yaw)
        label(nod, 75f, 132f, 13f, ink, centered = true)
        label(shake, 225f, 132f, 13f, ink, centered = true)
    }

    private fun Canvas.island() {
        val open = ease(.08f, .32f) * (1f - ease(.72f, .96f))
        // The crop ends inside the display, making the island belong to a screen edge.
        box(32f, 12f, 268f, 209f, 30f, muted)
        box(35f, 15f, 265f, 209f, 28f, paper)
        box(53f, 94f, 111f, 101f, 3.5f, track)
        box(53f, 111f, 203f, 116f, 2.5f, track)
        box(53f, 129f, 246f, 177f, 12f, fieldColor)
        val half = 28f + 56f * open
        val bottom = 49f + 21f * open
        val islandRadius = (bottom - 27f) / 2f
        box(150f - half, 27f, 150f + half, bottom, islandRadius, Color.BLACK)
        brushFor(islandStroke, 1f)
        drawRoundRect(150f - half, 27f, 150f + half, bottom, islandRadius, islandRadius, brush)
        if (open < .75f) {
            dot(163f, 38f, 2.5f, faded(Color.DKGRAY, 1f - open))
        } else {
            val alpha = ((open - .75f) * 4f).coerceIn(0f, 1f)
            image(leftBud, 83f, 36f, 22f, 25f, alpha)
            image(rightBud, 100f, 36f, 22f, 25f, alpha)
            label(sampleLeft, 151f, 55f, 20f, faded(Color.WHITE, alpha))
            arc(198f, 40f, 214f, 56f, -90f, 360f, faded(Color.DKGRAY, alpha), 2.8f)
            arc(198f, 40f, 214f, 56f, -90f, 360f * leftLevel / 100f, faded(green, alpha), 2.8f)
        }
    }

    private fun Canvas.popup() {
        val entered = ease(.23f, .50f)
        if (entered < 1f) {
            // Open the pictured lid before the card arrives. Keep both halves aligned to the
            // same catalogue image; the miniature buds only become visible through the opening.
            val opened = 15f * ease(.02f, .22f)
            val lid = save()
            translate(0f, -opened)
            clipRect(100f, 48f, 200f, 71f)
            image(caseArt, 106f, 49f, 88f, 66f)
            restoreToCount(lid)
            if (opened > 1f) {
                val gap = save()
                clipRect(108f, 71f - opened, 192f, 71f)
                image(leftBud, 125f, 70f - opened, 21f, 27f)
                image(rightBud, 154f, 70f - opened, 21f, 27f)
                restoreToCount(gap)
            }
            val base = save()
            clipRect(100f, 71f, 200f, 116f)
            image(caseArt, 106f, 49f, 88f, 66f)
            restoreToCount(base)
        }
        val save = save()
        translate(0f, (entered - 1f) * 151f)
        box(38f, 14f, 262f, 156f, 21f, faded(Color.BLACK, .09f))
        box(40f, 9f, 260f, 150f, 20f, paper)
        brushFor(hairline, .8f); drawRoundRect(40f, 9f, 260f, 150f, 20f, 20f, brush)
        label(productName, 56f, 32f, 14f, ink)
        image(product, 80f, 42f, 140f, 53f)
        line(54f, 103f, 246f, 103f, track, 1f)
        for (i in batteryLabels.indices) {
            val cx = 80f + 70f * i
            label(batteryValues[i], cx, 123f, 15f, ink, centered = true)
            label(batteryLabels[i], cx, 139f, 11f, muted, centered = true)
        }
        restoreToCount(save)
    }

    private fun Canvas.multiDevice() {
        val choice = ease(.32f, .7f)
        // One possible source at a time; connectors indicate a choice, not audio transmission.
        val phoneSelected = choice < .5f
        val p = if (phoneSelected) blue else muted
        val tablet = if (phoneSelected) muted else blue
        box(34f, 44f, 73f, 111f, 8f, p); box(37f, 47f, 70f, 108f, 6f, paper)
        box(49f, 50f, 58f, 52f, 1f, p)
        box(218f, 47f, 278f, 105f, 7f, tablet); box(221f, 50f, 275f, 102f, 5f, paper)
        box(241f, 98f, 255f, 100f, 1f, tablet)
        for (i in 0..4) {
            dot(81f + i * 7f, 76f, 1.6f, if (phoneSelected) blue else hairline)
            dot(181f + i * 7f, 76f, 1.6f, if (phoneSelected) hairline else blue)
        }
        image(leftBud, 120f, 53f, 28f, 45f); image(rightBud, 149f, 53f, 28f, 45f)
        val tap = sin(PI * interval(.36f, .66f)).toFloat()
        if (tap > 0f) arc(237f - 3f * tap, 67f - 3f * tap, 259f + 3f * tap, 89f + 3f * tap,
            -90f, 360f, faded(blue, tap), 1.6f)
        val tick = if (phoneSelected) 54f else 248f
        dot(tick, 78f, 9f, blue)
        line(tick - 4f, 78f, tick - 1f, 81f, Color.WHITE, 1.9f)
        line(tick - 1f, 81f, tick + 4f, 75f, Color.WHITE, 1.9f)
        label(phone, 54f, 132f, 13f, ink, centered = true)
        label(tabletLabel, 248f, 132f, 13f, ink, centered = true)
    }

    private fun Canvas.conversation() {
        val talk = ease(.13f, .32f) * (1f - ease(.62f, .8f))
        val duck = ease(.20f, .40f) * (1f - ease(.68f, .92f))
        // The speech bubble and music staff stay distinct even without colour or motion.
        box(23f, 24f, 277f, 80f, 17f, paper)
        brushFor(paper); path.rewind(); path.moveTo(47f, 75f); path.lineTo(41f, 87f)
        path.lineTo(62f, 78f); path.close(); drawPath(path, brush)
        label(voice, 41f, 58f, 13f, ink)
        wave(122f, 254f, 53f, 2f + 16f * talk, teal)
        label(music, 41f, 120f, 13f, ink)
        wave(122f, 254f, 116f, 20f - 15f * duck, orange)
    }

    private fun interval(from: Float, to: Float) = ((frame - from) / (to - from)).coerceIn(0f, 1f)
    private fun ease(from: Float, to: Float): Float {
        val t = interval(from, to)
        return t * t * (3f - 2f * t)
    }

    private fun Canvas.wave(x1: Float, x2: Float, y: Float, height: Float, color: Int) {
        for (i in waveHeights.indices) {
            val x = x1 + i * (x2 - x1) / (waveHeights.size - 1)
            val half = height * waveHeights[i]
            line(x, y - half, x, y + half, color, 4f)
        }
    }

    private fun Canvas.image(d: Drawable?, x: Float, y: Float, w: Float, h: Float, opacity: Float = 1f) {
        if (d == null || d.intrinsicWidth <= 0 || d.intrinsicHeight <= 0) return
        val fit = minOf(w / d.intrinsicWidth, h / d.intrinsicHeight)
        val iw = d.intrinsicWidth * fit; val ih = d.intrinsicHeight * fit
        val l = x + (w - iw) / 2f; val t = y + (h - ih) / 2f
        d.setBounds(l.roundToInt(), t.roundToInt(), (l + iw).roundToInt(), (t + ih).roundToInt())
        d.alpha = (opacity * 255f).roundToInt()
        d.draw(this)
    }

    private fun brushFor(color: Int, stroke: Float = 0f) {
        brush.style = if (stroke > 0f) Paint.Style.STROKE else Paint.Style.FILL
        brush.strokeWidth = stroke
        brush.color = color
    }
    private fun Canvas.box(l: Float, t: Float, r: Float, b: Float, radius: Float, color: Int) {
        brushFor(color); drawRoundRect(l, t, r, b, radius, radius, brush)
    }
    private fun Canvas.dot(x: Float, y: Float, radius: Float, color: Int) {
        brushFor(color); drawCircle(x, y, radius, brush)
    }
    private fun Canvas.line(x1: Float, y1: Float, x2: Float, y2: Float, color: Int, weight: Float) {
        brushFor(color, weight); drawLine(x1, y1, x2, y2, brush)
    }
    private fun Canvas.arc(l: Float, t: Float, r: Float, b: Float, start: Float, sweep: Float, color: Int, weight: Float) {
        brushFor(color, weight); drawArc(l, t, r, b, start, sweep, false, brush)
    }
    private fun Canvas.label(text: String, x: Float, baseline: Float, size: Float, color: Int, centered: Boolean = false) {
        // Diagram lettering is also in the wrapping native caption and the spoken description.
        brushFor(color); brush.typeface = medium; brush.textSize = size
        brush.textAlign = if (centered) Paint.Align.CENTER else Paint.Align.LEFT
        drawText(text, x, baseline, brush)
    }
    private fun faded(color: Int, alpha: Float) = (color and 0x00ffffff) or ((Color.alpha(color) * alpha).roundToInt() shl 24)
}
