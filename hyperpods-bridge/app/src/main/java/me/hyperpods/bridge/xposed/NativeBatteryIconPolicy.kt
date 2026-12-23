package me.hyperpods.bridge.xposed

/** The host uses ten rounded-up buckets; unknown slots retain its ordinary full outline. */
internal object NativeBatteryIconPolicy {
    fun drawableName(level: Int, charging: Boolean): String {
        val valid = level in 0..100
        // 0% 必须落 0 这一档：原来 `coerceAtLeast(1)` 把 0 抬成 battery10（一格≈10%），
        // 充电时还画 battery10_charge —— 没电了却画成"还有一格电"，与旁边的 «0%» 直接矛盾。
        val bucket = if (valid) ((level.coerceAtLeast(0) + 9) / 10) * 10 else 100
        return "battery$bucket" + if (valid && charging) "_charge" else ""
    }
}
