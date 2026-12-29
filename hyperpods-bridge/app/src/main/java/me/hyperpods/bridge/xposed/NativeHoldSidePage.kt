package me.hyperpods.bridge.xposed

import android.content.Context
import android.content.res.Configuration
import android.graphics.drawable.Drawable
import android.widget.Toast
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.BuildConfig
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.HoldActionValue
import me.hyperpods.bridge.backend.ScopedGestureEdit
import me.hyperpods.bridge.backend.ScopedGestureEditCodec
import me.hyperpods.bridge.backend.SharedListeningMaskEditCodec
import me.hyperpods.bridge.backend.SharedListeningMaskSnapshot
import me.hyperpods.bridge.backend.SharedSettingUi
import me.hyperpods.bridge.protocol.AirPodsModels
import me.hyperpods.bridge.protocol.LongPressMaskPolicy

/**
 * Native HyperOS/MIUIX two-card subpage for Press & Hold (Left / Right / Listening Modes).
 * Keeps the host's grouped card shell while showing mode icons, subtitles, checkmarks and
 * direct inline toggling without popups.
 */
internal class NativeHoldSidePage(private val host: NativeEditorHost) {
    internal enum class Mode(val pageKey: String, val titleKey: String) {
        LEFT("hold_true", "row_side_left"),
        RIGHT("hold_false", "row_side_right")
    }

    private data class ModeSpec(
        val bit: Int,
        val titleKey: String,
        val subtitleKey: String,
        val iconRes: Int
    )

    private var draftMask = 0
    private var draftScope: Pair<Long, String>? = null

    fun open(navigator: NativePreferenceNavigator, ctx: Context, mode: Mode) {
        host.controlOrRetry(ctx, "openHoldSidePage") { open(navigator, ctx, mode) } ?: return
        if (host.settingValues() == null) return
        val iconCtx = moduleContext(ctx)
        val night = NightMode.isNight(ctx)
        val groups = ArrayList<NativePreferenceNavigator.ChoiceGroup>(2)
        val left = mode == Mode.LEFT
        val actionLabels = listOf(
            HOLD_LISTENING to ModuleStrings.resolve(ctx, "inject_hold_action_listening"),
            HOLD_ASSISTANT to ModuleStrings.resolve(ctx, "inject_hold_action_assistant")
        )
        val actionRows = actionLabels.map { (action, label) ->
            NativePreferenceNavigator.ChoiceRow(
                title = label,
                summary = {
                    val values = host.settingValues()
                    val selected = values?.snapshot?.let { HoldActionValue.from(it, left)?.action } == action
                    val id = if (left) "press_hold_left" else "press_hold_right"
                    if (selected && values?.status(id) == "setting_value_failed") {
                        ModuleStrings.resolve(ctx, "setting_value_failed")
                    } else null
                },
                checked = {
                    host.settingValues()?.snapshot?.let { HoldActionValue.from(it, left)?.action } == action
                },
                enabled = {
                    host.control != null && host.settingValues()?.snapshot?.connected == true
                },
                select = { selectAction(ctx, left, action) }
            )
        }
        groups += NativePreferenceNavigator.ChoiceGroup(
            title = null,
            footer = {
                val values = host.settingValues() ?: return@ChoiceGroup null
                val companion = HoldActionValue.from(values.snapshot, !left)
                if (values.snapshot.connected && companion == null) {
                    ModuleStrings.resolve(ctx, "hold_single_default_peer_hint")
                } else null
            },
            rows = actionRows
        )

        val modeRows = MODE_SPECS.map { spec ->
            NativePreferenceNavigator.ChoiceRow(
                title = ModuleStrings.resolve(ctx, spec.titleKey),
                summary = {
                    val values = host.settingValues()
                    if (values?.status("long_press_modes") == "setting_value_failed") {
                        ModuleStrings.resolve(ctx, "setting_value_failed")
                    } else ModuleStrings.resolve(ctx, spec.subtitleKey)
                },
                icon = iconCtx?.let { loadModeIcon(it, spec.iconRes, night) },
                checked = {
                    val gate = currentGate()
                    val displayed = displayedMask(gate)
                    displayed != 0 && (displayed and spec.bit) != 0
                },
                enabled = {
                    val gate = currentGate()
                    host.control != null && gate.connected &&
                        (gate.visibleMask and spec.bit) != 0 &&
                        Integer.bitCount(gate.visibleMask) >= 2
                },
                visible = {
                    val gate = currentGate()
                    (gate.visibleMask and spec.bit) != 0
                },
                select = { toggleMode(ctx, spec.bit) }
            )
        }
        groups += NativePreferenceNavigator.ChoiceGroup(
            title = ModuleStrings.resolve(ctx, "sec_listening_modes"),
            footer = {
                val gate = currentGate()
                val current = readEffectiveMask(gate)
                val displayed = displayedMask(gate)
                val count = Integer.bitCount(displayed and gate.visibleMask)
                ModuleStrings.resolve(
                    ctx,
                    if (current == null && count == 1) "footer_hold_pick_one_more" else "footer_controls_gestures"
                )
            },
            visible = {
                val gate = currentGate()
                val action = host.settingValues()?.snapshot?.let { HoldActionValue.from(it, left)?.action }
                (action == null || action == HOLD_LISTENING) && gate.visibleMask != 0
            },
            rows = modeRows
        )
        navigator.showChoicePage(mode.pageKey, ModuleStrings.resolve(ctx, mode.titleKey), groups)
    }

    private data class Gate(
        val connected: Boolean,
        val allowOff: Boolean,
        val supportedMask: Int,
        val visibleMask: Int,
        val session: Pair<Long, String>?
    )

    private fun currentGate(): Gate {
        val snapshot = host.settingValues()?.snapshot
        val api = host.control
        val connected = api != null && snapshot?.connected == true &&
            snapshot.sessionId > 0 && snapshot.deviceAddress.isNotBlank()
        val modelNumber = snapshot?.textValues?.get("model_number").orEmpty()
        val supported = if (modelNumber.isNotBlank()) AirPodsModels.of(modelNumber).listeningModeMask() else 0
        val allowOff = if (snapshot != null) HoldCycleOffPolicy.allowed(modelNumber, snapshot.textValues) else false
        val visibleMask = if (allowOff) supported else (supported and BIT_OFF.inv())
        val session = if (snapshot != null && snapshot.sessionId > 0 && snapshot.deviceAddress.isNotBlank()) {
            snapshot.sessionId to snapshot.deviceAddress
        } else null
        return Gate(connected, allowOff, supported, visibleMask, session)
    }

    private fun readEffectiveMask(gate: Gate): Int? {
        if (!gate.connected || gate.supportedMask == 0) return null
        val snapshot = host.settingValues()?.snapshot ?: return null
        val mask = SharedListeningMaskSnapshot.from(snapshot)?.mask ?: return null
        return LongPressMaskPolicy.gate(mask, gate.allowOff, gate.supportedMask)
    }

    private fun displayedMask(gate: Gate): Int {
        val current = readEffectiveMask(gate)
        if (current != null) {
            draftMask = 0
            draftScope = null
            return current
        }
        if (draftScope != gate.session) {
            draftMask = 0
            draftScope = gate.session
        }
        return LongPressMaskPolicy.gate(draftMask, gate.allowOff, gate.supportedMask)
    }

    private fun selectAction(ctx: Context, left: Boolean, picked: Int): Boolean {
        val c: IAirPodsControl = host.control ?: return false
        val values = host.settingValues() ?: return false
        val opening = values.snapshot
        if (listOf("press_hold_left", "press_hold_right").any {
                values.setting(it).phase == SharedSettingUi.Phase.REQUESTED
            }) {
            Toast.makeText(ctx, ModuleStrings.resolve(ctx, "setting_value_sent"), Toast.LENGTH_SHORT).show()
            return false
        }
        if (!host.nativeEditGuard(ctx, c)()) return false
        val companion = HoldActionValue.from(opening, !left)
        val edit = if (companion != null) {
            ScopedGestureEdit.Side(opening.deviceAddress, opening.sessionId, left, picked, companion)
        } else {
            ScopedGestureEdit.Actions(
                opening.deviceAddress, opening.sessionId,
                left = if (left) picked else HOLD_LISTENING,
                right = if (left) HOLD_LISTENING else picked
            )
        }
        val code = runCatching {
            c.setExtendedConfigJson(ScopedGestureEditCodec.encode(edit))
        }.getOrDefault(AirPodsResult.ERR_PROTOCOL)
        val message = if (code == AirPodsResult.OK) ModuleStrings.resolve(ctx, "inject_cmd_sent")
            else UiCopy.scopedFailure(ctx, code, "inject_cmd_failed_retry")
        Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
        host.refresh(null)
        return code == AirPodsResult.OK
    }

    private fun toggleMode(ctx: Context, bit: Int): Boolean {
        val c: IAirPodsControl = host.control ?: return false
        val snapshot = host.settingValues()?.snapshot ?: return false
        val gate = currentGate()
        if (!gate.connected || (gate.visibleMask and bit) == 0) return false
        val opening = SharedListeningMaskSnapshot.from(snapshot)
        val current = readEffectiveMask(gate)
        if (current == null || opening == null) {
            if (draftScope != gate.session) {
                draftScope = gate.session
                draftMask = 0
            }
            val toggled = if ((draftMask and bit) != 0) draftMask and bit.inv() else draftMask or bit
            val nextDraft = LongPressMaskPolicy.gate(toggled, gate.allowOff, gate.supportedMask)
            if (!LongPressMaskPolicy.isUsable(nextDraft)) {
                draftMask = nextDraft
                return true
            }
            if (!host.nativeEditGuard(ctx, c)()) return false
            val code = runCatching {
                c.setExtendedConfigJson(ScopedGestureEditCodec.encode(
                    ScopedGestureEdit.Modes(snapshot.deviceAddress, snapshot.sessionId, nextDraft)
                ))
            }.getOrDefault(AirPodsResult.ERR_PROTOCOL)
            if (code == AirPodsResult.OK) {
                draftMask = 0
                draftScope = null
                host.refresh(null)
                return true
            }
            Toast.makeText(ctx, UiCopy.scopedFailure(ctx, code, "inject_cmd_failed_retry"), Toast.LENGTH_SHORT).show()
            host.refresh(null)
            return false
        }

        val enabling = (current and bit) == 0
        val candidate = if (enabling) current or bit else current and bit.inv()
        val effective = LongPressMaskPolicy.gate(candidate, gate.allowOff, gate.supportedMask)
        if (!LongPressMaskPolicy.isUsable(effective)) {
            Toast.makeText(ctx, ModuleStrings.resolve(ctx, "inject_hold_need_two"), Toast.LENGTH_SHORT).show()
            return false
        }
        if (!host.nativeEditGuard(ctx, c)()) return false
        val latestSnapshot = host.settingValues()?.snapshot
        val latestOpening = SharedListeningMaskSnapshot.from(latestSnapshot)
        if (latestOpening != opening) {
            Toast.makeText(ctx, ModuleStrings.resolve(ctx, "setting_values_changed"), Toast.LENGTH_SHORT).show()
            host.refresh(null)
            return false
        }
        val code = runCatching {
            c.setExtendedConfigJson(SharedListeningMaskEditCodec.encode(opening.edit(effective)))
        }.getOrDefault(AirPodsResult.ERR_PROTOCOL)
        if (code != AirPodsResult.OK) {
            Toast.makeText(ctx, UiCopy.scopedFailure(ctx, code, "inject_cmd_failed_retry"), Toast.LENGTH_SHORT).show()
        }
        host.refresh(null)
        return code == AirPodsResult.OK
    }

    private fun moduleContext(hostCtx: Context): Context? = runCatching {
        val moduleBase = hostCtx.createPackageContext(
            BuildConfig.APPLICATION_ID, Context.CONTEXT_IGNORE_SECURITY
        )
        val night = NightMode.isNight(hostCtx)
        val config = Configuration(hostCtx.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        }
        moduleBase.createConfigurationContext(config)
    }.getOrNull()

    private fun loadModeIcon(moduleCtx: Context, resId: Int, night: Boolean): Drawable? = runCatching {
        val drawable = moduleCtx.getDrawable(resId)?.mutate() ?: return@runCatching null
        val sizePx = (ICON_SIZE_DP * moduleCtx.resources.displayMetrics.density).toInt().coerceAtLeast(1)
        drawable.setBounds(0, 0, sizePx, sizePx)
        drawable.setTint(if (night) ICON_BLUE_NIGHT else ICON_BLUE_DAY)
        drawable
    }.getOrNull()

    companion object {
        private const val BIT_OFF = 0x01
        private const val BIT_ANC = 0x02
        private const val BIT_TRANS = 0x04
        private const val BIT_ADAPTIVE = 0x08
        private const val HOLD_LISTENING = 0
        private const val HOLD_ASSISTANT = 1
        private const val ICON_SIZE_DP = 24
        private const val ICON_BLUE_DAY = 0xFF007AFF.toInt()
        private const val ICON_BLUE_NIGHT = 0xFF0A84FF.toInt()

        private val MODE_SPECS = listOf(
            ModeSpec(BIT_OFF, "mode_off_ios", "mode_off_ios_sub", R.drawable.ic_mode_off),
            ModeSpec(BIT_TRANS, "mode_transparency_ios", "mode_transparency_ios_sub", R.drawable.hp_ios_mode_transparency),
            ModeSpec(BIT_ADAPTIVE, "mode_adaptive_ios", "mode_adaptive_ios_sub", R.drawable.hp_ios_mode_adaptive),
            ModeSpec(BIT_ANC, "mode_anc_ios", "mode_anc_ios_sub", R.drawable.hp_ios_mode_anc)
        )
    }
}
