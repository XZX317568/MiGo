package me.hyperpods.bridge.service

import org.junit.Assert.*
import org.junit.Test
import me.hyperpods.bridge.protocol.ListeningModeReadback
import me.hyperpods.bridge.protocol.ListeningModeReadbackTracker

class NoiseModeSchedulerTest {
    private val sent = mutableListOf<Int>()
    private val scheduler = NoiseModeScheduler()
    private val reports = ListeningModeReadbackTracker()
    private fun readback(mode: Int = 0, sequence: Long = 0, session: Long = 1) =
        ListeningModeReadback(session, sequence, 0, mode + 1, mode)
    private fun tick(time: Long, connected: Boolean = true, confirmed: Int? = null, succeeds: Boolean = true) {
        confirmed?.let { reports.record(1, it + 1, time) }
        scheduler.advance(time, connected, reports.snapshot(1)) { sent.add(it); succeeds }
    }

    @Test fun singleTapGoesOutAfterTheDebounceWindowOnly() {
        scheduler.request(1, 0)
        tick(449)
        assertTrue(sent.isEmpty())
        tick(450)
        assertEquals(listOf(1), sent)
        tick(500, confirmed = 1)
        assertNull(scheduler.pendingMode)
        tick(900)
        assertEquals(listOf(1), sent)
    }

    /** The reported bug: a fast burst used to walk the headset through every intermediate mode. */
    @Test fun burstOfTwentyTapsSendsOnlyTheFinalChoice() {
        repeat(20) { i -> scheduler.request(i % 4, i * 90L); tick(i * 90L) }
        assertTrue("nothing may be sent while the taps keep coming", sent.isEmpty())
        tick(19 * 90L + 699)
        assertTrue(sent.isEmpty())
        tick(19 * 90L + 700)
        assertEquals(listOf(3), sent)
    }

    /** Taps about 0.4s apart used to each go out, so the headset stepped through three modes. */
    @Test fun tapsDuringTheQuietWindowAreFoldedIntoTheFinalChoice() {
        scheduler.request(1, 0)
        tick(450)
        assertEquals(listOf(1), sent)
        scheduler.request(2, 500)
        scheduler.request(3, 700)
        tick(1399)
        assertEquals(listOf(1), sent)
        tick(1400)
        assertEquals(listOf(1, 3), sent)
    }

    @Test fun tapsFarApartStayIndependent() {
        scheduler.request(1, 0)
        tick(450)
        tick(600, confirmed = 1)
        scheduler.request(2, 3000)
        tick(3450)
        assertEquals(listOf(1, 2), sent)
    }

    @Test fun tapAfterTheQuietWindowUsesTheFreshWindow() {
        scheduler.request(1, 0)
        tick(450)
        assertEquals(listOf(1), sent)
        scheduler.request(2, 600)
        tick(1349)
        assertEquals(listOf(1), sent)
        tick(1350)
        assertEquals(listOf(1, 2), sent)
    }

    @Test fun newerRequestSurvivesAnOlderAck() {
        scheduler.request(1, 0)
        tick(450)
        scheduler.request(2, 1400)
        tick(1900)
        assertEquals(listOf(1, 2), sent)
        tick(2000, confirmed = 1)
        assertEquals(2, scheduler.pendingMode)
        tick(2200, confirmed = 2)
        assertNull(scheduler.pendingMode)
    }

    /**
     * A tap made while the buds are away is dropped, not held for the reconnect. Replaying it after
     * reconnect would apply a superseded choice the user has already moved past.
     */
    @Test fun coldStartDropsRequestsMadeWhileDisconnected() {
        scheduler.request(1, 0)
        tick(450, connected = false)
        tick(900, connected = false)
        scheduler.request(2, 1000)
        tick(1500, connected = false)
        tick(1600)
        assertTrue("nothing may be replayed after reconnect", sent.isEmpty())
        assertNull(scheduler.pendingMode)
    }

    @Test fun writeFailureAndAckTimeoutClearPending() {
        scheduler.request(1, 0)
        tick(450, succeeds = false)
        assertNull(scheduler.pendingMode)
        assertTrue(scheduler.failure)
        scheduler.request(2, 1000)
        tick(1450)
        tick(5450, confirmed = 1)
        assertNull(scheduler.pendingMode)
        assertTrue(scheduler.failure)
        assertEquals(listOf(1, 2), sent)
    }

    /**
     * The link drops before the ack lands. The intent is cleared (main-plan "safe1"), so the write is
     * not replayed once the buds come back.
     */
    @Test fun disconnectDuringWriteDropsTheRequestInsteadOfReplaying() {
        scheduler.request(1, 0)
        scheduler.advance(450, true, reports.snapshot(1)) { sent.add(it); true }
        assertEquals(listOf(1), sent)
        tick(600, connected = false)
        assertNull(scheduler.pendingMode)
        assertFalse(scheduler.failure)
        tick(1200)
        tick(9000)
        assertEquals(listOf(1), sent)
    }

    /** A write rejected while the link was dropping is spent too — one attempt, no replay. */
    @Test fun writeRejectedDuringADropIsNotReplayed() {
        scheduler.request(1, 0)
        scheduler.advance(450, true, readback(), connectedAfterSend = { false }) { sent.add(it); false }
        assertNull(scheduler.pendingMode)
        assertFalse(scheduler.failure)
        tick(900)
        assertEquals(listOf(1), sent)
    }

    @Test fun destructionCancelsUnsentRequest() {
        scheduler.request(1, 0)
        scheduler.clear()
        tick(5000)
        assertTrue(sent.isEmpty())
    }

    // --------------------------------------------------------------------------------------------
    // Field regression: on a real device HyperPods Bridge kept flipping between two modes after a
    // fast burst of Settings taps. The evidence trace (docs/mode-loop-evidence/before-log.txt) shows
    // 22 taps collapsing into 5 service writes, one per settled burst, so the scheduler is not the
    // loop source. These tests pin the contract and the one hazard that could still join a fight:
    // re-writing a mode. Nothing here may ever write an intent twice.
    // --------------------------------------------------------------------------------------------

    /**
     * Exactly the service's configuration, including the (now ignored) maxRetries it passes.
     *
     * 2026-10-21：`debounceMs` 从构造器删除 —— 它那条分支恒不可达（soloPending = !burst，
     * when 已覆盖两种情况），所以服务侧传的 1000ms 从来没生效过；真正决定首击延迟的是 soloMs。
     */
    private fun serviceConfig() = NoiseModeScheduler(
        soloMs = 120L,
        burstMs = 1000L,
        burstGapMs = 1500L,
        quietMs = 1200L,
        maxRetries = 2
    )

    /**
     * 2026-10-15 用户反馈"切模式比以前慢"：服务侧首个意图本来要等 debounce(1000ms) 才发。
     * 现在孤立单点只等 soloMs(120ms) —— 点一下就该立刻换，不该为"可能还有下一击"付一秒。
     */
    @Test fun isolatedTapOnDeviceConfigGoesOutAlmostImmediately() {
        val events = mutableListOf<Pair<Long, Int>>()
        val s = serviceConfig()
        s.request(1, 0)
        var now = 0L
        while (now <= 5_000L) {
            s.advance(now, true, readback()) { events.add(now to it); true }
            now += 60L
        }
        assertEquals("孤立单点应在 120ms 宽限后立刻发出（旧配置是 1000ms）", listOf(120L to 1), events)
    }

    /**
     * 反向：单点变快**不许**把连点保护放开 —— 两下间隔很短时，仍然一个写都不许有，
     * 只有用户停下来的那个模式会被写一次（modefix1 的现场回归就是这条）。
     */
    @Test fun twoQuickTapsStillWriteNothingUntilTheUserStops() {
        val events = mutableListOf<Pair<Long, Int>>()
        val s = serviceConfig()
        s.request(1, 0)
        s.request(3, 300)
        var now = 0L
        while (now <= 5_000L) {
            s.advance(now, true, readback()) { events.add(now to it); true }
            now += 60L
        }
        assertEquals("连点只能写用户停下的那一个模式", listOf(1320L to 3), events)
    }

    /** Mirrors the reported burst: taps ~0.7s apart, then the user stops. */
    @Test fun rapidBurstOnDeviceConfigWritesOnlyTheFinalModeOnce() {
        val events = mutableListOf<Pair<Long, Int>>()
        val s = serviceConfig()
        listOf(0L to 0, 700L to 0, 1500L to 3, 2200L to 1, 2900L to 2, 3600L to 0, 4300L to 3)
            .forEach { (t, m) -> s.request(m, t) }
        var now = 0L
        while (now <= 40_000L) {
            s.advance(now, true, readback()) { events.add(now to it); true }
            now += 120L
        }
        // Every intermediate mode is folded away; exactly one write, of the mode the user stopped on.
        assertEquals(listOf(5400L to 3), events)
    }

    /**
     * The readback is asynchronous and, under Conversation Awareness or a peer/stem restore,
     * legitimately sits on a different mode. Even with maxRetries configured, a missing readback must
     * be reported, not turned into a re-assert that races the protocol layer's own re-assert.
     */
    @Test fun laggingReadbackIsReportedNotResentEvenWithRetriesConfigured() {
        val events = mutableListOf<Long>()
        val s = serviceConfig()
        s.request(3, 0)
        var now = 0L
        while (now <= 30_000L) {
            s.advance(now, true, readback()) { events.add(now); true } // no new readback
            now += 120L
        }
        assertEquals("a readback timeout must never re-assert the tap", 1, events.size)
        assertTrue(s.failure)
        assertNull(s.pendingMode)
    }

    /** An externally driven mode change must be accepted, not fought with another write. */
    @Test fun externalModeChangeIsNotFoughtWithAResend() {
        val events = mutableListOf<Long>()
        val s = serviceConfig()
        s.request(3, 0)
        var now = 0L
        while (now <= 30_000L) {
            val confirmed = if (now < 2_000L) 0 else 2 // peer / CA holds the buds on Transparency
            s.advance(now, true, readback(confirmed, if (now < 2_000L) 0 else 1)) { events.add(now); true }
            now += 120L
        }
        assertEquals(1, events.size)
        assertNull(s.pendingMode)
    }

    /** A write rejected by the backend is attempted once and dropped — never replayed. */
    @Test fun rejectedWriteIsNotReplayedEvenWithRetriesConfigured() {
        val attempts = mutableListOf<Long>()
        val s = serviceConfig()
        s.request(3, 0)
        var now = 0L
        while (now <= 20_000L) {
            s.advance(now, true, readback()) { attempts.add(now); false } // every write is rejected
            now += 120L
        }
        assertEquals("one attempt per intent, no replay", 1, attempts.size)
        assertNull(s.pendingMode)
        assertTrue(s.failure)
    }

    /** With no fresh tap, the scheduler can never produce a second write on its own. */
    @Test fun schedulerNeverWritesWithoutAFreshRequest() {
        val events = mutableListOf<Long>()
        val s = serviceConfig()
        s.request(3, 0)
        var now = 0L
        while (now <= 60_000L) {
            s.advance(now, true, readback()) { events.add(now); true }
            now += 120L
        }
        assertEquals("no new request -> no self-generated write loop", 1, events.size)
    }

    /** Consecutive writes are never closer than the quiet window, however the requests alternate. */
    @Test fun consecutiveWritesAreNeverCloserThanTheQuietWindow() {
        val events = mutableListOf<Pair<Long, Int>>()
        scheduler.request(1, 0)
        scheduler.advance(450, true, readback()) { events.add(450L to it); true }
        assertEquals(listOf(450L to 1), events)
        // A different mode arrives while the first write's quiet window is still open.
        scheduler.request(2, 500)
        scheduler.advance(1349, true, readback()) { events.add(1349L to it); true }
        assertEquals("must wait out the quiet window", listOf(450L to 1), events)
        scheduler.advance(1350, true, readback()) { events.add(1350L to it); true }
        assertEquals(listOf(450L to 1, 1350L to 2), events)
        assertTrue(events[1].first - events[0].first >= 900L)
    }

    /** clear() fully resets the scheduler, including the failure flag. */
    @Test fun clearResetsFailureFlag() {
        scheduler.request(1, 0)
        tick(450, succeeds = false)
        assertTrue(scheduler.failure)
        scheduler.clear()
        assertFalse(scheduler.failure)
        assertNull(scheduler.pendingMode)
    }

    @Test fun matchingCachedValueCannotConfirmANewWrite() {
        val cached = readback(3, sequence = 7)
        scheduler.request(3, 0)
        scheduler.advance(450, true, cached) { sent.add(it); true }
        scheduler.advance(600, true, cached) { fail("must not resend"); false }
        assertEquals(3, scheduler.pendingMode)
        scheduler.advance(4450, true, cached) { fail("must not resend"); false }
        assertEquals("expired_no_new_report", scheduler.diagnostic.phase)
        assertTrue(scheduler.failure)
        assertEquals(listOf(3), sent)
    }

    @Test fun newSameValueReportCanConfirmAfterWrite() {
        scheduler.request(3, 0)
        scheduler.advance(450, true, readback(3, 7)) { true }
        scheduler.advance(600, true, readback(3, 8)) { fail("must not resend"); false }
        assertNull(scheduler.pendingMode)
        assertEquals("observed_match", scheduler.diagnostic.phase)
        assertFalse(scheduler.failure)
    }

    @Test fun mismatchingFreshReportHasADifferentTimeoutReason() {
        scheduler.request(3, 0)
        scheduler.advance(450, true, readback(2, 7)) { true }
        scheduler.advance(4450, true, readback(2, 8)) { fail("must not resend"); false }
        assertEquals("expired_mismatch", scheduler.diagnostic.phase)
        assertEquals(7L, scheduler.diagnostic.baseline?.sequence)
        assertEquals(8L, scheduler.diagnostic.latest.sequence)
    }

    @Test fun newSessionCannotConfirmAnOldIntentEvenWithSameMode() {
        scheduler.request(3, 0)
        scheduler.advance(450, true, readback(2, 7, session = 1)) { true }
        scheduler.advance(600, true, readback(3, 8, session = 2)) { fail("must not resend"); false }
        assertEquals("session_changed", scheduler.diagnostic.phase)
        assertNull(scheduler.pendingMode)
        assertFalse(scheduler.failure)
    }

    @Test fun failedWriteAndFreshIntentHaveDistinctDiagnosticGenerations() {
        scheduler.request(3, 0)
        scheduler.advance(450, true, readback()) { false }
        assertEquals("send_failed", scheduler.diagnostic.phase)
        val first = scheduler.diagnostic.generation
        scheduler.request(2, 1000)
        assertEquals(first + 1, scheduler.diagnostic.generation)
        assertEquals("queued", scheduler.diagnostic.phase)
        assertNull(scheduler.diagnostic.attemptedAtMs)
    }
}
