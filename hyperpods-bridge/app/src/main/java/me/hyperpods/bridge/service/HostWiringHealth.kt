package me.hyperpods.bridge.service

/**
 * 宿主「接线健康」的纯判据（OI-K167）。
 *
 * 背景：注入进程 `com.android.settings` 里跑起来了（日志有 installed），但宿主改类名/插件 dex 过期时
 * `FeatureUiInjector` 的 fragment / wear 钩子一个都没接上 —— 页面看起来正常，其实增强全没了。
 * 这条判据只回答一件事：**最近一次上报是否新鲜、上报里说接上没有**。
 *
 * 不 import Android 类：状态机是纯函数，JVM 单测覆盖；prefs 名字与 key 也放这里，服务与 App 共用。
 */
internal object HostWiringHealth {
    const val PREFS_NAME = "hyperpods_host_wiring"
    const val KEY_WIRED = "wired"
    const val KEY_ENHANCEMENT_GENERATION = "enhancement_generation"
    const val KEY_AT = "at_ms"
    const val KEY_DETAIL = "detail"
    /** OTA 后旧记录失效（OI-K176/L5）：上报时一起存 Build.FINGERPRINT。 */
    const val KEY_FINGERPRINT = "fingerprint"
    const val KEY_MODULE = "module"
    const val KEY_HOST_VERSION = "host_version"

    /** 超过一天没有新的上报，就不再声称「正常」——用户可能很久没打开过系统设置页。 */
    const val STALE_MS = 24L * 60L * 60L * 1000L
    const val MAX_DETAIL = 120

    enum class State { NEVER, OK, DEGRADED, GATED, STALE, PAUSED }

    /**
     * @param wired 注入侧最后一次上报里，页面注入链是否真的接上（fragment hook 装上了）
     * @param atMs 上报时间；0 = 从未上报
     * @param nowMs 当前时间（测试可注入）
     */
    fun state(
        wired: Boolean,
        atMs: Long,
        nowMs: Long,
        gated: Boolean = false,
        fingerprintChanged: Boolean = false
    ): State {
        if (atMs <= 0L) return State.NEVER
        // 时间倒错（用户改过系统时间）时不判 STALE：宁可显示上一次的真值，也不要凭空吓人。
        if (nowMs > atMs && nowMs - atMs > STALE_MS) return State.STALE
        // OTA/换 ROM 后旧记录不再可信（OI-K176/L5）：不能拿升级前的「正常」继续装绿灯。
        if (fingerprintChanged) return State.STALE
        // 授权闸门关闭 = 增强本来就不该注入：这是第三种状态，不能算「未接线」（错误归因到 ROM）。
        if (gated) return State.GATED
        return if (wired) State.OK else State.DEGRADED
    }

    /** 两条证据任一成立即算接上（纯函数，便于 JVM 直测；OI-K167 复核 M3 的回退守卫）。 */
    fun wired(fragmentWired: Boolean, pageInjected: Boolean): Boolean = fragmentWired || pageInjected

    /** 上报的 detail 只用于诊断：截断，避免一个异常带一长串类名把 prefs 撑大。 */
    fun truncateDetail(raw: String): String = raw.trim().take(MAX_DETAIL)

    /**
     * 诊断页可展示的 detail（OI-K176/L7）：`gated` 是状态哨兵不是诊断文本，空串也不展示。
     * 只读诊断用途，不参与任何状态判定。
     */
    fun detailForDisplay(raw: String): String? {
        val text = truncateDetail(raw)
        return text.takeIf { it.isNotEmpty() && it != "gated" }
    }
}

/**
 * 两次上报之间的节流/状态变更策略（OI-K167）。
 *
 * 60 秒内同一状态不重复打 Binder；但**状态变了要立刻报** —— 否则页面刚恢复时先报的
 * 「未接线」会一直挂到下一分钟内，用户看到的是假红。
 */
internal object HostWiringReportPolicy {
    const val MIN_INTERVAL_MS = 60_000L

    fun shouldSend(lastAtMs: Long, lastOk: Boolean?, nowMs: Long, ok: Boolean): Boolean =
        lastOk != ok || nowMs - lastAtMs >= MIN_INTERVAL_MS
}
