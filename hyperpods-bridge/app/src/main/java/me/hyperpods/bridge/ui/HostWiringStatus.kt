package me.hyperpods.bridge.ui

import android.content.Context
import android.text.format.DateUtils
import me.hyperpods.bridge.R
import me.hyperpods.bridge.service.HostCapabilityEvidence
import me.hyperpods.bridge.service.HostEvidenceTime
import me.hyperpods.bridge.service.HostWiringHealth

/**
 * 「连接与排障」自检卡上的「系统增强」行（OI-K167）。
 *
 * 先判断本机增强是否开通，再读注入侧上报；已开通但读不到上报时说「尚未检测到」——
 * 宁可让用户看到一句「打开一次系统 AirPods 设置页」，也不要在增强已经失效时显示绿灯。
 * 第三态 GATED：授权闸门关闭时增强本来就不该注入，不能归因成「宿主版本变了」。
 */
internal object HostWiringStatus {

    /** 自检卡与「系统增强」行共用同一份判据：只在宿主接线 DEGRADED 时算故障。 */
    internal fun state(context: Context): HostWiringHealth.State {
        if (me.hyperpods.bridge.service.SystemEnhancementPreferences.paused(context)) return HostWiringHealth.State.PAUSED
        val prefs = context.getSharedPreferences(HostWiringHealth.PREFS_NAME, Context.MODE_PRIVATE)
        if (!currentGeneration(context, prefs)) return HostWiringHealth.State.NEVER
        val time = HostEvidenceTime.read(context, prefs, "") ?: return HostWiringHealth.State.NEVER
        val wired = prefs.getBoolean(HostWiringHealth.KEY_WIRED, false)
        val gated = prefs.getString(HostWiringHealth.KEY_DETAIL, "") == "gated"
        val storedFingerprint = prefs.getString(HostWiringHealth.KEY_FINGERPRINT, "").orEmpty()
        val fingerprintChanged =
            storedFingerprint.isNotBlank() && storedFingerprint != android.os.Build.FINGERPRINT
        return HostWiringHealth.state(wired, time.observed, time.now, gated, fingerprintChanged)
    }

    /** gated 的两种说法：真没激活 vs 读不到授权（已激活但注入侧缓存旧值）。 */
    internal fun gatedTextRes(appUnlocked: Boolean): Int =
        if (appUnlocked) R.string.host_wiring_gated_stale else R.string.host_wiring_gated

    fun describe(context: Context): CharSequence = presentation(context).text

    /**
     * 文字与状态点**同一次读**得出（20261028-labui1）：分开读两遍 prefs，两次之间注入侧
     * 恰好上报的话，就会出现「绿点 + 未接线」这种自相矛盾的一行。
     */
    fun presentation(context: Context): Presentation {
        if (me.hyperpods.bridge.service.SystemEnhancementPreferences.paused(context))
            return Presentation(context.getString(R.string.enhancement_paused_title), StatusTone.NEUTRAL)
        val prefs = context.getSharedPreferences(HostWiringHealth.PREFS_NAME, Context.MODE_PRIVATE)
        if (!currentGeneration(context, prefs))
            return Presentation(
                // 2026-11-13：刚装完新模块时，系统设置页里还跑着旧版本（LSPosed 缓存旧 dex）。
                // 那不是"宿主结构变了"，重开一次系统设置页就好——如实说出来。
                if (storedModuleIsOlder(prefs)) context.getString(R.string.host_wiring_module_outdated)
                else context.getString(R.string.host_wiring_never),
                StatusTone.NEUTRAL)
        val time = HostEvidenceTime.read(context, prefs, "")
            ?: return Presentation(
                // 2026-11-13：重启后旧证据会整体作废（这是对的），但把「还没复核」说成
                // 「宿主结构可能变了」会让用户去查一个没坏的东西。分开说：
                // 上一次证据来自**别的开机** → 重启后待复核；否则才怀疑宿主结构。
                if (evidenceFromAnotherBoot(context, prefs)) context.getString(R.string.host_wiring_reboot_pending)
                else context.getString(R.string.host_wiring_never),
                StatusTone.NEUTRAL)
        val wired = prefs.getBoolean(HostWiringHealth.KEY_WIRED, false)
        val gated = prefs.getString(HostWiringHealth.KEY_DETAIL, "") == "gated"
        val storedFingerprint = prefs.getString(HostWiringHealth.KEY_FINGERPRINT, "").orEmpty()
        val fingerprintChanged =
            storedFingerprint.isNotBlank() && storedFingerprint != android.os.Build.FINGERPRINT
        val state = HostWiringHealth.state(wired, time.observed, time.now, gated, fingerprintChanged)
        // App 自己已解锁却收到 gated：多半是注入进程读了被强行停止的旧 App（M2）。
        val appUnlocked = state == HostWiringHealth.State.GATED
        val tone = tone(state, wired, fingerprintChanged, appUnlocked)
        if (state == HostWiringHealth.State.NEVER) {
            return Presentation(context.getString(R.string.host_wiring_never), tone)
        }
        val now = System.currentTimeMillis()
        val relative = DateUtils.getRelativeTimeSpanString(now - time.age, now, DateUtils.MINUTE_IN_MILLIS)
        val text = when (state) {
            HostWiringHealth.State.PAUSED -> context.getString(R.string.enhancement_paused_title)
            HostWiringHealth.State.NEVER -> context.getString(R.string.host_wiring_never)
            HostWiringHealth.State.OK -> context.getString(R.string.host_wiring_ok_fmt, relative)
            HostWiringHealth.State.DEGRADED ->
                context.getString(R.string.host_wiring_degraded_fmt, relative)
            HostWiringHealth.State.GATED -> context.getString(gatedTextRes(appUnlocked))
            HostWiringHealth.State.STALE -> when {
                fingerprintChanged -> context.getString(R.string.host_wiring_updated_fmt, relative)
                // OI-K176/L4：上一次本来就是「未接线」时，别把 STALE 洗成中性灰。
                wired -> context.getString(R.string.host_wiring_stale_ok_fmt, relative)
                else -> context.getString(R.string.host_wiring_stale_bad_fmt, relative)
            }
        }
        return Presentation(text, tone)
    }

    /**
     * 状态点的颜色。**绿只给「刚确认接上」**：旧记录（STALE）、从没检测过（NEVER）、
     * 未激活（GATED）都不是"确认正常"，一律灰 —— 不拿「没坏的证据」冒充「好的证据」。
     * 橙给用户真要去处理的：确认未接线、上一次就未接线、或 App 已解锁注入侧却读不到授权。
     */
    internal fun tone(
        state: HostWiringHealth.State,
        wired: Boolean,
        fingerprintChanged: Boolean,
        appUnlocked: Boolean
    ): StatusTone = when (state) {
        HostWiringHealth.State.OK -> StatusTone.OK
        HostWiringHealth.State.DEGRADED -> StatusTone.ATTENTION
        HostWiringHealth.State.GATED -> if (appUnlocked) StatusTone.ATTENTION else StatusTone.NEUTRAL
        // 系统更新后旧记录整体作废（L5），无论上次是好是坏都只能说「未复核」。
        HostWiringHealth.State.STALE ->
            if (!fingerprintChanged && !wired) StatusTone.ATTENTION else StatusTone.NEUTRAL
        HostWiringHealth.State.NEVER, HostWiringHealth.State.PAUSED -> StatusTone.NEUTRAL
    }

    data class Presentation(val text: CharSequence, val tone: StatusTone)

    private fun currentGeneration(context: Context, prefs: android.content.SharedPreferences): Boolean =
        prefs.getLong(HostWiringHealth.KEY_ENHANCEMENT_GENERATION, 0L) ==
            me.hyperpods.bridge.service.SystemEnhancementPreferences.generation(context) &&
            HostCapabilityEvidence.legacyVersionsMatch(context, prefs) &&
            me.hyperpods.bridge.SystemHostIdentity.uid(context, "com.android.settings") >= 0

    /** 上次接线证据来自更早的一次开机（重启后还没复核过），而不是从没上报过。 */
    private fun evidenceFromAnotherBoot(context: Context, prefs: android.content.SharedPreferences): Boolean {
        val stored = prefs.getInt("observation_boot", -1)
        val current = runCatching {
            android.provider.Settings.Global.getInt(
                context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1)
        }.getOrDefault(-1)
        return stored > 0 && current > 0 && stored != current
    }

    /** 接线证据带着的模块版本不是当前正在运行的版本（装完新包后设置页还用着旧 dex）。 */
    private fun storedModuleIsOlder(prefs: android.content.SharedPreferences): Boolean {
        val stored = prefs.getString(HostWiringHealth.KEY_MODULE, null) ?: return false
        return stored != me.hyperpods.bridge.service.HostEvidenceReport.MODULE_IDENTITY
    }
}
