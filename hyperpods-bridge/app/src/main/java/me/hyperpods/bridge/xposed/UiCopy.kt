package me.hyperpods.bridge.xposed

import android.content.Context

/**
 * 注入界面的用户可见文案与「数值 → 语义」映射。
 *
 * 阶段 3 起文案住在模块资源里（`inject_copy_*` / `strings_control_feedback`），
 * 这里只存**资源名**并经 [ModuleStrings] 解析 —— 系统语言是英文时注入页自动英文。
 * 布局/配色仍留在 FeatureUiInjector；不依赖 android.* 的纯格式化（percent/bandValue）保留原样。
 */
internal object UiCopy {

    fun connecting(ctx: Context): String = ModuleStrings.resolve(ctx, "inject_copy_connecting")

    fun controlConnecting(ctx: Context): String = ModuleStrings.resolve(ctx, "inject_copy_control_connecting")

    fun controlDisconnected(ctx: Context): String = ModuleStrings.resolve(ctx, "inject_copy_control_disconnected")

    /**
     * connect1：系统蓝牙还连着、只是控制通道按策略待命时的提示。
     *
     * 这种情况下耳机**没有**断开（音乐照常从耳机出），所以不能写「耳机未连接」——
     * 那是假话。点一下控制项时我们先请服务接管控制通道，再用这句话说明正在做什么。
     */
    fun controlStandby(ctx: Context): String = ModuleStrings.resolve(ctx, "inject_copy_control_standby")

    /** A refused recovery request has not started taking over the control channel. */
    fun connectionFailure(ctx: Context, code: Int?): String = ModuleStrings.resolve(ctx, when (code) {
        me.hyperpods.bridge.AirPodsResult.ERR_PERMISSION -> "connection_permission_open_app_detail"
        me.hyperpods.bridge.AirPodsResult.ERR_NOT_CONNECTED -> "connect_no_paired"
        me.hyperpods.bridge.AirPodsResult.ERR_NOT_READY -> "connect_bluetooth_off"
        else -> "connection_service_detail"
    })

    fun allowOffRequired(ctx: Context): String = ModuleStrings.resolve(ctx, "inject_copy_allow_off_required")

    fun apply(ctx: Context): String = ModuleStrings.resolve(ctx, "btn_confirm")

    fun cancel(ctx: Context): String = ModuleStrings.resolve(ctx, "btn_cancel")

    /**
     * 模式切换失败的提示。**与 App 侧 `strings_control_feedback.xml` 同 key** ——
     * 同一个失败在两个界面必须是同一句话（`CrossSurfaceCopyTest` 守着）。
     */
    fun modeUnconfirmed(ctx: Context): String = ModuleStrings.resolve(ctx, "mode_change_unconfirmed")

    fun modeSendFailed(ctx: Context): String = ModuleStrings.resolve(ctx, "mode_change_send_failed")

    /** 重试用尽仍停在待命：告诉用户去打开 App，而不是让高亮自己弹回去却不说一句。 */
    fun modeStandbyRetry(ctx: Context): String = ModuleStrings.resolve(ctx, "inject_copy_mode_standby_retry")

    /**
     * 前台服务没起来（OI-K85）：这时「接管」救不回来，用户必须去 App 里点一次重连 ——
     * 说「控制通道待命」会把方向指错。
     */
    fun foregroundNotRunning(ctx: Context): String =
        ModuleStrings.resolve(ctx, "inject_copy_foreground_not_running")

    /** 失败类型 → 注入侧文案。App 侧对应 `mode_change_unconfirmed` / `mode_change_send_failed`。 */
    fun modeFailure(ctx: Context, failure: ModeSelectionPolicy.Failure): String = when (failure) {
        ModeSelectionPolicy.Failure.UNCONFIRMED -> modeUnconfirmed(ctx)
        ModeSelectionPolicy.Failure.SEND_FAILED -> modeSendFailed(ctx)
    }

    fun percent(pct: Int): String = "$pct%"

    /** 均衡器频段值：显示裸整数，**不带百分号**（与两个滑杆弹窗不同）。 */
    fun bandValue(pct: Int): String = "$pct"

    fun failure(ctx: Context, code: Int): String =
        ModuleStrings.resolve(ctx, "inject_copy_set_failed", code)

    /** Scoped writes cannot fall back to a legacy setter when an older service rejects the schema. */
    fun scopedFailure(ctx: Context, code: Int, fallback: String = "inject_copy_set_failed"): String =
        if (code == me.hyperpods.bridge.AirPodsResult.ERR_UNSUPPORTED)
            ModuleStrings.resolve(ctx, "scoped_control_service_unsupported")
        else ModuleStrings.resolve(ctx, fallback, code)

    /** 2026-10-11：官方中文是「提示声音量」（ipad-09），此前写「提示音音量」。 */
    fun chimeVolumeToast(ctx: Context, pct: Int): String =
        ModuleStrings.resolve(ctx, "inject_copy_chime_volume_toast", pct)
}
