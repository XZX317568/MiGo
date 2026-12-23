package me.hyperpods.bridge.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 只数减少就暂停；增加只数仅提供恢复机会，无人佩戴后的恢复权限由会话撤销。
 * 盒子里的 `0x00` 靠充电锁、未知电量和短暂稳定确认挡住，瞬时误报不算戴上。
 */
class EarWearPolicyTest {

    @Test fun `current charging is out evidence for every possible wear byte`() {
        for (raw in 0..255) {
            assertTrue(EarWearPolicy.confirmedOut(EarWearPolicy.Bud(raw = raw.toByte()), charging = true))
        }
        assertTrue(EarWearPolicy.confirmedOut(EarWearPolicy.Bud(), charging = true))
    }

    @Test fun `missing unknown or insertion without case evidence is not confirmed removal`() {
        for (raw in listOf<Byte?>(null, 0, 0xFF.toByte())) {
            assertFalse(EarWearPolicy.confirmedOut(EarWearPolicy.Bud(raw = raw)))
        }
    }

    @Test
    fun `zero means in the ear and other values mean out`() {
        assertTrue(EarWearPolicy.inEar(0x00, charging = false))
        assertFalse("0x01 是过渡态（正在摘）", EarWearPolicy.inEar(0x01, charging = false))
        assertFalse(EarWearPolicy.inEar(0x02, charging = false))
    }

    @Test
    fun `a bud that is charging is never considered worn`() {
        assertFalse(
            "盒里那只也会报 0x00，但在充电就不可能戴着",
            EarWearPolicy.inEar(0x00, charging = true)
        )
    }

    @Test
    fun `removing one bud pauses and putting it back resumes`() {
        assertEquals(EarWearPolicy.Action.PAUSE, EarWearPolicy.action(prevWorn = 2, worn = 1))
        assertEquals(EarWearPolicy.Action.PAUSE, EarWearPolicy.action(prevWorn = 1, worn = 0))
        assertEquals(EarWearPolicy.Action.PAUSE, EarWearPolicy.action(prevWorn = 2, worn = 0))
        assertEquals(EarWearPolicy.Action.RESUME, EarWearPolicy.action(prevWorn = 1, worn = 2))
        assertEquals(EarWearPolicy.Action.RESUME, EarWearPolicy.action(prevWorn = 0, worn = 1))
        assertEquals(EarWearPolicy.Action.RESUME, EarWearPolicy.action(prevWorn = 0, worn = 2))
        assertEquals(EarWearPolicy.Action.NONE, EarWearPolicy.action(prevWorn = 1, worn = 1))
        assertEquals(EarWearPolicy.Action.NONE, EarWearPolicy.action(prevWorn = 0, worn = 0))
    }

    @Test
    fun `responsive timing keeps a pause before release margin`() {
        assertEquals(250L, EarWearPolicy.DEBOUNCE_MS)
        assertEquals(400L, EarWearPolicy.WORN_DWELL_MS)
        assertEquals(500L, EarWearPolicy.OUTPUT_RELEASE_DELAY_MS)
        assertTrue(EarWearPolicy.OUTPUT_RELEASE_DELAY_MS > EarWearPolicy.DEBOUNCE_MS)
    }

    @Test
    fun `wear becomes eligible exactly at the short dwell boundary`() {
        val candidate = EarWearPolicy.step(EarWearPolicy.Bud(), 0, false, true, 100L)
        assertFalse(EarWearPolicy.wornNow(candidate, 499L))
        assertTrue(EarWearPolicy.wornNow(candidate, 500L))
        assertTrue(EarWearPolicy.step(candidate, 0, false, true, 500L).worn)
    }

    @Test
    fun `a short false insertion ending before the boundary never becomes worn`() {
        val candidate = EarWearPolicy.step(EarWearPolicy.Bud(), 0, false, true, 100L)
        val removed = EarWearPolicy.step(candidate, 2, false, true, 499L)
        assertFalse(EarWearPolicy.wornNow(removed, 1_000L))
        assertNull(removed.candidateSinceMs)
    }

    @Test
    fun `a bud reporting in-ear while charging is never worn`() {
        var bud = EarWearPolicy.step(EarWearPolicy.Bud(), 0x00, charging = true, chargingKnown = true, nowMs = 0L)
        bud = EarWearPolicy.step(bud, 0x00, charging = true, chargingKnown = true, nowMs = 5_000L)
        assertFalse(bud.worn)
        assertTrue(bud.caseLatched)
        assertNull(bud.candidateSinceMs)
    }

    @Test
    fun `charging bit dropping while raw stays in-ear keeps the case latch`() {
        val bud = EarWearPolicy.step(EarWearPolicy.Bud(), 0x00, charging = true, chargingKnown = true, nowMs = 0L)
        val dropped = EarWearPolicy.onCharging(bud, charging = false, chargingKnown = true, nowMs = 4_000L)
        assertTrue(dropped.caseLatched)
        assertFalse(dropped.worn)
        assertEquals(EarWearPolicy.Action.NONE, edge(dropped, 0x00, charging = false, nowMs = 4_000L).second)
    }

    @Test
    fun `in-ear before any battery reading does not arm and a later charge does not pause`() {
        val (unknown, first) = edge(
            EarWearPolicy.Bud(), 0x00, charging = false, chargingKnown = false, nowMs = 0L,
        )
        assertFalse(unknown.worn)
        assertNull(unknown.candidateSinceMs)
        assertEquals(EarWearPolicy.Action.NONE, first)
        val (stillUnknown, stillOut) = edge(
            unknown, 0x00, charging = false, chargingKnown = false, nowMs = 10_000L,
        )
        assertFalse(stillUnknown.worn)
        assertEquals(EarWearPolicy.Action.NONE, stillOut)
        val (_, left) = edge(unknown, 0x02, charging = false, chargingKnown = false, nowMs = 200L)
        assertEquals(EarWearPolicy.Action.NONE, left)
        val (latched, action) = edge(unknown, 0x00, charging = true, chargingKnown = true, nowMs = 300L)
        assertTrue(latched.caseLatched)
        assertFalse(latched.worn)
        assertEquals(EarWearPolicy.Action.NONE, action)
    }

    @Test
    fun `one in-ear packet followed by out does not pause`() {
        val (bud, action) = edge(EarWearPolicy.Bud(), 0x00, charging = false, nowMs = 0L)
        assertFalse(bud.worn)
        assertEquals(EarWearPolicy.Action.NONE, action)
        val (_, left) = edge(bud, 0x02, charging = false, nowMs = 200L)
        assertEquals(EarWearPolicy.Action.NONE, left)
    }

    @Test
    fun `charging before the dwell cancels the candidate`() {
        val (started, _) = edge(EarWearPolicy.Bud(), 0x00, charging = false, nowMs = 0L)
        val (latched, action) = edge(started, 0x00, charging = true, nowMs = EarWearPolicy.WORN_DWELL_MS - 1)
        assertTrue(latched.caseLatched)
        assertFalse(latched.worn)
        assertEquals(EarWearPolicy.Action.NONE, action)
    }

    @Test
    fun `leaving the case then staying in-ear for the dwell counts as worn`() {
        val latched = EarWearPolicy.step(
            EarWearPolicy.Bud(), 0x00, charging = true, chargingKnown = true, nowMs = 0L,
        )
        val (unlocked, _) = edge(latched, 0x02, charging = false, nowMs = 100L)
        assertFalse(unlocked.caseLatched)
        val (candidate, stillOut) = edge(unlocked, 0x00, charging = false, nowMs = 200L)
        assertEquals(EarWearPolicy.Action.NONE, stillOut)
        assertFalse(candidate.worn)
        val (worn, resumed) = edge(candidate, 0x00, charging = false, nowMs = 200L + EarWearPolicy.WORN_DWELL_MS)
        assertTrue(worn.worn)
        assertEquals(EarWearPolicy.Action.RESUME, resumed)
    }

    @Test
    fun `removing one worn bud pauses and putting it back resumes after the dwell`() {
        var left = wear(EarWearPolicy.Bud(), at = 0L)
        var right = wear(EarWearPolicy.Bud(), at = 0L)
        val oneOut = pair(left, right, leftRaw = 0x02, rightRaw = 0x00, nowMs = 5_000L)
        left = oneOut.first
        right = oneOut.second
        assertEquals("摘一只就暂停", EarWearPolicy.Action.PAUSE, oneOut.third)
        assertFalse(left.worn)
        assertTrue(right.worn)
        val returned = pair(left, right, leftRaw = 0x00, rightRaw = 0x00, nowMs = 5_200L)
        assertEquals("刚放回的这一包还不算戴上", EarWearPolicy.Action.NONE, returned.third)
        assertFalse(returned.first.worn)
        val stable = pair(
            returned.first, returned.second,
            leftRaw = 0x00, rightRaw = 0x00,
            nowMs = 5_200L + EarWearPolicy.WORN_DWELL_MS,
        )
        assertTrue(stable.first.worn)
        assertEquals(EarWearPolicy.Action.RESUME, stable.third)
    }

    @Test
    fun `both out then one returning resumes only after the dwell`() {
        val left = wear(EarWearPolicy.Bud(), at = 0L)
        val right = wear(EarWearPolicy.Bud(), at = 0L)
        val bothOut = pair(left, right, leftRaw = 0x02, rightRaw = 0x02, nowMs = 5_000L)
        assertEquals(EarWearPolicy.Action.PAUSE, bothOut.third)
        val back = pair(bothOut.first, bothOut.second, leftRaw = 0x00, rightRaw = 0x02, nowMs = 5_100L)
        assertFalse(back.first.worn)
        assertEquals(EarWearPolicy.Action.NONE, back.third)
        val stable = pair(
            back.first, back.second,
            leftRaw = 0x00, rightRaw = 0x02,
            nowMs = 5_100L + EarWearPolicy.WORN_DWELL_MS,
        )
        assertTrue(stable.first.worn)
        assertEquals(EarWearPolicy.Action.RESUME, stable.third)
    }

    @Test
    fun `already in-ear at connect pauses when one leaves after the dwell`() {
        val seeded = pair(
            EarWearPolicy.Bud(), EarWearPolicy.Bud(),
            leftRaw = 0x00, rightRaw = 0x00,
            nowMs = 0L,
        )
        assertEquals(EarWearPolicy.Action.NONE, seeded.third)
        assertFalse(seeded.first.worn)
        val removeAt = EarWearPolicy.WORN_DWELL_MS
        assertTrue(EarWearPolicy.wornNow(seeded.first, removeAt))
        val oneOut = pair(
            seeded.first, seeded.second,
            leftRaw = 0x02, rightRaw = 0x00,
            nowMs = removeAt,
        )
        assertEquals("连上时已经戴着，满确认窗口后摘一只就暂停", EarWearPolicy.Action.PAUSE, oneOut.third)
        assertTrue(oneOut.second.worn)
    }

    @Test
    fun `a removal before the dwell is not a pause`() {
        val (candidate, _) = edge(EarWearPolicy.Bud(), 0x00, charging = false, nowMs = 0L)
        assertFalse(EarWearPolicy.wornNow(candidate, EarWearPolicy.WORN_DWELL_MS - 1))
        val (_, action) = edge(candidate, 0x02, charging = false, nowMs = EarWearPolicy.WORN_DWELL_MS - 1)
        assertEquals(EarWearPolicy.Action.NONE, action)
    }

    @Test
    fun `transitional out is still covered by the pause debounce`() {
        val worn = wear(EarWearPolicy.Bud(), at = 0L)
        val (_, action) = edge(worn, 0x01, charging = false, nowMs = 5_000L)
        assertEquals("0x01 结束戴上，暂停仍交给短防抖窗口", EarWearPolicy.Action.PAUSE, action)
    }

    @Test
    fun `the bud that stays in does not cancel a one-bud removal`() {
        val stayed = wear(EarWearPolicy.Bud(), at = 0L)
        val left = EarWearPolicy.step(EarWearPolicy.Bud(), 0x02, charging = false, chargingKnown = true, nowMs = 5_000L)
        assertFalse(EarWearPolicy.cancelsPendingPause(inEar = false, bud = left))
        assertFalse(
            "留在耳朵里的那只不是刚放回来",
            EarWearPolicy.cancelsPendingPause(inEar = true, bud = stayed),
        )
        val returning = EarWearPolicy.step(left, 0x00, charging = false, chargingKnown = true, nowMs = 5_100L)
        assertTrue(EarWearPolicy.cancelsPendingPause(inEar = true, bud = returning))
        val latched = EarWearPolicy.step(
            EarWearPolicy.Bud(), 0x00, charging = true, chargingKnown = true, nowMs = 0L,
        )
        val flickered = EarWearPolicy.onCharging(latched, charging = false, chargingKnown = true, nowMs = 50L)
        assertFalse(EarWearPolicy.cancelsPendingPause(inEar = true, bud = flickered))
    }

    @Test
    fun `a single in-ear packet does not clear the user hold`() {
        val (bud, _) = edge(EarWearPolicy.Bud(), 0x00, charging = false, nowMs = 0L)
        assertFalse(bud.worn)
        assertTrue(EarWearPolicy.nextHold(held = true, woreAgain = false, userResumed = false))
    }

    @Test
    fun `user resume suppresses later fake removals until a bud is worn again`() {
        var held = EarWearPolicy.nextHold(held = false, woreAgain = false, userResumed = true)
        assertTrue(held)
        assertEquals(
            EarWearPolicy.Action.NONE,
            EarWearPolicy.mediaAction(prevWorn = 1, worn = 0, userHoldingPlayback = held),
        )
        held = EarWearPolicy.nextHold(held, woreAgain = true, userResumed = false)
        assertFalse("真戴上之后放开", held)
        assertEquals(
            EarWearPolicy.Action.PAUSE,
            EarWearPolicy.mediaAction(prevWorn = 1, worn = 0, userHoldingPlayback = held),
        )
    }

    @Test
    fun `continuing with one bud still in suppresses removing the remaining bud`() {
        var held = EarWearPolicy.nextHold(held = false, woreAgain = false, userResumed = true)
        held = EarWearPolicy.nextHold(held, woreAgain = false, userResumed = false)
        assertTrue("留在耳朵里的那只不是一次新的戴上", held)
        assertEquals(EarWearPolicy.Action.NONE, EarWearPolicy.mediaAction(1, 0, held))
        held = EarWearPolicy.nextHold(held, woreAgain = true, userResumed = false)
        assertFalse(held)
        assertEquals(EarWearPolicy.Action.PAUSE, EarWearPolicy.mediaAction(1, 0, held))
    }

    @Test
    fun `our own play key is not a user resume`() {
        assertFalse(
            EarWearPolicy.userResumedPlayback(
                pausedByUs = true,
                musicActive = true,
                wasActive = false,
                fromOurKey = true,
            )
        )
        assertTrue(
            EarWearPolicy.userResumedPlayback(
                pausedByUs = true,
                musicActive = true,
                wasActive = false,
                fromOurKey = false,
            )
        )
        assertFalse(
            EarWearPolicy.userResumedPlayback(
                pausedByUs = true,
                musicActive = true,
                wasActive = true,
                fromOurKey = false,
            )
        )
    }

    @Test
    fun `charging with no ear packet does not invent a wear state`() {
        val fresh = EarWearPolicy.Bud()
        assertEquals(fresh, EarWearPolicy.onCharging(fresh, charging = true, chargingKnown = true, nowMs = 1_000L))
    }

    @Test
    fun `losing the battery reading does not drop a wear that was already accepted`() {
        val worn = wear(EarWearPolicy.Bud(), at = 0L)
        val kept = EarWearPolicy.onCharging(worn, charging = false, chargingKnown = false, nowMs = 5_000L)
        assertTrue(kept.worn)
        assertEquals(
            EarWearPolicy.Action.NONE,
            edge(kept, 0x00, charging = false, chargingKnown = false, nowMs = 5_000L).second,
        )
    }

    private fun wear(bud: EarWearPolicy.Bud, at: Long): EarWearPolicy.Bud {
        val (started, _) = edge(bud, 0x00, charging = false, nowMs = at)
        val (worn, action) = edge(started, 0x00, charging = false, nowMs = at + EarWearPolicy.WORN_DWELL_MS)
        assertEquals(EarWearPolicy.Action.RESUME, action)
        assertTrue(worn.worn)
        return worn
    }

    private fun pair(
        left: EarWearPolicy.Bud,
        right: EarWearPolicy.Bud,
        leftRaw: Byte,
        rightRaw: Byte,
        chargingLeft: Boolean = false,
        chargingRight: Boolean = false,
        nowMs: Long,
    ): Triple<EarWearPolicy.Bud, EarWearPolicy.Bud, EarWearPolicy.Action> {
        val endLeft = EarWearPolicy.streakEnding(left, leftRaw, chargingLeft)
        val endRight = EarWearPolicy.streakEnding(right, rightRaw, chargingRight)
        val latent = endLeft || endRight
        val prev = (if (EarWearPolicy.wornForEdge(left, nowMs, latent)) 1 else 0) +
            (if (EarWearPolicy.wornForEdge(right, nowMs, latent)) 1 else 0)
        val nextLeft = EarWearPolicy.step(left, leftRaw, chargingLeft, chargingKnown = true, nowMs)
        val nextRight = EarWearPolicy.step(right, rightRaw, chargingRight, chargingKnown = true, nowMs)
        val now = (if (nextLeft.worn) 1 else 0) + (if (nextRight.worn) 1 else 0)
        return Triple(nextLeft, nextRight, EarWearPolicy.action(prev, now))
    }

    private fun edge(
        bud: EarWearPolicy.Bud,
        raw: Byte,
        charging: Boolean,
        chargingKnown: Boolean = true,
        nowMs: Long,
    ): Pair<EarWearPolicy.Bud, EarWearPolicy.Action> {
        val ending = EarWearPolicy.streakEnding(bud, raw, charging)
        val prev = if (EarWearPolicy.wornForEdge(bud, nowMs, countLatent = ending)) 1 else 0
        val next = EarWearPolicy.step(bud, raw, charging, chargingKnown, nowMs)
        val now = if (next.worn) 1 else 0
        return next to EarWearPolicy.action(prev, now)
    }
}
