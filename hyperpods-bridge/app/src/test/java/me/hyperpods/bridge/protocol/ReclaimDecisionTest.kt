package me.hyperpods.bridge.protocol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自动抢回音频的判据回归（挑刺第 3 轮）。
 *
 * 修的是：`autoReclaimAllowed`（"让出音频后静默 3 秒"）在 `MediaActions` 里**声明并赋值但从不读取**
 * → 双设备场景下对端（iPad）正在起播的第一下会被本机自动抢回踢掉，而代码注释声称这个保护已存在。
 */
class ReclaimDecisionTest {

    /**
     * 一个"音乐上升沿、对端确实持有音频、刚好可以抢回"的基线场景，各用例只改需要改的位。
     *
     * `peerOccupiesAudio` 默认 true：自动抢回的唯一正当理由是「耳机回报对端正放着音」。
     */
    private fun decide(
        isActive: Boolean = true,
        hasMusicOrMovie: Boolean = true,
        pausedWhileTakingOver: Boolean = false,
        lastKnownIsMusicActive: Boolean? = false,
        peerOccupiesAudio: Boolean = true,
        autoReclaimAllowed: Boolean = true,
    ) = ReclaimDecision.shouldAutoReclaim(
        isActive, hasMusicOrMovie, pausedWhileTakingOver,
        lastKnownIsMusicActive, peerOccupiesAudio, autoReclaimAllowed,
    )

    @Test
    fun `a rising music edge reclaims when the peer holds the audio`() {
        assertTrue(decide())
    }

    /**
     * 本轮的修复点：对端没占着耳机时不许自动抢回。
     *
     * 复现的就是「刷短视频每次换片都弹正在切回」：本机持续在放、耳机没被对端占用，
     * 每个换片上升沿都发起一次 reclaim，于是超级岛白闪、A2DP 白停起一次。
     */
    @Test
    fun `no reclaim when the peer does not hold the audio`() {
        assertFalse(
            "本地已经在放、对端没占用时，抢回是无操作，只会白弹一次正在切回",
            decide(peerOccupiesAudio = false),
        )
        // 没有持有证据时，即使静默窗已过、是干净的上升沿，也必须保持安静。
        assertFalse(decide(peerOccupiesAudio = false, lastKnownIsMusicActive = null, autoReclaimAllowed = true))
    }

    /** 对端在放（用户确实想在本机接着听）→ 允许抢回，行为与旧逻辑一致。 */
    @Test
    fun `a peer holding the audio still allows an automatic reclaim`() {
        assertTrue(decide(peerOccupiesAudio = true, autoReclaimAllowed = true))
    }

    /** 本轮的修复点：静默窗没过就不许自动抢回。 */
    @Test
    fun `the yield settle window blocks an automatic reclaim`() {
        assertFalse(
            "刚让出音频、静默窗未过时必须闭嘴，否则会踢掉对端正准备起播的第一下",
            decide(autoReclaimAllowed = false),
        )
    }

    /** 静默窗即使在对端持有音频时也生效 —— 原先 `|| peerOwns` 会把它短路掉，这正是 bug。 */
    @Test
    fun `the settle window still blocks even when the peer owns the audio`() {
        assertFalse(
            "peerOwns=true 是「让出后」的常态，不能让短路把它变成恒真",
            decide(peerOccupiesAudio = true, autoReclaimAllowed = false),
        )
        // 同场景但静默窗已过 → 应放行（用户回到本机放音乐，该抢回来）。
        assertTrue(decide(peerOccupiesAudio = true, autoReclaimAllowed = true))
    }

    @Test
    fun `no reclaim while a takeover is already in flight`() {
        assertFalse(decide(pausedWhileTakingOver = true))
    }

    @Test
    fun `no reclaim without active music or for non-music sessions`() {
        assertFalse(decide(isActive = false))
        assertFalse(decide(hasMusicOrMovie = false))
    }

    /** 只有上升沿算数：同一拍的重复回调（UI/状态刷新）不得授权抢回。 */
    @Test
    fun `only a fresh edge reclaims, not a repeated callback`() {
        assertFalse("lastKnown=true 表示这一拍不是新的播放开始", decide(lastKnownIsMusicActive = true))
        assertTrue("lastKnown=false/null 都算上升沿", decide(lastKnownIsMusicActive = null))
    }

    /** 穷尽：静默窗是最后一道闸，任何其它位为真都不能绕过它。 */
    @Test
    fun `the settle window is the final gate across all other flag combinations`() {
        for (peer in listOf(false, true)) {
            for (edge in listOf(false, true, null)) {
                val allowed = decide(
                    peerOccupiesAudio = peer,
                    lastKnownIsMusicActive = edge,
                    autoReclaimAllowed = false,
                )
                assertFalse(
                    "peer=$peer edge=$edge 时静默窗未过仍不得抢回",
                    allowed,
                )
            }
        }
    }

    /** 穷尽：没有对端持有的证据时，任何其它位为真都不构成抢回的理由。 */
    @Test
    fun `the peer holding the audio is required across all other flag combinations`() {
        for (edge in listOf(false, true, null)) {
            for (takingOver in listOf(false, true)) {
                for (settle in listOf(false, true)) {
                    val allowed = decide(
                        peerOccupiesAudio = false,
                        lastKnownIsMusicActive = edge,
                        pausedWhileTakingOver = takingOver,
                        autoReclaimAllowed = settle,
                    )
                    assertFalse(
                        "edge=$edge takingOver=$takingOver settle=$settle 时没有对端持有证据不得抢回",
                        allowed,
                    )
                }
            }
        }
    }
}
