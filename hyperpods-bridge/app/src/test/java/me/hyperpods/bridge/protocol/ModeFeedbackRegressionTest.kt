package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.service.NoiseModeScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/**
 * 2026-10-11 mode-loop regression guard.
 *
 * Evidence: `docs/mode-loop-evidence/before-log.txt` — roughly every 2.8 s, with the user no
 * longer tapping:
 *
 *     RX 0D 03 (transparency) -> "delayed transparency after CA; reasserting 关闭"
 *     -> setNoiseMode(关闭) -> RX 0D 01 -> RX 0D 03 -> ...
 *
 * Three report-driven paths (mismatch reassert, off-reassert, CA restore) each spawned a thread
 * that called setNoiseMode from the reader thread, which reset the request generation/deadline so
 * the throttle could never bite. This test drives the *real* state machine through that exact
 * interleaving and pins the one invariant that stops the loop: a headset report can never start a
 * new request, so the report path cannot write.
 */
class ModeFeedbackRegressionTest {

    private fun machine(timeoutMs: Long = 4000L) =
        NoiseModeStateMachine(pendingTimeoutMs = timeoutMs)

    @Test
    fun offTransparencyCaAndOldAckInterleaveNeverStartsANewGeneration() {
        val m = machine()
        m.setInitial(NoiseMode.NOISE_CANCELLATION)

        // 1) Explicit user tap: 关闭.
        m.request(NoiseMode.OFF, 0)
        m.markSent(0)
        assertEquals(1L, m.generation)

        // 2) Firmware blips into 通透 while the OFF request is pending: stale, ignored.
        assertEquals(NoiseModeStateMachine.Report.STALE, m.onReport(NoiseMode.TRANSPARENCY, 300))
        assertNotNull("a stale report must not release the pending request", m.pending)

        // 3) The ack of our own request lands.
        assertEquals(NoiseModeStateMachine.Report.CONFIRMED, m.onReport(NoiseMode.OFF, 1300))
        assertNull(m.pending)
        assertEquals(NoiseMode.OFF, m.desiredMode)
        assertEquals(NoiseMode.OFF, m.confirmedMode)

        // 4) Delayed 通透 after CA end — no active detection, so adopt the wire truth, no write.
        assertEquals(
            NoiseModeStateMachine.Report.ADOPTED,
            m.onReport(NoiseMode.TRANSPARENCY, 1900)
        )
        assertEquals("do not hide physical changes as fake CA", NoiseMode.TRANSPARENCY, m.displayMode())

        // 5) A genuine headset-originated change (stem / peer) is adopted.
        assertEquals(NoiseModeStateMachine.Report.ADOPTED, m.onReport(NoiseMode.NOISE_CANCELLATION, 2500))
        assertEquals(NoiseMode.NOISE_CANCELLATION, m.confirmedMode)

        // Repeat the log's cycle ten more times. None of it may create a request.
        var t = 3000L
        repeat(10) {
            m.onReport(NoiseMode.TRANSPARENCY, t); t += 1400
            m.onReport(NoiseMode.OFF, t); t += 1400
        }
        assertEquals("reports must never bump the generation", 1L, m.generation)
        assertNull("no report may leave a request pending", m.pending)
        assertEquals("last real headset report is retained", NoiseMode.OFF, m.desiredMode)
    }

    @Test
    fun repeatedOldReportsDoNotExtendTheFixedDeadline() {
        val m = machine(timeoutMs = 4000L)
        m.setInitial(NoiseMode.NOISE_CANCELLATION)
        val pending = m.request(NoiseMode.OFF, 0)
        m.markSent(0)
        assertEquals(4000L, pending.deadline)

        // A storm of old 通透 packets: none may move the deadline.
        for (t in listOf(500L, 1500L, 2500L, 3500L, 3900L)) {
            m.onReport(NoiseMode.TRANSPARENCY, t)
            assertEquals(4000L, m.pending?.deadline)
        }
        assertFalse("still inside the window", m.expirePending(3999L))
        assertTrue("the fixed clock releases it", m.expirePending(4000L))
        assertNull(m.pending)
        // Releasing a request never rewrites the user's intent nor the wire truth.
        assertEquals(NoiseMode.OFF, m.desiredMode)
        assertEquals(NoiseMode.TRANSPARENCY, m.confirmedMode)
        assertEquals(1L, m.generation)

        // A report landing after the deadline is adopted, not treated as a pending match.
        assertEquals(NoiseModeStateMachine.Report.ADOPTED, m.onReport(NoiseMode.NOISE_CANCELLATION, 4200))
        assertEquals(1L, m.generation)
    }

    @Test
    fun linkLossReleasesPendingWithoutFakingAnything() {
        val m = machine()
        m.setInitial(NoiseMode.OFF)
        m.onReport(NoiseMode.OFF, 0)
        m.request(NoiseMode.NOISE_CANCELLATION, 0)
        m.markSent(0)
        m.releasePending()
        assertNull(m.pending)
        assertEquals(NoiseMode.NOISE_CANCELLATION, m.desiredMode)
        assertEquals("confirmed is still whatever the wire last said", NoiseMode.OFF, m.confirmedMode)
    }

    @Test
    fun serviceAndProtocolCannotSustainAReportDrivenWriteLoop() {
        val m = machine()
        m.setInitial(NoiseMode.NOISE_CANCELLATION)
        m.onReport(NoiseMode.NOISE_CANCELLATION, 0)
        val reports = ListeningModeReadbackTracker()
        reports.record(1, NoiseMode.NOISE_CANCELLATION + 1, 0)
        // 2026-10-21：`debounceMs` 是死参数（分支恒不可达），已从构造器删除。
        val scheduler = NoiseModeScheduler(soloMs = 120, maxRetries = 2)
        val writes = mutableListOf<Int>()
        scheduler.request(NoiseMode.OFF, 0)
        for (now in 0L..60_000L step 100L) {
            // Even a stream of CA start/end plus alternating physical mode reports cannot send.
            if (now > 1000L && now % 1400L == 0L) {
                m.onConversationDetection(now % 2800L == 0L)
                m.onReport(if (now % 2800L == 0L) NoiseMode.TRANSPARENCY else NoiseMode.OFF, now)
                reports.record(1, m.confirmedMode + 1, now)
            }
            m.expirePending(now)
            scheduler.advance(now, true, reports.snapshot(1)) { mode ->
                writes += mode
                m.request(mode, now)
                m.markSent(now)
                true
            }
        }
        assertEquals(listOf(NoiseMode.OFF), writes)
        assertEquals(1L, m.generation)
        assertNull(scheduler.pendingMode)
        assertNull(m.pending)
    }

    @Test
    fun rapidBurstFollowedByMissingAckIsAttemptedOnceThenReleased() {
        val m = machine()
        m.setInitial(NoiseMode.NOISE_CANCELLATION)
        val scheduler = NoiseModeScheduler()
        val writes = mutableListOf<Int>()
        for (now in 0L..20_000L step 100L) {
            if (now <= 1900) scheduler.request((now / 100).toInt() % 4, now)
            m.expirePending(now)
            scheduler.advance(now, true, ListeningModeReadback(sessionId = 1)) { mode ->
                writes += mode
                m.request(mode, now)
                m.markSent(now)
                true
            }
        }
        assertEquals(listOf(NoiseMode.ADAPTIVE), writes)
        assertTrue(scheduler.failure)
        assertNull(scheduler.pendingMode)
        assertNull(m.pending)
        assertEquals(-1, m.confirmedMode)
    }

    @Test
    fun reconnectCannotReplayABurstFromThePreviousConnection() {
        val m = machine()
        val scheduler = NoiseModeScheduler()
        val writes = mutableListOf<Int>()
        scheduler.request(NoiseMode.OFF, 0)
        scheduler.request(NoiseMode.ADAPTIVE, 100)
        scheduler.advance(200, false, ListeningModeReadback(sessionId = 1)) { writes += it; true }
        m.disconnect()
        scheduler.advance(10_000, true, ListeningModeReadback(sessionId = 2)) { writes += it; true }
        assertTrue(writes.isEmpty())
        assertNull(scheduler.pendingMode)
        assertNull(m.pending)
    }

    // ── source guards (behaviour is covered above; these only stop the loops from coming back) ──

    private fun protocolSource(): String =
        SourceTree.unit(SourceUnit.PROTOCOL_SESSION)

    /** Body of one function: from its declaration up to the next top-level declaration. */
    private fun body(text: String, decl: String): String {
        val a = text.indexOf(decl)
        assertTrue("declaration not found: " + decl, a >= 0)
        val rest = text.substring(a + decl.length)
        val stops = listOf("\n    private fun ", "\n    fun ", "\n    /**")
            .map { rest.indexOf(it) }.filter { it >= 0 }
        return rest.substring(0, stops.minOrNull() ?: rest.length)
    }

    @Test
    fun reportPathNeverWritesListeningMode() {
        val text = protocolSource()
        for (marker in listOf(
            "HyperPods-mode-reassert",
            "HyperPods-off-reassert",
            "HyperPods-ca-restore",
            "reassert mode after peer override",
            "delayed transparency after CA; reasserting",
            "lastModeReassertAtMs",
            "modeControlHoldUntilMs",
            "status stale transparency ignored"
        )) {
            assertFalse("a report-driven write loop must stay deleted: " + marker, text.contains(marker))
        }
        assertFalse(
            "applyListeningModeFromHeadset must not write",
            body(text, "private fun applyListeningModeFromHeadset(mapped: Int, raw: Int) {")
                .contains("setNoiseMode(")
        )
        assertFalse(
            "CA end must not write",
            body(text, "private fun restorePreferredAfterConversation(status: Int) {")
                .contains("setNoiseMode(")
        )
    }

    @Test
    fun listeningModeIsAppliedFromOneSinglePlace() {
        val text = protocolSource()
        val incoming = body(text, "private fun handleIncoming(packet: ByteArray) {")
        assertFalse(
            "handleIncoming must not re-apply the mode from the status table",
            incoming.contains("applyListeningModeFromHeadset(")
        )
        assertFalse(
            "handleIncoming must not read back the cached LISTENING_MODE value",
            incoming.contains("LISTENING_MODE\n")
        )
        assertEquals(
            "real incoming packets never re-read cached settings; each report uses one callback",
            0,
            incoming.split("getControlCommandStatus(").size - 1
        )
    }
}
