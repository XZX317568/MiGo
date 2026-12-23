package me.hyperpods.bridge.protocol

/**
 * 播放回调的去抖（纯逻辑、可脱 Android 单测）。
 *
 * 去抖的锚点必须是**上一次真正被处理**的回调。原来 `MediaActions` 写成「间隔内就 return，
 * 但先把时间戳刷新成本次时间」——那是一个**滑动窗口**：只要回调来得比窗口密，窗口就一直
 * 往后滑，一次都不会被处理。播放配置回调恰恰会在切歌/多 App 抢音频时成串到达，
 * 于是「手机上按下播放、把音频从 iPad 抢回来」这条路径在最需要它的时候整段被吞掉
 * （`MediaActions` 里那段 "why does tap play to reclaim audio not always take over" 的
 * 诊断日志问的就是这个）。
 */
internal class PlaybackDebounce(private val windowMs: Long) {

    private var lastAcceptedAtMs = Long.MIN_VALUE / 2

    /** @return true = 这次回调该处理；被忽略的回调**不会**把窗口往后推。 */
    fun accept(nowMs: Long): Boolean {
        if (nowMs - lastAcceptedAtMs < windowMs) return false
        lastAcceptedAtMs = nowMs
        return true
    }

    /** 会话换代时复位，避免把上一会话的时间戳带进来。 */
    fun reset() {
        lastAcceptedAtMs = Long.MIN_VALUE / 2
    }
}