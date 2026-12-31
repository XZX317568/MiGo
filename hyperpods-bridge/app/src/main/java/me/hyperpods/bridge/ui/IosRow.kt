package me.hyperpods.bridge.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.HoldActionValue
import me.hyperpods.bridge.backend.ScopedGestureEdit
import me.hyperpods.bridge.protocol.AppleFirmwareVersion
import me.hyperpods.bridge.protocol.BoolFeature
import me.hyperpods.bridge.protocol.writeOnlySettings
import me.hyperpods.bridge.service.CaseBatteryAlertPreferences

/**
 * iOS「inset grouped」表格里的一行 —— App 里**所有**可交互行的唯一实现。
 *
 * 一行的"长什么样"和"能做什么"都写在布局 XML 里（见 values/attrs.xml 的 IosRow）：
 *
 *   <me.hyperpods.bridge.ui.IosRow
 *       app:hpTitle="@string/row_ear_detection"
 *       app:hpKind="toggle"
 *       app:hpFeature="switch:ear_detection" />
 *
 * 这样加一行 = 加一段 XML，不用碰渲染代码；而 feature 名拼错有单测拦（AppFeatureTest）。
 *
 * 三种"读不到就退化"的规则（照 Apple 的行为）：
 *   · 服务没绑定 / 耳机没连上 → 设备配置行整行置灰（0.35），点了没反应，不会假装写成功；
 *     （系统媒体音量与显式「重新连接」豁免，见 [DeviceConfigGate]）
 *   · 充电盒不在      → 盒相关的行置灰（[hpRequiresCase]）；
 *   · 写失败          → 开关**弹回原位**并提示，不留一个骗人的状态。
 */
class IosRow @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr), HpControlBus.Client {

    enum class Kind { NAV, SWITCH, CHOICE, INFO, ACTION, SLIDER, STATUS, VOLUME }

    internal var collapseUnreadOffline = false
    private val kind: Kind
    private val feature: AppFeature?
    private val pageId: String?
    private val dialogId: String?
    private val subtitleRes: Int
    private val valueRes: Int
    private val iconRes: Int
    private val rangeMin: Int
    private val rangeMax: Int
    private val requiresCase: Boolean
    private val requiresConnected: Boolean
    /** 无标题滑杆是否在右侧显示数值（提示声音量官方显示 100%，自适应强度不显示）。 */
    private val showValue: Boolean
    /** 只在聆听模式等于该值时显示本行（目前只有 "adaptive" = 选中自适应时那条强度滑杆）。 */
    private val visibleWhenMode: String?
    /** 这一行只有在某个布尔能力为真时才可用（Apple：自定义均衡器关掉时三个频段是灰的）。 */
    private val enabledBy: String?
    private val fallbackValue: String

    private var titleView: TextView? = null
    private var headsetArt: ImageView? = null
    private var headsetArtRes = 0

    internal fun setHeadsetArt(resource: Int) {
        if (kind != Kind.ACTION || headsetArtRes == resource) return
        headsetArtRes = resource
        if (resource == 0) { headsetArt?.visibility = View.GONE; return }
        val image = headsetArt ?: ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            val size = res(R.dimen.hp_row_icon)
            addView(this, 0, LayoutParams(size, size).apply { marginEnd = res(R.dimen.hp_row_icon_gap) })
        }.also { headsetArt = it }
        image.setImageResource(resource)
        image.visibility = View.VISIBLE
    }
    private var textColumn: LinearLayout? = null
    private var subtitleView: TextView? = null
    /** STATUS 行：详情文字（行名常驻在 [titleView]）与它前面的状态点。 */
    private var statusView: TextView? = null
    private var statusDot: View? = null
    private var statusTone: StatusTone? = null
    private var valueView: TextView? = null
    private var switchView: IosSwitch? = null
    private var unreadSwitchView: TextView? = null
    private var switchValueKnown = false // The editor has a value; it may still be a default.
    private var switchSource: String? = null
    @Volatile private var switchRequest = 0L
    private var renderedSwitch: HpControlBus.SwitchTarget? = null
    private var pendingSwitch: HpControlBus.SwitchTarget? = null
    private var seekBar: SeekBar? = null

    private val handler = Handler(Looper.getMainLooper())
    private var pendingWrite: Runnable? = null
    /** 写成功后排队的那次全局扇出。必须只有一个，否则一次连写会攒出好几次全量重读。 */
    private var pendingRefresh: Runnable? = null
    private var sliderDragging = false
    private val dividerPaint: Paint = IosDivider.newPaint(context)

    init {
        val a = context.obtainStyledAttributes(attrs, R.styleable.IosRow)
        val titleRes = a.getResourceId(R.styleable.IosRow_hpTitle, 0)
        subtitleRes = a.getResourceId(R.styleable.IosRow_hpSubtitle, 0)
        valueRes = a.getResourceId(R.styleable.IosRow_hpValue, 0)
        val kindIndex = a.getInt(R.styleable.IosRow_hpKind, 0)
        kind = Kind.values().getOrElse(kindIndex) { Kind.NAV }
        feature = AppFeature.parse(a.getString(R.styleable.IosRow_hpFeature))
        pageId = a.getString(R.styleable.IosRow_hpPage)
        dialogId = a.getString(R.styleable.IosRow_hpDialog)
        // 行首彩色图标（Apple 的导航行）；0 = 不画
        iconRes = a.getResourceId(R.styleable.IosRow_hpIcon, 0)
        showValue = a.getBoolean(R.styleable.IosRow_hpShowValue, true)
        visibleWhenMode = a.getString(R.styleable.IosRow_hpVisibleWhenMode)
        rangeMin = a.getInt(R.styleable.IosRow_hpRangeMin, 0)
        rangeMax = a.getInt(R.styleable.IosRow_hpRangeMax, 100)
        val labelStartRes = a.getResourceId(R.styleable.IosRow_hpLabelStart, 0)
        val labelEndRes = a.getResourceId(R.styleable.IosRow_hpLabelEnd, 0)
        enabledBy = a.getString(R.styleable.IosRow_hpEnabledBy)
        requiresCase = a.getBoolean(R.styleable.IosRow_hpRequiresCase, false)
        requiresConnected = a.getBoolean(R.styleable.IosRow_hpRequiresConnected, false)
        a.recycle()
        fallbackValue = if (valueRes != 0) context.getString(valueRes)
        else context.getString(R.string.app_battery_unknown)

        val padH = res(R.dimen.hp_row_h_padding)
        val padV = res(R.dimen.hp_row_v_padding)
        val stacked = kind == Kind.SLIDER
        orientation = if (stacked) VERTICAL else HORIZONTAL
        if (!stacked) gravity = Gravity.CENTER_VERTICAL
        minimumHeight = res(R.dimen.hp_row_min_height)
        setPadding(padH, padV, padH, padV)
        setBackgroundResource(R.drawable.hp_ios_row_bg)
        // 开关行整行可点：iOS 的设置行本来就点整行就能开关（Android 原生只有开关本体响应）
        isClickable = kind == Kind.NAV || kind == Kind.CHOICE || kind == Kind.ACTION ||
            kind == Kind.SWITCH
        isFocusable = isClickable

        // 行首图标先加，后面的文字列才排在它右边（Apple 的导航行：彩色图标 + 标题）
        if (iconRes != 0) attachLeadingIcon()

        when (kind) {
            Kind.SLIDER -> buildSlider(titleRes, labelStartRes, labelEndRes)
            Kind.STATUS -> buildStatus(titleRes)
            Kind.VOLUME -> buildVolume()
            else -> buildTextColumn(titleRes)
        }

        when (kind) {
            Kind.SWITCH -> attachSwitch()
            Kind.CHOICE -> attachTrailing(withValue = true)
            // 导航行也带值（Apple：「名称  AirPods Pro ›」），值由宿主在刷新时写进来
            Kind.NAV -> attachTrailing(withValue = valueRes != 0)
            Kind.INFO -> attachTrailing(withValue = true, chevron = false)
            else -> Unit
        }

        if (isClickable) {
            setOnClickListener { handleClick() }
        }
    }

    // ── 视图搭建 ────────────────────────────────────────────────────────────

    /** 行首的彩色图标（Apple 导航行）：固定边长 + 与标题的间距都走令牌。 */
    private fun attachLeadingIcon() {
        addView(ImageView(context).apply {
            setImageResource(iconRes)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            layoutParams = LayoutParams(res(R.dimen.hp_nav_icon_size), res(R.dimen.hp_nav_icon_size)).apply {
                marginEnd = res(R.dimen.hp_nav_icon_gap)
            }
        })
    }

    /** 行首图标的占位宽度 —— 分隔线要从标题左缘起，就得跳过这一段。 */
    private fun leadingIconOffset(): Float = when {
        iconRes != 0 -> (res(R.dimen.hp_nav_icon_size) + res(R.dimen.hp_nav_icon_gap)).toFloat()
        statusDot != null -> (res(R.dimen.hp_status_dot_size) + res(R.dimen.hp_status_dot_gap)).toFloat()
        else -> 0f
    }

    private fun buildTextColumn(titleRes: Int) {
        val column = LinearLayout(context).apply {
            orientation = VERTICAL
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        titleView = TextView(context, null, 0, titleStyle()).apply {
            if (titleRes != 0) setText(titleRes)
        }
        column.addView(titleView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        if (subtitleRes != 0 || kind == Kind.SWITCH) {
            subtitleView = TextView(context, null, 0, R.style.HpText_Footnote).apply {
                if (subtitleRes != 0) setText(subtitleRes)
                else visibility = View.GONE
            }
            column.addView(
                subtitleView,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = resources.getDimensionPixelSize(R.dimen.hp_row_subtitle_gap)
                }
            )
        }
        textColumn = column
        addView(column)
    }

    /**
     * 状态行（「连接与排障」）：状态点 + 行名 + 详情（20261028-labui1）。
     *
     * 以前整行只有一段灰色小字，而且详情会**盖掉行名** —— 用户只看到「正常 · 检测于 4 分钟前」，
     * 不知道是谁正常；竖排又没居中，字贴在 52dp 格子的顶上。行名现在常驻，详情另起一行，
     * 颜色只做辅助（详情里的字本身就说了正常/需处理），读屏把整行当一个焦点读。
     * 状态点与**行名那一行**对齐，而不是整块居中：详情折成三四行（大字体 / 英文）时，
     * 居中的点会掉到详情中间，看不出它标的是哪一行。
     */
    private fun buildStatus(titleRes: Int) {
        val column = LinearLayout(context).apply {
            orientation = VERTICAL
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        val head = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        statusDot = View(context).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        head.addView(statusDot, LayoutParams(res(R.dimen.hp_status_dot_size), res(R.dimen.hp_status_dot_size)).apply {
            marginEnd = res(R.dimen.hp_status_dot_gap)
        })
        titleView = TextView(context, null, 0, R.style.HpText_Body).apply {
            if (titleRes != 0) setText(titleRes)
        }
        head.addView(titleView, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        column.addView(head, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        statusView = TextView(context, null, 0, R.style.HpText_Footnote)
        column.addView(
            statusView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = res(R.dimen.hp_row_subtitle_gap)
                // 详情与行名左缘对齐（同 Apple 带图标行的副标题）
                marginStart = leadingIconOffset().toInt()
            }
        )
        addView(column)
        isScreenReaderFocusable = true
        applyStatus(StatusLine(fallbackValue, StatusTone.NEUTRAL))
    }

    private fun applyStatus(line: StatusLine) {
        statusView?.text = line.text
        statusTone = line.tone
        val color = when (line.tone) {
            StatusTone.OK -> R.color.hp_green
            StatusTone.ATTENTION -> R.color.hp_orange
            StatusTone.NEUTRAL -> R.color.hp_gray
        }
        (statusDot?.background as? GradientDrawable)?.setColor(ContextCompat.getColor(context, color))
    }

    private fun titleStyle(): Int = when (kind) {
        Kind.ACTION -> R.style.HpText_Body_Tint
        else -> R.style.HpText_Body
    }

    private fun attachSwitch() {
        unreadSwitchView = TextView(context, null, 0, R.style.HpText_Body_Secondary).apply {
            setText(R.string.device_info_unread)
            gravity = Gravity.END
            maxLines = 2
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            visibility = View.GONE
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = res(R.dimen.hp_row_trailing_gap)
            }
        }
        addView(unreadSwitchView)
        switchView = IosSwitch(context).apply {
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = res(R.dimen.hp_row_trailing_gap)
            }
            // The full row is the labeled switch; its thumb must not add a duplicate focus stop.
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            isFocusable = false
            visibility = View.VISIBLE
            onUserToggle = { checked -> commitBool(checked) }
        }
        addView(switchView)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val available = (View.MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
        if (kind == Kind.INFO && iconRes == 0) {
            val value = valueView
            val title = titleView
            val column = textColumn
            if (value != null && title != null && column != null) {
                val gap = res(R.dimen.hp_row_trailing_gap)
                val valueWidth = value.paint.measureText(value.text.toString())
                val stack = title.paint.measureText(title.text.toString()) + gap + minOf(valueWidth, available * .48f) > available ||
                    valueWidth > available * 1.2f ||
                    (rowFeatureName() == "app_version" && valueWidth > available * .48f)
                val target = if (stack) VERTICAL else HORIZONTAL
                if (orientation != target) {
                    orientation = target
                    gravity = if (stack) Gravity.START else Gravity.CENTER_VERTICAL
                    column.layoutParams = LayoutParams(if (stack) LayoutParams.MATCH_PARENT else 0,
                        LayoutParams.WRAP_CONTENT, if (stack) 0f else 1f)
                    value.layoutParams = LayoutParams(if (stack) LayoutParams.MATCH_PARENT else LayoutParams.WRAP_CONTENT,
                        LayoutParams.WRAP_CONTENT).apply {
                        marginStart = if (stack) 0 else gap
                        topMargin = if (stack) res(R.dimen.hp_row_subtitle_gap) else 0
                    }
                    value.gravity = if (stack) Gravity.START else Gravity.END
                }
                if (stack) value.maxWidth = Int.MAX_VALUE
            }
        }
        // Keep a long name/serial/current choice from consuming the title's entire column.
        if (orientation == HORIZONTAL) {
            val cap = (available * .48f).toInt().coerceAtLeast(0)
            valueView?.let { if (it.maxWidth != cap) it.maxWidth = cap }
            unreadSwitchView?.let { if (it.maxWidth != cap) it.maxWidth = cap }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun attachTrailing(withValue: Boolean, chevron: Boolean = true) {
        if (withValue) {
            val valueStyle = if (rowFeatureName() == "app_version") R.style.HpText_Subheadline
                else R.style.HpText_Body_Secondary
            valueView = TextView(context, null, 0, valueStyle).apply {
                gravity = Gravity.END
                // Large text on narrow phones must keep normal device names and choices readable.
                maxLines = if (kind == Kind.INFO) Int.MAX_VALUE else 3
                ellipsize = if (kind == Kind.INFO) null else TextUtils.TruncateAt.END
                layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
            }
            addView(valueView)
        }
        if (chevron) {
            addView(ImageView(context).apply {
                setImageResource(R.drawable.hp_ios_chevron)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                layoutParams = LayoutParams(
                    res(R.dimen.hp_chevron_width), res(R.dimen.hp_chevron_height)
                ).apply {
                    marginStart = res(R.dimen.hp_row_trailing_gap)
                }
            })
        }
    }

    private fun buildSlider(titleRes: Int, labelStartRes: Int, labelEndRes: Int) {
        // 官方有两条滑杆是**没有行标题**的：无障碍页的「提示声音量」（右侧显示 100%）
        // 与「自适应音频强度」（只有轨道 + 两端小字）。标题为空时就不做上面那一行，
        // 改成"轨道 + 右侧数值"同行 —— 这正是官方截图里的样子。
        val titleless = titleRes == 0
        if (!titleless) {
            val head = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            titleView = TextView(context, null, 0, R.style.HpText_Body).apply { setText(titleRes) }
            valueView = TextView(context, null, 0, R.style.HpText_Subheadline).apply {
                gravity = Gravity.END
            }
            head.addView(titleView, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            head.addView(valueView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            addView(head, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        } else {
            valueView = TextView(context, null, 0, R.style.HpText_Subheadline).apply {
                gravity = Gravity.END
                if (!showValue) visibility = View.GONE
            }
        }

        seekBar = SeekBar(context, null, 0, R.style.HpSeekBar).apply {
            max = (rangeMax - rangeMin).coerceAtLeast(1)
            setOnTouchListener { _, event ->
                if (event.actionMasked == android.view.MotionEvent.ACTION_CANCEL) {
                    discardPendingWrite()
                    sliderDragging = false
                    sliderSession = null
                    sliderToneEdit = null
                    syncValue()
                }
                false
            }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    val value = progress + rangeMin
                    valueView?.text = sliderText(value)
                    if (fromUser) scheduleWrite(value)
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {
                    discardPendingWrite()
                    sliderDragging = true
                    sliderSession = HpControlBus.sessionToken()
                    sliderToneEdit = if (rowFeatureName() == "chime_volume")
                        HpControlBus.toneEdit() else null
                }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    sliderDragging = false
                    // Flush the last user value before a quick Back detaches this row.
                    val last = pendingWrite
                    if (last != null) { handler.removeCallbacks(last); last.run() }
                    sliderSession = null
                    sliderToneEdit = null
                }
            })
        }
        if (titleless) {
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            row.addView(seekBar, LayoutParams(0, res(R.dimen.hp_slider_thumb), 1f))
            row.addView(valueView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = res(R.dimen.hp_row_trailing_gap)
            })
            addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        } else {
            seekBar?.layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, res(R.dimen.hp_slider_thumb)).apply {
                topMargin = res(R.dimen.hp_slider_row_gap)
            }
            addView(seekBar)
        }

        if (labelStartRes != 0 || labelEndRes != 0) {
            val foot = LinearLayout(context).apply { orientation = HORIZONTAL }
            val start = TextView(context, null, 0, R.style.HpText_Footnote).apply {
                if (labelStartRes != 0) setText(labelStartRes)
            }
            val end = TextView(context, null, 0, R.style.HpText_Footnote).apply {
                if (labelEndRes != 0) setText(labelEndRes)
                gravity = Gravity.END
            }
            foot.addView(start, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            foot.addView(end, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(foot, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }
    }

    /**
     * 系统媒体音量行（Apple 主页分段控件下面那条 Volume）。
     *
     * 与其它滑杆的区别：它**不走 AIDL**，直接读写 `AudioManager.STREAM_MUSIC`——
     * 这正是 Apple 那条滑杆在 iPad/iPhone 上控制的东西（iPad 截图里它没有标题、没有数值）。
     * 因为没有哪只耳机能"让手机音量变成 30%"，所以整行不需要服务绑定，服务没起来也能用。
     */
    private fun buildVolume() {
        setPadding(0, 0, 0, 0)
        seekBar = IosVolumeSlider(context).apply {
            max = mediaMax()
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, res(R.dimen.hp_volume_row_min_height))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        writeMediaVolume(progress)
                        publishMediaPercent(progress.takeIf { mediaRangeKnown })
                    }
                }

                override fun onStartTrackingTouch(sb: SeekBar?) { sliderDragging = true }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    sliderDragging = false
                    verifyMediaVolume()
                    syncMediaVolume()
                }
            })
        }
        addView(seekBar)
    }

    // ── 系统媒体音量（唯一一处不走 AIDL 的行）────────────────────────────────

    private val audioManager: AudioManager?
        get() = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private var mediaRangeKnown = false
    internal var displayedMediaVolumePercent: Int? = null
        private set
    internal var onMediaVolumeDisplayed: ((Int?) -> Unit)? = null

    private fun mediaMax(): Int {
        val maximum = audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 0
        mediaRangeKnown = maximum > 0
        return maximum.coerceAtLeast(1)
    }

    private fun publishMediaPercent(current: Int?) {
        val maximum = seekBar?.max ?: 0
        val percent = current?.takeIf { mediaRangeKnown && maximum > 0 && it in 0..maximum }
            ?.let { kotlin.math.round(it * 100.0 / maximum).toInt() }
        displayedMediaVolumePercent = percent
        onMediaVolumeDisplayed?.invoke(percent)
    }

    private fun syncMediaVolume() {
        if (sliderDragging) return
        val max = mediaMax()
        val observed = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC)
        val current = observed ?: 0
        seekBar?.max = max
        seekBar?.progress = current.coerceIn(0, max)
        publishMediaPercent(observed)
    }

    /**
     * `setStreamVolume` 在部分 ROM 上**不抛异常却不生效**（固定音量 / 被策略限制）。
     * 抬手后回读一次：不一致就明说，然后 [syncMediaVolume] 把滑杆弹回真实值 ——
     * 否则用户只看到"拖了又自己跳回去"，不知道为什么。
     */
    private fun verifyMediaVolume() {
        val expected = seekBar?.progress ?: return
        val actual = runCatching { audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) }
            .getOrNull() ?: return
        if (actual != expected) {
            android.util.Log.w(
                "HyperPods/Row",
                "media volume not applied: asked=$expected actual=$actual"
            )
            toastCode(VOLUME_WRITE_FAILED)
        }
    }

    private fun writeMediaVolume(volume: Int) {
        runCatching {
            audioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, volume, 0)
        }.onFailure {
            // 少数 ROM 会拦下音量写入：不静默，读回真实值让滑杆弹回去
            toastCode(VOLUME_WRITE_FAILED)
            handler.post { syncMediaVolume() }
        }
    }

    // ── 用户交互 ────────────────────────────────────────────────────────────

    private fun handleClick() {
        if (!isEnabled) return
        val host = host() ?: return
        when (kind) {
            Kind.NAV -> {
                val page = pageId
                val dialog = dialogId
                if (!page.isNullOrEmpty()) host.openPage(page)
                else if (!dialog.isNullOrEmpty()) handleDialog(host, dialog)
                else (feature as? AppFeature.Named)?.let { host.runRowAction(it.name, this) }
            }
            // Apple 的选项不是弹窗：进一个"单选页"，选中行右边一个蓝勾，选完自动退回。
            // 带 dialogId 的行另走专用页（例如「按住 AirPods」那一页：单选 + 多选 + 脚注）。
            Kind.CHOICE -> {
                val dialog = dialogId
                if (!dialog.isNullOrEmpty()) handleDialog(host, dialog) else host.openChoicePage(this)
            }
            Kind.ACTION -> (feature as? AppFeature.Named)?.let { host.runRowAction(it.name, this) }
            Kind.SWITCH -> switchView?.performClick()
            else -> Unit
        }
    }

    /** dialogId → 专用页。两个具名出口都在这里，别再散在分支里。 */
    private fun handleDialog(host: IosHost, dialog: String) {
        when (dialog) {
            DIALOG_RENAME -> host.openRenamePage(this)
            DIALOG_PRESS_HOLD -> host.openPressHoldPage(this)
        }
    }

    private fun host(): IosHost? {
        var c: Context? = context
        while (c is android.content.ContextWrapper) {
            if (c is IosHost) return c
            c = c.baseContext
        }
        return null
    }

    private fun commitBool(checked: Boolean) {
        if (!switchValueKnown || !isEnabled) {
            switchView?.setCheckedSilently(readBoolOrNull() ?: !checked, animate = true)
            return
        }
        val local = rowFeatureName() == "auto_connect"
        if (!local && !DeviceConfigGate.writesDevice(kind.name, rowFeatureName())) {
            finishSwitch(writeBoolOf(feature, checked), checked)
            return
        }
        val target = renderedSwitch
        if (target == null || target != HpControlBus.switchTarget(local) || !isAttachedToWindow) {
            switchView?.setCheckedSilently(!checked, animate = true)
            if (isAttachedToWindow) {
                HpControlBus.withPresentation { onHpStateChanged() }
                toast(if (local && renderedSwitch == null) R.string.connection_checking_selected_model
                    else R.string.connection_switch_retry)
            }
            return
        }
        val request = ++switchRequest
        pendingSwitch = target
        switchSource = null
        applySwitchSubtitle(null)
        sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        val command = runCatching { switchCommand(feature, checked, target) }.getOrNull()
        HpControlBus.submitSwitch(target, requireNotNull(featureKey()), command) { code ->
            if (request != switchRequest || !isAttachedToWindow) return@submitSwitch
            pendingSwitch = null
            HpControlBus.withPresentation {
                if (local && code in listOf(AirPodsResult.ERR_NOT_READY, AirPodsResult.ERR_SUPERSEDED)) {
                    syncValue()
                    toast(R.string.connection_checking_selected_model)
                } else finishSwitch(code, checked)
            }
        }
    }

    private fun finishSwitch(code: Int, checked: Boolean) {
        if (code != 0) {
            switchView?.setCheckedSilently(readBoolOrNull() ?: !checked, animate = true)
            toastCode(code)
        } else refreshSoon()
        syncValue()
    }

    private var sliderSession: Pair<Long, String>? = null
    private var sliderToneEdit: me.hyperpods.bridge.backend.ScopedToneEdit? = null

    /** 防抖窗口里"还没发出去"的那个值：detach 时靠它补最后一刀（见 onDetachedFromWindow）。 */
    private data class SliderValue(val value: Int, val session: Pair<Long, String>,
        val toneEdit: me.hyperpods.bridge.backend.ScopedToneEdit?)
    private var pendingValue: SliderValue? = null

    private fun discardPendingWrite() {
        pendingWrite?.let { handler.removeCallbacks(it) }
        pendingWrite = null
        pendingValue = null
    }

    private fun scheduleWrite(value: Int) {
        val session = sliderSession ?: HpControlBus.sessionToken()
        val previous = pendingValue
        val toneEdit = when {
            sliderDragging -> sliderToneEdit
            previous != null && previous.session == session -> previous.toneEdit
            rowFeatureName() == "chime_volume" -> HpControlBus.toneEdit()
            else -> null
        }
        discardPendingWrite()
        pendingValue = SliderValue(value, session, toneEdit)
        val r = Runnable {
            pendingWrite = null
            pendingValue = null
            if (!isAttachedToWindow || !isEnabled || !HpControlBus.isConnected ||
                session != HpControlBus.sessionToken() || visibility != View.VISIBLE || !isShown) {
                syncValue()
                return@Runnable
            }
            val code = writeSlider(value, toneEdit)
            if (code != 0) { toastCode(code); syncValue() } else refreshSoon()
        }
        pendingWrite = r
        // Touch commits on release; keyboard/accessibility changes use the debounce.
        if (!sliderDragging) handler.postDelayed(r, WRITE_DEBOUNCE_MS)
    }

    private fun refreshSoon() {
        // 每次写成功都排一次全局扇出：一次连写（键盘连按、无障碍连续调整）会攒出好几次，
        // 而每次扇出都让页面上每个可见行重新读 Binder。合并成一次，并且在行已摘下时不再跑。
        pendingRefresh?.let { handler.removeCallbacks(it) }
        val r = Runnable {
            pendingRefresh = null
            HpControlBus.notifyChanged()
        }
        pendingRefresh = r
        handler.postDelayed(r, SYNC_DELAY_MS)
    }

    // ── 服务端 → 界面 ───────────────────────────────────────────────────────

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        HpControlBus.register(this)
        // 读屏聚焦滑杆时只说 "SeekBar 50 percent"：给它挂上本行的标题（同 IosVolumeSlider 的做法），
        // 否则用户不知道自己在调哪一项。标题为空（无标题行）时保持 null，不塞一个空描述。
        seekBar?.let { bar ->
            val label = titleText()
            if (label.isNotEmpty()) bar.contentDescription = label
        }
        // 音量键 / 别的 App 改音量时，这条滑杆也要跟着动（它是系统媒体音量的一面镜子）
        if (kind == Kind.VOLUME) {
            runCatching {
                ContextCompat.registerReceiver(
                    context,
                    volumeReceiver,
                    IntentFilter(ACTION_VOLUME_CHANGED),
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
            }.onFailure {
                // 注册被 ROM 拒掉（或上下文已销毁）：这条滑杆此后不再跟音量键/别处改动，
                // 只剩状态扇出时同步（onHpStateChanged → syncMediaVolume）。至少留一条可查的日志。
                android.util.Log.w("HyperPods/Row", "volume receiver not registered: ${it.javaClass.simpleName}")
            }
        }
        onHpStateChanged()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != View.VISIBLE) cancelHiddenSlider()
        else refreshVisibleSlider()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        // Android also reports GONE during detach while the window is still visible.
        // Preserve that final edit; cancel only when the window itself was hidden.
        if (visibility != View.VISIBLE && windowVisibility != View.VISIBLE) cancelHiddenSlider()
        else if (visibility == View.VISIBLE) refreshVisibleSlider()
    }

    private fun refreshVisibleSlider() {
        if (kind == Kind.SLIDER && isAttachedToWindow && isShown) syncValue()
    }

    private fun cancelHiddenSlider() {
        if (kind != Kind.SLIDER) return
        discardPendingWrite()
        sliderDragging = false
        sliderSession = null
        sliderToneEdit = null
    }

    override fun onDetachedFromWindow() {
        switchRequest++
        pendingSwitch = null
        // 防抖窗口（120ms）内返回上一页 / 旋转屏幕时，最后一次调节**不能静默丢掉**：
        // 原来只 removeCallbacks 不 flush —— 滑杆回来显示旧值、耳机没动、也没有任何提示。
        // 这里补发一次（此时行还没真正从窗口上摘掉，写的是全局服务，不依赖视图）。
        val flush = pendingValue
        discardPendingWrite()
        if (flush != null && isEnabled && HpControlBus.isConnected &&
            flush.session == HpControlBus.sessionToken() && visibility == View.VISIBLE) {
            val code = runCatching { writeSlider(flush.value, flush.toneEdit) }.getOrDefault(0)
            if (code != 0) toastCode(code)
        }
        pendingRefresh?.let { handler.removeCallbacks(it) }
        pendingRefresh = null
        sliderDragging = false
        sliderSession = null
        sliderToneEdit = null
        if (kind == Kind.VOLUME) runCatching { context.unregisterReceiver(volumeReceiver) }
        HpControlBus.unregister(this)
        super.onDetachedFromWindow()
    }

    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            val stream = intent?.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, -1) ?: -1
            if (stream == AudioManager.STREAM_MUSIC) syncMediaVolume()
        }
    }

    override fun onHpStateChanged() {
        refreshVisibility()
        // Reading before enabling avoids offering a toggle based on an invented initial "off".
        if (kind == Kind.SWITCH) syncValue()
        refreshEnabled()
        if (kind != Kind.SWITCH) syncValue()
    }

    /**
     * 型号不支持的能力 → 整行**不显示**（Apple 的行为：够不着的设置根本不出现，而不是灰在那里）。
     * 行消失后要通知卡片重算"我是不是空了"。
     */
    private fun refreshVisibility() {
        val gate = featureCapability()
        // 有能力映射的行只问 capability；没有映射的通用行才需要「型号认不认得」（都要连着才算数）。
        val modelKnown = if (gate == null) HpControlBus.isPresentationModelKnown() else false
        val modelNumber = when {
            rowFeatureName() in setOf("case_low_battery_alert", "transparency_tuning") || pageId == "battery" ->
                HpControlBus.visibleModelNumber()
            else -> null
        }
        val supported = AppRowVisibility.visible(
            kindName = kind.name,
            featureName = rowFeatureName(),
            capabilityName = gate,
            modelKnown = modelKnown,
            capabilitySupported = gate != null && HpControlBus.showsCapability(gate),
            modelNumber = modelNumber
        )
        // 官方主页：只有选中「自适应」时，那条强度滑杆才出现在分段控件下面
        val modeOk = (visibleWhenMode == null || visibleWhenModeMatches()) &&
            (pageId != "eq" || !HpControlBus.isPresentationModelKnown() || HpControlBus.showsFeature("eq_enabled")) &&
            (pageId != "battery" || AppFeatureTable.batteryPageSupported(
                modelKnown, modelNumber, HpControlBus::showsCapability))
        val deviceFeature = featureKey()
        val modelOk = deviceFeature == null || kind.name !in setOf("SWITCH", "SLIDER", "CHOICE") ||
            deviceFeature in AppFeature.LOCAL_SWITCHES || HpControlBus.showsFeature(deviceFeature)
        val earSetup = tag != "hp_ear_playback_setup" || HpControlBus.earPlaybackNeedsSetup()
        // Only pages with a recovery panel can replace unknown values with one explanation.
        // Keep genuine saved values (including their source), navigation and local choices.
        val unavailable = collapseUnreadOffline && when (kind) {
            Kind.SWITCH, Kind.CHOICE, Kind.SLIDER -> sharedSettingId()?.let {
                !HpControlBus.isConnected && HpControlBus.setting(it).display == null
            } ?: false
            Kind.NAV -> pageId == "hpp" && !HpControlBus.isConnected
            else -> false
        }
        val wanted = if (supported && modeOk && modelOk && earSetup && !unavailable) View.VISIBLE else View.GONE
        if (visibility != wanted) {
            if (isLaidOut && parent is ViewGroup && visibleWhenMode != null &&
                android.animation.ValueAnimator.areAnimatorsEnabled()) {
                android.transition.TransitionManager.beginDelayedTransition(
                    parent as ViewGroup, android.transition.AutoTransition().setDuration(180)
                )
            }
            if (wanted != View.VISIBLE) {
                cancelHiddenSlider()
            }
            visibility = wanted
            recomputeContainingCard()
        } else if (supported && wanted == View.VISIBLE) {
            // Only recompute if an ancestor card is currently hidden (avoids O(N^2) tree scans per refresh).
            var ancestor = parent
            while (ancestor is View) {
                if (ancestor is IosCard) {
                    if (ancestor.visibility != View.VISIBLE) ancestor.recomputeEmptiness()
                    break
                }
                ancestor = ancestor.parent
            }
        }
    }

    /** `hpVisibleWhenMode="adaptive"`：当前聆听模式是不是它。未知取值一律当作"始终显示"。 */
    private fun visibleWhenModeMatches(): Boolean {
        val want = when (visibleWhenMode) {
            "adaptive" -> NoiseMode.ADAPTIVE
            "anc" -> NoiseMode.NOISE_CANCELLATION
            "transparency" -> NoiseMode.TRANSPARENCY
            "off" -> NoiseMode.OFF
            else -> return true
        }
        return HpControlBus.displayedNoiseMode() == want
    }

    private fun featureCapability(): String? {
        val f = feature ?: return AppFeatureTable.pageCapabilityOf(pageId)
        val name = when (f) {
            is AppFeature.Toggle -> f.id
            is AppFeature.Choice -> f.id
            is AppFeature.Named -> f.name
        }
        return AppFeatureTable.capabilityOf(name)
    }

    private fun refreshEnabled() {
        val gate = enabledBy?.let(::dependencyEnabled) ?: true
        // 设备配置控件要「耳机连着」才可点 —— 旧规则只要求「服务绑着」，于是耳机一断行还亮着，
        // 点下去写了个寂寞。系统媒体音量与显式「重新连接」豁免，见 [DeviceConfigGate]。
        val enabled = DeviceConfigGate.enabled(
            kindName = kind.name,
            featureName = rowFeatureName(),
            connected = HpControlBus.isConnected,
            caseConnected = HpControlBus.isCaseConnected,
            requiresCase = requiresCase,
            requiresConnected = requiresConnected,
            enabledByGate = gate
        ) && (kind != Kind.SWITCH || switchValueKnown) &&
            (kind != Kind.SLIDER || readSlider() in rangeMin..rangeMax)
        isEnabled = enabled
        // A readable "未读取" replaces the thumb, so it needs no extra disabled wash.
        alpha = 1f
        if (kind == Kind.ACTION) titleView?.setTextColor(ContextCompat.getColor(context,
            if (enabled) R.color.hp_action_text else R.color.hp_label2))
        // 开关是**子 View**,父布局置灰不会把点击一起收掉 —— 只改 isEnabled 的话,断连时开关
        // 看着是灰的,手指按下去 IosSwitch 仍会自己翻一次并回调 commitBool,留下一个"离线也能
        // 拨动"的假象。显式把子开关也置成不可用,视觉与可点性才一致。
        switchView?.isEnabled = enabled
        seekBar?.isEnabled = enabled
        switchView?.alpha = if (enabled) 1f else DISABLED_ALPHA
        seekBar?.alpha = if (enabled) 1f else DISABLED_ALPHA
        if (!enabled && kind == Kind.SLIDER) {
            discardPendingWrite()
            sliderDragging = false
            sliderSession = null
            sliderToneEdit = null
        }
    }

    private fun syncValue() {
        when (kind) {
            Kind.SWITCH -> {
                val local = rowFeatureName() == "auto_connect"
                val target = HpControlBus.switchTarget(local, rendered = true)
                if (pendingSwitch != null && pendingSwitch == target) return
                pendingSwitch = null
                renderedSwitch = target
                val identifying = local && target == null && HpControlBus.isBound
                val observed = if (identifying) null else readBoolOrNull()
                val value = observed ?: readBoolFallback()
                // Defaults may seed a write-only switch, never stand for a device report.
                val defaulted = observed == null && !identifying &&
                    BoolFeature.byId(featureKey().orEmpty())?.let { it.id in writeOnlySettings } == true
                val status = when {
                    identifying -> context.getString(R.string.connection_checking_selected_model)
                    defaulted -> null
                    else -> valueStatus()?.takeUnless {
                        it == context.getString(R.string.device_info_unread) && subtitleRes != 0
                    } ?: if (observed == null && subtitleRes == 0) context.getString(R.string.device_info_unread) else null
                }
                val changed = !switchValueKnown || switchView?.isChecked != value || switchSource != status
                switchSource = status
                switchValueKnown = !identifying
                switchView?.setCheckedSilently(value)
                switchView?.visibility = View.VISIBLE
                unreadSwitchView?.visibility = View.GONE
                applySwitchSubtitle(status)
                if (changed) sendAccessibilityEvent(
                    android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
            }
            Kind.CHOICE -> {
                val index = choiceIndex()
                val localPrompt = if (collapseUnreadOffline && rowFeatureName() in AppFeature.LOCAL_CHOICES &&
                    isEnabled && !HpControlBus.isConnected) context.getString(R.string.offline_choose_action) else null
                val holdPrompt = if (index < 0 && rowFeatureName() in setOf("press_hold_left", "press_hold_right"))
                    context.getString(R.string.setting_tap_to_configure) else null
                valueView?.text = withStatus(choiceLabels().getOrNull(index) ?: holdPrompt ?: localPrompt
                    ?: context.getString(R.string.device_info_unread))
            }
            Kind.INFO -> valueView?.text = readInfoText()
            Kind.SLIDER -> {
                if (sliderDragging || pendingWrite != null) return
                val value = readSlider()
                seekBar?.visibility = if (value in rangeMin..rangeMax) View.VISIBLE else View.INVISIBLE
                if (value !in rangeMin..rangeMax) {
                    // 读不出来 ≠ 0：原来 `HpControlBus.read(rangeMin)` 失败时回退成 0，
                    // 于是滑杆停在 0、文本写「0%」——把"未知"显示成真实值（同页 INFO 行有「未读取」）。
                    valueView?.text = withStatus(context.getString(R.string.device_info_unread))
                    return
                }
                seekBar?.progress = value - rangeMin
                valueView?.text = withStatus(sliderText(value))
            }
            Kind.STATUS -> LabStatus.resolve(context, rowFeatureName())?.let { applyStatus(it) }
            Kind.VOLUME -> syncMediaVolume()
            Kind.NAV, Kind.ACTION -> Unit
        }
    }

    // ── 宿主（MainActivity）要用的接口 ──────────────────────────────────────

    fun choiceLabels(): List<String> = when (val f = feature) {
        // 阶段 3：表里存资源 key，渲染时解析（Siri 等跨界面固定词直接返回）
        is AppFeature.Choice -> AppChoiceTable.generic(f.id).orEmpty().map { resolveChoiceLabel(it) }
        is AppFeature.Named -> AppChoiceTable.named(f.name).orEmpty().map { resolveChoiceLabel(it) }
        else -> emptyList()
    }

    private fun resolveChoiceLabel(keyOrLiteral: String): String {
        val id = resources.getIdentifier(keyOrLiteral, "string", context.packageName)
        return if (id != 0) context.getString(id) else keyOrLiteral
    }

    /**
     * 当前选中的档位；**-1 = 读不到**（服务未绑定 / 调用抛异常）。
     *
     * 哨兵值与 EQ 的 `known=false`、滑杆的 `UNREAD_SLIDER` 同一口径：读不到时不能说"第 0 档"，
     * 因为 0 是合法档位（麦克风「自动」、单击「Siri」…），UI 会把未知当成设备真值显示。
     */
    fun choiceIndex(): Int = when (val f = feature) {
        is AppFeature.Choice -> HpControlBus.setting(f.id).intValue() ?: UNREAD_CHOICE
        is AppFeature.Named -> when (f.name) {
            "mic_mode" -> HpControlBus.setting(f.name).intValue() ?: UNREAD_CHOICE
            "press_hold_left" -> HpControlBus.setting(f.name).intValue() ?: UNREAD_CHOICE
            "press_hold_right" -> HpControlBus.setting(f.name).intValue() ?: UNREAD_CHOICE
            "stem_single" -> HpControlBus.readForDisplay(UNREAD_CHOICE,
                { it.intValues["stem_single"] ?: UNREAD_CHOICE }) { it.getStemPressAction(STEM_SINGLE) }
            "stem_double" -> HpControlBus.readForDisplay(UNREAD_CHOICE,
                { it.intValues["stem_double"] ?: UNREAD_CHOICE }) { it.getStemPressAction(STEM_DOUBLE) }
            "stem_triple" -> HpControlBus.readForDisplay(UNREAD_CHOICE,
                { it.intValues["stem_triple"] ?: UNREAD_CHOICE }) { it.getStemPressAction(STEM_TRIPLE) }
            else -> UNREAD_CHOICE
        }
        else -> UNREAD_CHOICE
    }

    /** 写回选项；返回 false 表示服务拒绝（弹窗不必关，界面已经提示了）。 */
    fun isChoiceAvailable(): Boolean {
        if (rowFeatureName() in AppFeature.LOCAL_CHOICES) return HpControlBus.isBound
        val capability = featureCapability()
        return HpControlBus.isConnected &&
            (featureKey()?.let(HpControlBus::supportsFeature) ?: true) &&
            (if (capability == null) HpControlBus.isModelKnown() else HpControlBus.supportsCapability(capability)) &&
            (!requiresCase || HpControlBus.isCaseConnected) &&
            (enabledBy?.let(::dependencyEnabled) ?: true)
    }

    private fun writePressHoldChoice(left: Boolean, index: Int, onPairApplied: () -> Unit): Int? {
        val snapshot = HpControlBus.currentSnapshot()
        if (snapshot != null && snapshot.connected && snapshot.sessionId > 0 && snapshot.deviceAddress.isNotBlank()) {
            val companion = HoldActionValue.from(snapshot, !left)
            if (companion == null) {
                // AACP 0x16 writes both earbuds together; default the unread peer to Listening Mode (0)
                // instead of popping a second dialog. Both sides are saved once this succeeds.
                val code = HpControlBus.applyScopedGesture(ScopedGestureEdit.Actions(
                    snapshot.deviceAddress, snapshot.sessionId,
                    left = if (left) index else 0,
                    right = if (left) 0 else index))
                if (code == AirPodsResult.OK) {
                    toast(R.string.hold_single_default_peer_hint)
                    syncValue(); refreshSoon(); onPairApplied()
                }
                return code
            }
            val scopedCode = HpControlBus.applyScopedGesture(ScopedGestureEdit.Side(
                snapshot.deviceAddress, snapshot.sessionId, left, index, companion))
            if (scopedCode != me.hyperpods.bridge.AirPodsResult.ERR_UNSUPPORTED) return scopedCode
        }
        return HpControlBus.write { if (left) it.setPressHoldLeft(index) else it.setPressHoldRight(index) }
    }

    internal fun applyChoice(index: Int, target: HpControlBus.ChoiceTarget? = HpControlBus.choiceTarget(choiceKey()),
        onPairApplied: () -> Unit = {}): Boolean {
        if (!isChoiceAvailable()) {
            toast(R.string.row_choice_unavailable)
            return false
        }
        val code = when (val f = feature) {
            is AppFeature.Choice -> HpControlBus.applyChoice(target, f.id, index)
            is AppFeature.Named -> when (f.name) {
                "mic_mode" -> HpControlBus.applyChoice(target, f.name, index)
                "press_hold_left" -> writePressHoldChoice(true, index, onPairApplied) ?: return false
                "press_hold_right" -> writePressHoldChoice(false, index, onPairApplied) ?: return false
                "stem_single" -> HpControlBus.applyChoice(target, f.name, index)
                "stem_double" -> HpControlBus.applyChoice(target, f.name, index)
                "stem_triple" -> HpControlBus.applyChoice(target, f.name, index)
                else -> -1
            }
            else -> -1
        }
        if (code != 0) {
            toastCode(code)
            return false
        }
        syncValue()
        refreshSoon()
        return true
    }

    /** 选项页的稳定 key（同一行的能力只应该有一页，连点两下不该叠两层）。 */
    fun choiceKey(): String = (feature as? AppFeature.Choice)?.id
        ?: (feature as? AppFeature.Named)?.name
        ?: "unknown"

    /** 行标题（选项页 / 重命名页拿它当标题，别再让宿主查一遍字符串表）。 */
    fun titleText(): CharSequence = titleView?.text ?: ""

    /** 宿主改右侧当前值（设备名这种由服务端状态驱动的文本）。 */
    fun setValueText(text: CharSequence?) {
        valueView?.text = text
    }

    /** 宿主改副标题（查找播放中/已停止这种临时状态）。 */
    fun setSubtitleText(resId: Int) {
        subtitleView?.setText(resId)
    }

    override fun onInitializeAccessibilityNodeInfo(info: android.view.accessibility.AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        if (kind != Kind.SWITCH) return
        val actionable = switchValueKnown && isEnabled
        info.className = if (switchValueKnown) "android.widget.Switch" else "android.view.View"
        info.isCheckable = switchValueKnown
        info.isChecked = switchValueKnown && switchView?.isChecked == true
        info.isEnabled = isEnabled
        info.isClickable = actionable
        if (!actionable) {
            info.removeAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
        }
        val subtitle = subtitleView?.text?.takeUnless { switchSource != null && it.toString() == switchSource }
        info.contentDescription = listOfNotNull(titleView?.text, subtitle)
            .filter { it.isNotBlank() }.joinToString("，")
        val checkedState = context.getString(if (switchView?.isChecked == true)
            R.string.a11y_switch_on else R.string.a11y_switch_off)
        val unreadState = context.getString(R.string.device_info_unread)
        val source = switchSource
        androidx.core.view.accessibility.AccessibilityNodeInfoCompat.wrap(info).stateDescription =
            if (!switchValueKnown) context.getString(R.string.device_info_unread)
            else if (source == null) checkedState
            else if (source == unreadState) unreadState
            else "$checkedState，$source"
    }

    override fun performAccessibilityAction(action: Int, arguments: android.os.Bundle?): Boolean {
        if (kind == Kind.SWITCH && action == android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK &&
            (!switchValueKnown || !isEnabled)) return false
        return super.performAccessibilityAction(action, arguments)
    }

    /** 均衡器「还原」这类动作后，宿主把整页刷一遍即可。 */
    private fun featureKey(): String? = when (val f = feature) {
        is AppFeature.Toggle -> f.id
        is AppFeature.Choice -> f.id
        is AppFeature.Named -> f.name
        null -> null
    }

    fun rowFeatureName(): String? = (feature as? AppFeature.Named)?.name

    // ── AIDL 派发（读/写各一张表，别处不要再写 AIDL 调用）────────────────────

    private fun readBool(fallback: Boolean): Boolean = readBoolOf(feature, fallback)

    /**
     * 读开关；**读不到返回 null**。
     *
     * `HpControlBus.read(fallback)` 会吞掉 Binder 异常并回落默认值，所以"未知"只能靠可空哨兵表达。
     * `syncValue` 用它：读不到时**不动开关视觉**（原来是画成「关」——一个具体值）。
     */
    private fun readBoolOrNull(): Boolean? = readBoolValue(feature)

    private fun readBoolValue(target: AppFeature?): Boolean? = when (val f = target) {
        is AppFeature.Toggle -> HpControlBus.setting(f.id).booleanValue()?.let { ToggleUiValue.toUi(f.id, it) }
        is AppFeature.Named -> when (f.name) {
            "adaptive_volume", "conversation", "eq_enabled", "hearing_aid", "ear_detection", "in_case_tone" ->
                HpControlBus.setting(f.name).booleanValue()
            "multi_device" -> HpControlBus.readForDisplay(null as Boolean?,
                { it.booleanValues["multi_device"] }) { it.isMultiDeviceEnabled }
            "auto_connect" -> HpControlBus.readForDisplay(null as Boolean?,
                { it.booleanValues["auto_connect"] }) { it.isAutomaticConnectionEnabled }
            "lid_popup_enabled" -> me.hyperpods.bridge.service.LidPopupPreferences.enabled(context)
            "lid_island_enabled" -> me.hyperpods.bridge.service.LidIslandPreferences.enabled(context)
            "peer_island_enabled" -> me.hyperpods.bridge.service.PeerIslandPreferences.enabled(context)
            "case_low_battery_alert" -> CaseBatteryAlertPreferences.enabled(context)
            else -> null
        }
        else -> null
    }

    private fun readBoolFallback(): Boolean = when (val f = feature) {
        is AppFeature.Toggle -> ToggleUiValue.toUi(f.id, HpControlBus.fallbackBoolFeature(f.id))
        is AppFeature.Named -> HpControlBus.fallbackNamedBool(f.name)
        else -> false
    }

    private fun readBoolOf(target: AppFeature?, fallback: Boolean): Boolean = readBoolValue(target) ?: fallback

    private fun sharedSettingId(): String? = featureKey()?.takeUnless {
        it in AppFeature.LOCAL_SWITCHES || it in AppFeature.LOCAL_CHOICES || it == "multi_device"
    }

    private fun dependencyEnabled(raw: String): Boolean {
        val dependency = AppFeature.parse(raw) ?: AppFeature.Named(raw)
        return when (dependency) {
            is AppFeature.Toggle -> HpControlBus.confirmedSettingBoolean(dependency.id)
                ?.let { ToggleUiValue.toUi(dependency.id, it) } == true
            is AppFeature.Named -> if (dependency.name in AppFeature.LOCAL_SWITCHES)
                readBoolValue(dependency) == true
            else HpControlBus.confirmedSettingBoolean(dependency.name) == true
            is AppFeature.Choice -> false
        }
    }

    fun sharedValueStatus(): String? = valueStatus()

    private fun valueStatus(): String? = sharedSettingId()?.let { id ->
        (appStatusKey(HpControlBus.setting(id).statusKey)
            ?: if (id == "ear_detection") HpControlBus.earPlaybackStatusKey() else null)?.let { key ->
            val res = resources.getIdentifier(key, "string", context.packageName)
            if (res != 0) context.getString(res) else null
        }
    }

    private fun withStatus(value: CharSequence): CharSequence = valueStatus()?.let {
        if (value.toString() == it) value else "$value · $it"
    } ?: value

    private fun switchCommand(target: AppFeature?, value: Boolean, scope: HpControlBus.SwitchTarget): String? {
        if (target is AppFeature.Named && target.name == "eq_enabled") {
            val eq = HpControlBus.eqSnapshot()?.takeIf {
                it.address == scope.address && it.sessionId == scope.sessionId
            } ?: return null
            return me.hyperpods.bridge.backend.SharedEqEditCodec.encode(eq.edit(eq.value.copy(enabled = value)))
        }
        val id = featureKey() ?: return null
        val wire = if (target is AppFeature.Toggle) ToggleUiValue.toDevice(id, value) else value
        return me.hyperpods.bridge.backend.ScopedBooleanEditCodec.encode(
            me.hyperpods.bridge.backend.ScopedBooleanEdit(scope.address, scope.sessionId, id, wire))
    }

    private fun writeBoolOf(target: AppFeature?, value: Boolean): Int = when (val f = target) {
        is AppFeature.Named -> when (f.name) {
            // 本地设置：只写本机偏好，不发设备命令、不需要连接。
            "peer_island_enabled" -> {
                me.hyperpods.bridge.service.PeerIslandPreferences.setEnabled(context, value)
                AirPodsResult.OK
            }
            "lid_island_enabled" -> {
                // 岛只在增强生效时才真的会出现（消费侧 LidPopupSetting.islandEnabled 还要
                // SystemEnhancementGate + EntitlementGate 双门禁）。这里以前直接落盘：
                // 未开通增强时开关照翻、照样保存，岛却永远不来 —— 用户看到的就是「改了没反应」。
                // 断连时仍要能改，所以不走服务（服务可能未绑定），只补上同一条门禁。
                if (value && !me.hyperpods.bridge.service.EnhancementAccess.active(context)) {
                    me.hyperpods.bridge.service.EnhancementAccess.state(context).operationResult
                } else {
                    me.hyperpods.bridge.service.LidIslandPreferences.setEnabled(context, value)
                    AirPodsResult.OK
                }
            }
            "lid_popup_enabled" -> {
                // Free local presentation preference (matches AirPodsControlService,
                // OnboardingFeatureControls, and LidPopupSetting.enabled): only the
                // dynamic island row above requires EnhancementAccess.
                me.hyperpods.bridge.service.LidPopupPreferences.setEnabled(context, value)
                AirPodsResult.OK
            }
            "case_low_battery_alert" -> {
                CaseBatteryAlertPreferences.setEnabled(context, value)
                AirPodsResult.OK
            }
            else -> -1
        }
        else -> -1
    }

    private fun readSlider(): Int = when (val f = feature) {
        is AppFeature.Named -> when (f.name) {
            "adaptive_strength" -> HpControlBus.displayedAdaptiveStrength().value
            // 哨兵 -1 = 读不出来（`HpControlBus.read` 会吞掉 Binder 异常并返回默认值，
            // 所以默认值必须是一个**不可能是真实读数**的数，而不是 rangeMin）。
            "chime_volume" -> HpControlBus.toneEdit()?.target ?: UNREAD_SLIDER
            "eq_low" -> HpControlBus.setting("eq_low").intValue() ?: UNREAD_SLIDER
            "eq_mid" -> HpControlBus.setting("eq_mid").intValue() ?: UNREAD_SLIDER
            "eq_high" -> HpControlBus.setting("eq_high").intValue() ?: UNREAD_SLIDER
            else -> UNREAD_SLIDER
        }
        else -> UNREAD_SLIDER
    }

    private fun writeSlider(value: Int,
        toneEdit: me.hyperpods.bridge.backend.ScopedToneEdit?): Int = when (val f = feature) {
        is AppFeature.Named -> when (f.name) {
            "adaptive_strength" -> HpControlBus.selectAdaptiveStrength(value)
            "chime_volume" -> toneEdit?.let {
                when {
                    it != HpControlBus.toneEdit() -> AirPodsResult.ERR_NOT_READY
                    it.target == value -> AirPodsResult.OK
                    else -> HpControlBus.applyToneEdit(it.copy(target = value))
                }
            } ?: AirPodsResult.ERR_NOT_READY
            "eq_low" -> writeEq(low = value)
            "eq_mid" -> writeEq(mid = value)
            "eq_high" -> writeEq(high = value)
            else -> -1
        }
        else -> -1
    }

    /** AACP 的自定义 EQ 一次写三段，所以改一段要先把另外两段的当前值读出来。 */
    private fun writeEq(low: Int? = null, mid: Int? = null, high: Int? = null): Int {
        val current = HpControlBus.eqSnapshot() ?: return AirPodsResult.ERR_NOT_READY
        return HpControlBus.applyEq(current.edit(current.value.copy(
            low = low ?: current.value.low, mid = mid ?: current.value.mid, high = high ?: current.value.high)))
    }

    private fun readInfoText(): CharSequence {
        val name = (feature as? AppFeature.Named)?.name ?: return fallbackValue
        val raw: CharSequence = when (name) {
            "about_name" -> HpControlBus.readForDisplay("", { it.textValues["model_name"].orEmpty() }) { it.getModelName() }
            "about_model" -> HpControlBus.readForDisplay("", { it.textValues["model_number"].orEmpty() }) { it.getModelNumber() }
            "about_firmware" -> AppleFirmwareVersion.format(HpControlBus.displayedFirmware())
            "about_serial" -> HpControlBus.readForDisplay("", { it.textValues["serial"].orEmpty() }) { it.getSerialNumber() }
            // 「连接与排障」的 lab_status / daily_readiness / host_wiring 是 STATUS 行，
            // 文字与状态点一起由 LabStatus.resolve 给出，不走这里。
            // 自有「关于 HyperPods」页：本 App 自己的版本号（不走 AIDL）
            "app_version" -> me.hyperpods.bridge.BuildConfig.VERSION_NAME
            else -> ""
        }
        if (raw.isNotBlank()) return raw
        return if (name.startsWith("about_")) context.getString(R.string.device_info_unread) else fallbackValue
    }

    private fun sliderText(value: Int): String {
        val name = (feature as? AppFeature.Named)?.name
        return if (name == "eq_low" || name == "eq_mid" || name == "eq_high") "$value" else "$value%"
    }

    // ── 分隔线（iOS：0.5pt，从行内边距处起，画在行顶部；第一行不画）────────────

    override fun dispatchDraw(canvas: Canvas) {
        if (visibleWhenMode == null)
            IosDivider.draw(this, canvas, dividerPaint, leadingIconOffset())
        super.dispatchDraw(canvas)
    }

    // ── 小工具 ──────────────────────────────────────────────────────────────

    private fun applySwitchSubtitle(status: String?) {
        subtitleView?.text = status ?: if (subtitleRes != 0) context.getString(subtitleRes) else ""
        subtitleView?.visibility = if (status != null || subtitleRes != 0) View.VISIBLE else View.GONE
    }

    private fun res(id: Int): Int = resources.getDimensionPixelSize(id)

    private fun toast(resId: Int) {
        Toast.makeText(context, resId, Toast.LENGTH_SHORT).show()
    }

    private fun toastCode(code: Int) {
        if (code == AirPodsResult.ERR_UNSUPPORTED) {
            toast(R.string.scoped_control_service_unsupported)
            return
        }
        Toast.makeText(context, context.getString(R.string.toast_set_failed, code), Toast.LENGTH_SHORT).show()
    }

    companion object {
        internal fun appStatusKey(key: String?): String? = when (key) {
            "setting_value_failed", "device_info_unread" -> key
            else -> null
        }

        /** 「名称」页（重命名）与「按住 AirPods」页的 dialogId —— 布局里 app:hpDialog 用的就是它们。 */
        const val DIALOG_RENAME = "rename"
        const val DIALOG_PRESS_HOLD = "press_hold"

        private const val STEM_SINGLE = 0
        private const val STEM_DOUBLE = 1
        private const val STEM_TRIPLE = 2
        private const val EQ_NEUTRAL = 50
        /** 音量写入失败时给用户看的状态码（复用「设置失败(code)」那句提示）。 */
        private const val VOLUME_WRITE_FAILED = -1

/** `readSlider` 的"读不出来"哨兵（任何可能的真实读数都不长这样）。 */
private const val UNREAD_SLIDER = Int.MIN_VALUE

/** `choiceIndex` 的"读不出来"哨兵：-1 不可能是合法档位（档位从 0 起）。 */
internal const val UNREAD_CHOICE = -1

        /**
         * 系统音量变化广播。这两个常量**不写成 AudioManager 的静态字段**：
         * `VOLUME_CHANGED_ACTION` / `EXTRA_VOLUME_STREAM_TYPE` 只以字符串形式是稳定公开的
         * （compileSdk 35 上引用 `AudioManager.*` 会 Unresolved reference，实测）。
         */
        private const val ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        private const val EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"
        private const val SYNC_DELAY_MS = 300L
        private const val WRITE_DEBOUNCE_MS = 120L
        private const val DISABLED_ALPHA = 0.35f
    }
}

/**
 * 「这一行要不要连着耳机才能点」的纯判定（不碰 View / Binder，可单测）。
 *
 * 规则：**设备配置控件必须连着耳机才可点** —— 开关 / 选项 / 滑杆，以及会写耳机的动作行
 * （查找耳机 / 接管音频 / 还原均衡器）。三类豁免：
 *   · 系统媒体音量（[IosRow.Kind.VOLUME]）读写的是手机自己的音量，不需要耳机；
 *   · 显式「重新连接」（action:reconnect）正是**断连时**要按的恢复动作，置灰等于把用户锁在门外。
 *   · 本地设置开关（[AppFeature.LOCAL_SWITCHES]，如充电盒低电量提醒）只写本机偏好。
 * NAV / INFO / STATUS 这些只读或纯导航的行也不拦，页面里的控件各自再判。
 */
internal object DeviceConfigGate {

    /** 会写耳机的动作行；其余 action 只是开页面 / 开浏览器 / 加小组件，断连也能点。 */
    private val DEVICE_ACTIONS = setOf("find_pods", "find_case", "takeover", "eq_reset")

    /**
     * 这类控件会不会写耳机（= 需要连接才可点）。[kindName] 传 `IosRow.Kind.name`
     * （用字符串而不是枚举，是为了这条纯策略能脱离 Android 单测）。
     */
    fun writesDevice(kindName: String, featureName: String?): Boolean = when (kindName) {
        // 本地开关（充电盒低电量提醒）只写本机偏好：断连时也要能点。
        "SWITCH" -> featureName !in AppFeature.LOCAL_SWITCHES
        "CHOICE" -> featureName !in AppFeature.LOCAL_CHOICES
        "SLIDER" -> true
        "ACTION" -> featureName in DEVICE_ACTIONS
        else -> false
    }

    /**
     * 一行最终是否可点：设备配置控件要求 [connected]；充电盒相关的行照旧要求 [caseConnected]
     * （hpRequiresCase）；[requiresConnected]（hpRequiresConnected）的行照旧要求 [connected]；
     * [enabledByGate] 为 false 直接不可点（自定义均衡器关掉时三个频段是灰的）。
     */
    fun enabled(
        kindName: String,
        featureName: String?,
        connected: Boolean,
        caseConnected: Boolean,
        requiresCase: Boolean,
        requiresConnected: Boolean,
        enabledByGate: Boolean
    ): Boolean =
        (!writesDevice(kindName, featureName) || connected) &&
            (!requiresCase || caseConnected) &&
            (!requiresConnected || connected) &&
            enabledByGate
}
