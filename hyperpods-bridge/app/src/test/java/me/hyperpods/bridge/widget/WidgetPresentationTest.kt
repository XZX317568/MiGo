package me.hyperpods.bridge.widget

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A killed control service must not leave the desktop widget showing yesterday's percentages.
 */
class WidgetPresentationTest {

    private val now = 1_000_000_000L

    @Test fun supportedIdentityRequiresAnEarbudNumberAndANonzeroBoundAddress() {
        assertTrue(WidgetPresentation.hasSupportedIdentity(" a3049 ", " aa:bb:cc:dd:ee:ff "))
        for (address in listOf("", " ", "00:00:00:00:00:00", "AA:BB", "AA-BB-CC-DD-EE-FF", "GG:BB:CC:DD:EE:FF")) {
            assertFalse(address, WidgetPresentation.hasSupportedIdentity("A3049", address))
        }
        for (model in listOf("", "A2096", "A3184", "A1914", "A2968", "unknown")) {
            assertFalse(model, WidgetPresentation.hasSupportedIdentity(model, "00:11:22:33:44:55"))
        }
    }

    @Test
    fun aFreshSnapshotFromAConnectedDeviceShowsLevels() {
        assertTrue(WidgetPresentation.showLevels(connected = true, updatedMs = now - 60_000L, nowMs = now))
    }

    @Test
    fun theSnapshotIsStillUsableExactlyAtTheStaleThreshold() {
        assertTrue(
            WidgetPresentation.showLevels(
                connected = true,
                updatedMs = now - WidgetPresentation.STALE_AFTER_MS,
                nowMs = now
            )
        )
    }

    @Test
    fun oneMillisecondOlderThanTheThresholdIsStale() {
        assertFalse(
            WidgetPresentation.showLevels(
                connected = true,
                updatedMs = now - WidgetPresentation.STALE_AFTER_MS - 1,
                nowMs = now
            )
        )
    }

    @Test
    fun aDisconnectedSnapshotNeverShowsLevels() {
        assertFalse(WidgetPresentation.showLevels(connected = false, updatedMs = now, nowMs = now))
    }

    @Test
    fun anUnwrittenSnapshotNeverShowsLevels() {
        assertFalse(WidgetPresentation.showLevels(connected = true, updatedMs = 0L, nowMs = now))
    }

    /**
     * 手机时钟被回拨（或快照时间戳来自一次错误的系统时间）时，年龄变成负数。
     * 若只写下界比较，`ageMs <= STALE_AFTER_MS` 恒真 —— 陈旧读数会永久冒充最新，
     * 小部件既不会画空环，模式磁贴也不会翻成「未连接」。
     */
    @Test
    fun aSnapshotStampedFarInTheFutureIsNotFresh() {
        assertFalse(
            WidgetPresentation.showLevels(
                connected = true,
                updatedMs = now + WidgetPresentation.STALE_AFTER_MS,
                nowMs = now
            )
        )
    }

    @Test
    fun aSmallNegativeAgeWithinTheClockToleranceStaysFresh() {
        assertTrue(
            WidgetPresentation.showLevels(
                connected = true,
                updatedMs = now + WidgetPresentation.CLOCK_TOLERANCE_MS,
                nowMs = now
            )
        )
    }

    @Test
    fun aFreshSystemLinkMaySayStandby() {
        assertTrue(WidgetPresentation.showStandby(fresh = true, systemLinkUp = true))
    }

    @Test
    fun aStaleSystemLinkMustNotSayStandby() {
        assertFalse(WidgetPresentation.showStandby(fresh = false, systemLinkUp = true))
    }
}
