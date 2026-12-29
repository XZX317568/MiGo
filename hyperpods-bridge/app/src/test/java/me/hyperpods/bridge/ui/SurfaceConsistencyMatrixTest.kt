package me.hyperpods.bridge.ui

import me.hyperpods.bridge.R
import me.hyperpods.bridge.protocol.BatteryFreshness
import me.hyperpods.bridge.protocol.LinkState
import me.hyperpods.bridge.protocol.LinkTruth
import me.hyperpods.bridge.protocol.SurfaceVerdict
import me.hyperpods.bridge.service.NotificationFacts
import me.hyperpods.bridge.service.NotificationPresentation
import me.hyperpods.bridge.widget.WidgetPresentation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T1：同一物理状态 → 通知 / App / 组件必须落到同一语义结论（各面文案仍各自决定）。
 * 注入页没有常驻状态行（有意设计），不参与本矩阵。
 * 快捷设置磁贴在 2026-11-13 B1b/D-16 整块取消，也不再是矩阵里的一面。
 */
class SurfaceConsistencyMatrixTest {

    private val now = 10_000_000L

    private fun notificationVerdict(
        connected: Boolean,
        systemLinkUp: Boolean,
        bridgeStarted: Boolean
    ): SurfaceVerdict {
        if (!bridgeStarted) {
            return SurfaceVerdict.BRIDGE_NOT_STARTED
        }
        val state = LinkTruth.of(connected, systemLinkUp)
        val phase = NotificationPresentation.phaseOf(
            systemOnlyLink = state == LinkState.SYSTEM_ONLY,
            connected = connected,
            nowMs = now,
            connectingUntilMs = 0L,
            modeFailureUntilMs = 0L,
            pendingMode = null
        )
        val line = NotificationPresentation.present(
            NotificationFacts(
                connected = connected,
                phase = phase,
                currentModeName = "降噪",
                targetModeName = "",
                left = 88,
                right = 87
            )
        )
        return when (line.textRes) {
            R.string.notification_text_not_started -> SurfaceVerdict.BRIDGE_NOT_STARTED
            R.string.notification_text_system_only -> SurfaceVerdict.STANDBY
            R.string.notification_text_disconnected -> SurfaceVerdict.OFFLINE
            else -> SurfaceVerdict.CONTROL_READY
        }
    }

    private fun appVerdict(connected: Boolean, systemLinkUp: Boolean, bridgeStarted: Boolean): SurfaceVerdict {
        val state = LinkTruth.of(connected, systemLinkUp)
        val res = AppStatusCopy.statusRes(connected, bridgeStarted, state.code())
        return when (res) {
            null -> SurfaceVerdict.CONTROL_READY
            R.string.app_status_bridge_not_started -> SurfaceVerdict.BRIDGE_NOT_STARTED
            R.string.app_status_system_only -> SurfaceVerdict.STANDBY
            else -> SurfaceVerdict.OFFLINE
        }
    }

    private fun widgetVerdict(connected: Boolean, systemLinkUp: Boolean, fresh: Boolean): SurfaceVerdict = when {
        !fresh -> SurfaceVerdict.EXPIRED
        WidgetPresentation.showLevels(connected, now, now) -> SurfaceVerdict.CONTROL_READY
        WidgetPresentation.showStandby(fresh, systemLinkUp) -> SurfaceVerdict.STANDBY
        else -> SurfaceVerdict.OFFLINE
    }

    @Test fun controlReadyIsTheSameOnEverySurface() {
        listOf(notificationVerdict(true, true, true), appVerdict(true, true, true),
            widgetVerdict(true, true, true))
            .forEach { assertEquals(SurfaceVerdict.CONTROL_READY, it) }
    }

    @Test fun standbyIsTheSameOnEverySurface() {
        listOf(notificationVerdict(false, true, true), appVerdict(false, true, true),
            widgetVerdict(false, true, true))
            .forEach { assertEquals(SurfaceVerdict.STANDBY, it) }
    }

    @Test fun offlineIsTheSameOnEverySurface() {
        listOf(notificationVerdict(false, false, true), appVerdict(false, false, true),
            widgetVerdict(false, false, true))
            .forEach { assertEquals(SurfaceVerdict.OFFLINE, it) }
    }

    @Test fun bridgeNotStartedIsSaidTheSameWayWhereItCanBeSaid() {
        assertEquals(SurfaceVerdict.BRIDGE_NOT_STARTED, notificationVerdict(false, false, false))
        assertEquals(SurfaceVerdict.BRIDGE_NOT_STARTED, appVerdict(false, false, false))
    }

    @Test fun unavailableAppLinkObservationDoesNotBecomeOffline() {
        assertEquals(R.string.app_status_unknown,
            AppStatusCopy.statusRes(false, true, LinkStateReadPolicy.UNKNOWN))
    }

    @Test fun expiredSnapshotIsNeverReportedAsControlReady() {
        assertEquals(SurfaceVerdict.EXPIRED, widgetVerdict(true, true, false))
    }

    @Test fun batteryFreshnessUsesTheSameThresholdEverywhere() {
        for (ageMinutes in listOf(0L, 1L, 19L, 20L, 21L, 120L)) {
            val ageMs = ageMinutes * 60_000L
            val widgetFresh = WidgetPresentation.showLevels(true, now - ageMs, now)
            val sharedFresh = BatteryFreshness.isFresh(now - ageMs, now)
            assertEquals("age=$ageMinutes", sharedFresh, widgetFresh)
        }
        assertTrue(WidgetPresentation.STALE_AFTER_MS == BatteryFreshness.STALE_AFTER_MS)
    }
}
