package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.AirPodsResult

internal class AdaptiveStrengthWriter(
    private val send: (Int) -> Boolean,
    private val save: (Int) -> Unit
) {
    fun write(value: Int, connected: Boolean, ready: Boolean, supported: Boolean): Int {
        if (!connected) return AirPodsResult.ERR_NOT_CONNECTED
        if (!ready) return AirPodsResult.ERR_NOT_READY
        if (!supported) return AirPodsResult.ERR_UNSUPPORTED
        val ui = value.coerceIn(0, 100)
        // 2026-10-15 用户实测：方向与界面标签相反 —— 靠「更多环境声」那头应该**噪音更多**，
        // 靠「更强降噪」那头才是更少噪音。耳机这边 raw 与界面值**同向**（raw 0 = 最多环境声、
        // raw 100 = 最强降噪），所以直接发 ui，不再做 100-ui 的取反。
        if (!runCatching { send(ui) }.getOrDefault(false)) return AirPodsResult.ERR_PROTOCOL
        save(ui)
        return AirPodsResult.OK
    }
}
