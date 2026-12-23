package me.hyperpods.bridge.xposed

import me.hyperpods.bridge.protocol.AirPodsModels
import me.hyperpods.bridge.protocol.WidgetBatteryFreshness
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 读数租约只服务「官方设备电量」的只读展示：它不能变成控制权，也不能活过读数 TTL。
 */
class WidgetFeedLeaseTest {
    private val address = "00:11:22:33:44:55"
    private val now = 10_000_000L
    private val registry = DeviceSupportRegistry(AirPodsModels::isKnown).also {
        it.restore(address, "A3049")
    }

    private fun accept(
        readingAt: Long = now,
        sentAt: Long = now,
        publisher: Long = 1L,
        sequence: Long = 1L,
        model: String = "A3049",
        at: Long = now,
        session: Long = -1L
    ) = registry.acceptFeed(address, model, readingAt, publisher, sequence, sentAt, at, session)

    @Test fun aFreshReportBecomesADisplayLeaseWithoutControlAuthority() {
        assertTrue(accept())
        val lease = registry.feedLease(address, now)
        assertNotNull(lease)
        assertEquals("A3049", lease!!.model)
        assertFalse("a display lease must not look like an admitted control session",
            registry.isActive(address, now))
        assertEquals(-1L, lease.session)
    }

    @Test fun theLeaseEndsExactlyAtTheDesktopTtl() {
        assertTrue(accept())
        assertNotNull(registry.feedLease(address, now + WidgetBatteryFreshness.TTL_MS - 1))
        assertNull(registry.feedLease(address, now + WidgetBatteryFreshness.TTL_MS))
    }

    @Test fun anAlreadyStaleReportIsRefused() {
        assertFalse(accept(readingAt = now - WidgetBatteryFreshness.TTL_MS))
        assertNull(registry.feedLease(address, now))
    }

    @Test fun anOldDeliveryCannotBeReplayed() {
        assertFalse("a delivery older than the control lease is not a current observation",
            accept(sentAt = now - 30_000L, at = now))
        assertTrue("a delivery inside the lease window is accepted",
            accept(sentAt = now - 1_000L, at = now))
    }

    @Test fun aReplayOfAnOlderSequenceIsRefused() {
        assertTrue(accept(sequence = 5L))
        assertFalse(accept(sequence = 5L, readingAt = now - 1_000L))
        assertFalse(accept(sequence = 4L, readingAt = now - 1_000L))
        assertTrue(accept(sequence = 6L, readingAt = now - 1_000L))
    }

    @Test fun anUnknownModelNeverBecomesADisplayLease() {
        assertFalse(accept(model = "ZZZZ"))
        assertNull(registry.feedLease(address, now))
    }

    @Test fun aModelThatDiffersFromTheVerifiedIdentityIsNotDisplayed() {
        assertFalse(accept(model = "A2096"))
        assertNull(registry.feedLease(address, now))
    }

    @Test fun clearingTheFeedEndsTheLease() {
        assertTrue(accept())
        registry.clearFeed(address)
        assertNull(registry.feedLease(address, now))
    }

    @Test fun anInvalidatedDeviceCannotKeepADisplayLease() {
        assertTrue(accept())
        // 解绑/拒绝：身份被删，展示租约必须立刻失效，不能继续画一台不该显示的耳机。
        registry.receive(address, "A3049", 9L, false, true, 1L, 2L, now, now)
        assertNull(registry.feedLease(address, now))
    }

    @Test fun aDelayedClearCannotWithdrawANewerSessionOrSequence() {
        assertTrue(accept(sequence = 4L, session = 7L))
        assertTrue(accept(sequence = 5L, session = 8L))
        assertFalse(registry.clearFeedIfCurrent(address, 1L, 4L, 7L))
        assertFalse(registry.clearFeedIfCurrent(address, 1L, 5L, 7L))
        assertFalse("missing sequence is never an address-only wildcard", registry.clearFeedIfCurrent(address, 1L, -1L, 8L))
        assertNotNull(registry.feedLease(address, now))
        assertTrue(registry.clearFeedIfCurrent(address, 1L, 5L, 8L))
        assertNull(registry.feedLease(address, now))
    }

    @Test fun aClearIsIdempotentForBothReceiversButItsReportCannotResurrect() {
        assertTrue(accept(sequence = 5L, session = 7L))
        assertTrue(registry.clearFeedIfCurrent(address, 1L, 5L, 7L))
        assertTrue("the second host has the same revocation decision", registry.clearFeedIfCurrent(address, 1L, 5L, 7L))
        assertFalse(accept(sequence = 5L, session = 7L))
        assertFalse(accept(sequence = 4L, session = 7L))
        assertTrue(accept(sequence = 6L, session = 7L))
        assertFalse(registry.clearFeedIfCurrent(address, 1L, 5L, 7L))
        assertNotNull(registry.feedLease(address, now))
    }

    @Test fun aReadOnlyPublicationHasAnExactSessionFenceToo() {
        assertTrue(accept(sequence = 5L))
        assertFalse("a former control session cannot clear an unscoped read-only publication",
            registry.clearFeedIfCurrent(address, 1L, 5L, 7L))
        assertTrue(registry.clearFeedIfCurrent(address, 1L, 5L, -1L))
        assertTrue(accept(sequence = 6L, session = 7L))
        assertFalse(registry.clearFeedIfCurrent(address, 1L, 6L, -1L))
        assertTrue(registry.clearFeedIfCurrent(address, 1L, 6L, 7L))
    }

    @Test fun onePublicationCannotChangeItsSessionOnDuplicateDelivery() {
        assertTrue(accept(sequence = 5L, session = 7L))
        assertTrue(accept(sequence = 5L, session = 7L))
        assertFalse(accept(sequence = 5L, session = 8L))
        assertEquals(7L, registry.feedIdentities().getValue(address).session)
    }

    @Test fun anOlderSessionCannotGainAReadOnlyLeaseAfterReconnect() {
        assertTrue(registry.receive(address, "A3049", 8L, true, false, 1L, 1L, now, now))
        assertFalse(accept(sequence = 6L, session = 7L))
        assertTrue(accept(sequence = 7L, session = 8L))
        assertNotNull(registry.feedLease(address, now))
    }

    @Test fun aNewPublisherDropsTheOldProcessFeed() {
        assertTrue(accept())
        // A different publisher is a restarted app process: its old reading cannot survive.
        registry.receive(address, "A3049", 9L, true, false, 2L, 1L, now, now)
        assertNull(registry.feedLease(address, now))
    }
}
