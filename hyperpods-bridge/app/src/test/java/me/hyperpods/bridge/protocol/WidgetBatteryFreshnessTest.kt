package me.hyperpods.bridge.protocol

import org.junit.Assert.*
import org.junit.Test

class WidgetBatteryFreshnessTest {
    @Test fun repeatedPublishingDoesNotRenewTheReport() {
        val at = 1_000L
        val ttl = WidgetBatteryFreshness.TTL_MS
        assertEquals(ttl, WidgetBatteryFreshness.remainingMs(at, at))
        assertEquals(1L, WidgetBatteryFreshness.remainingMs(at, at + ttl - 1L))
        assertFalse(WidgetBatteryFreshness.isFresh(at, at + ttl))
        assertFalse(WidgetBatteryFreshness.isFresh(at, at + ttl * 10))
    }

    @Test fun missingAndFutureTimestampsCannotAuthorizeCachedState() {
        assertFalse(WidgetBatteryFreshness.isFresh(0L, 10_000L))
        assertFalse(WidgetBatteryFreshness.isFresh(-1L, 10_000L))
        assertFalse(WidgetBatteryFreshness.isFresh(10_001L, 10_000L))
    }

    @Test fun desktopDeadlineStaysFixedAcrossRepeats() {
        val ttl = WidgetBatteryFreshness.TTL_MS
        val at = 1_000L
        val wall = 1_700_000_000_000L
        assertEquals(wall + ttl, WidgetBatteryFreshness.expiresAtWallMs(at, at, wall))
        assertEquals(wall + ttl, WidgetBatteryFreshness.expiresAtWallMs(at, at + 20_000L, wall + 20_000L))
        assertEquals(0L, WidgetBatteryFreshness.expiresAtWallMs(at, at + ttl, wall + ttl))
    }
}
