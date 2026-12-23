package me.hyperpods.bridge.xposed

import android.content.Context
import android.content.Intent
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
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import me.hyperpods.bridge.ui.HeadGestureUiSession
import me.hyperpods.bridge.ui.headGestureApps
import me.hyperpods.bridge.xposed.NativeDialogFactory.HpDialog
import me.hyperpods.bridge.xposed.NativeDialogFactory.HpDialogBuilder
import me.hyperpods.bridge.xposed.NativeDialogFactory.dp
import me.hyperpods.bridge.xposed.NativeDialogFactory.newNativeSwitch
import me.hyperpods.bridge.xposed.NativeDialogFactory.systemNight
import me.hyperpods.bridge.xposed.NativeDialogFactory.themeColor

/** Small, focused screens inside the host dialog. Local settings remain editable offline. */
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
        private val primary = themeColor(ctx, android.R.attr.textColorPrimary,
            if (systemNight(ctx)) 0xFFFFFFFF.toInt() else 0xFF111111.toInt())
        private val secondary = themeColor(ctx, android.R.attr.textColorSecondary,
            if (systemNight(ctx)) 0xBBFFFFFF.toInt() else 0x99000000.toInt())
        private val accent = themeColor(widgetContext, android.R.attr.colorAccent, 0xFF277AF7.toInt())
        private val switches = linkedMapOf<String, CompoundButton>()
        private val choices = linkedMapOf<String, List<RadioButton>>()
        private val statuses = linkedMapOf<String, TextView>()
        private val actions = ArrayList<View>()
        private val stack = arrayListOf(Page.HOME)
        private val appChecks = linkedMapOf<String, CheckBox>()
        private var dialog: HpDialog? = null
        private var scroll: ScrollView? = null
        private var unavailable: TextView? = null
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
            setPadding(dp(ctx, 20), dp(ctx, 4), dp(ctx, 20), dp(ctx, 16))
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
            unavailable = null; appSummary = null; mappingSummary = null; lockSummary = null
            appRows = null; trial = null; interaction = null; scopeStatus = null
            when (stack.last()) {
                Page.HOME -> {
                    unavailable = note("head_service_unavailable")
                    toggle("enabled", "head_enable")
                    gap()
                    mappingSummary = navigation("head_mapping", Page.MAPPING, summary = true)
                    toggle("calls", "head_calls")
                    toggle("notifications", "head_notifications")
                    navigation("head_message_settings", Page.MESSAGES)
                    gap()
                    navigation("head_trial_start", Page.TRIAL)
                    navigation("head_setup", Page.SETUP)
                }
                Page.MAPPING -> choice("reversed", listOf("head_mapping_default", "head_mapping_reversed"))
                Page.MESSAGES -> {
                    appSummary = navigation("head_apps", Page.APPS, summary = true)
                    lockSummary = navigation("head_lock_screen", Page.LOCK, summary = true)
                    gap()
                    note("head_reply_flow")
                }
                Page.APPS -> {
                    val filter = EditText(context).apply {
                        hint = str("head_search_apps")
                        setTextColor(primary)
                        setHintTextColor(secondary)
                        minHeight = dp(context, 48)
                        setSingleLine(true)
                        inputType = android.text.InputType.TYPE_CLASS_TEXT
                        addTextChangedListener(object : TextWatcher {
                            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) =
                                showApps(s?.toString().orEmpty())
                            override fun afterTextChanged(s: Editable?) = Unit
                        })
                    }
                    addView(filter, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
                    navigation("head_app_details", Page.APP_DETAILS)
                    appRows = LinearLayout(context).also {
                        it.orientation = VERTICAL
                        addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
                    }
                    appChoices = headGestureApps(context, selected)
                    showApps("")
                }
                Page.APP_DETAILS -> noteText(headGestureApps(context, selected)
                    .joinToString("\n\n") { "${it.label}\n${it.packageName}" })
                Page.LOCK -> {
                    choice("lock_mode", listOf("head_lock_source", "head_lock_body", "head_lock_reply"))
                    note("head_lock_help")
                }
                Page.SETUP -> {
                    action("head_prepare") { session.prepare() }
                    action("head_notification_access", false) {
                        session.stopTrial()
                        runCatching { context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
                            .onFailure { Toast.makeText(context, str("head_settings_unavailable"), Toast.LENGTH_LONG).show() }
                    }
                    navigation("head_scope_title", Page.SCOPE)
                    gap()
                    navigation("head_connection_status", Page.STATUS)
                }
                Page.SCOPE -> {
                    note("head_scope_help")
                    action("head_scope_open") { session.openScopeManager() }
                    scopeStatus = note("head_status_unknown").apply {
                        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                    }
                }
                Page.STATUS -> {
                    HeadGestureUiSession.STATUS_KEYS.take(4).zip(listOf("head_status_headset", "head_status_voice",
                        "head_status_notification", "head_status_call")).forEach { (key, title) ->
                        label(title)
                        statuses[key] = note("head_status_unknown")
                    }
                    navigation("head_status_adapter", Page.ADAPTER)
                }
                Page.ADAPTER -> statuses["adapter_status"] = note("head_status_unknown")
                Page.TRIAL -> {
                    note("head_trial_help")
                    trial = action("head_trial_begin") {
                        if (session.ownsTrial) { session.stopTrial(); session.refresh() }
                        else session.startTrial()
                    }
                    interaction = note("head_trial_idle").apply {
                        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                    }
                }
            }
            render(session.state)
        }

        private fun toggle(key: String, title: String) {
            val row = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(context, 52)
                orientation = HORIZONTAL
                setPadding(0, dp(context, 10), 0, dp(context, 10))
            }
            row.addView(text(str(title)), LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            // MIUIX widgets require the Settings host loader and its widget theme.
            // The dialog's wrapper supplies panel text colours, but can lose that loader/style.
            val sw = newNativeSwitch(widgetContext, false).apply {
                contentDescription = str(title)
                setOnCheckedChangeListener { _, checked ->
                    if (!updating && session.toggle(key, checked) && key == "enabled" && checked) {
                        session.prepare()
                        open(Page.SETUP)
                    }
                }
            }
            switches[key] = sw
            row.addView(sw, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(context, 12) })
            row.setOnClickListener { if (sw.isEnabled) sw.performClick() }
            addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }

        private fun choice(key: String, labels: List<String>) {
            choices[key] = labels.mapIndexed { index, title ->
                RadioButton(context).apply {
                    text = str(title)
                    textSize = 17f
                    setTextColor(primary)
                    setSingleLine(false)
                    maxLines = Int.MAX_VALUE
                    ellipsize = null
                    minimumHeight = dp(context, 56)
                    setPadding(paddingLeft, dp(context, 12), paddingRight, dp(context, 12))
                    setOnClickListener {
                        if (!updating) session.configure(Bundle().apply {
                            if (key == "reversed") putBoolean(key, index == 1) else putInt(key, index)
                        })
                    }
                    addView(this, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
                }
            }
        }

        private fun showApps(query: String) {
            val rows = appRows ?: return
            rows.removeAllViews()
            appChecks.clear()
            appChoices.filter {
                query.isBlank() || it.label.contains(query, true) || it.packageName.contains(query, true)
            }.forEach { app ->
                val row = CheckBox(context).apply {
                    text = app.label
                    textSize = 17f
                    setTextColor(primary)
                    setSingleLine(false)
                    maxLines = Int.MAX_VALUE
                    ellipsize = null
                    minimumHeight = dp(context, 52)
                    setPadding(paddingLeft, dp(context, 10), paddingRight, dp(context, 10))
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
        }

        private fun render(state: Bundle?) {
            updating = true
            try {
                val ready = state != null
                scopeStatus?.apply {
                    text = state?.getString("scope_setup_status").orEmpty()
                    visibility = if (text.isBlank()) GONE else VISIBLE
                }
                unavailable?.visibility = if (ready) GONE else VISIBLE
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
            text = value; textSize = 17f; setTextColor(primary)
            setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
        }

        private fun label(key: String) = text(str(key)).apply {
            setPadding(0, dp(context, 14), 0, dp(context, 2))
            addView(this, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }

        private fun note(key: String) = noteText(str(key))

        private fun noteText(value: String) = text(value).apply {
            textSize = 15f; setTextColor(secondary)
            setPadding(0, dp(context, 8), 0, dp(context, 12))
            addView(this, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }

        private fun gap() = addView(View(context), LayoutParams(1, dp(context, 12)))

        private fun navigation(key: String, page: Page, summary: Boolean = false): TextView? {
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(context, 52)
                setPadding(0, dp(context, 12), 0, dp(context, 12))
                isFocusable = true
                val value = android.util.TypedValue()
                if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, value, true) && value.resourceId != 0)
                    setBackgroundResource(value.resourceId)
                setOnClickListener { open(page) }
            }
            val column = LinearLayout(context).apply { orientation = VERTICAL }
            val title = text(str(key))
            column.addView(title, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            val detail = if (summary) text("").apply {
                textSize = 15f; setTextColor(secondary)
                column.addView(this, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(context, 3)
                })
            } else null
            row.addView(column, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            row.addView(text("›").apply {
                textSize = 24f; setTextColor(secondary)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(context, 12) })
            addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            return detail
        }

        private fun action(key: String, needsService: Boolean = true, clicked: () -> Unit) =
            text(str(key)).apply {
                setTextColor(accent)
                minimumHeight = dp(context, 52)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(context, 12), 0, dp(context, 12))
                isFocusable = true
                val value = android.util.TypedValue()
                if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, value, true) && value.resourceId != 0)
                    setBackgroundResource(value.resourceId)
                setOnClickListener { if (isEnabled) clicked() }
                addView(this, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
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
