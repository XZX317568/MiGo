package me.hyperpods.bridge.ui

import android.Manifest
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatButton
import androidx.core.view.doOnNextLayout
import androidx.lifecycle.ViewModelProvider
import me.hyperpods.bridge.R
import me.hyperpods.bridge.preferences.*

/** Local document workflow. No control Binder, service startup or headset commands. */
class PreferenceTransferActivity : AppCompatActivity() {
    private val model by lazy { ViewModelProvider(this)[PreferenceTransferModel::class.java] }
    private lateinit var scaffold: IosSubpageScaffold
    private lateinit var content: LinearLayout
    private var choiceDialog: android.app.Dialog? = null
    private val openDocument = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.load(uri)
    }
    private val createDocument = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val text = model.pendingSaveText
        model.pendingSaveText = null
        if (uri != null) {
            if (text == null) toast(R.string.transfer_export_expired) else model.save(uri, text)
        }
    }
    private val pairingPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) chooseDevice() else toast(R.string.transfer_pairing_permission)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (model.pendingSaveText == null) model.pendingSaveText = savedInstanceState?.getString("pendingSave")
        scaffold = IosSubpageScaffold(this).apply {
            setTitle(R.string.transfer_title)
            onBack = { finish() }
        }
        content = scaffold.content
        setContentView(scaffold)
        model.state.observe(this, ::render)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("pendingSave", model.pendingSaveText)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        choiceDialog?.dismiss()
        choiceDialog = null
        super.onDestroy()
    }

    private fun render(state: PreferenceTransferState) {
        content.removeAllViews()
        val document = state.document
        if (document == null) {
            renderInitial(state)
        } else {
            renderPreview(state, document)
        }
        state.message?.let {
            content.addView(label(getString(it)).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE },
                params(R.dimen.hp_card_gap))
        }
        if (state.busy) content.addView(label(getString(R.string.transfer_working)), params(R.dimen.hp_card_gap))
    }

    /** 初始入口：顶部引导 + 操作分组卡（导出 / 恢复）+ 备份范围说明卡。 */
    private fun renderInitial(state: PreferenceTransferState) {
        val heroIconSize = (60 * resources.displayMetrics.density + .5f).toInt()
        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dimen(R.dimen.hp_card_gap) / 2, 0, dimen(R.dimen.hp_footer_top_gap))
            addView(IconTile.create(context, R.drawable.hp_ios_ic_export, R.color.hp_tile_blue, heroIconSize),
                LinearLayout.LayoutParams(heroIconSize, heroIconSize))
            addView(label(getString(R.string.transfer_hero_title), R.style.HpText_Title3).apply {
                gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dimen(R.dimen.hp_connection_action_gap)
            })
            addView(label(getString(R.string.transfer_hero_desc), R.style.HpText_Subheadline).apply {
                gravity = Gravity.CENTER
                setLineSpacing(0f, 1.28f)
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dimen(R.dimen.hp_row_subtitle_gap) * 2
                marginStart = dimen(R.dimen.hp_page_margin)
                marginEnd = dimen(R.dimen.hp_page_margin)
            })
        }
        content.addView(hero, params())

        content.addView(IosCard(this).apply {
            setPadding(0, 0, 0, 0)
            entryRow(
                iconRes = R.drawable.hp_ios_ic_export,
                iconColor = R.color.hp_tile_blue,
                titleRes = R.string.transfer_export,
                subtitleRes = R.string.transfer_export_subtitle,
                enabled = !state.busy
            ) {
                model.previewExport()
                scaffold.scrollView.doOnNextLayout { it.scrollTo(0, 0) }
            }
            entryRow(
                iconRes = R.drawable.hp_ios_ic_import,
                iconColor = R.color.hp_tile_green,
                titleRes = R.string.transfer_restore,
                subtitleRes = R.string.transfer_restore_subtitle,
                enabled = !state.busy
            ) {
                openSettingsFile()
            }
        }, params(R.dimen.hp_card_gap))

        content.addView(label(getString(R.string.transfer_scope_header), R.style.HpText_SectionHeader).apply {
            isAccessibilityHeading = true
        }, params())
        compactCard(topGap = null) {
            scopeRow(R.string.transfer_scope_included_title, R.string.transfer_scope_included_desc, R.color.hp_green)
            scopeRow(R.string.transfer_scope_excluded_title, R.string.transfer_scope_excluded_desc, R.color.hp_gray)
            scopeRow(R.string.transfer_scope_safe_title, R.string.transfer_scope_safe_desc, R.color.hp_tint)
        }
    }

    private fun LinearLayout.scopeRow(titleRes: Int, descRes: Int, dotColorRes: Int) {
        val dotSize = (8 * resources.displayMetrics.density + .5f).toInt()
        val row = object : LinearLayout(context) {
            private val dividerPaint = IosDivider.newPaint(context)
            override fun dispatchDraw(canvas: android.graphics.Canvas) {
                IosDivider.draw(this, canvas, dividerPaint,
                    startOffset = (dotSize + dimen(R.dimen.hp_nav_icon_gap)).toFloat())
                super.dispatchDraw(canvas)
            }
        }.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            val padV = dimen(R.dimen.hp_row_v_padding)
            setPadding(0, padV, 0, padV)
            setWillNotDraw(false)
            addView(View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(getColor(dotColorRes))
                }
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dotSize, dotSize).apply {
                topMargin = (7 * resources.displayMetrics.density + .5f).toInt()
                marginEnd = dimen(R.dimen.hp_nav_icon_gap)
            })
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(label(getString(titleRes), R.style.HpText_Body), params())
                addView(label(getString(descRes), R.style.HpText_Footnote).apply {
                    setLineSpacing(0f, 1.25f)
                }, params(R.dimen.hp_row_subtitle_gap))
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        addView(row)
    }

    /** IconTile + title/subtitle + chevron row; divider drawn for non-first rows. */
    private fun LinearLayout.entryRow(
        iconRes: Int,
        iconColor: Int,
        titleRes: Int,
        subtitleRes: Int,
        enabled: Boolean,
        action: () -> Unit
    ) {
        val iconSize = dimen(R.dimen.hp_nav_icon_size)
        val row = object : LinearLayout(context) {
            private val dividerPaint = IosDivider.newPaint(context)
            override fun dispatchDraw(canvas: android.graphics.Canvas) {
                IosDivider.draw(this, canvas, dividerPaint,
                    startOffset = (iconSize + dimen(R.dimen.hp_nav_icon_gap)).toFloat())
                super.dispatchDraw(canvas)
            }
        }.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            isEnabled = enabled
            alpha = if (enabled) 1f else .5f
            minimumHeight = dimen(R.dimen.hp_row_min_height)
            val padH = dimen(R.dimen.hp_row_h_padding)
            val padV = dimen(R.dimen.hp_row_v_padding)
            setPadding(padH, padV, padH, padV)
            setWillNotDraw(false)
            setBackgroundResource(R.drawable.hp_ios_row_bg)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            addView(IconTile.create(context, iconRes, iconColor, iconSize),
                LinearLayout.LayoutParams(iconSize, iconSize).apply { marginEnd = dimen(R.dimen.hp_nav_icon_gap) })
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(label(getString(titleRes), R.style.HpText_Body), params())
                addView(label(getString(subtitleRes), R.style.HpText_Footnote), params(R.dimen.hp_row_subtitle_gap))
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(ImageView(context).apply {
                setImageResource(R.drawable.hp_ios_chevron)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                layoutParams = LinearLayout.LayoutParams(dimen(R.dimen.hp_chevron_width), dimen(R.dimen.hp_chevron_height))
                    .apply { marginStart = dimen(R.dimen.hp_row_trailing_gap) }
            })
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                action()
            }
        }
        addView(row)
    }

    private fun renderPreview(state: PreferenceTransferState, document: LocalPreferenceTransfer) {
        content.addView(label(getString(
            if (state.importing) R.string.transfer_import_preview else R.string.transfer_export_preview),
            R.style.HpText_Body).apply { isAccessibilityHeading = true }, params())
        document.phone?.let { phone ->
            content.addView(label(getString(R.string.transfer_phone), R.style.HpText_SectionHeader).apply {
                isAccessibilityHeading = true
            }, params())
            card {
                bool(R.string.transfer_popup, phone.lidPopup)
                bool(R.string.transfer_island, phone.batteryIsland)
                bool(R.string.row_peer_island, phone.peerIsland)
                bool(R.string.transfer_alert, phone.caseAlert)
                bool(R.string.row_multi_device, phone.multiDevice)
                phone.automaticAudioReturn?.let {
                    row(R.string.audio_return_policy_title, getString(
                        if (it) R.string.audio_return_automatic else R.string.audio_return_manual))
                }
            }
        }
        document.head?.let { head ->
            content.addView(label(getString(R.string.transfer_head), R.style.HpText_SectionHeader).apply {
                isAccessibilityHeading = true
            }, params())
            card {
                bool(R.string.transfer_calls, head.calls)
                bool(R.string.transfer_notifications, head.notifications)
                bool(R.string.transfer_reversed, head.reversed)
                head.lockMode?.let { row(R.string.transfer_lock, getString(arrayOf(
                    R.string.transfer_lock_source, R.string.transfer_lock_content, R.string.transfer_lock_reply)[it])) }
                head.apps?.let { apps ->
                    val names = apps.sorted().map { name ->
                        runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(name, 0)).toString() }
                            .getOrDefault(name)
                    }
                    row(R.string.transfer_apps, if (names.isEmpty()) getString(R.string.transfer_apps_none) else names.joinToString("、"))
                }
                addView(label(getString(R.string.transfer_head_off)), params(R.dimen.hp_footer_top_gap))
            }
        }
        if (!state.importing || document.device != null) {
            content.addView(label(getString(R.string.transfer_device), R.style.HpText_SectionHeader).apply {
                isAccessibilityHeading = true
            }, params())
            card {
            addView(label(state.device?.let(::deviceLabel) ?: getString(
                if (state.importing) R.string.transfer_target_skipped else R.string.transfer_device_optional)), params(R.dimen.hp_footer_top_gap))
            if (state.result == null) addView(button(R.string.transfer_choose_device, !state.busy) { chooseDevice() },
                params(R.dimen.hp_connection_action_gap))
            document.device?.let { device ->
                bool(R.string.row_auto_connect, device.automaticConnection)
                val actions = intArrayOf(R.string.inject_stem_play_pause, R.string.inject_stem_next,
                    R.string.inject_stem_prev, R.string.inject_stem_assistant, R.string.transfer_mode_cycle)
                device.single?.let { row(R.string.row_stem_single, getString(actions[it])) }
                device.double?.let { row(R.string.row_stem_double, getString(actions[it])) }
                device.triple?.let { row(R.string.row_stem_triple, getString(actions[it])) }
            }
            }
        }
        state.result?.let { result ->
            content.addView(label(getString(R.string.transfer_result), R.style.HpText_SectionHeader).apply {
                isAccessibilityHeading = true
            }, params())
            card {
                for ((section, outcome) in result.sections) row(when (section) {
                    PreferenceSection.PHONE -> R.string.transfer_phone
                    PreferenceSection.CASE_ALERT -> R.string.transfer_alert
                    PreferenceSection.HEAD -> R.string.transfer_head
                    PreferenceSection.DEVICE -> R.string.transfer_device
                }, getString(when (outcome) {
                    PreferenceWrite.SAVED -> R.string.transfer_section_saved
                    PreferenceWrite.NOT_PERSISTED -> R.string.transfer_section_failed
                    PreferenceWrite.SKIPPED -> R.string.transfer_section_skipped
                }))
                if (result.sections.values.any { it == PreferenceWrite.NOT_PERSISTED })
                    addView(label(getString(R.string.transfer_partial_failure)), params(R.dimen.hp_footer_top_gap))
                if (result.connectionPreferencesDeferred)
                    addView(label(getString(R.string.transfer_deferred)), params(R.dimen.hp_footer_top_gap))
            }
            return
        }
        content.addView(label(getString(if (state.importing) R.string.transfer_import_scope else R.string.transfer_export_scope)),
            params(R.dimen.hp_card_gap))
        content.addView(button(if (state.importing) R.string.transfer_apply else R.string.transfer_save, !state.busy, primary = true) {
            if (state.importing) model.apply() else {
                model.pendingSaveText = LocalPreferenceCodec.encode(document)
                runCatching { createDocument.launch("HyperPods-preferences.json") }.onFailure {
                    model.pendingSaveText = null
                    toast(R.string.transfer_save_failed)
                }
            }
        }, params(R.dimen.hp_connection_action_gap))
        content.addView(button(R.string.transfer_restore, !state.busy) { openSettingsFile() },
            params(R.dimen.hp_connection_action_gap))
    }

    private fun openSettingsFile() {
        runCatching { openDocument.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }
            .onFailure { toast(R.string.transfer_open_failed) }
    }

    private fun chooseDevice() {
        if (model.current.busy) return
        if (!LocalPreferenceStore.hasPairingPermission(this)) {
            pairingPermission.launch(Manifest.permission.BLUETOOTH_CONNECT)
            return
        }
        val paired = runCatching { LocalPreferenceStore(this).pairedDevices() }.getOrElse {
            toast(R.string.transfer_read_failed); return
        }
        val choices = listOf(getString(R.string.transfer_no_device)) + paired.map(::deviceLabel)
        choiceDialog?.dismiss()
        choiceDialog = showFloatingChoiceSheet(this, R.string.transfer_choose_device, choices) { index ->
            model.selectTarget(if (index == 0) null else paired[index - 1])
        }.also { dialog ->
            dialog.setOnDismissListener { if (choiceDialog === dialog) choiceDialog = null }
        }
    }

    private fun deviceLabel(device: PreferenceDevice) = getString(R.string.transfer_device_label,
        device.name.ifBlank { getString(R.string.transfer_unnamed) }, device.address.takeLast(5))
    private fun LinearLayout.bool(title: Int, value: Boolean?) {
        if (value != null) row(title, getString(if (value) R.string.transfer_on else R.string.transfer_off))
    }
    private fun isNarrowOrLargeText(): Boolean =
        resources.configuration.screenWidthDp < 360 || resources.configuration.fontScale > 1.2f
    /** Key-value line inside a preview card, with a divider for non-first rows. */
    private fun LinearLayout.row(title: Int, value: String) {
        val stacked = isNarrowOrLargeText()
        addView(object : LinearLayout(context) {
            private val dividerPaint = IosDivider.newPaint(context)
            override fun dispatchDraw(canvas: android.graphics.Canvas) {
                IosDivider.draw(this, canvas, dividerPaint)
                super.dispatchDraw(canvas)
            }
        }.apply {
            orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = if (stacked) Gravity.START else Gravity.CENTER_VERTICAL
            val padV = dimen(R.dimen.hp_row_v_padding)
            setPadding(0, padV, 0, padV)
            setWillNotDraw(false)
            addView(label(getString(title), R.style.HpText_Body).apply {
                layoutParams = if (stacked) params()
                    else LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.38f)
            })
            addView(label(value, R.style.HpText_Body_Secondary).apply {
                gravity = if (stacked) Gravity.START else Gravity.END
                // Values get the wider share: a long value (app/device names) wraps inside
                // its column instead of being measured at full text width and clipped.
                layoutParams = if (stacked) params(R.dimen.hp_row_subtitle_gap)
                    else LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.62f)
                        .apply { marginStart = dimen(R.dimen.hp_row_trailing_gap) }
            })
        }, params())
    }
    private fun compactCard(topGap: Int? = R.dimen.hp_card_gap, block: LinearLayout.() -> Unit) {
        content.addView(IosCard(this).apply {
            val padH = dimen(R.dimen.hp_row_h_padding)
            val padV = (6 * resources.displayMetrics.density + .5f).toInt()
            setPadding(padH, padV, padH, padV)
            block()
        }, params(topGap))
    }
    private fun card(block: LinearLayout.() -> Unit) {
        content.addView(IosCard(this).apply {
            val pad = dimen(R.dimen.hp_row_h_padding)
            setPadding(pad, pad, pad, pad)
            block()
        }, params(R.dimen.hp_card_gap))
    }
    private fun label(text: CharSequence, style: Int = R.style.HpText_Subheadline) = TextView(this).apply {
        setTextAppearance(style); this.text = text
    }
    private fun button(text: Int, enabled: Boolean = true, primary: Boolean = false, action: () -> Unit) = AppCompatButton(this).apply {
        setText(text); isAllCaps = false; gravity = Gravity.CENTER
        stateListAnimator = null; elevation = 0f; translationZ = 0f
        setTextAppearance(R.style.HpText_Body_Tint)
        isEnabled = enabled; alpha = if (enabled) 1f else .5f
        minWidth = 0; minimumWidth = 0; minimumHeight = dimen(R.dimen.hp_connection_action_height)
        backgroundTintList = null
        val surface = if (primary) R.color.hp_enhancement_primary else R.color.hp_segment_bg
        val shape = GradientDrawable().apply {
            cornerRadius = resources.getDimension(R.dimen.hp_pill_radius)
            setColor(getColor(surface))
        }
        if (primary) setTextColor(getColor(android.R.color.white))
        background = android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(getColor(R.color.hp_press_highlight)), shape, null)
        val pad = dimen(R.dimen.hp_connection_action_gap)
        setPadding(pad, pad, pad, pad)
        setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            action()
        }
    }
    private fun params(gap: Int? = null) = LinearLayout.LayoutParams(-1, -2).apply {
        if (gap != null) topMargin = dimen(gap)
    }
    private fun dimen(id: Int) = resources.getDimensionPixelSize(id)
    private fun toast(id: Int) = Toast.makeText(this, id, Toast.LENGTH_LONG).show()
}
