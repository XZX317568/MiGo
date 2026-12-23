package me.hyperpods.bridge.service

/**
 * 前台服务（FGS）健康判据（2026-10-20 审查 OI-K72，纯逻辑、不 import Android 类）。
 *
 * **缺陷原形**：`AirPodsControlService.startAsForeground()` 失败时只有
 * `Log.e` + `stopSelf()` —— 用户侧表现是「常驻通知没了、控制全没了」，
 * 而 App 里**没有任何一处**能显示"前台服务起不来"。这正是本项目最怕的
 * 「静默失效」族：功能坏了，界面上看不出来，只能靠 adb 才知道。
 *
 * 最常见的真实原因是 `BLUETOOTH_CONNECT` 运行时权限没授予
 * （targetSdk 35 + `connectedDevice` 类型的前台服务必须要它），
 * 所以这条要接到「连接与排障」自检卡上（`DailyReadiness`），和蓝牙权限那一行并列。
 *
 * 为什么需要"时间窗"而不是简单的"失败过就红"：失败标记是**持久化**的，
 * 一次很久以前的失败（比如用户当时还没授权、后来授权了但服务没重启过）
 * 不该在今天继续把卡片判红。判据只看"最近一次失败是否比最近一次成功更新、且不太旧"。
 */
internal object ForegroundServiceHealth {

    /** 失败标记超过这个时长就不再作为"当前状态"的依据。 */
    const val STALE_FAILURE_MS = 6L * 60 * 60 * 1000

    // ── 持久化位置（写方 = AirPodsControlService，读方 = ui/DailyReadiness）──────────
    // 单独一个小 prefs 文件，不塞进协议层的 hyperpods_settings：
    // 这两个时间戳是**服务健康**，不是用户设置，混在一起以后没人知道能不能删。
    const val PREFS_NAME = "hyperpods_fgs_health"

    /** 最近一次成功进入前台的墙钟时间。 */
    const val KEY_OK_AT = "fgs_ok_at"

    /** 最近一次 startForeground 失败的墙钟时间。 */
    const val KEY_FAILED_AT = "fgs_failed_at"

    /**
     * @param lastFailureAtMs 最近一次 `startForeground` 失败的墙钟时间；`<= 0` 表示从未失败
     * @param lastSuccessAtMs 最近一次成功的墙钟时间；`<= 0` 表示从未成功过
     * @param nowMs           当前墙钟时间
     * @return true = 认为前台服务是健康的（不该在自检卡上报红）
     */
    fun isHealthy(lastFailureAtMs: Long, lastSuccessAtMs: Long, nowMs: Long): Boolean {
        // 从未失败过 → 健康。
        if (lastFailureAtMs <= 0L) return true
        // 成功发生在失败之后（或同一时刻）→ 已恢复。
        if (lastSuccessAtMs >= lastFailureAtMs) return true
        // 时钟往回跳过（用户改时间 / 时区）：delta 为负说明这条记录不可信，
        // 宁可不说谎报红，也不要拿一条时间倒错的记录去判"服务坏了"。
        val age = nowMs - lastFailureAtMs
        if (age < 0L) return true
        // 失败记录太旧 → 不作为当前依据。
        if (age > STALE_FAILURE_MS) return true
        return false
    }
}
