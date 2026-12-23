package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.AirPodsResult

/**
 * 提示声音量(tone volume,AACP CHIME_VOLUME 0x1F)与充电盒提示音量(AACP IN_CASE_TONE_VOLUME 0x40)
 * 使用两个独立命令编号，滑杆分别读写各自的设置。
 *
 * 事实(2026-10-12 查明):无障碍页的「提示声音量」原本接到 [ProtocolSession.setInCaseToneVolume],
 * 那个方法同时发 0x40 + 0x1F 并用 `||` 判成功 —— 于是两种设置互相污染、失败也被记成成功。
 *
 * 这里把「该发哪个 opcode」与「什么情况下才落盘」两件事抽成纯逻辑,可脱 Android 单测:
 *   · 提示声音量   → 只 [TONE_CMD](0x1F)
 *   · 充电盒提示音量 → 只 [CASE_CMD](0x40),绝不夹带 0x1F
 *   · 未连接 / 写入失败 → 不落盘,返回失败码
 *   · 音量值一律夹到 0..100
 */
internal class ToneVolumeWriter(
    private val send: (cmdId: Int, value: Int) -> Boolean,
    private val save: (prefKey: String, value: Int) -> Unit
) {

    fun write(prefKey: String, cmdId: Int, value: Int, connected: Boolean): Int {
        if (!connected) return AirPodsResult.ERR_NOT_CONNECTED
        val v = value.coerceIn(MIN, MAX)
        val ok = try {
            send(cmdId, v)
        } catch (_: Throwable) {
            false
        }
        if (!ok) return AirPodsResult.ERR_PROTOCOL
        save(prefKey, v)
        return AirPodsResult.OK
    }

    companion object {
        const val MIN = 0
        const val MAX = 100
    }
}

/**
 * 提示声音量 / 充电盒提示音量各自的线上命令与默认值,集中一处,避免再串线。
 */
internal object ToneVolumeChannels {
    /** 提示声音量(AACP CHIME_VOLUME 0x1F)。 */
    const val TONE_CMD = 0x1F

    /** 充电盒提示音量(AACP IN_CASE_TONE_VOLUME 0x40)。 */
    const val CASE_CMD = 0x40

    /** LibrePods 的提示声音量默认值。 */
    const val DEFAULT_TONE = 75

    /** 旧行为遗留的盒音量默认值(原硬编码 0x50)。 */
    const val DEFAULT_CASE = 80
}
