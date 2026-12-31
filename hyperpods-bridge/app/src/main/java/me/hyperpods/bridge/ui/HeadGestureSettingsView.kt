package me.hyperpods.bridge.ui

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.AttributeSet
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.widget.AppCompatTextView
import me.hyperpods.bridge.R

/** Local configuration has no AACP connectivity gate. The service alone owns live interactions. */
class HeadGestureSettingsView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr), HpControlBus.Client {
    private val switches = linkedMapOf<String, Pair<View, IosSwitch>>()
    private val maps = ArrayList<IosOptionRow>()
    private val locks = ArrayList<IosOptionRow>()
    private val statuses = linkedMapOf<String, TextView>()
    private val writable = ArrayList<View>()
    private lateinit var availability: TextView
    private lateinit var appSummary: TextView
    private lateinit var appRows: LinearLayout
    private lateinit var appArea: LinearLayout
    private lateinit var trial: TextView
    private lateinit var interaction: TextView
    private lateinit var setupHeading: TextView
    private lateinit var scopeStatus: TextView
    private var apps = emptyList<HeadGestureApp>()
    private var appByPackage = emptyMap<String, HeadGestureApp>()
    private var appOptions = linkedMapOf<String, IosOptionRow>()
    private val appLabelCache = HashMap<String, String>()
    private val appIconCache = android.util.LruCache<String, android.graphics.drawable.Drawable>(128)
    private val appIconMiss = HashSet<String>()
    private var appQuery = ""
    private var renderedAppAreaReady: Boolean? = null
    private var renderedAppAreaSelected: List<String>? = null
    private var lastApps = emptyList<String>()
    private var renderedSummaryReady: Boolean? = null
    private var renderedSummaryApps: List<String>? = null
    private var detailsDialog: android.app.Dialog? = null
    private val session = HeadGestureUiSession({ HpControlBus.api }, ::render) { code ->
        Toast.makeText(context, if (code == null) context.getString(R.string.head_service_unavailable)
            else context.getString(R.string.toast_set_failed, code), Toast.LENGTH_LONG).show()
    }

    init {
        orientation = VERTICAL
        availability = note(R.string.head_service_unavailable)
        card().apply { addView(toggle("enabled", R.string.head_enable)) }
        note(R.string.head_enable_help)

        section(R.string.head_mapping)
        card().apply {
            listOf(R.string.head_mapping_default, R.string.head_mapping_reversed).forEachIndexed { index, title ->
                val row = IosOptionRow(context).apply {
                    bind(context.getString(title), false)
                    onSelected = { session.toggle("reversed", index == 1) }
                }
                maps += row
                writable += row
                addView(row)
            }
        }

        section(R.string.head_uses)
        card().apply {
            addView(toggle("calls", R.string.head_calls))
            addView(toggle("notifications", R.string.head_notifications))
        }
        note(R.string.head_reply_flow)

        section(R.string.head_apps)
        card().apply {
            appSummary = text("", R.style.HpText_Footnote).apply { rowPadding() }
            addView(appSummary)
            addView(action(R.string.head_choose_apps) {
                val expand = appArea.visibility != VISIBLE
                appArea.visibility = if (expand) VISIBLE else GONE
                if (expand) loadApps() else {
                    appRows.removeAllViews()
                    appOptions.clear()
                    renderedAppAreaReady = null
                    renderedAppAreaSelected = null
                }
            })
            appArea = LinearLayout(context).apply {
                orientation = VERTICAL
                visibility = GONE
                val filter = EditText(context).apply {
                    hint = context.getString(R.string.head_search_apps)
                    setTextAppearance(R.style.HpText_Body)
                    setTextColor(context.getColor(R.color.hp_label))
                    setHintTextColor(context.getColor(R.color.hp_label2))
                    setSingleLine(true)
                    inputType = android.text.InputType.TYPE_CLASS_TEXT
                    minimumHeight = dp(48)
                    setPadding(dp(16), dp(10), dp(16), dp(10))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(14).toFloat()
                        setColor(context.getColor(R.color.hp_segment_bg))
                    }
                    addTextChangedListener(object : TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                            showApps(s?.toString().orEmpty())
                        }
                        override fun afterTextChanged(s: Editable?) = Unit
                    })
                }
                val hPad = resources.getDimensionPixelSize(R.dimen.hp_row_h_padding)
                addView(filter, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    setMargins(hPad, dp(8), hPad, dp(8))
                })
                appRows = LinearLayout(context).apply { orientation = VERTICAL }
                addView(appRows)
            }
            addView(appArea)
            addView(action(R.string.head_app_details, needsService = false) {
                val details = headGestureApps(context, lastApps)
                    .joinToString("\n\n") { "${it.label}\n${it.packageName}" }
                    .ifEmpty { context.getString(R.string.head_apps_none) }
                detailsDialog?.dismiss()
                detailsDialog = showFloatingInfoSheet(
                    context = context,
                    titleRes = R.string.head_app_details,
                    message = details,
                    buttonRes = android.R.string.ok,
                    centerMessage = false,
                ).also { dialog ->
                    dialog.setOnDismissListener { if (detailsDialog === dialog) detailsDialog = null }
                }
            })
        }

        section(R.string.head_lock_screen)
        card().apply {
            LOCK_LABELS.forEachIndexed { index, title ->
                val row = IosOptionRow(context).apply {
                    bind(context.getString(title), false)
                    onSelected = { session.configure(Bundle().apply { putInt("lock_mode", index) }) }
                }
                locks += row
                writable += row
                addView(row)
            }
        }
        note(R.string.head_lock_help)

        setupHeading = section(R.string.head_setup)
        note(R.string.head_scope_help)
        card().apply {
            addView(action(R.string.head_scope_open) { session.openScopeManager() })
            scopeStatus = text("", R.style.HpText_Footnote).apply {
                rowPadding()
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }
            addView(scopeStatus)
            HeadGestureUiSession.STATUS_KEYS.zip(STATUS_LABELS).forEach { (key, title) ->
                val row = object : LinearLayout(context) {
                    private val dividerPaint = IosDivider.newPaint(context)
                    override fun dispatchDraw(canvas: Canvas) {
                        IosDivider.draw(this, canvas, dividerPaint)
                        super.dispatchDraw(canvas)
                    }
                }.apply {
                    orientation = VERTICAL
                    rowPadding()
                    setWillNotDraw(false)
                }
                row.addView(text(context.getString(title), R.style.HpText_Body))
                val value = text(context.getString(R.string.head_status_unknown), R.style.HpText_Footnote)
                row.addView(value)
                statuses[key] = value
                addView(row)
            }
            addView(action(R.string.head_prepare) { session.prepare() })
            addView(action(R.string.head_notification_access, needsService = false) {
                stopTrial()
                runCatching { context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
                    .onFailure { Toast.makeText(context, R.string.head_settings_unavailable, Toast.LENGTH_LONG).show() }
            })
        }

        section(R.string.head_trial_title)
        card().apply {
            trial = action(R.string.head_trial_start) {
                if (session.ownsTrial) { session.stopTrial(); session.refresh() }
                else session.startTrial()
            }
            addView(trial)
            interaction = text(context.getString(R.string.head_trial_idle), R.style.HpText_Footnote).apply {
                rowPadding()
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }
            addView(interaction)
        }
        note(R.string.head_trial_help)
        render(null)
    }

    private fun toggle(key: String, title: Int): View {
        val row = object : LinearLayout(context) {
            private val dividerPaint = IosDivider.newPaint(context)
            override fun dispatchDraw(canvas: Canvas) {
                IosDivider.draw(this, canvas, dividerPaint)
                super.dispatchDraw(canvas)
            }
        }.apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            rowPadding()
            setWillNotDraw(false)
            setBackgroundResource(R.drawable.hp_ios_row_bg)
            minimumHeight = resources.getDimensionPixelSize(R.dimen.hp_row_min_height)
        }
        row.addView(text(context.getString(title), R.style.HpText_Body), LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        val control = IosSwitch(context).apply {
            contentDescription = context.getString(title)
            onUserToggle = { enabled ->
                if (session.toggle(key, enabled) && key == "enabled" && enabled) {
                    session.prepare()
                    setupHeading.post { setupHeading.requestRectangleOnScreen(android.graphics.Rect(0, 0,
                        setupHeading.width, setupHeading.height), false) }
                }
            }
        }
        row.addView(control, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(12) })
        row.setOnClickListener { if (row.isEnabled) control.performClick() }
        switches[key] = row to control
        return row
    }

    private fun render(state: Bundle?) {
        val ready = state != null
        scopeStatus.text = state?.getString("scope_setup_status").orEmpty()
        scopeStatus.visibility = if (scopeStatus.text.isBlank()) GONE else VISIBLE
        availability.visibility = if (ready) GONE else VISIBLE
        writable.forEach { it.isEnabled = ready; it.alpha = if (ready || it is IosOptionRow) 1f else .45f }
        switches.forEach { (key, pair) ->
            pair.first.isEnabled = ready
            pair.first.alpha = 1f
            pair.second.isEnabled = ready
            pair.second.alpha = if (ready) 1f else .45f
            pair.second.setCheckedSilently(state?.getBoolean(key) == true)
        }
        maps.forEachIndexed { index, row -> row.bind(context.getString(if (index == 0)
            R.string.head_mapping_default else R.string.head_mapping_reversed), ready && state!!.getBoolean("reversed") == (index == 1)) }
        locks.forEachIndexed { index, row -> row.bind(context.getString(LOCK_LABELS[index]), ready && state!!.getInt("lock_mode") == index) }
        statuses.forEach { (key, label) -> label.text = state?.getString(key)?.takeIf(String::isNotBlank)
            ?: context.getString(R.string.head_status_unknown) }
        lastApps = state?.getStringArrayList("apps")?.toList().orEmpty()
        if (renderedSummaryReady != ready || renderedSummaryApps != lastApps) {
            renderedSummaryReady = ready
            renderedSummaryApps = lastApps
            appSummary.text = if (!ready) context.getString(R.string.head_status_unknown)
                else if (lastApps.isEmpty()) context.getString(R.string.head_apps_none)
                else lastApps.joinToString("、") { packageName ->
                    appLabelFor(packageName)
                }
        }
        if (appArea.visibility == VISIBLE &&
            (renderedAppAreaReady != ready || renderedAppAreaSelected != lastApps)) {
            renderedAppAreaReady = ready
            renderedAppAreaSelected = lastApps
            val selectedSet = lastApps.toHashSet()
            appOptions.forEach { (pkg, row) ->
                if (row.isEnabled != ready) row.isEnabled = ready
                row.setCheckedOnly(pkg in selectedSet)
            }
        }
        trial.text = context.getString(if (session.ownsTrial) R.string.head_trial_stop else R.string.head_trial_start)
        interaction.text = session.trialStatus ?: context.getString(R.string.head_trial_idle)
    }

    private fun appLabelFor(packageName: String): String =
        appByPackage[packageName]?.label ?: appLabelCache.getOrPut(packageName) {
            runCatching {
                context.packageManager.getApplicationLabel(
                    context.packageManager.getApplicationInfo(packageName, 0)
                ).toString()
            }.getOrDefault(packageName)
        }

    private fun appIconFor(packageName: String): android.graphics.drawable.Drawable? {
        appIconCache.get(packageName)?.let { return it }
        if (packageName in appIconMiss) return null
        val icon = runCatching { context.packageManager.getApplicationIcon(packageName) }.getOrNull()
        if (icon != null) appIconCache.put(packageName, icon) else appIconMiss.add(packageName)
        return icon
    }

    private fun loadApps() {
        apps = headGestureApps(context, lastApps)
        appByPackage = apps.associateBy { it.packageName }
        apps.forEach { appLabelCache[it.packageName] = it.label }
        appRows.removeAllViews()
        appOptions.clear()
        val selectedSet = lastApps.toHashSet()
        val ready = session.state != null
        apps.forEach { app ->
            val row = IosOptionRow(context).apply {
                bind(app.label, app.packageName in selectedSet)
                setApplicationIcon(appIconFor(app.packageName))
                isEnabled = ready
                onSelected = {
                    val selected = session.state?.getStringArrayList("apps")?.toMutableSet() ?: mutableSetOf()
                    if (!selected.remove(app.packageName)) selected.add(app.packageName)
                    session.configure(Bundle().apply { putStringArrayList("apps", ArrayList(selected)) })
                }
            }
            appOptions[app.packageName] = row
            appRows.addView(row)
        }
        renderedAppAreaReady = ready
        renderedAppAreaSelected = lastApps
        showApps(appQuery)
    }

    private fun showApps(query: String) {
        appQuery = query
        // Filter in place by toggling visibility instead of recreating 100+ views per keystroke.
        apps.forEach { app ->
            val row = appOptions[app.packageName] ?: return@forEach
            val visible = query.isBlank() || app.label.contains(query, true) || app.packageName.contains(query, true)
            val want = if (visible) VISIBLE else GONE
            if (row.visibility != want) row.visibility = want
        }
    }

    private fun text(value: String, style: Int) = TextView(context, null, 0, style).apply { text = value }
    private fun card() = IosCard(context).also { addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)) }
    private fun section(title: Int) = text(context.getString(title), R.style.HpText_SectionHeader).also {
        it.setPadding(dp(16), 0, dp(16), 0)
        addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(24); bottomMargin = dp(8) })
    }
    private fun note(title: Int) = text(context.getString(title), R.style.HpText_Footnote).also {
        it.setLineSpacing(0f, 1.15f)
        it.setPadding(dp(16), dp(8), dp(16), dp(8))
        addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }
    private fun action(title: Int, needsService: Boolean = true, click: () -> Unit): TextView =
        object : AppCompatTextView(context) {
            private val dividerPaint = IosDivider.newPaint(context)
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                IosDivider.draw(this, canvas, dividerPaint)
            }
        }.apply {
            setTextAppearance(R.style.HpText_Body)
            includeFontPadding = false
            text = context.getString(title)
            gravity = Gravity.CENTER_VERTICAL
            rowPadding()
            minimumHeight = resources.getDimensionPixelSize(R.dimen.hp_row_min_height)
            setTextColor(context.getColorStateList(R.color.hp_action_text))
            setBackgroundResource(R.drawable.hp_ios_row_bg)
            isFocusable = true
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                click()
            }
            if (needsService) writable += this
        }
    private fun View.rowPadding() = setPadding(dp(16), dp(12), dp(16), dp(12))
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    fun stopTrial() { session.stopTrial(); session.refresh() }
    override fun onHpStateChanged() {
        if (isAttachedToWindow && isShown && windowVisibility == VISIBLE) session.refresh()
    }
    private fun syncSessionVisibility() {
        if (!isAttachedToWindow) return
        if (isShown && windowVisibility == VISIBLE) session.start() else session.stop()
    }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); HpControlBus.register(this); syncSessionVisibility() }
    override fun onDetachedFromWindow() {
        detailsDialog?.dismiss()
        detailsDialog = null
        session.stop()
        HpControlBus.unregister(this)
        super.onDetachedFromWindow()
    }
    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncSessionVisibility()
    }
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        syncSessionVisibility()
    }

    companion object {
        private val LOCK_LABELS = listOf(R.string.head_lock_source, R.string.head_lock_body, R.string.head_lock_reply)
        private val STATUS_LABELS = listOf(R.string.head_status_headset, R.string.head_status_voice,
            R.string.head_status_notification, R.string.head_status_call, R.string.head_status_adapter)
    }
}
