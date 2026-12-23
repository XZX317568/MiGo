package me.hyperpods.bridge.xposed

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.backend.HoldActionValue
import me.hyperpods.bridge.backend.ScopedGestureEdit
import me.hyperpods.bridge.backend.SharedSettingUi
import me.hyperpods.bridge.backend.SharedListeningMaskEditCodec
import me.hyperpods.bridge.backend.SharedListeningMaskSnapshot
import me.hyperpods.bridge.protocol.AirPodsModels
import me.hyperpods.bridge.protocol.LongPressMaskPolicy

import me.hyperpods.bridge.xposed.NativeDialogFactory.HpDialogBuilder
import me.hyperpods.bridge.xposed.NativeDialogFactory.twoLineLabel
import me.hyperpods.bridge.xposed.NativeDialogFactory.nativeTwoLineAdapter
import me.hyperpods.bridge.xposed.NativeDialogFactory.dp
import me.hyperpods.bridge.xposed.NativeDialogFactory.themeColor
import me.hyperpods.bridge.xposed.NativeFeatureLog.log

/** Press and hold editors, retaining the existing mask and command contracts. */
internal class NativeGestureEditors(private val host: NativeEditorHost) {
    private fun readStemPress(c: IAirPodsControl, pressType: Int): Int {
        return try {
            c.getStemPressAction(pressType).takeIf { it in 0..STEM_CYCLE } ?: -1
        } catch (_: Throwable) {
            -1
        }
    }

    private fun readLongPressMask(c: IAirPodsControl): Int? {
        val values = host.settingValues() ?: return null
        val mask = values.confirmedInt("long_press_modes") ?: return null
        val allowOff = values.confirmedBoolean("allow_off") ?: return null
        return LongPressMaskPolicy.gate(mask, allowOff, supportedHoldMask(c))
    }

    private fun supportedHoldMask(c: IAirPodsControl): Int = runCatching {
        if (!c.isConnected) return@runCatching 0
        val model = AirPodsModels.of(c.modelNumber)
        model.listeningModeMask()
    }.getOrDefault(0)

    // ─── Apple-style UI (matches 照片/ reference screenshots) ───────────────

    /** 控制与手势：按压（单击/双击/三击）+ 按住（左/右） */
    fun showControlsGesturesHub(ctx: Context, screen: Any) {
        val c = host.controlOrRetry(ctx) { showControlsGesturesHub(ctx, screen) } ?: return
        // 澎湃原生：两行项列表（标题 + 当前值），用 MIUIX 自己的两行行布局
        val rows = ArrayList<Pair<String, String>>()
        val openers = ArrayList<() -> Unit>()
        listOf(
            PRESS_SINGLE to ModuleStrings.resolve(ctx, "inject_press_single"),
            PRESS_DOUBLE to ModuleStrings.resolve(ctx, "inject_press_double"),
            PRESS_TRIPLE to ModuleStrings.resolve(ctx, "inject_press_triple")
        )
            .forEach { (type, name) ->
                rows.add(
                    ModuleStrings.resolve(ctx, "inject_press_hub_entry", name) to
                        ModuleStrings.resolve(ctx, "inject_press_hub_current", stemActionLabel(ctx, readStemPress(c, type)))
                )
                openers += { showStemPressPicker(ctx, screen, type) }
            }
        // 两条点击路径（条目视图 / ListView）都接上，并去重：实测只有其一会触发，
        // 但哪个触发取决于 MIUIX 是否让条目视图吃掉触摸，所以都留着更稳。
        var lastWhich = -1
        var lastAt = 0L
        val handle: (Int) -> Unit = { which ->
            val now = android.os.SystemClock.uptimeMillis()
            if (which != lastWhich || now - lastAt > 300) {
                lastWhich = which
                lastAt = now
                log("hub 行点击 which=$which total=${rows.size}")
                openers.getOrNull(which)?.invoke() ?: log("hub 行点击越界 which=$which")
            }
        }
        val adapter = nativeTwoLineAdapter(ctx, rows, handle)
        val hub = HpDialogBuilder.of(ctx)
            .setTitle(ModuleStrings.resolve(ctx, "dlg_press_actions_title"))
            .setAdapter(adapter) { _, which -> handle(which) }
            .setNegativeButton(ModuleStrings.resolve(ctx, "inject_cancel"), null)
            .create()
        host.showDialog(hub)
    }

    /**
     * 单击 / 双击 / 三击 动作选择 —— 澎湃原生单选列表，点了就生效（无自绘、无"应用"）。
     */
    fun showStemPressPicker(ctx: Context, screen: Any, pressType: Int) {
        // 原来这里是 `host.control ?: return` 静默退出 —— 用户点下去完全没反应，是明确的体验缺陷。
        // 改成与「麦克风」等弹窗一致：提示 + 重试。
        val c = host.controlOrRetry(ctx, "showStemPressPicker") { showStemPressPicker(ctx, screen, pressType) } ?: return
        val canApply = host.nativeEditGuard(ctx, c)
        val options = listOf(
            STEM_PLAY_PAUSE to (ModuleStrings.resolve(ctx, "inject_stem_play_pause") to
                ModuleStrings.resolve(ctx, "inject_stem_play_pause_sub")),
            STEM_NEXT to (ModuleStrings.resolve(ctx, "inject_stem_next") to
                ModuleStrings.resolve(ctx, "inject_stem_next_sub")),
            STEM_PREV to (ModuleStrings.resolve(ctx, "inject_stem_prev") to
                ModuleStrings.resolve(ctx, "inject_stem_prev_sub")),
            STEM_ASSISTANT to (ModuleStrings.resolve(ctx, "inject_stem_assistant") to
                ModuleStrings.resolve(ctx, "inject_stem_assistant_sub")),
            STEM_CYCLE to (ModuleStrings.resolve(ctx, "mode_listening") to
                ModuleStrings.resolve(ctx, "inject_stem_cycle_sub"))
        )
        val current = readStemPress(c, pressType)
        // 原生两行列表项：标题 + 次要色说明（Span 压小压灰，而非同一样式两行）
        val labels = options.map {
            twoLineLabel(ctx, it.second.first, it.second.second)
        }.toTypedArray()
        val checked = options.indexOfFirst { it.first == current }
        val dlg = HpDialogBuilder.of(ctx)
            .setTitle(pressTypeLabel(ctx, pressType))
            .setSingleChoiceItems(labels, checked) { d, which ->
                d.dismiss()
                // which 由宿主列表回调给出，正常等于 items 下标；越界就当没点，
                // 绝不让 IOOBE 从按钮回调里穿出去。
                val picked = options.getOrNull(which)?.first ?: return@setSingleChoiceItems
                if (!canApply()) return@setSingleChoiceItems
                applyStemPress(ctx, screen, c, pressType, picked)
            }
            .setNegativeButton(ModuleStrings.resolve(ctx, "inject_cancel"), null)
            .create()
        host.showDialog(dlg)
        dlg.expandSingleChoiceLines()
    }

    /** 写入单击/双击/三击动作（含未连接时的提示与状态刷新）。 */
    private fun applyStemPress(
        ctx: Context,
        screen: Any,
        c: IAirPodsControl,
        pressType: Int,
        action: Int
    ) {
        if (!runCatching { c.isConnected }.getOrDefault(false)) {
            host.announceControlUnavailable(ctx, c)
            return
        }
        val code = try {
            c.setStemPressAction(pressType, action)
        } catch (th: Throwable) {
            log("setStemPress fail: ${th.message}")
            -1
        }
        val aacpUp = try {
            c.isConnected
        } catch (_: Throwable) {
            false
        }
        log("stem pressType=$pressType action=$action code=$code aacpUp=$aacpUp")
        when {
            code == 0 && aacpUp ->
                Toast.makeText(ctx, ModuleStrings.resolve(ctx, "inject_set_done"), Toast.LENGTH_SHORT).show()
            code == 0 && !aacpUp ->
                Toast.makeText(ctx, ModuleStrings.resolve(ctx, "inject_set_saved_pending"), Toast.LENGTH_LONG).show()
            else ->
                Toast.makeText(
                    ctx,
                    ModuleStrings.resolve(ctx, "inject_set_save_failed", code),
                    Toast.LENGTH_LONG
                ).show()
        }
        host.refresh(screen)
    }

    /** Edit one ear, retaining the other ear's captured value and source in the scoped request. */
    fun showPressHoldSide(ctx: Context, screen: Any, left: Boolean) {
        val c = host.controlOrRetry(ctx, "showPressHoldSide") { showPressHoldSide(ctx, screen, left) } ?: return
        val values = host.settingValues() ?: return
        val opening = values.snapshot
        val canApply = host.nativeEditGuard(ctx, c)
        if (listOf("press_hold_left", "press_hold_right").any {
                values.setting(it).phase == SharedSettingUi.Phase.REQUESTED
            }) {
            Toast.makeText(ctx, ModuleStrings.resolve(ctx, "setting_value_sent"), Toast.LENGTH_SHORT).show()
            return
        }
        val companion = HoldActionValue.from(opening, !left) ?: run {
            showInitialHoldActions(ctx, screen, c, values, canApply)
            return
        }
        val current = HoldActionValue.from(opening, left)?.action ?: -1
        val labels = arrayOf(
            holdActionLabel(ctx, HOLD_LISTENING),
            holdActionLabel(ctx, HOLD_ASSISTANT)
        )
        val dialog = HpDialogBuilder.of(ctx)
            .setTitle(ModuleStrings.resolve(ctx, if (left) "row_press_hold_left" else "row_press_hold_right"))
            .setSingleChoiceItems(labels, current) { d, which ->
                if (which !in labels.indices) return@setSingleChoiceItems
                d.dismiss()
                if (!canApply()) return@setSingleChoiceItems
                sendExplicitGesture(ctx, screen, c, ScopedGestureEdit.Side(
                    opening.deviceAddress, opening.sessionId, left, which, companion))
            }
            .setNegativeButton(ModuleStrings.resolve(ctx, "inject_cancel"), null)
            .create()
        host.showDialog(dialog)
        dialog.expandSingleChoiceLines()
        dialog.showListFromStart()
        dialog.fitPlatformShortChoiceList()
    }

    /** With no usable companion record, collect two independent choices once in the same dialog. */
    private fun showInitialHoldActions(ctx: Context, screen: Any, c: IAirPodsControl,
        values: NativeUiValues, canApply: () -> Boolean) {
        val opening = values.snapshot
        val builder = HpDialogBuilder.of(ctx)
        val dialogCtx = builder.contentContext(ctx)
        val isNight = NativeDialogFactory.systemNight(dialogCtx)
        val primaryColor = themeColor(dialogCtx, android.R.attr.textColorPrimary, if (isNight) 0xFFFFFFFF.toInt() else 0xFF111111.toInt())
        val secondaryColor = themeColor(dialogCtx, android.R.attr.textColorSecondary, if (isNight) 0x99FFFFFF.toInt() else 0x99000000.toInt())
        val content = LinearLayout(dialogCtx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(dialogCtx, 24), 0, dp(dialogCtx, 24), dp(dialogCtx, 8))
        }
        content.addView(TextView(dialogCtx).apply {
            text = ModuleStrings.resolve(ctx, "hold_initial_choices")
            textSize = 14f
            setTextColor(secondaryColor)
            setPadding(0, dp(dialogCtx, 8), 0, dp(dialogCtx, 4))
        })
        val groups = listOf(true, false).map { left ->
            content.addView(TextView(dialogCtx).apply {
                text = ModuleStrings.resolve(ctx, if (left) "app_battery_left" else "app_battery_right")
                textSize = 15f
                setTextColor(secondaryColor)
                setPadding(0, dp(dialogCtx, 16), 0, dp(dialogCtx, 4))
                isAccessibilityHeading = true
            })
            RadioGroup(dialogCtx).apply {
                tag = if (left) "hold_left_choices" else "hold_right_choices"
                orientation = RadioGroup.VERTICAL
                for (action in HOLD_LISTENING..HOLD_ASSISTANT) {
                    addView(RadioButton(dialogCtx).apply {
                        id = View.generateViewId()
                        tag = action
                        text = holdActionLabel(ctx, action)
                        textSize = 17f
                        setTextColor(primaryColor)
                        minHeight = dp(dialogCtx, 48)
                    }, RadioGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                }
                HoldActionValue.from(opening, left)?.action?.let { check(getChildAt(it).id) }
                content.addView(this, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
        }
        fun selected(group: RadioGroup): Int? =
            group.findViewById<RadioButton>(group.checkedRadioButtonId)?.tag as? Int
        val dialog = builder
            .setTitle(ModuleStrings.resolve(ctx, "setting_hold_pair"))
            .setView(ScrollView(dialogCtx).apply { addView(content) })
            .setPositiveButton(ModuleStrings.resolve(ctx, "inject_apply")) { _, _ ->
                val l = selected(groups[0]) ?: return@setPositiveButton
                val r = selected(groups[1]) ?: return@setPositiveButton
                if (canApply()) sendExplicitGesture(ctx, screen, c,
                    ScopedGestureEdit.Actions(opening.deviceAddress, opening.sessionId, l, r))
            }
            .setNegativeButton(ModuleStrings.resolve(ctx, "inject_cancel"), null)
            .create()
        host.showDialog(dialog)
        fun updateApply() = dialog.setPositiveEnabled(groups.all { selected(it) != null })
        groups.forEach { it.setOnCheckedChangeListener { _, _ -> updateApply() } }
        updateApply()
    }

    /** Both buds use the same listening-mode set. */
    fun showHoldModesPicker(ctx: Context, screen: Any) {
        val c = host.controlOrRetry(ctx, "showHoldModesPicker") { showHoldModesPicker(ctx, screen) } ?: return
        val canApply = host.nativeEditGuard(ctx, c)
        val mask = readLongPressMask(c) ?: run {
            showExplicitHoldModes(ctx, screen, c, canApply)
            return
        }
        val opening = SharedListeningMaskSnapshot.from(host.settingValues()?.snapshot)
            ?: return
        // 实测：MIUIX 的多选行布局 miuix_appcompat_select_dialog_multichoice 是 singleLine=true
        // （res/ME.xml），塞 "标题\n说明" 会被压成一行 —— 所以多选这里只用单行模式名。
        val supported = supportedHoldMask(c)
        val options = listOf(
            ModuleStrings.resolve(ctx, "inject_mode_transparency_full") to BIT_TRANS,
            ModuleStrings.resolve(ctx, "mode_adaptive") to BIT_ADAPTIVE,
            ModuleStrings.resolve(ctx, "mode_anc") to BIT_ANC
        )
            .filter { supported and it.second != 0 }
        if (options.isEmpty()) {
            Toast.makeText(ctx, ModuleStrings.resolve(ctx, "inject_hold_modes_unavailable"), Toast.LENGTH_SHORT).show()
            return
        }
        val labels = options.map { it.first }.toTypedArray()
        val bits = options.map { it.second }.toIntArray()
        val checked = BooleanArray(labels.size) { mask and bits[it] != 0 }
        val builder = HpDialogBuilder.of(ctx)
        val dialogCtx = builder.contentContext(ctx)
        val isNight = NativeDialogFactory.systemNight(dialogCtx)
        val secondaryColor = themeColor(dialogCtx, android.R.attr.textColorSecondary, if (isNight) 0x99FFFFFF.toInt() else 0x99000000.toInt())
        val dlg = builder
            .setTitle(ModuleStrings.resolve(ctx, "hold_cycle_modes"))
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                if (which !in checked.indices) return@setMultiChoiceItems
                checked[which] = isChecked
            }
            .setPositiveButton(ModuleStrings.resolve(ctx, "inject_apply"), null)
            .setNegativeButton(ModuleStrings.resolve(ctx, "inject_cancel"), null)
            .create()
        dlg.addListFooter(TextView(dialogCtx).apply {
            text = ModuleStrings.resolve(ctx, "hold_modes_minimum")
            textSize = 14f
            setTextColor(secondaryColor)
            setPadding(dp(dialogCtx, 24), dp(dialogCtx, 8), dp(dialogCtx, 24), dp(dialogCtx, 8))
        })
        host.showDialog(dlg)
        dlg.expandSingleChoiceLines()
        dlg.showListFromStart()
        val wired = dlg.setPositiveAction {
            if (!canApply()) { dlg.dismiss(); return@setPositiveAction }
            if (readLongPressMask(c) != mask ||
                SharedListeningMaskSnapshot.from(host.settingValues()?.snapshot) != opening) {
                Toast.makeText(ctx, ModuleStrings.resolve(ctx, "setting_values_changed"), Toast.LENGTH_SHORT).show()
                host.refresh(screen)
                dlg.dismiss()
                return@setPositiveAction
            }
            var modeMask = 0
            bits.forEachIndexed { i, b -> if (checked[i]) modeMask = modeMask or b }
            if (applyListeningModes(ctx, screen, c, modeMask, opening)) {
                dlg.dismiss()
            }
        }
        if (!wired) {
            dlg.dismiss()
            Toast.makeText(ctx, UiCopy.failure(ctx, -1), Toast.LENGTH_SHORT).show()
        }
    }

    private fun showExplicitHoldModes(ctx: Context, screen: Any, c: IAirPodsControl,
        canApply: () -> Boolean) {
        val opening = host.settingValues()?.snapshot ?: return
        val supported = supportedHoldMask(c)
        val allowOff = me.hyperpods.bridge.protocol.SharedSettingPermission.enabled(opening.textValues, "allow_off")
        val options = listOf(
            ModuleStrings.resolve(ctx, "setting_option_off") to BIT_OFF,
            ModuleStrings.resolve(ctx, "inject_mode_transparency_full") to BIT_TRANS,
            ModuleStrings.resolve(ctx, "mode_adaptive") to BIT_ADAPTIVE,
            ModuleStrings.resolve(ctx, "mode_anc") to BIT_ANC
        ).filter { supported and it.second != 0 && (it.second != BIT_OFF || allowOff) }
        if (options.size < 2) {
            Toast.makeText(ctx, ModuleStrings.resolve(ctx, "inject_hold_modes_unavailable"), Toast.LENGTH_SHORT).show()
            return
        }
        // A new full selection starts empty, even when a last-read mask is available.
        val checked = BooleanArray(options.size)
        val builder = HpDialogBuilder.of(ctx)
        val dialogCtx = builder.contentContext(ctx)
        val isNight = NativeDialogFactory.systemNight(dialogCtx)
        val secondaryColor = themeColor(dialogCtx, android.R.attr.textColorSecondary, if (isNight) 0x99FFFFFF.toInt() else 0x99000000.toInt())
        val dialog = builder
            .setTitle(ModuleStrings.resolve(ctx, "setting_hold_modes_select"))
            .setMultiChoiceItems(options.map { it.first }.toTypedArray(), checked) { _, which, value ->
                if (which in checked.indices) checked[which] = value
            }
            .setPositiveButton(ModuleStrings.resolve(ctx, "inject_apply"), null)
            .setNegativeButton(ModuleStrings.resolve(ctx, "inject_cancel"), null)
            .create()
        dialog.addListFooter(TextView(dialogCtx).apply {
            text = ModuleStrings.resolve(ctx, "hold_modes_minimum")
            textSize = 14f
            setTextColor(secondaryColor)
            setPadding(dp(dialogCtx, 24), dp(dialogCtx, 8), dp(dialogCtx, 24), dp(dialogCtx, 8))
        })
        host.showDialog(dialog)
        dialog.expandSingleChoiceLines()
        dialog.showListFromStart()
        val wired = dialog.setPositiveAction {
            if (!canApply()) { dialog.dismiss(); return@setPositiveAction }
            val mask = options.indices.filter { checked[it] }.fold(0) { value, i -> value or options[i].second }
            if (!LongPressMaskPolicy.isUsable(mask)) {
                Toast.makeText(ctx, ModuleStrings.resolve(ctx, "inject_hold_need_two"), Toast.LENGTH_SHORT).show()
                return@setPositiveAction
            }
            sendExplicitGesture(ctx, screen, c, ScopedGestureEdit.Modes(
                opening.deviceAddress, opening.sessionId, mask))
            dialog.dismiss()
        }
        if (!wired) {
            dialog.dismiss()
            Toast.makeText(ctx, UiCopy.failure(ctx, -1), Toast.LENGTH_SHORT).show()
        }
    }

    private fun sendExplicitGesture(ctx: Context, screen: Any, c: IAirPodsControl,
        edit: ScopedGestureEdit) {
        val code = runCatching {
            c.setExtendedConfigJson(me.hyperpods.bridge.backend.ScopedGestureEditCodec.encode(edit))
        }.getOrDefault(me.hyperpods.bridge.AirPodsResult.ERR_PROTOCOL)
        finishGesture(ctx, screen, code)
    }

    private fun applyListeningModes(ctx: Context, screen: Any, c: IAirPodsControl,
        modeMask: Int, opening: SharedListeningMaskSnapshot): Boolean {
        val previous = readLongPressMask(c)
        val allowOff = host.settingValues()?.confirmedBoolean("allow_off")
        if (previous == null || allowOff == null) {
            Toast.makeText(ctx, ModuleStrings.resolve(ctx, "device_info_unread"), Toast.LENGTH_SHORT).show()
            return true
        }
        val effective = LongPressMaskPolicy.gate(modeMask or (previous and BIT_OFF), allowOff, supportedHoldMask(c))
        if (!LongPressMaskPolicy.isUsable(effective)) {
            Toast.makeText(ctx, ModuleStrings.resolve(ctx, "inject_hold_need_two"), Toast.LENGTH_SHORT).show()
            return false
        }
        val code = runCatching { c.setExtendedConfigJson(SharedListeningMaskEditCodec.encode(opening.edit(effective))) }
            .getOrDefault(AirPodsResult.ERR_PROTOCOL)
        finishGesture(ctx, screen, code)
        return true
    }

    private fun finishGesture(ctx: Context, screen: Any, code: Int) {
        val message = if (code == AirPodsResult.OK) ModuleStrings.resolve(ctx, "inject_cmd_sent")
            else UiCopy.scopedFailure(ctx, code, "inject_cmd_failed_retry")
        Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
        host.refresh(screen)
    }
}

internal fun holdActionLabel(action: Int): String =
    when (action) { HOLD_ASSISTANT -> "手机助理"; HOLD_LISTENING -> "聆听模式"; else -> "未读取" }

internal fun holdActionLabel(ctx: Context, action: Int): String =
    ModuleStrings.resolve(ctx, when (action) { HOLD_ASSISTANT -> "inject_hold_action_assistant"; HOLD_LISTENING -> "inject_hold_action_listening"; else -> "device_info_unread" })

internal fun stemActionLabel(action: Int): String = when (action) {
    STEM_PLAY_PAUSE -> "播放/暂停"
    STEM_NEXT -> "下一曲"
    STEM_PREV -> "上一曲"
    STEM_ASSISTANT -> "手机助理"
    STEM_CYCLE -> "聆听模式"
    else -> "未读取"
}

internal fun stemActionLabel(ctx: Context, action: Int): String = when (action) {
    STEM_PLAY_PAUSE -> ModuleStrings.resolve(ctx, "inject_stem_play_pause")
    STEM_NEXT -> ModuleStrings.resolve(ctx, "inject_stem_next")
    STEM_PREV -> ModuleStrings.resolve(ctx, "inject_stem_prev")
    STEM_ASSISTANT -> ModuleStrings.resolve(ctx, "inject_stem_assistant")
    STEM_CYCLE -> ModuleStrings.resolve(ctx, "mode_listening")
    else -> ModuleStrings.resolve(ctx, "device_info_unread")
}

internal fun pressTypeLabel(pressType: Int): String = when (pressType) {
    PRESS_SINGLE -> "单击"
    PRESS_DOUBLE -> "双击"
    PRESS_TRIPLE -> "三击"
    else -> "按压"
}

internal fun pressTypeLabel(ctx: Context, pressType: Int): String = when (pressType) {
    PRESS_SINGLE -> ModuleStrings.resolve(ctx, "inject_press_single")
    PRESS_DOUBLE -> ModuleStrings.resolve(ctx, "inject_press_double")
    PRESS_TRIPLE -> ModuleStrings.resolve(ctx, "inject_press_triple")
    else -> ModuleStrings.resolve(ctx, "inject_press_generic")
}

/** AACP 0x1A — Apple 左页展示通透/自适应/降噪（无关闭，与参考图一致） */
private const val BIT_OFF = 0x01
private const val BIT_ANC = 0x02
private const val BIT_TRANS = 0x04
private const val BIT_ADAPTIVE = 0x08
private const val HOLD_LISTENING = 0
/** Phone voice assistant (小爱同学 on HyperOS), not Apple Siri */
private const val HOLD_ASSISTANT = 1
/** Stem pressType: 0 single, 1 double, 2 triple */
private const val PRESS_SINGLE = 0
private const val PRESS_DOUBLE = 1
private const val PRESS_TRIPLE = 2
/** Stem action codes (match ProtocolSession / AIDL) */
private const val STEM_PLAY_PAUSE = 0
private const val STEM_NEXT = 1
private const val STEM_PREV = 2
private const val STEM_ASSISTANT = 3
private const val STEM_CYCLE = 4
