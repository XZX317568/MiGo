package me.hyperpods.bridge.xposed

import android.content.Context
import android.provider.Settings
import android.widget.SeekBar
import de.robv.android.xposed.XposedHelpers
import me.hyperpods.bridge.protocol.AirPodsModels
import me.hyperpods.bridge.protocol.Capability

import me.hyperpods.bridge.xposed.NativePreferenceAccess.findContext
import me.hyperpods.bridge.xposed.NativePreferenceAccess.childCount
import me.hyperpods.bridge.xposed.NativeFeatureLog.log

/** Renders only immutable, process-local values. No Binder dependency. */
internal class NativeFeatureStateRenderer(
    private val readControl: () -> NativeUiValues?,
    private val findRow: (Any, String) -> Any?,
    private val refreshNavigation: () -> Unit,
    private val supportedModelCaps: (NativeUiValues?) -> Set<String> = { values ->
        AirPodsModels.of(values?.modelNumber.orEmpty()).capabilities.map { it.name }.toSet()
    }
) {
    private data class BeforeUnavailable(val enabled: Boolean, val summary: CharSequence?)
    private val unavailableRows = java.util.WeakHashMap<Any, BeforeUnavailable>()
    private val aboutKeys = setOf(KEY_ABOUT_NAME, KEY_ABOUT_MODEL, KEY_ABOUT_SERIAL, KEY_ABOUT_FIRMWARE)
    private val switchKeys = BOOL_TOGGLE_UI.map { "hyperpods_toggle_${it.id}" }.toSet() + setOf(
        KEY_CONVERSATION, KEY_ADAPTIVE_VOLUME, KEY_EAR_DETECTION, KEY_IN_CASE_TONE,
        KEY_HEARING_AID_UI, KEY_MULTI_DEVICE, KEY_AUTO_CONNECT, KEY_CASE_ALERT, KEY_LID_POPUP, KEY_LID_ISLAND)

    private fun renderUnavailable(screen: Any, values: NativeUiValues?, ctx: Context?) {
        (ROW_LAYOUT.keys - aboutKeys).forEach { key -> findIncludingCollapsed(screen, key)?.let { row ->
            runCatching {
                if (row !in unavailableRows) unavailableRows[row] = BeforeUnavailable(
                    XposedHelpers.callMethod(row, "isEnabled") as? Boolean ?: true,
                    XposedHelpers.callMethod(row, "getSummary") as? CharSequence)
                NativePreferenceAccess.setIfChanged(row, "Enabled", false)
                if (key in switchKeys) NativePreferenceAccess.setCheckedKnown(row, null)
                val rowCtx = ctx ?: findContext(row)
                NativePreferenceAccess.setIfChanged(row, "Summary", rowCtx?.let(UiCopy::controlDisconnected)
                    ?: "耳机控制通道未连接，请重新连接控制服务")
            }
        } }
        aboutKeys.forEach { key -> findIncludingCollapsed(screen, key)?.let { row ->
            val identity = when (key) {
                KEY_ABOUT_MODEL -> values?.snapshot?.textValues?.get("model_number")
                KEY_ABOUT_NAME -> values?.snapshot?.textValues?.get("model_name")
                KEY_ABOUT_FIRMWARE -> values?.snapshot?.textValues?.get("firmware")
                KEY_ABOUT_SERIAL -> values?.snapshot?.textValues?.get("serial")
                else -> null
            }
            val rowCtx = ctx ?: findContext(row)
            runCatching { NativePreferenceAccess.setIfChanged(row, "Summary", identity
                ?: rowCtx?.let { ModuleStrings.resolve(it, "device_info_unread") } ?: "未读取") }
        } }
        refreshNavigation()
    }

    fun clearUnavailableState() { unavailableRows.clear() }

    private fun restoreAvailableRows() {
        unavailableRows.entries.toList().forEach { (row, saved) -> runCatching {
            NativePreferenceAccess.setIfChanged(row, "Enabled", saved.enabled)
            NativePreferenceAccess.setIfChanged(row, "Summary", saved.summary)
        } }
        unavailableRows.clear()
    }
    /**
 * Show or hide rows according to what the recognized page model supports.
 *
 * Model identity may arrive with the AACP INFORMATION packet after the page is built, or from
 * the recognized-device registry while disconnected. It only determines visible rows.
 * Runs from [syncPreferenceStates], which the service pings as soon as the model is known.
 *
 * `setVisible` rather than `removePreference`: removal is one-way. The `hasKey` guard in
 * addBoolToggle/addChoiceRow would refuse to re-add, so pairing the buds with a Pro while the page
 * is open would permanently lose the rows a Pro supports. Hiding keeps them in the tree and
 * reversible.
 */
private fun applyModelVisibility(screen: Any, c: NativeUiValues?) {
    val caps = supportedModelCaps(c)
    // The session supplies a sanitized identity-only projection while control is unavailable.
    // This class has no command interface; model knowledge only classifies visible rows.
    val known = runCatching {
        me.hyperpods.bridge.protocol.AirPodsModels.isKnown(c?.modelNumber.orEmpty())
    }.getOrDefault(false)
    val number = runCatching { c?.modelNumber.orEmpty() }.getOrDefault("")
    fun featureSupported(feature: String) = me.hyperpods.bridge.protocol.ModelFeaturePolicy.supports(number, feature)
    fun supports(capability: String?) = known && (capability == null || capability in caps)
    fun show(key: String, want: Boolean) {
        try {
            val p = findIncludingCollapsed(screen, key) ?: return
            // 每次服务推送都会整轮重算（一轮约 28 个 key），仅更新实际变化的状态。
            // 但只在**可见性真的变了**时记一行：原来无条件打，2026-10-27 真机 92 秒 1593 行
            // （`smoke-20261027/logcat-retest2.txt`），且每行都双写进 LSPosed 持久日志。
            // 读不到 isVisible（before == null）按"变了"处理：宁可多一行，不丢证据。
            val before = runCatching { XposedHelpers.callMethod(p, "isVisible") as? Boolean }.getOrNull()
            if (before != want) NativePreferenceAccess.setIfChanged(p, "Visible", want)
            if (before != want) log("${if (want) "显示" else "隐藏"} $key（按型号）")
        } catch (t: Throwable) {
            // Silent catch would make a host Preference without setVisible look like "filtering
            // works" while nothing is actually hidden. Say so.
            log("setVisible $key 失败：${t.javaClass.simpleName} ${t.message}")
        }
    }
    for (item in BOOL_TOGGLE_UI) {
        show("hyperpods_toggle_${item.id}", supports(item.capability) && featureSupported(item.id))
    }
    for (item in CHOICE_UI) {
        show("hyperpods_choice_${item.id}", supports(item.capability) && featureSupported(item.id))
    }
    show(KEY_HEARING_AID_UI, supports(KEY_HEARING_AID_CAPABILITY))
    show(KEY_CONVERSATION, supports(NAMED_CAPABILITY_UI.getValue("conversation")))
    show(KEY_ADAPTIVE_VOLUME, supports(NAMED_CAPABILITY_UI.getValue("adaptive_volume")))
    show(KEY_IN_CASE_TONE, supports(NAMED_CAPABILITY_UI.getValue("in_case_tone")))
    show(KEY_MIC, supports(NAMED_CAPABILITY_UI.getValue("mic_mode")))
    show(KEY_EQUALIZER, known && featureSupported("eq_enabled"))
    show(KEY_CHIME_VOLUME, known && featureSupported("chime_volume"))
    show(KEY_EAR_DETECTION, known && featureSupported("ear_detection"))
    show(KEY_MULTI_DEVICE, known)
    show(KEY_AUTO_CONNECT, known && featureSupported("auto_connect"))
    show(KEY_CONTROLS_GESTURES, supports(Capability.STEM_CONFIG.name))
    show(KEY_HOLD_RIGHT, supports(Capability.STEM_CONFIG.name))
    show(KEY_HOLD_MODES, supports(Capability.STEM_CONFIG.name) && supports(Capability.LISTENING_MODE.name))
    show(KEY_STEM_ACTIONS, supports(Capability.STEM_CONFIG.name))
    show(KEY_FIND_CASE, false)
    show(KEY_CASE_ALERT, !known || me.hyperpods.bridge.protocol.AirPodsModels.of(number).hasCaseBattery)
    // 2026-10-19 layout2b：宿主那个「音频共享音量」滑杆**对 AirPods 没有意义** ——
    // 它是小米「音频共享」（一副耳机同时推给两副）那套 UI 里的控件：宿主 XML 里它的标题是占位串
    // "SeekBar preference"，key `audio_share_volume_pre` 在 Settings 里只作为资源名出现、
    // 没有任何代码引用（`classes*.dex` 全量扫描），旁边还有 `audio_share_switch_pre`。
    // 用户口径：「这个音频共享音量有什么用，几乎用不到吧」→ 直接隐藏（保留在树里，可逆）。
    try {
        val share = findIncludingCollapsed(screen, "audio_share_volume_pre")
        if (share != null) {
            val before = runCatching { XposedHelpers.callMethod(share, "isVisible") as? Boolean }.getOrNull()
            NativePreferenceAccess.setIfChanged(share, "Visible", false)
            if (before != false) log("隐藏 audio_share_volume_pre（小米音频共享用，AirPods 无意义）")
        }
    } catch (t: Throwable) {
        log("隐藏 audio_share_volume_pre 失败：${t.javaClass.simpleName} ${t.message}")
    }
    for (section in GROUP_TITLES.keys) {
        val group = findIncludingCollapsed(screen, groupKeyOf(section)) ?: continue
        val visibleChildren = (0 until childCount(group)).any { index ->
            runCatching {
                val child = XposedHelpers.callMethod(group, "getPreference", index)
                XposedHelpers.callMethod(child, "isVisible") as? Boolean != false
            }.getOrDefault(false)
        }
        runCatching { NativePreferenceAccess.setIfChanged(group, "Visible", visibleChildren) }
        // 2026-10-19 layout2b：**不再整卡置灰**。
        // 原先断连时对每张分区卡 `setEnabled(false)`；真机上出现过「整片列表被蒙一层灰」的渲染
        // （用户截图，像素：卡片 #242424→#5e5e5e、卡间 #000→#434343，标题栏与聆听模式不受影响）。
        // 断连只禁用本模块接管的操作行，并清除开关的旧值；导航和只读「关于」保持可读。
    }
}

private fun findIncludingCollapsed(screen: Any, key: String): Any? = findRow(screen, key)

fun syncPreferenceStates(screen: Any) {
        val c = readControl()
        val strCtx = findContext(screen)
        // 按型号隐藏行**不依赖服务**：放在 `control ?: return` 之前，服务还没绑上时（比如刚展开收纳段）
        // 也能把该型号不支持的行收起来，而不是等下一次状态推送。
        try {
            runCatching { applyModelVisibility(screen, c) }
                .onFailure { log("drop rows: ${it.javaClass.simpleName}") }
        } catch (_: Throwable) {
        }
        // Keep same-device setting history visible while controls remain disabled offline.
        findIncludingCollapsed(screen, "hyperpods_page_entry_experiments")?.let { entry ->
            val rowCtx = strCtx ?: findContext(entry)
            if (rowCtx != null) runCatching {
                val hasHrm = Capability.HRM.name in supportedModelCaps(c)
                val summaryKey = if (hasHrm) "nav_summary_experiments_hrm" else "nav_summary_experiments"
                NativePreferenceAccess.setIfChanged(entry, "Summary", ModuleStrings.resolve(rowCtx, summaryKey) as CharSequence)
            }
        }
        if (c == null) { renderUnavailable(screen, null, strCtx); return }
        val live = c.isConnected && c.snapshot.sessionId > 0 &&
            c.snapshot.deviceAddress.isNotBlank()
        val hasPhoneSideValues = c.snapshot.textValues.keys.any { it.startsWith("setting_") }
        if (!live && !hasPhoneSideValues) { renderUnavailable(screen, c, strCtx); return }
        restoreAvailableRows()
        for ((key, id, summary) in listOf(
            Triple(KEY_CASE_ALERT, LOCAL_CASE_ALERT_ID, "row_case_low_battery_alert_sub"),
            Triple(KEY_LID_POPUP, LOCAL_LID_POPUP_ID, "row_lid_popup_sub"),
            Triple(KEY_LID_ISLAND, LOCAL_LID_ISLAND_ID, "row_lid_island_sub"))) {
        findIncludingCollapsed(screen, key)?.let { pref ->
            val value = runCatching { c.getToggle(id) }.getOrNull()
            runCatching {
                // 离线保留值和开关位置（灰掉），用户仍能看到上次读取 / 本机设置的状态。
                NativePreferenceAccess.setIfChanged(pref, "Enabled", live && value != null)
                NativePreferenceAccess.setCheckedKnown(pref, value)
                val rowCtx = strCtx ?: findContext(pref)
                if (rowCtx != null) NativePreferenceAccess.setIfChanged(pref, "Summary",
                    ModuleStrings.resolve(rowCtx, if (value == null) "device_info_unread" else summary) as CharSequence)
            }
        }
        }
        try {
            fun setCheckedKnown(key: String, summary: String, settingId: String? = null, read: () -> Boolean): Boolean {
                val p = findIncludingCollapsed(screen, key) ?: return false
                val value = runCatching { read() }.getOrNull()
                // 离线保留值和开关位置（灰掉）；开关本身由 Enabled 控制，不能再点写。
                runCatching { NativePreferenceAccess.setIfChanged(p, "Enabled", live && (value != null || settingId != null)) }
                runCatching { NativePreferenceAccess.setCheckedKnown(p, value) }
                val rowCtx = strCtx ?: findContext(p)
                if (rowCtx != null) runCatching {
                    // 有值时保留功能介绍，来源（上次读取 / 本机设置 / 已发送…）追加在后面：
                    // 直接把说明换成状态会把「这一行是干什么的」藏掉。
                    val unreadKey = if (key == KEY_EAR_DETECTION && live) "inject_unread_tap_to_set" else "device_info_unread"
                    val base = ModuleStrings.resolve(rowCtx,
                        if (value == null && settingId != null) unreadKey else summary)
                    val text = when {
                        value == null && key == KEY_EAR_DETECTION && live -> base
                        settingId == null -> base
                        else -> withStatus(rowCtx, c, settingId, base)
                    }
                    NativePreferenceAccess.setIfChanged(p, "Summary", text as CharSequence)
                }
                return value != null
            }
            setCheckedKnown(KEY_CONVERSATION, "row_conversation_sub", "conversation") { c.isConversationalAwarenessEnabled }
            setCheckedKnown(KEY_ADAPTIVE_VOLUME, "row_adaptive_volume_inject_sub", "adaptive_volume") { c.isAdaptiveVolumeEnabled }
            setCheckedKnown(KEY_EAR_DETECTION,
                me.hyperpods.bridge.backend.EarPlaybackUi.detail(c.snapshot, android.os.Build.VERSION.SDK_INT)
                    ?: "row_ear_detection_inject_sub",
                "ear_detection") { c.isEarDetectionEnabled }
            val caseOk = try {
                c.isCaseConnected
            } catch (_: Throwable) {
                false
            }
            val caseToneKnown = setCheckedKnown(KEY_IN_CASE_TONE, "row_in_case_tone_inject_sub", "in_case_tone") { c.isInCaseToneEnabled }
            // Gate case-related prefs (Apple: no case → features unavailable)
            setCasePrefEnabled(strCtx, screen, KEY_IN_CASE_TONE, caseOk, c, caseToneKnown)
            setCheckedKnown(KEY_HEARING_AID_UI, "row_hearing_aid_inject_sub", "hearing_aid") { c.isHearingAidEnabled }
            setCasePrefEnabled(strCtx, screen, KEY_FIND_CASE, caseOk, c)
            setCheckedKnown(KEY_MULTI_DEVICE, "inject_dual_device_sub") { c.isMultiDeviceEnabled }
            setCheckedKnown(KEY_AUTO_CONNECT, "inject_auto_connect_sub") { c.isAutomaticConnectionEnabled }
            refreshNavigation()
            for ((key, id) in listOf(KEY_CONTROLS_GESTURES to "press_hold_left", KEY_HOLD_RIGHT to "press_hold_right")) {
                val row = findIncludingCollapsed(screen, key) ?: continue
                val ctx = strCtx ?: findContext(row)
                val action = c.setting(id).intValue() ?: -1
                NativePreferenceAccess.setIfChanged(row, "Enabled", live)
                NativePreferenceAccess.setIfChanged(row, "Summary",
                    withStatus(ctx, c, id, ctx?.let { holdActionLabel(it, action) } ?: holdActionLabel(action)))
            }
            findIncludingCollapsed(screen, KEY_HOLD_MODES)?.let { row ->
                NativePreferenceAccess.setIfChanged(row, "Enabled", live)
                val ctx = strCtx ?: findContext(row) ?: return@let
                val mask = c.setting("long_press_modes").intValue()?.takeIf { it in 1..15 }
                val count = mask?.let { Integer.bitCount(it and AirPodsModels.of(c.modelNumber).listeningModeMask()) }
                val detail = count?.let { withStatus(ctx, c, "long_press_modes", ModuleStrings.resolve(ctx, "hold_mode_count", it)) }
                    ?: ModuleStrings.resolve(ctx, "device_info_unread")
                NativePreferenceAccess.setIfChanged(row, "Summary", "${ModuleStrings.resolve(ctx, "hold_modes_shared")} · $detail")
            }
            findIncludingCollapsed(screen, KEY_STEM_ACTIONS)?.let { row ->
                runCatching {
                    NativePreferenceAccess.setIfChanged(row, "Enabled", live)
                    val rowCtx = strCtx ?: findContext(row)
                    if (rowCtx != null) {
                        NativePreferenceAccess.setIfChanged(row, "Summary",
                            ModuleStrings.resolve(rowCtx, "row_stem_actions_sub") as CharSequence)
                    }
                }
            }
            findIncludingCollapsed(screen, KEY_HEAD_GESTURES)?.let { row ->
                runCatching {
                    NativePreferenceAccess.setIfChanged(row, "Enabled", live)
                    val rowCtx = strCtx ?: findContext(row)
                    if (rowCtx != null) {
                        NativePreferenceAccess.setIfChanged(row, "Summary",
                            ModuleStrings.resolve(rowCtx, "row_head_gestures_sub") as CharSequence)
                    }
                }
            }
            findIncludingCollapsed(screen, KEY_FIND)?.let { row ->
                runCatching { NativePreferenceAccess.setIfChanged(row, "Enabled", live) }
            }
            // 「关于」：INFORMATION 包（型号/固件/序列号）总是比页面晚到，这里每轮状态推送补一次。
            // 三行各自独立兜底 —— 服务刚死时第一行抛 DeadObject 不该连坐另外两行。
            fun info(key: String, field: String) {
                runCatching {
                    val row = findIncludingCollapsed(screen, key) ?: return@runCatching
                    // 型号/名称这类身份信息离线也成立；只有快照里确实没有这一项时才写「未读取」。
                    val text = c.snapshot.textValues[field]?.trim()?.takeIf { it.isNotEmpty() }
                        ?: strCtx?.let { ModuleStrings.resolve(it, "device_info_unread") } ?: "未读取"
                    NativePreferenceAccess.setIfChanged(row, "Summary", text as CharSequence)
                }.onFailure {
                    log("关于 $key 同步失败：${it.javaClass.simpleName} ${it.message}")
                }
            }
            info(KEY_ABOUT_NAME, "model_name")
            info(KEY_ABOUT_MODEL, "model_number")
            info(KEY_ABOUT_FIRMWARE, "firmware")
            info(KEY_ABOUT_SERIAL, "serial")
            try {
                val rename = findIncludingCollapsed(screen, KEY_RENAME)
                if (rename != null) {
                    NativePreferenceAccess.setIfChanged(rename, "Enabled", live)
                    if (!live) {
                        NativePreferenceAccess.setIfChanged(rename, "Summary",
                            strCtx?.let(UiCopy::controlDisconnected) ?: "耳机控制通道未连接，请重新连接控制服务")
                    } else {
                        val rowCtx = strCtx ?: findContext(rename)
                        NativePreferenceAccess.setIfChanged(rename, "Summary",
                            (rowCtx?.let { ModuleStrings.resolve(it, "row_rename_inject_sub") } ?: "修改后会同步到耳机和其他设备") as CharSequence
                        )
                    }
                }
            } catch (_: Throwable) {
            }
            try {
                val mic = findIncludingCollapsed(screen, KEY_MIC)
                if (mic != null) {
                    NativePreferenceAccess.setIfChanged(mic, "Enabled", live)
                    val mode = try {
                        c.micMode
                    } catch (_: Throwable) {
                        -1
                    }
                    NativePreferenceAccess.setIfChanged(mic, "Summary",
        withStatus(strCtx, c, "mic_mode", strCtx?.let { micModeLabel(it, mode) } ?: micModeLabel(mode))
                    )
                }
            } catch (_: Throwable) {
            }
            for (item in CHOICE_UI) {
                try {
                    val p = findIncludingCollapsed(screen, "hyperpods_choice_${item.id}") ?: continue
                    if (item.id == "volume_swipe_interval") {
                        val swipeEnabled = c.confirmedBoolean("volume_swipe") == true
                        NativePreferenceAccess.setIfChanged(p, "Enabled", live && swipeEnabled)
                    } else {
                        NativePreferenceAccess.setIfChanged(p, "Enabled", live)
                    }
                    val idx = try {
                        c.getChoice(item.id)
                    } catch (_: Throwable) {
                        -1
                    }
                    // 读失败/越界一律「未读取」：原来兜成 0 再回落第一个选项，页面看起来像
                    // "当前就是默认"，而其实谁也不知道耳机现在是什么值。
                    // 表里存资源 key：页面取不到 Context 时再尝试行 Context，
                    // 都取不到就保留原有文案，不能用 choice_* 覆盖它。
                    val rowCtx = strCtx ?: findContext(p) ?: continue
                    val label = item.options.getOrNull(idx)?.let { ModuleStrings.resolve(rowCtx, it) }
                        ?: ModuleStrings.resolve(rowCtx, "device_info_unread")
                    NativePreferenceAccess.setIfChanged(p, "Summary", withStatus(rowCtx, c, item.id, label))
                } catch (_: Throwable) {
                }
            }

            for (item in BOOL_TOGGLE_UI) {
                try {
                    val p = findIncludingCollapsed(screen, "hyperpods_toggle_${item.id}") ?: continue
                    val on = runCatching { item.checkedValue(c.getToggle(item.id)) }.getOrNull()
                    // The switch itself, not just the summary: these preferences are non-persistent,
                    // so without this they render "off" while the phone-side state says on — and the
                    // first tap would then flip to "on" and re-send a value that was already set.
                    try {
                        NativePreferenceAccess.setCheckedKnown(p, on)
                    } catch (_: Throwable) {
                    }
                    NativePreferenceAccess.setIfChanged(p, "Enabled", live)
                    // 摘要**始终**显示功能介绍：开、关都是同一句说明（用户 2026-10-04 要求）。
                    // 以前开启后会把说明换成"已开启"，等于把这一行是干什么用的信息藏起来了；
                    // 开关状态右侧滑杆已经表达得很清楚，不需要再写一遍。
                    // 创建和状态回填都要解析资源，不能把说明覆盖为 row_*_sub。
                    // 无 Context 时只保留原说明，上面的开关状态仍照常同步。
                    val rowCtx = strCtx ?: findContext(p) ?: continue
                    val summary = if (on == null) withStatus(rowCtx, c, item.id, ModuleStrings.resolve(rowCtx, "device_info_unread"))
                        else withStatus(rowCtx, c, item.id, ModuleStrings.resolve(rowCtx, item.summary))
                    NativePreferenceAccess.setIfChanged(p, "Summary", summary as CharSequence)
                } catch (_: Throwable) {
                }
            }
            try {
                val cvPref = findIncludingCollapsed(screen, KEY_CHIME_VOLUME)
                if (cvPref != null) {
                    NativePreferenceAccess.setIfChanged(cvPref, "Enabled", live)
                    val rowCtx = strCtx ?: findContext(cvPref)
                    val v = runCatching { c.toneVolume }.getOrNull()?.takeIf { it in 0..100 }
                    val summary = if (v == null) {
                        rowCtx?.let { ModuleStrings.resolve(it, "device_info_unread") } ?: "未读取"
                    } else {
                        val level = when {
                            v == 0 -> "inject_volume_mute"
                            v < 40 -> "inject_volume_low"
                            v > 80 -> "inject_volume_high"
                            else -> "inject_volume_standard"
                        }
                        val fallback = when {
                            v == 0 -> "静音"
                            v < 40 -> "低"
                            v > 80 -> "高"
                            else -> "标准"
                        }
                        val description = rowCtx?.let { ModuleStrings.resolve(it, level) } ?: fallback
                        rowCtx?.let { ModuleStrings.resolve(it, "inject_chime_current_with_level", v, description) }
                            ?: "当前 $v% · $description"
                    }
                    NativePreferenceAccess.setIfChanged(cvPref, "Summary", withStatus(rowCtx, c, "chime_volume", summary))
                }
            } catch (_: Throwable) {
            }
            try {
                val eqPref = findIncludingCollapsed(screen, KEY_EQUALIZER)
                if (eqPref != null) {
                    NativePreferenceAccess.setIfChanged(eqPref, "Enabled", live)
                    val rowCtx = strCtx ?: findContext(eqPref)
                    val summary = runCatching {
                        if (c.isCustomEqEnabled) {
                            val low = c.customEqLow
                            val mid = c.customEqMid
                            val high = c.customEqHigh
                            check(low in 0..100 && mid in 0..100 && high in 0..100)
                            rowCtx?.let { ModuleStrings.resolve(it, "inject_eq_custom_summary", low, mid, high) }
                                ?: "自定义 · 低$low 中$mid 高$high"
                        } else rowCtx?.let { ModuleStrings.resolve(it, "inject_eq_recommended_short") } ?: "推荐"
                    }.getOrElse { rowCtx?.let { ModuleStrings.resolve(it, "device_info_unread") } ?: "未读取" }
                    val status = listOf("eq_enabled", "eq_low", "eq_mid", "eq_high").mapNotNull(c::status)
                    val statusKey = status.firstOrNull { !isProvenanceNoise(it) }
                    val statusText = statusKey?.let { key -> rowCtx?.let { ModuleStrings.resolve(it, key) } }
                    val text = if (statusText != null && statusText != summary) "$summary · $statusText" else summary
                    NativePreferenceAccess.setIfChanged(eqPref, "Summary", text as CharSequence)
                }
            } catch (t: Throwable) {
                log("sync eq row: ${t.javaClass.simpleName} ${t.message}")
            }
            if (!live) {
                // 值要留着（上次读取 / 本机设置），但控制通道没通时按钮按下去只会失败：
                // 只收掉可点性，不动开关位置和摘要。关于行只读，保持原样。
                for (key in ROW_LAYOUT.keys) {
                    if (key in aboutKeys) continue
                    findIncludingCollapsed(screen, key)?.let { row ->
                        runCatching { NativePreferenceAccess.setIfChanged(row, "Enabled", false) }
                    }
                }
            }
        } catch (t: Throwable) {
            // 这一层原先是个空 catch：服务刚死时 :2339 起的裸属性读取会抛 DeadObjectException，
            // 于是「关于 / 麦克风 / 选项 / 开关 / 提示声音量 / 均衡器」整段都不执行，
            // 而日志里一个字都没有。至少留一行，并且带上异常类型。
            log("sync prefs aborted: ${t.javaClass.simpleName} ${t.message}")
        }
    }
    private fun isProvenanceNoise(key: String?): Boolean =
        key == "setting_value_local" || key == "setting_value_recalled" ||
            key == "setting_value_written" || key == "setting_value_sent" ||
            key == "setting_value_failed"

    private fun withStatus(ctx: Context?, values: NativeUiValues, id: String, value: String): CharSequence {
        val key = values.status(id)?.takeUnless(::isProvenanceNoise) ?: return value
        val status = ctx?.let { ModuleStrings.resolve(it, key) } ?: "未读取"
        return if (key == "device_info_unread") status else "$value · $status"
    }

    /** Enable/disable case-only preferences + update summary. */
    private fun setCasePrefEnabled(ctx: Context?, screen: Any, key: String, caseOk: Boolean, c: NativeUiValues, known: Boolean = true) {
        try {
            val p = findIncludingCollapsed(screen, key) ?: return
            try {
                NativePreferenceAccess.setIfChanged(p, "Enabled", c.isConnected && c.snapshot.sessionId > 0 && c.snapshot.deviceAddress.isNotBlank() && caseOk &&
                    (known || key == KEY_IN_CASE_TONE))
            } catch (_: Throwable) {
            }
            // 没有值就别动摘要（保留上面「未读取」）；有值时摘要必须留着值和来源。
            if (!known) return
            if (!caseOk) {
                // 盒子没连，行本来就因为 caseOk 变灰；找耳机这一行没有值可展示，
                // 仍然写一句原因。盒声音开关则继续显示「本机设置」，不被这句盖掉。
                if (key == KEY_FIND_CASE) {
                    NativePreferenceAccess.setIfChanged(p, "Summary",
                        (ctx?.let { ModuleStrings.resolve(it, "inject_case_not_connected") } ?: "充电盒未连接") as CharSequence)
                }
                return
            }
            if (key == KEY_IN_CASE_TONE && c.status("in_case_tone") != null) return
            val summary = when (key) {
                // 开/关都用同一句功能介绍（用户 2026-10-04 要求），不再写"已关闭"。
                KEY_IN_CASE_TONE -> ctx?.let { ModuleStrings.resolve(it, "row_in_case_tone_inject_sub") }
                    ?: "放回充电盒时播放提示音"
                KEY_CHIME_VOLUME -> {
                    // 提示声音量是 0x1F（耳机真的会回报）；0x40 是充电盒自己的音量，别串。
                    val v = c.toneVolume.takeIf { it in 0..100 } ?: 80
                    val volDesc = when {
                        v == 0 -> ctx?.let { ModuleStrings.resolve(it, "inject_volume_mute") } ?: "静音"
                        v < 40 -> ctx?.let { ModuleStrings.resolve(it, "inject_volume_low") } ?: "低"
                        v > 80 -> ctx?.let { ModuleStrings.resolve(it, "inject_volume_high") } ?: "高"
                        else -> ctx?.let { ModuleStrings.resolve(it, "inject_volume_standard") } ?: "标准"
                    }
                    ctx?.let { ModuleStrings.resolve(it, "inject_chime_current_with_level", v, volDesc) }
                        ?: "当前 $v% · $volDesc"
                }
                KEY_FIND_CASE -> ctx?.let { ModuleStrings.resolve(it, "inject_find_case_firmware_silent") }
                    ?: "当前固件多半无声"
                else -> ""
            }
            if (summary.isNotEmpty()) {
                NativePreferenceAccess.setIfChanged(p, "Summary", summary as CharSequence)
            }
        } catch (_: Throwable) {
        }
    }
}
