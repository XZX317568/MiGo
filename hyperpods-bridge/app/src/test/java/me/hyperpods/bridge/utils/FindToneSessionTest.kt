package me.hyperpods.bridge.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 纯生命周期回归：证明「一次播放一个令牌」——旧会话 / 旧回调携带的令牌被丢弃，
 * 且 [FindToneSession.end] 只在确实有活动会话时返回 true，从而让资源释放只有一个所有者。
 */
class FindToneSessionTest {

    @Test fun `begin starts a pending session with a fresh non-zero token`() {
        val session = FindToneSession()
        assertFalse(session.isActive())
        assertEquals(FindToneSession.Phase.IDLE, session.phase)

        val token = session.begin()
        assertTrue(token != 0L)
        assertTrue(session.isActive())
        assertEquals(FindToneSession.Phase.PENDING, session.phase)
        assertTrue(session.isCurrent(token))
        assertFalse(session.isCurrent(0L))
    }

    @Test fun `a new session invalidates the previous token`() {
        val session = FindToneSession()
        val first = session.begin()
        val second = session.begin()
        assertTrue(second > first)
        assertFalse(session.isCurrent(first))
        assertTrue(session.isCurrent(second))
    }

    @Test fun `markPlaying only advances the current pending session once`() {
        val session = FindToneSession()
        val token = session.begin()
        assertTrue(session.markPlaying(token))
        assertEquals(FindToneSession.Phase.PLAYING, session.phase)
        // 第二次调用不再算「首次解除静音」，避免重复放声。
        assertFalse(session.markPlaying(token))
    }

    @Test fun `markPlaying rejects stale and idle tokens`() {
        val session = FindToneSession()
        assertFalse(session.markPlaying(0L))
        val stale = session.begin()
        val fresh = session.begin()
        assertFalse(session.markPlaying(stale))
        assertTrue(session.markPlaying(fresh))
    }

    @Test fun `end reports whether a session was actually active so release happens at most once`() {
        val session = FindToneSession()
        assertFalse("idle session must not request a release", session.end())
        session.begin()
        assertTrue("active session owns exactly one release", session.end())
        assertFalse("second end must not release again", session.end())
    }

    @Test fun `end invalidates the token so late callbacks are dropped`() {
        val session = FindToneSession()
        val token = session.begin()
        session.end()
        assertFalse(session.isCurrent(token))
        assertFalse(session.isActive())
        // 旧令牌晚到的回调既不能推进状态，也不能解除静音。
        assertFalse(session.markPlaying(token))
    }

    @Test fun `a session restarted after end gets a newer token than every old one`() {
        val session = FindToneSession()
        val first = session.begin()
        session.end()
        val second = session.begin()
        assertTrue(second > first)
        assertFalse(session.isCurrent(first))
        assertTrue(session.isCurrent(second))
    }

    // ── 原子 identity guard 回归：旧会话回调不得影响新 track ─────────────────────

    @Test fun `accepts requires both the current token and the matching track`() {
        val session = FindToneSession()
        val token = session.begin()
        assertTrue(session.accepts(token, sameTrack = true))
        assertFalse("a different track must be rejected", session.accepts(token, sameTrack = false))
        assertFalse("token 0 is never current", session.accepts(0L, sameTrack = true))
    }

    /** 这正是 TOCTOU 场景：旧回调通过了 identity 校验的「track 相同」那一半。 */
    @Test fun `a callback from an old session is rejected even when the track identity still matches`() {
        val session = FindToneSession()
        val old = session.begin()
        val fresh = session.begin()
        assertFalse("old token must not be accepted after a new session began", session.accepts(old, sameTrack = true))
        assertTrue(session.accepts(fresh, sameTrack = true))
    }

    @Test fun `a stale callback cannot advance or unmute a freshly started session`() {
        val session = FindToneSession()
        val old = session.begin()
        session.markPlaying(old)
        session.end()               // 旧会话停止（释放）
        val fresh = session.begin() // 新会话开始（新的 track / 令牌）
        // 旧回调即便 track identity 相同，也不能推进新会话，更不能解除新 track 的静音。
        assertFalse(session.accepts(old, sameTrack = true))
        assertFalse(session.markPlaying(old))
        assertEquals("new session must stay muted-pending", FindToneSession.Phase.PENDING, session.phase)
        assertTrue(session.accepts(fresh, sameTrack = true))
    }
}