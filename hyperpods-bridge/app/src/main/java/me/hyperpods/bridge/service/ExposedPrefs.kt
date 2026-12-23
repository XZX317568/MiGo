package me.hyperpods.bridge.service

import android.content.Context
import me.hyperpods.bridge.ModuleContract

/**
 * 允许经 [VendorPrefProvider] 供**其它进程**读取的布尔偏好白名单。
 *
 * 为什么要白名单：注入侧（蓝牙进程 uid 1002）读不到 App 的私有 prefs，而它确实需要知道
 * 用户有没有关掉「双设备」伪装。通道只能读**一个布尔值**，所以这里必须是一张显式清单 ——
 * 否则哪天有人往 prefs 里加了设备名/MAC/序列号，就会顺带被暴露出去。
 */
internal object ExposedPrefs {

    /** 键名 → 缺省值（读不到时用）。 */
    private val exposed = mapOf(
        "vendor_id_spoof" to true,
        // 开盖时弹自定义卡片还是走系统原生面板（蓝牙进程读它，见 AirPodsLidTrigger）
        "custom_lid_popup" to false,
        LidPopupPreferences.FEATURE_ID to false,
        "lid_island_enabled" to true,
        "peer_island_enabled" to true,
        ModuleContract.ENHANCEMENTS_PAUSED_KEY to false
    )

    fun isExposed(key: String): Boolean = exposed.containsKey(key)

    fun defaultFor(key: String): Boolean? = exposed[key]

    fun keys(): Set<String> = exposed.keys

    /** The legacy URI is an alias, not a second switch with its own stored truth. */
    fun value(context: Context, key: String): Boolean? {
        val fallback = defaultFor(key) ?: return null
        return when (key) {
            LidPopupPreferences.FEATURE_ID, LidPopupPreferences.LEGACY_FEATURE_ID ->
                LidPopupPreferences.enabled(context)
            else -> context.getSharedPreferences("hyperpods_session", Context.MODE_PRIVATE)
                .getBoolean(key, fallback)
        }
    }
}
