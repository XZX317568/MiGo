package me.hyperpods.bridge.xposed

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.CheckBox
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import me.hyperpods.bridge.BuildConfig
import me.hyperpods.bridge.R
import me.hyperpods.bridge.ui.HeadGestureUiSession
import me.hyperpods.bridge.ui.headGestureApps
import me.hyperpods.bridge.xposed.NativeDialogFactory.HpDialog
import me.hyperpods.bridge.xposed.NativeDialogFactory.HpDialogBuilder
import me.hyperpods.bridge.xposed.NativeDialogFactory.dp
import me.hyperpods.bridge.xposed.NativeDialogFactory.newNativeSwitch
import me.hyperpods.bridge.xposed.NativeDialogFactory.systemNight
import me.hyperpods.bridge.xposed.NativeDialogFactory.themeColor

/** Grouped card screens inside the host dialog. Local settings remain editable offline. */
internal class NativeHeadGestureEditor(private val host: NativeEditorHost) {
    private var currentContent: Content? = null
    val isOpen: Boolean get() = currentContent != null

    private enum class Page(val title: String) {
        HOME("head_title"),
        MAPPING("head_mapping"),
        MESSAGES("head_message_settings"),
        APPS("head_apps"),
        APP_DETAILS("head_app_details"),
        LOCK("head_lock_screen"),
        SETUP("head_setup"),
        SCOPE("head_scope_title"),
        STATUS("head_connection_status"),
        ADAPTER("head_status_adapter"),
        TRIAL("head_trial_start")
    }

    fun show(ctx: Context, screen: Any) {
        val builder = HpDialogBuilder.of(ctx)
        val dialogContext = builder.contentContext(ctx)
        val content = Content(dialogContext, ctx)
        val scroll = ScrollView(dialogContext).apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = false
            addView(content)
        }
        val dialog = builder
            .setTitle(ModuleStrings.resolve(ctx, "head_title"))
            .setView(scroll)
            .setNegativeButton(ModuleStrings.resolve(ctx, "head_done"), null)
            .setOnKeyListener { _, key, event ->
                if (key == KeyEvent.KEYCODE_BACK && content.canGoBack) {
                    if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) content.back()
                    true
                } else false
            }
            .setOnDismissListener {
                content.stop()
                if (currentContent === content) currentContent = null
                host.refresh(screen)
            }
            .create()
        host.showDialog(dialog)
        currentContent = content
        content.bindNavigation(dialog, scroll)
    }

    private inner class Content(ctx: Context, private val widgetContext: Context) : LinearLayout(ctx) {
        private fun str(key: String) = ModuleStrings.resolve(context, key)
        private val night = systemNight(ctx)
        private val primary = themeColor(ctx, android.R.attr.textColorPrimary,
            if (night) 0xFFFFFFFF.toInt() else 0xFF111111.toInt())
        private val secondary = themeColor(ctx, android.R.attr.textColorSecondary,
            if (night) 0x99FFFFFF.toInt() else 0x8A000000.toInt())
        private val accent = themeColor(widgetContext, android.R.attr.colorAccent,
            if (night) 0xFF0A84FF.toInt() else 0xFF0D84FF.toInt())
        private val cardColor = if (night) 0xFF2E3035.toInt() else 0xFFF4F5F7.toInt()
        private val dividerColor = if (night) 0x1EFFFFFF.toInt() else 0x14000000.toInt()
        private val chevronColor = if (night) 0x5CFFFFFF.toInt() else 0x4D000000.toInt()
        private val bannerColor = if (night) 0x33FF9F0A.toInt() else 0x1AFF9500.toInt()
        private val moduleCtx: Context? = runCatching {
            val base = ctx.createPackageContext(BuildConfig.APPLICATION_ID, Context.CONTEXT_IGNORE_SECURITY)
            val cfg = Configuration(ctx.resources.configuration).apply {
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                    if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
            }
            base.createConfigurationContext(cfg)
        }.getOrNull()

        private val switches = linkedMapOf<String, CompoundButton>()
        private val choices = linkedMapOf<String, List<RadioButton>>()
        private val statuses = linkedMapOf<String, TextView>()
        private val actions = ArrayList<View>()
        private val stack = arrayListOf(Page.HOME)
        private val appChecks = linkedMapOf<String, CheckBox>()
        private var dialog: HpDialog? = null
        private var scroll: ScrollView? = null
        private var unavailable: TextView? = null
        private var enableHint: TextView? = null
        private var usesCard: LinearLayout? = null
        private var appSummary: TextView? = null
        private var mappingSummary: TextView? = null
        private var lockSummary: TextView? = null
        private var appRows: LinearLayout? = null
        private var trial: TextView? = null
        private var interaction: TextView? = null
        private var scopeStatus: TextView? = null
        private var updating = false
        private var selected = emptyList<String>()
        private var appChoices = emptyList<me.hyperpods.bridge.ui.HeadGestureApp>()
        val canGoBack: Boolean get() = stack.size > 1
        private val session = HeadGestureUiSession({ host.control }, ::render) { code ->
            Toast.makeText(context, if (code == null) str("head_service_unavailable") else
                ModuleStrings.resolve(context, "inject_set_save_failed", code), Toast.LENGTH_LONG).show()
        }

        init {
            orientation = VERTICAL
            setPadding(dp(ctx, 16), dp(ctx, 4), dp(ctx, 16), dp(ctx, 12))
            buildPage()
        }

        fun bindNavigation(value: HpDialog, viewport: ScrollView) {
            dialog = value
            scroll = viewport
            updateNavigation()
        }

        private fun updateNavigation() {
            dialog?.setTitle(str(stack.last().title))
            dialog?.setNegativeAction(str(if (canGoBack) "head_back" else "head_done")) {
                if (canGoBack) back() else dialog?.dismiss()
            }
            scroll?.scrollTo(0, 0)
        }

        private fun open(page: Page) {
            session.stopTrial()
            stack += page
            buildPage()
            updateNavigation()
        }

        fun back() {
            if (!canGoBack) return
            session.stopTrial()
            stack.removeAt(stack.lastIndex)
            buildPage()
            updateNavigation()
        }

        private fun buildPage() {
            removeAllViews()
            switches.clear(); choices.clear(); statuses.clear(); actions.clear(); appChecks.clear()
            unavailable = null; enableHint = null; usesCard = null
            appSummary = null; mappingSummary = null; lockSummary = null
            appRows = null; trial = null; interaction = null; scopeStatus = null
            when (stack.last()) {
                Page.HOME -> {
                    unavailable = banner("head_service_unavailable")
                    card {
                        toggleInto(this, "enabled", "head_enable")
                    }
                    enableHint = caption("head_enable_off_hint")
                    sectionHeader("head_uses")
                    usesCard = card {
                        mappingSummary = navigationInto(this, "head_mapping", Page.MAPPING, summary = true)
                        dividerInto(this)
                        toggleInto(this, "calls", "head_calls")
                        dividerInto(this)
                        toggleInto(this, "notifications", "head_notifications")
                        dividerInto(this)
                        navigationInto(this, "head_message_settings", Page.MESSAGES)
                    }
                    sectionHeader("head_tools")
                    card {
                        navigationInto(this, "head_trial_start", Page.TRIAL)
                        dividerInto(this)
                        navigationInto(this, "head_setup", Page.SETUP)
                    }
                }
                Page.MAPPING -> {
                    card {
                        choiceInto(this, "reversed", listOf("head_mapping_default", "head_mapping_reversed"))
                    }
                }
                Page.MESSAGES -> {
                    card {
                        appSummary = navigationInto(this, "head_apps", Page.APPS, summary = true)
                        dividerInto(this)
                        lockSummary = navigationInto(this, "head_lock_screen", Page.LOCK, summary = true)
                    }
                    caption("head_reply_flow")
                }
                Page.APPS -> {
                    val filter = EditText(context).apply {
                        hint = str("head_search_apps")
                        setTextColor(primary)
                        setHintTextColor(secondary)
                        textSize = 15f
                        minHeight = dp(context, 48)
                        setSingleLine(true)
                        setPadding(dp(context, 14), dp(context, 10), dp(context, 14), dp(context, 10))
                        background = roundedBox(cardColor, 14)
                        inputType = android.text.InputType.TYPE_CLASS_TEXT
                        addTextChangedListener(object : TextWatcher {
                            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) =
                                showApps(s?.toString().orEmpty())
                            override fun afterTextChanged(s: Editable?) = Unit
                        })
                    }
                    addView(filter, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(context, 10)
                    })
                    card {
                        navigationInto(this, "head_app_details", Page.APP_DETAILS)
                    }
                    appRows = card(topGap = 10)
                    appChoices = headGestureApps(context, selected)
                    showApps("")
                }
                Page.APP_DETAILS -> {
                    val details = headGestureApps(context, selected)
                        .joinToString("\n\n") { "${it.label}\n${it.packageName}" }
                        .ifEmpty { str("head_apps_none") }
                    card {
                        addView(text(details).apply {
                            textSize = 14f
                            setTextColor(secondary)
                            setPadding(dp(context, 16), dp(context, 14), dp(context, 16), dp(context, 14))
                        }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
                    }
                }
                Page.LOCK -> {
                    card {
                        choiceInto(this, "lock_mode", listOf("head_lock_source", "head_lock_body", "head_lock_reply"))
                    }
                    caption("head_lock_help")
                }
                Page.SETUP -> {
                    card {
                        actionInto(this, "head_prepare") { session.prepare() }
                        dividerInto(this)
                        actionInto(this, "head_notification_access", false) {
                            session.stopTrial()
                            runCatching { context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
                                .onFailure { Toast.makeText(context, str("head_settings_unavailable"), Toast.LENGTH_LONG).show() }
                        }
                        dividerInto(this)
                        navigationInto(this, "head_scope_title", Page.SCOPE)
                    }
                    card(topGap = 12) {
                        navigationInto(this, "head_connection_status", Page.STATUS)
                    }
                }
                Page.SCOPE -> {
                    caption("head_scope_help", topGap = 4)
                    card(topGap = 10) {
                        actionInto(this, "head_scope_open") { session.openScopeManager() }
                    }
                    scopeStatus = caption("head_status_unknown").apply {
                        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                    }
                }
                Page.STATUS -> {
                    card {
                        val items = HeadGestureUiSession.STATUS_KEYS.take(4).zip(listOf(
                            "head_status_headset", "head_status_voice",
                            "head_status_notification", "head_status_call"
                        ))
                        items.forEachIndexed { index, (key, title) ->
                            if (index > 0) dividerInto(this)
                            statuses[key] = statusRowInto(this, title)
                        }
                    }
                    card(topGap = 12) {
                        navigationInto(this, "head_status_adapter", Page.ADAPTER)
                    }
                }
                Page.ADAPTER -> {
                    card {
                        statuses["adapter_status"] = statusRowInto(this, "head_status_adapter")
                    }
                }
                Page.TRIAL -> {
                    caption("head_trial_help", topGap = 4)
                    card(topGap = 10) {
                        trial = actionInto(this, "head_trial_begin") {
                            if (session.ownsTrial) { session.stopTrial(); session.refresh() }
                            else session.startTrial()
                        }
                        dividerInto(this)
                        val resultView = text(str("head_trial_idle")).apply {
                            textSize = 15f
                            setTextColor(secondary)
                            setPadding(dp(context, 16), dp(context, 14), dp(context, 16), dp(context, 14))
                            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                        }
                        addView(resultView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
                        interaction = resultView
                    }
                }
            }
            render(session.state)
        }

        private fun roundedBox(color: Int, radiusDp: Int) = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(context, radiusDp).toFloat()
            setColor(color)
        }

        private fun card(topGap: Int = 0, block: LinearLayout.() -> Unit = {}): LinearLayout =
            LinearLayout(context).apply {
                orientation = VERTICAL
                background = roundedBox(cardColor, 16)
                clipToOutline = true
                block()
                this@Content.addView(this, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    if (topGap > 0) topMargin = dp(context, topGap)
                })
            }

        private fun dividerInto(parent: LinearLayout) {
            val h = (0.5f * context.resources.displayMetrics.density).toInt().coerceAtLeast(1)
            parent.addView(View(context).apply {
                setBackgroundColor(dividerColor)
            }, LayoutParams(LayoutParams.MATCH_PARENT, h).apply {
                marginStart = dp(context, 16)
                marginEnd = dp(context, 16)
            })
        }

        private fun sectionHeader(key: String) {
            addView(text(str(key)).apply {
                textSize = 12.5f
                setTextColor(secondary)
                setPadding(dp(context, 12), dp(context, 16), dp(context, 12), dp(context, 6))
            }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }

        private fun caption(key: String, topGap: Int = 6) = text(str(key)).apply {
            textSize = 12.5f
            setTextColor(secondary)
            setPadding(dp(context, 12), dp(context, topGap), dp(context, 12), dp(context, 2))
            addView(this, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }

        private fun banner(key: String) = text(str(key)).apply {
            textSize = 13.5f
            setTextColor(primary)
            background = roundedBox(bannerColor, 12)
            setPadding(dp(context, 14), dp(context, 10), dp(context, 14), dp(context, 10))
            addView(this, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(context, 10)
            })
        }

        private fun statusRowInto(parent: LinearLayout, titleKey: String): TextView {
            val row = LinearLayout(context).apply {
                orientation = VERTICAL
                minimumHeight = dp(context, 52)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(context, 16), dp(context, 12), dp(context, 16), dp(context, 12))
            }
            row.addView(text(str(titleKey)).apply { textSize = 16f },
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            val value = text(str("head_status_unknown")).apply {
                textSize = 13.5f
                setTextColor(secondary)
            }
            row.addView(value, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(context, 2)
            })
            parent.addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            return value
        }

        private fun toggleInto(parent: LinearLayout, key: String, title: String) {
            val row = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(context, 54)
                orientation = HORIZONTAL
                setPadding(dp(context, 16), dp(context, 10), dp(context, 14), dp(context, 10))
                applyRowRipple(this)
            }
            row.addView(text(str(title)).apply { textSize = 16f },
                LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            // MIUIX widgets require the Settings host loader and its widget theme.
            val sw = newNativeSwitch(widgetContext, false).apply {
                contentDescription = str(title)
                setOnCheckedChangeListener { _, checked ->
                    if (!updating && session.toggle(key, checked) && key == "enabled" && checked) {
                        // Prepare quietly in the background without yanking the user away to Setup.
                        session.prepare()
                    }
                }
            }
            switches[key] = sw
            row.addView(sw, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(context, 12)
            })
            row.setOnClickListener { if (sw.isEnabled) sw.performClick() }
            parent.addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }

        private fun choiceInto(parent: LinearLayout, key: String, labels: List<String>) {
            choices[key] = labels.mapIndexed { index, title ->
                if (index > 0) dividerInto(parent)
                RadioButton(context).apply {
                    text = str(title)
                    textSize = 16f
                    setTextColor(primary)
                    setSingleLine(false)
                    maxLines = Int.MAX_VALUE
                    ellipsize = null
                    minimumHeight = dp(context, 54)
                    setPadding(dp(context, 12), dp(context, 12), dp(context, 16), dp(context, 12))
                    applyRowRipple(this)
                    setOnClickListener {
                        if (!updating) session.configure(Bundle().apply {
                            if (key == "reversed") putBoolean(key, index == 1) else putInt(key, index)
                        })
                    }
                    parent.addView(this, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
                }
            }
        }

        private fun showApps(query: String) {
            val rows = appRows ?: return
            rows.removeAllViews()
            appChecks.clear()
            val matches = appChoices.filter {
                query.isBlank() || it.label.contains(query, true) || it.packageName.contains(query, true)
            }
            matches.forEachIndexed { index, app ->
                if (index > 0) dividerInto(rows)
                val row = CheckBox(context).apply {
                    text = app.label
                    textSize = 16f
                    setTextColor(primary)
                    setSingleLine(false)
                    maxLines = Int.MAX_VALUE
                    ellipsize = null
                    minimumHeight = dp(context, 52)
                    setPadding(dp(context, 12), dp(context, 10), dp(context, 16), dp(context, 10))
                    applyRowRipple(this)
                    isChecked = app.packageName in selected
                    isEnabled = session.state != null
                    setOnCheckedChangeListener { _, checked ->
                        if (!updating) {
                            val next = selected.toMutableSet()
                            if (checked) next.add(app.packageName) else next.remove(app.packageName)
                            session.configure(Bundle().apply { putStringArrayList("apps", ArrayList(next)) })
                        }
                    }
                }
                appChecks[app.packageName] = row
                rows.addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            }
            rows.visibility = if (matches.isEmpty()) GONE else VISIBLE
        }

        private fun render(state: Bundle?) {
            updating = true
            try {
                val ready = state != null
                val masterOn = state?.getBoolean("enabled") == true
                scopeStatus?.apply {
                    text = state?.getString("scope_setup_status").orEmpty()
                    visibility = if (text.isBlank()) GONE else VISIBLE
                }
                unavailable?.visibility = if (ready) GONE else VISIBLE
                enableHint?.visibility = if (ready && !masterOn) VISIBLE else GONE
                usesCard?.alpha = if (!ready || !masterOn) 0.48f else 1f
                actions.forEach { it.isEnabled = ready; it.alpha = if (ready) 1f else 0.45f }
                switches.forEach { (key, control) ->
                    control.isEnabled = ready
                    control.isChecked = state?.getBoolean(key) == true
                }
                choices.forEach { (key, rows) -> rows.forEachIndexed { index, row ->
                    row.isEnabled = ready
                    row.isChecked = ready && if (key == "reversed") state!!.getBoolean(key) == (index == 1) else state!!.getInt(key) == index
                } }
                statuses.forEach { (key, view) -> view.text = state?.getString(key)?.takeIf(String::isNotBlank) ?: str("head_status_unknown") }
                selected = state?.getStringArrayList("apps")?.toList().orEmpty()
                appSummary?.text = if (!ready) str("head_status_unknown") else if (selected.isEmpty()) str("head_apps_none")
                    else selected.joinToString("、") { name -> runCatching {
                        context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(name, 0)).toString()
                    }.getOrDefault(name) }
                mappingSummary?.text = if (!ready) str("head_status_unknown")
                    else str(if (state!!.getBoolean("reversed")) "head_mapping_reversed_short" else "head_mapping_default_short")
                lockSummary?.text = if (!ready) str("head_status_unknown") else str(
                    listOf("head_lock_source", "head_lock_body", "head_lock_reply")[state!!.getInt("lock_mode").coerceIn(0, 2)])
                appChecks.forEach { (name, row) -> row.isEnabled = ready; row.isChecked = name in selected }
                trial?.text = str(if (session.ownsTrial) "head_trial_stop" else "head_trial_begin")
                interaction?.text = session.trialStatus ?: str("head_trial_idle")
            } finally { updating = false }
        }

        private fun text(value: CharSequence) = TextView(context).apply {
            text = value; textSize = 16f; setTextColor(primary)
            setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
        }

        private fun applyRowRipple(view: View) {
            val value = android.util.TypedValue()
            if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, value, true) && value.resourceId != 0) {
                view.setBackgroundResource(value.resourceId)
            }
        }

        private fun chevronView(): View {
            val drawable = runCatching {
                moduleCtx?.getDrawable(R.drawable.hp_ios_chevron)?.mutate()?.apply { setTint(chevronColor) }
            }.getOrNull()
            return if (drawable != null) {
                ImageView(context).apply {
                    setImageDrawable(drawable)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
            } else {
                text("›").apply {
                    textSize = 18f
                    setTextColor(chevronColor)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
            }
        }

        private fun navigationInto(parent: LinearLayout, key: String, page: Page, summary: Boolean = false): TextView? {
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(context, 54)
                setPadding(dp(context, 16), dp(context, 12), dp(context, 16), dp(context, 12))
                isFocusable = true
                applyRowRipple(this)
                setOnClickListener { open(page) }
            }
            val column = LinearLayout(context).apply { orientation = VERTICAL }
            column.addView(text(str(key)).apply { textSize = 16f },
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            val detail = if (summary) text("").apply {
                textSize = 13.5f; setTextColor(secondary)
                column.addView(this, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(context, 2)
                })
            } else null
            row.addView(column, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            row.addView(chevronView(), LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(context, 10)
            })
            parent.addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            return detail
        }

        private fun actionInto(parent: LinearLayout, key: String, needsService: Boolean = true, clicked: () -> Unit) =
            text(str(key)).apply {
                textSize = 16f
                setTextColor(accent)
                minimumHeight = dp(context, 52)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(context, 16), dp(context, 12), dp(context, 16), dp(context, 12))
                isFocusable = true
                applyRowRipple(this)
                setOnClickListener { if (isEnabled) clicked() }
                parent.addView(this, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
                if (needsService) actions += this
            }

        fun stop() = session.stop()
        private fun syncSessionVisibility() {
            if (!isAttachedToWindow) return
            if (isShown && windowVisibility == VISIBLE) session.start() else session.stop()
        }
        override fun onAttachedToWindow() { super.onAttachedToWindow(); syncSessionVisibility() }
        override fun onDetachedFromWindow() { session.stop(); super.onDetachedFromWindow() }
        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            syncSessionVisibility()
        }
        override fun onWindowVisibilityChanged(visibility: Int) {
            super.onWindowVisibilityChanged(visibility)
            syncSessionVisibility()
        }
    }
}
