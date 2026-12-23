package me.hyperpods.bridge.widget

import java.time.Clock
import me.hyperpods.bridge.protocol.AirPodsModels

/**
 * Whether the desktop widget may show the stored levels.
 *
 * The snapshot lives in a file written by the control service. Once that process is gone — killed
 * by the ROM, Bluetooth off, phone rebooted — nothing rewrites the file, so a widget that trusted
 * `connected` alone kept showing yesterday's percentages forever. Identity and reading age must
 * both be checked before a retained compatibility widget presents a cached supported device.
 */
internal object WidgetPresentation {
    /** Shared wall-clock boundary for file timestamps, rendering and one-shot expiry. */
    @Volatile internal var clock: Clock = Clock.systemUTC()
    /**
     * Long enough to survive the service's own 10 s repeat and an overnight screen-off stretch
     * (the service refreshes the snapshot when the screen comes on), short enough that a stale
     * reading never poses as the current one.
     */
    const val STALE_AFTER_MS = me.hyperpods.bridge.protocol.BatteryFreshness.STALE_AFTER_MS

    /**
     * 时钟回拨 / 快照时间戳落在未来时，`nowMs - updatedMs` 会是负数 —— 只写下界比较的话它**永远**
     * 小于等于阈值，于是一份陈旧读数会长期冒充当前读数（这正是本类要防的事）。
     * 正常写入只可能比读侧早（同一台机器），所以负年龄宽限 [CLOCK_TOLERANCE_MS] 之外一律按过期处理。
     */
    const val CLOCK_TOLERANCE_MS = me.hyperpods.bridge.protocol.BatteryFreshness.CLOCK_TOLERANCE_MS

    /** Legacy JSON without a bound, supported earbud identity cannot authorize widget content. */
    fun hasSupportedIdentity(modelNumber: String, deviceAddress: String): Boolean =
        AirPodsModels.isKnown(modelNumber) &&
            me.hyperpods.bridge.protocol.utils.FastBleCrypto.normalizeTrimmedMac(deviceAddress, rejectZero = true) != null

    /** @param updatedMs wall-clock time the service wrote the snapshot (0 = never written) */
    fun showLevels(connected: Boolean, updatedMs: Long, nowMs: Long): Boolean {
        if (!connected || updatedMs <= 0L) return false
        val ageMs = nowMs - updatedMs
        if (ageMs < -CLOCK_TOLERANCE_MS) return false
        return ageMs <= STALE_AFTER_MS
    }

    /** Files carry a same-boot clock; in-memory legacy callers retain the timestamp contract. */
    fun snapshotIsFresh(snapshot: BatterySnapshotStore.Snapshot): Boolean =
        snapshot.elapsedMs?.let {
            me.hyperpods.bridge.protocol.BatteryFreshness.isFresh(
                it, android.os.SystemClock.elapsedRealtime(), clockToleranceMs = 0L)
        } ?: snapshotIsFresh(snapshot.updatedMs)

    /** 快照过期后 systemLinkUp 也是旧的，不能再写成「待命」。 */
    fun showStandby(fresh: Boolean, systemLinkUp: Boolean): Boolean = fresh && systemLinkUp

    /**
     * 快照是否还新鲜（同上口径，自己读墙钟）。
     *
     * 给**不允许用墙钟做判断**的调用方（`ProtocolSession` 有守卫测试禁止出现 `currentTimeMillis`）用：
     * 时间口径集中在这个类里，调用方只传快照时间戳。
     */
    fun snapshotIsFresh(updatedMs: Long, nowMs: Long = clock.millis()): Boolean =
        showLevels(connected = true, updatedMs = updatedMs, nowMs = nowMs)
}
