package me.hyperpods.bridge.ui

/**
 * 均衡器拖动的**写入节流**（2026-10-20 审查 S2-13，纯逻辑、不 import Android 类）。
 *
 * 缺陷原形：曲线的 `onBandChanged` 每次整数台阶变化就回调一次，而回调一路走到
 * `MainActivity.writeEq` —— 那里**每次**都要
 * `sessionToken()`（1 次 Binder）+ `readEqSnapshot()`（4 次 Binder）+ `setCustomEq`（1 次）
 * ≈ **7 次主线程同步 Binder**。从 0 拖到 100 就是 ~700 次跨进程往返，
 * 拖动跟手感直接崩掉。同页的强度滑杆早用"松手/防抖才写"的队列修过同一个病，EQ 漏了。
 *
 * 现在的口径（与 [IosRow] 的滑杆一致）：
 *   · 拖动按整数更新曲线，不按每台阶写设备；
 *   · 过程中最多每 [THROTTLE_MS] 提交一次（避免长按拖动完全没有中间反馈）；
 *   · 抬手（ACTION_UP）**立刻**提交变更的最终值；取消不追加提交。
 *
 * 2026-10-21：删掉了从未被调用、也无法生效的 `withinSettle()` / `SETTLE_MS` ——
 * 拖动间隙的 `THROTTLE_MS`(250ms) 本来就大于它想要的 120ms 冷却，写进去也是死代码，
 * 而 KDoc 却宣称有这层防抖（文档与实现不符也是缺陷）。
 *
 * 这里只放"什么时候该写"的判据；真正的 Binder 调用由调用方执行。
 */
internal class EqWriteThrottle(
    private val throttleMs: Long = THROTTLE_MS
) {

    private var lastSubmitAtMs = Long.MIN_VALUE / 2

    /**
     * 拖动过程中是否该提交一次。
     *
     * @param nowMs 当前时刻（`SystemClock.elapsedRealtime()`）
     * @param values 当前三档值
     * @param lastSubmitted 上一次提交出去的值（null = 本次拖动还没提交过）
     * @return true = 调用方现在就该写一次
     */
    fun shouldSubmitWhileDragging(nowMs: Long, values: IntArray, lastSubmitted: IntArray?): Boolean {
        if (lastSubmitted != null && lastSubmitted.contentEquals(values)) return false
        return nowMs - lastSubmitAtMs >= throttleMs
    }

    /** 抬手时是否该提交（值没变就不必再写）。 */
    fun shouldSubmitOnRelease(lastSubmitted: IntArray?, values: IntArray): Boolean =
        lastSubmitted == null || !lastSubmitted.contentEquals(values)

    /** 记一次提交时刻（调用方在真正写完以后调）。 */
    fun markSubmitted(nowMs: Long) {
        lastSubmitAtMs = nowMs
    }

    /** 页面切走 / 设备换代时复位，避免把上一页的时间戳带进来。 */
    fun reset() {
        lastSubmitAtMs = Long.MIN_VALUE / 2
    }

    companion object {
        /** 拖动过程中的最大提交频率（约 4 次/秒，够看到中间反馈，又不至于卡住 UI 线程）。 */
        const val THROTTLE_MS = 250L
    }
}
