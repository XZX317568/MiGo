package me.hyperpods.bridge.xposed

import android.app.AlertDialog
import android.content.Context
import android.widget.Toast
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.backend.SharedSettingUi
import me.hyperpods.bridge.protocol.AirPodsModels

import me.hyperpods.bridge.xposed.NativeDialogFactory.HpDialogBuilder
import me.hyperpods.bridge.xposed.NativeFeatureLog.log

/** Native radio editors shared by the audio and generic preference rows. */
internal class NativeChoiceEditors(private val host: NativeEditorHost) {
    /**
     * 单选选择器：**用原生单选弹窗，而不是注入一整页开关**。
     *
     * 2026-10-19 用户口径：「图一那种（一页三个开关，还只能开一个）一点也不美观，我看见有很多像图一这种的」
     * —— 那些页面原来是 `NativePreferenceNavigator.showOptions()` 用 `CheckBoxPreference` 堆出来的，
     * 互斥的选项却画成开关，既误导也不好点。
     *
     * 现在统一走 MIUIX 的 `AlertDialog.setSingleChoiceItems`：蓝字 + 右侧勾 + 底部「取消」胶囊，
     * 就是系统「按压·单击」那种长相（用户给的图二/图三）。
     *
     * 返回 false 表示选项或型号能力不匹配，调用方继续走自己的兜底。
     * 等待连接或页面未获授权由统一入口处理，不再打开另一份编辑器。
     */
    fun showNativeChoice(
        ctx: Context, key: String, title: String, labels: List<String>,
        read: (IAirPodsControl) -> Int, write: (IAirPodsControl, Int) -> Int, capability: String? = null
    ): Boolean {
        if (labels.isEmpty()) return false
        val api = host.controlOrRetry(ctx) {
            showNativeChoice(ctx, key, title, labels, read, write, capability)
        } ?: return true
        val usable = runCatching {
            api.isConnected && me.hyperpods.bridge.protocol.AirPodsModels.isKnown(api.modelNumber) &&
                (capability == null || capability in host.supportedModelCaps())
        }.getOrDefault(false)
        if (!usable) return false
        val canApply = host.nativeEditGuard(ctx, api)
        // 读不到 / 越界 / 服务返回 -1（尚未读到真值）时**不要**把第一项画成已选：
        // 那个勾是「当前值」的断言，猜一个会把用户引到错的方向（他会以为现状就是这样）。
        // -1 = 一项都不勾，等用户自己选。
        val settingId = if (key == "mic") "mic_mode" else key.removePrefix("choice:")
        val setting = choiceSetting(settingId)
        val current = choiceIndex(setting, labels.size)
        val displayTitle = choiceTitle(ctx, title, setting)
        val dlg = HpDialogBuilder.of(ctx)
            .setTitle(displayTitle)
            .setSingleChoiceItems(labels.toTypedArray(), current) { dialog, which ->
                if (which !in labels.indices) return@setSingleChoiceItems
                if (!canApply()) {
                    dialog.dismiss()
                    host.refresh()
                    return@setSingleChoiceItems
                }
                val code = runCatching { write(api, which) }.getOrDefault(-1)
                // The host checks the tapped item before this callback. A rejected write
                // must not leave that optimistic check visible as the current device value.
                dialog.dismiss()
                if (code != 0) {
                    Toast.makeText(ctx, UiCopy.failure(ctx, code), Toast.LENGTH_SHORT).show()
                }
                host.refresh()
            }
            .setNegativeButton(ModuleStrings.resolve(ctx, "inject_cancel"), null)
            .create()
        host.showDialog(dlg)
        dlg.expandSingleChoiceLines()
        log("choice dialog opened: $key")
        return true
    }
/** Single-choice dialog for one of the value-list settings (ChoiceFeature ids). */
fun showChoiceDialog(ctx: Context, screen: Any, item: ChoiceUi) {
    val titleText = ModuleStrings.resolve(ctx, item.title)
    val optionTexts = item.options.map { ModuleStrings.resolve(ctx, it) }
    fun writeAvailable(api: IAirPodsControl, index: Int): Int =
        if (item.id == "volume_swipe_interval" && host.settingValues()?.confirmedBoolean("volume_swipe") != true) AirPodsResult.ERR_NOT_READY
        else api.setChoice(item.id, index)
    if (showNativeChoice(ctx, "choice:${item.id}", titleText, optionTexts,
            read = { it.getChoice(item.id) }, write = { api, index -> writeAvailable(api, index) },
            capability = item.capability)) return
    val c = host.controlOrRetry(ctx) { showChoiceDialog(ctx, screen, item) } ?: return
    val canApply = host.nativeEditGuard(ctx, c)
    // 同上：显示值可以来自本次回报、本机历史或本机设置；读失败/越界仍不假装第一项是当前值。
    val setting = choiceSetting(item.id)
    val current = choiceIndex(setting, item.options.size)
    val displayTitle = choiceTitle(ctx, titleText, setting)
    val labels = optionTexts.toTypedArray()
    val dlg = HpDialogBuilder.of(ctx)
        .setTitle(displayTitle)
        .setSingleChoiceItems(labels, current) { d, which ->
            val idx = which.takeIf { it in labels.indices } ?: return@setSingleChoiceItems
            d.dismiss()
            if (!canApply()) return@setSingleChoiceItems
            val code = try {
                writeAvailable(c, idx)
            } catch (t: Throwable) {
                log("setChoice ${item.id}: ${t.message}")
                -1
            }
            // 2026-10-10：成功不再弹 Toast —— 行副标题由 syncPreferenceStates 同步，弹一次是重复反馈。
            // 失败仍然要说出来（失败路径缺反馈比重复反馈更糟）。
            if (code != 0) Toast.makeText(ctx, UiCopy.failure(ctx, code), Toast.LENGTH_SHORT).show()
            host.refresh(screen)
        }
        .setNegativeButton(ModuleStrings.resolve(ctx, "inject_cancel"), null)
        .create()
    host.showDialog(dlg)
    dlg.expandSingleChoiceLines()
}

/** 同一台耳机的当前显示值；异常或没有快照都按未知处理，绝不回退到别的设备。 */
private fun choiceSetting(id: String): SharedSettingUi? =
    runCatching { host.settingValues()?.setting(id) }.getOrNull()

/** 单选下标必须落在真实选项范围内；未知/越界一律不勾。 */
private fun choiceIndex(setting: SharedSettingUi?, size: Int): Int =
    setting?.intValue()?.takeIf { it in 0 until size } ?: -1

/**
 * 历史值或本机设置可以预选，但标题要标明来源，避免把「上次读取」冒称成当前耳机状态。
 * CONFIRMED 不额外标注；UNKNOWN 由 [choiceIndex] 保持不勾，也不伪造来源。
 */
private fun choiceTitle(ctx: Context, title: String, setting: SharedSettingUi?): String {
    if (setting == null || setting.phase == SharedSettingUi.Phase.UNKNOWN) return title
    val source = setting.statusKey?.takeUnless {
        it == "setting_value_local" || it == "setting_value_recalled" ||
            it == "setting_value_written" || it == "setting_value_sent" ||
            it == "setting_value_failed"
    } ?: return title
    return "$title · ${ModuleStrings.resolve(ctx, source)}"
}
}
