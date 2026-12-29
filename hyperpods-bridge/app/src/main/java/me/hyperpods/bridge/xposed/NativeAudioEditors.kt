package me.hyperpods.bridge.xposed

import android.content.Context
import android.graphics.Typeface
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import me.hyperpods.bridge.AirPodsResult

import me.hyperpods.bridge.xposed.NativeDialogFactory.HpDialogBuilder
import me.hyperpods.bridge.xposed.NativeDialogFactory.newNativeSwitch
import me.hyperpods.bridge.xposed.NativeDialogFactory.themeColor
import me.hyperpods.bridge.xposed.NativeDialogFactory.twoLineLabel
import me.hyperpods.bridge.xposed.NativeDialogFactory.systemNight
import me.hyperpods.bridge.xposed.NativeDialogFactory.newSeekBar
import me.hyperpods.bridge.xposed.NativeDialogFactory.dp
import me.hyperpods.bridge.xposed.NativeDialogFactory.buildSliderBlock
import me.hyperpods.bridge.xposed.NativeFeatureLog.log

/** EQ, earbud chime and microphone editing; values remain scoped to the opening session. */
internal class NativeAudioEditors(private val host: NativeEditorHost, private val choices: NativeChoiceEditors) {
    private fun eqSnapshot() = me.hyperpods.bridge.backend.SharedEqSnapshot.from(host.settingValues()?.snapshot)
    private val DISABLED_ALPHA = 0.4f
    /**
     * 滑杆弹窗的纯数据描述：标题、初值、成功提示都在这里，协议调用由调用方注入。
     *
     * 2026-10-19 用户口径：「这两个功能不是同一个功能，把它里面的小字去掉」——
     * 这里原先还带着「状态语义行（静音 / 低音量 / 标准音量）」和「两端标签（静音—最大）」，
     * 那是**自适应音频强度**那套（<35 偏环境声 / >65 偏降噪）设计里残留的一层；
     * 提示声音量是另一个功能，苹果原生那行也没有这些小字，所以整层删掉。
     */
    private data class SliderDialogSpec(
        val title: String,
        val initial: Int,
        val successToast: ((Int) -> String)?,
        /** 失败日志前缀，保持与拆分前逐字一致（现场按这个标签查日志）。 */
        val logTag: String
    )
    /**
     * 滑杆弹窗外壳：标题 / 内容 / 「应用」/「取消」。
     * apply 只做一次协议调用并返回错误码（0 = 成功），成功文案由 spec 提供，失败文案统一。
     */
    private fun showSliderDialog(
        ctx: Context,
        screen: Any,
        spec: SliderDialogSpec,
        canApply: () -> Boolean,
        apply: (Int) -> Int
    ) {
        val builder = HpDialogBuilder.of(ctx)
        val block = buildSliderBlock(builder.contentContext(ctx), spec.initial)
        val col = block.first
        val seek = block.second
        val dlg = builder
            .setTitle(spec.title)
            .setView(col)
            .setPositiveButton(UiCopy.apply(ctx)) { _, _ ->
                if (!canApply()) return@setPositiveButton
                val v = seek.progress
                if (v == spec.initial) return@setPositiveButton
                val code = try {
                    apply(v)
                } catch (ex: Throwable) {
                    log("${spec.logTag}: ${ex.message}")
                    -1
                }
                val toastText = if (code == 0) spec.successToast?.invoke(v) else UiCopy.failure(ctx, code)
                if (!toastText.isNullOrEmpty()) {
                    Toast.makeText(ctx, toastText, Toast.LENGTH_SHORT).show()
                }
                host.refresh(screen)
            }
            .setNegativeButton(UiCopy.cancel(ctx), null)
            .create()
        host.showDialog(dlg)
    }


    /**
     * Earbud accessibility tone volume (AACP CHIME_VOLUME 0x1F), independent of case volume.
     * Same slider layout as the adaptive-strength dialog: big value / native seek bar / end labels.
     * 2026-10-10：骨架与自适应强度弹窗合并到 buildSliderBlock + showSliderDialog。
     */
    fun showChimeVolumeDialog(ctx: Context, screen: Any) {
        val c = host.controlOrRetry(ctx) { showChimeVolumeDialog(ctx, screen) } ?: return
        val canApply = host.nativeEditGuard(ctx, c)
        val snapshot = host.settingValues()?.snapshot
        val opening = me.hyperpods.bridge.backend.ScopedToneEdit.from(snapshot) ?: run {
            Toast.makeText(ctx, ModuleStrings.resolve(ctx, "device_info_unread"), Toast.LENGTH_SHORT).show()
            host.refresh(screen)
            return
        }
        showSliderDialog(
            ctx,
            screen,
            SliderDialogSpec(
                title = ModuleStrings.resolve(ctx, "inject_chime_dialog_title"),
                initial = opening.target,
                successToast = null,
                logTag = "setToneVolume"
            ),
            canApply = canApply
        ) { v ->
            if (me.hyperpods.bridge.backend.ScopedToneEdit.from(host.settingValues()?.snapshot) != opening)
                AirPodsResult.ERR_NOT_READY
            else c.setExtendedConfigJson(me.hyperpods.bridge.backend.ScopedToneEditCodec.encode(
                opening.copy(target = v)))
        }
    }

    fun showEqualizerDialog(ctx: Context, screen: Any) {
        val c = host.controlOrRetry(ctx) { showEqualizerDialog(ctx, screen) } ?: return
        val canApply = host.nativeEditGuard(ctx, c)
        val opening = eqSnapshot() ?: run {
            Toast.makeText(ctx, ModuleStrings.resolve(ctx, "device_info_unread"), Toast.LENGTH_SHORT).show()
            host.refresh(screen)
            return
        }
        val enabled0 = opening.value.enabled
        val bands = intArrayOf(opening.value.low, opening.value.mid, opening.value.high)
        var low = bands[0]
        var mid = bands[1]
        var high = bands[2]

        val builder = HpDialogBuilder.of(ctx)
        val dialogCtx = builder.contentContext(ctx)
        val pad = dp(dialogCtx, 20)
        val isNight = systemNight(dialogCtx)
        val primaryColor = themeColor(dialogCtx, android.R.attr.textColorPrimary, if (isNight) 0xFFFFFFFF.toInt() else 0xFF111111.toInt())
        val secondaryColor = themeColor(dialogCtx, android.R.attr.textColorSecondary, if (isNight) 0x99FFFFFF.toInt() else 0x99000000.toInt())

        // 澎湃原生：默认控件 + 默认配色，不自绘
        val root = LinearLayout(dialogCtx).apply {
            orientation = LinearLayout.VERTICAL
            // 2026-10-10：上下内边距取同值（原先上 10 下 4），与两个滑杆弹窗同口径
            setPadding(pad, dp(dialogCtx, 4), pad, dp(dialogCtx, 8))
        }
        val swRow = LinearLayout(dialogCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(dialogCtx, 48)
            setPadding(dp(dialogCtx, 4), dp(dialogCtx, 2), dp(dialogCtx, 4), dp(dialogCtx, 10))
        }
        val swLabel = TextView(dialogCtx).apply {
            text = ModuleStrings.resolve(ctx, "inject_eq_custom_label")
            textSize = 16f
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            setTextColor(primaryColor)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val sw = newNativeSwitch(dialogCtx, enabled0).apply {
            contentDescription = swLabel.text
        }
        swRow.setOnClickListener { sw.performClick() }
        swRow.addView(swLabel)
        swRow.addView(sw)
        root.addView(swRow)

        fun bandRow(name: String, initial: Int, onChange: (Int) -> Unit): LinearLayout {
            val col = LinearLayout(dialogCtx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(dialogCtx, 4), dp(dialogCtx, 6), dp(dialogCtx, 4), dp(dialogCtx, 4))
                alpha = if (enabled0) 1.0f else DISABLED_ALPHA
            }
            // 原生一行标题条：名称在左、数值在右
            val head = LinearLayout(dialogCtx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(dialogCtx, 2), 0, dp(dialogCtx, 2), dp(dialogCtx, 4))
            }
            val nameTv = TextView(dialogCtx).apply {
                text = name
                textSize = 14f
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                setTextColor(primaryColor)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val valueTv = TextView(dialogCtx).apply {
                text = UiCopy.bandValue(initial)
                textSize = 14f
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                setTextColor(secondaryColor)
            }
            head.addView(nameTv)
            head.addView(valueTv)
            val seek = newSeekBar(dialogCtx).apply {
                max = 100
                progress = initial
                isEnabled = enabled0
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(dialogCtx, 2) }
            }
            fun syncBandA11y(progress: Int) {
                val valueText = UiCopy.bandValue(progress)
                runCatching {
                    seek.contentDescription = "$name $valueText"
                    if (android.os.Build.VERSION.SDK_INT >= 30) {
                        seek.stateDescription = valueText
                    }
                }
            }
            syncBandA11y(initial)
            seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    valueTv.text = UiCopy.bandValue(progress)
                    syncBandA11y(progress)
                    onChange(progress)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
            col.addView(head)
            col.addView(seek)
            col.tag = seek
            return col
        }
        val lowRow = bandRow(ModuleStrings.resolve(ctx, "eq_band_low"), low) { low = it }
        val midRow = bandRow(ModuleStrings.resolve(ctx, "eq_band_mid"), mid) { mid = it }
        val highRow = bandRow(ModuleStrings.resolve(ctx, "eq_band_high"), high) { high = it }
        root.addView(lowRow)
        root.addView(midRow)
        root.addView(highRow)

        fun updateBandRowState(row: LinearLayout, checked: Boolean) {
            (row.tag as? SeekBar)?.isEnabled = checked
            try {
                row.animate().alpha(if (checked) 1.0f else DISABLED_ALPHA).setDuration(160).start()
            } catch (_: Throwable) {
                row.alpha = if (checked) 1.0f else DISABLED_ALPHA
            }
        }
        sw.setOnCheckedChangeListener { _, checked ->
            updateBandRowState(lowRow, checked)
            updateBandRowState(midRow, checked)
            updateBandRowState(highRow, checked)
        }

        fun apply(target: me.hyperpods.bridge.backend.SharedEqValue) {
            if (!canApply()) return
            val latest = eqSnapshot()
            if (latest != opening) {
                Toast.makeText(ctx, ModuleStrings.resolve(ctx, "setting_values_changed"), Toast.LENGTH_SHORT).show()
                host.refresh(screen)
                return
            }
            if (target == opening.value) {
                host.refresh(screen)
                return
            }
            val code = try {
                c.setExtendedConfigJson(me.hyperpods.bridge.backend.SharedEqEditCodec.encode(opening.edit(target)))
            } catch (ex: Throwable) {
                log("applySharedEqEdit: ${ex.message}")
                AirPodsResult.ERR_PROTOCOL
            }
            if (code != AirPodsResult.OK) {
                Toast.makeText(ctx, UiCopy.failure(ctx, code), Toast.LENGTH_SHORT).show()
            }
            host.refresh(screen)
        }

        val scroll = ScrollView(dialogCtx).apply {
            isFillViewport = false
            addView(root)
        }
        val dlg = builder
            .setTitle(ModuleStrings.resolve(ctx, "row_equalizer"))
            .setView(scroll)
            .setPositiveButton(UiCopy.apply(ctx)) { _, _ ->
                apply(me.hyperpods.bridge.backend.SharedEqValue(sw.isChecked, low, mid, high))
            }
            .setNeutralButton(ModuleStrings.resolve(ctx, "inject_eq_reset")) { _, _ ->
                apply(me.hyperpods.bridge.backend.SharedEqValue.RECOMMENDED)
            }
            .setNegativeButton(ModuleStrings.resolve(ctx, "inject_cancel"), null)
            .create()
        host.showDialog(dlg)
    }
    fun showMicModeDialog(ctx: Context, screen: Any) {
        // 2026-10-11：首项照官方值写「自动」（此前「自动切换」），副标题保留我们自己的解释
        val shortNames = arrayOf(
            ModuleStrings.resolve(ctx, "mic_auto"),
            ModuleStrings.resolve(ctx, "mic_always_right"),
            ModuleStrings.resolve(ctx, "mic_always_left")
        )
        if (choices.showNativeChoice(ctx, "mic", ModuleStrings.resolve(ctx, "dlg_mic_title"), shortNames.toList(),
                read = { it.micMode }, write = { api, index -> api.setMicMode(index) })) return
        val c = host.controlOrRetry(ctx) { showMicModeDialog(ctx, screen) } ?: return
        val canApply = host.nativeEditGuard(ctx, c)
        val labels = arrayOf(
            twoLineLabel(ctx, shortNames[0], ModuleStrings.resolve(ctx, "inject_mic_auto_sub")),
            twoLineLabel(ctx, shortNames[1], ModuleStrings.resolve(ctx, "inject_mic_right_sub")),
            twoLineLabel(ctx, shortNames[2], ModuleStrings.resolve(ctx, "inject_mic_left_sub"))
        )
        // 同 showNativeChoice：读失败时不假装「自动」是当前值，一项都不勾。
        val current = try {
            host.settingValues()?.confirmedInt("mic_mode")?.takeIf { it in 0..2 }
        } catch (_: Throwable) {
            null
        } ?: -1
        val title = ModuleStrings.resolve(ctx, "dlg_mic_title")
        val hpDlg = HpDialogBuilder.of(ctx)
            .setTitle(title)
            .setSingleChoiceItems(labels, current) { dlg, which ->
                // which 由宿主列表回调给出；越界就当没点，别让 IOOBE 穿出回调。
                val name = shortNames.getOrNull(which) ?: return@setSingleChoiceItems
                if (!canApply()) { dlg.dismiss(); return@setSingleChoiceItems }
                // 诊断：验证 MIUIX 弹窗里的列表项点击是否普遍可用（对照组，非自绘适配器）
                log("mic 项点击 which=$which")
                val code = try {
                    c.setMicMode(which)
                } catch (t: Throwable) {
                    log("setMicMode: ${t.message}")
                    -1
                }
                if (code != 0) {
                    Toast.makeText(ctx, UiCopy.failure(ctx, code), Toast.LENGTH_SHORT).show()
                }
                host.refresh(screen)
                dlg.dismiss()
            }
            .setNegativeButton(ModuleStrings.resolve(ctx, "inject_cancel"), null)
            .create()
        host.showDialog(hpDlg)
        hpDlg.expandSingleChoiceLines()
    }
}

internal fun micModeLabel(mode: Int): String = when (mode) {
    0 -> "自动"
    1 -> "始终右耳"
    2 -> "始终左耳"
    else -> "未读取"
}

internal fun micModeLabel(ctx: Context, mode: Int): String = when (mode) {
    0 -> ModuleStrings.resolve(ctx, "mic_auto")
    1 -> ModuleStrings.resolve(ctx, "mic_always_right")
    2 -> ModuleStrings.resolve(ctx, "mic_always_left")
    else -> ModuleStrings.resolve(ctx, "device_info_unread")
}
