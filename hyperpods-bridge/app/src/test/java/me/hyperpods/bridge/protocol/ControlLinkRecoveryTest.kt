package me.hyperpods.bridge.protocol

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 控制链路恢复的**时间线**回归：把 [ControlConnectionPolicy]、[LinkTruth]、[UiSessionRegistry]
 * 按 ProtocolSession 重连循环的调用顺序串起来，模拟真机上最常见的几段现场。
 *
 * 为什么单测不能只测纯类：真正的坑在顺序与状态衔接上 —— 例如「ACL 掉线时先
 * noteControlDropped 再 observeSystemLink(false)」「前台变化每轮轮询都会重报、只有
 * false→true 才算新授权」「真实链路重连只给有界宽限、不解除用户 cancel」。这些顺序写错，
 * 单类测试全绿、真机仍然一直断着或把用户断开操作抹掉。
 *
 * 2026-10-18 connect1 第二轮之后的行为契约：
 *  - 控制通道掉线 60 s 内、或真实链路 false→true 后 60 s 内 → 自动重开（冷启动/摘戴自愈）；
 *  - 超过宽限 → 空闲待命，界面显示「系统已连接 · 控制待命」而不是「未连接」；
 *  - 连续 5 次失败停手，用户打开界面/播放/点重连才重新开始；
 *  - 让出给对端 / 用户断开后：**链路自己连回来也不算授权**，只有 request / 开界面能解禁。
 *
 * 允许重开控制通道 ≠ 取得媒体权（媒体权由 routing 独立判定），本测试不涉及音频路由。
 */
class ControlLinkRecoveryTest {

    @Before
    fun resetRegistryBeforeTest() {
        UiSessionRegistry.resetForTest()
    }

    @After
    fun resetRegistryAfterTest() {
        // 单例对象跨测试类共享：不清干净会把 inUse 泄漏给别的套件。
        UiSessionRegistry.resetForTest()
    }

    /**
     * 最小时间线：把「真实世界事实」和「状态机输入」分开，避免测试直接改坏内部状态。
     * 与 ProtocolSession.tryConnectLoop 的调用顺序一致：
     * 先 observeInUse → 再 observeSystemLink → 最后 canOpen。
     */
    private class LinkTimeline {
        val policy = ControlConnectionPolicy()
        var systemUp = false
            private set
        var controlConnected = false
            private set

        fun systemLink(up: Boolean, nowMs: Long) {
            systemUp = up
            policy.observeSystemLink(up, nowMs)
        }

        /** 控制通道掉线：socket EOF / ACL 消失都会走到这里。 */
        fun controlDrop(reason: LinkDropReason, nowMs: Long) {
            controlConnected = false
            policy.noteControlDropped(reason, nowMs)
        }

        fun controlSuccess(nowMs: Long) {
            controlConnected = true
            policy.noteAttemptSucceeded(nowMs)
        }

        fun attemptFailed(nowMs: Long) = policy.noteAttemptFailed(nowMs)

        fun uiVisible(visible: Boolean, nowMs: Long) = policy.observeInUse(visible, nowMs)

        /** 与 ProtocolSession 一致：inUse 由「本地播放 || 本模块界面在前台」实时算出来。 */
        fun canOpen(nowMs: Long, playback: Boolean = false): Boolean = policy.canOpen(
            multiDevice = true,
            localPlayback = playback,
            nowMs = nowMs
        )

        /** 与 AirPodsControlService.refreshLinkState 同一判据。 */
        fun state(): LinkState = LinkTruth.of(controlConnected, systemUp)
    }

    @Test
    fun `摘下再戴上：ACL 掉线后 60 秒内回来，控制通道自动重开`() {
        val t = LinkTimeline()
        t.systemLink(true, 0L)
        t.controlSuccess(0L)
        assertEquals("控制通道在线时界面才可以说'已连接'", LinkState.CONTROL_READY, t.state())

        // 用户摘下耳机：先看到控制通道死掉，随后 ACL 也没了（真实顺序）。
        t.controlDrop(LinkDropReason.SYSTEM_LINK_LOST, 10_000L)
        t.systemLink(false, 10_000L)
        assertEquals(
            "ACL 也不在时才是真正的未连接（OFFLINE）：不能把两种情况混成一句'未连接'",
            LinkState.OFFLINE,
            t.state()
        )

        // 30 秒后戴回去：ACL 真实 false→true（linkUp 宽限也从这一刻起算）。
        t.systemLink(true, 40_000L)
        assertEquals(
            "控制通道还没开好，但 ACL 在 → 只能显示 SYSTEM_ONLY（系统已连接·控制待命），不是 OFFLINE",
            LinkState.SYSTEM_ONLY,
            t.state()
        )
        assertTrue(
            "掉线才 30 秒（< 60 s 宽限）+ 真实重连：应主动重开；否则用户看到的就是'戴上了还一直断着'",
            t.canOpen(40_000L)
        )

        t.controlSuccess(45_000L)
        assertEquals("重开后三态回到 CONTROL_READY", LinkState.CONTROL_READY, t.state())
    }

    @Test
    fun `蓝牙进程重建冷启动：ACL 已在时靠 linkUp 宽限自己把控制通道接回来`() {
        val t = LinkTimeline()
        // 冷启动：先观察到不在，然后再真实连上（多设备模式、无播放、无前台）。
        t.systemLink(false, 0L)
        t.systemLink(true, 5_000L)
        assertEquals(
            "控制通道还没开，但 ACL 在 → SYSTEM_ONLY，界面不能写'未连接'",
            LinkState.SYSTEM_ONLY,
            t.state()
        )
        assertTrue(
            "冷启动/蓝牙进程重建是旧实现 20 s 窗口覆盖的场景：现在靠 linkUp 宽限自恢复",
            t.canOpen(5_000L)
        )
        assertTrue("linkUp 宽限 60 秒是闭区间", t.canOpen(65_000L))
        assertFalse(
            "60_001 ms 后回落到空闲待命：宽限有界，不能变成常开",
            t.canOpen(65_001L)
        )

        t.controlSuccess(66_000L)
        assertEquals(LinkState.CONTROL_READY, t.state())
    }

    @Test
    fun `掉线超过 60 秒保持空闲待命，用户打开界面才立刻恢复`() {
        val t = LinkTimeline()
        t.systemLink(true, 0L)
        t.controlDrop(LinkDropReason.CONTROL_EOF, 10_000L)
        assertTrue("刚掉线先允许重开", t.canOpen(10_001L))
        assertFalse(
            "65 秒后宽限过期：不能再每轮唤醒盒里的耳机（电量/发热代价）",
            t.canOpen(75_000L)
        )
        assertEquals(
            "宽限过期不等于未连接：ACL 还在，界面必须显示 SYSTEM_ONLY",
            LinkState.SYSTEM_ONLY,
            t.state()
        )

        // 用户打开 App / 系统设置页：界面 +1，循环下一轮观察到 inUse。
        UiSessionRegistry.onSurfaceVisible()
        t.uiVisible(true, 80_000L)
        assertTrue(
            "用户正看着界面（电量/模式就是他要的），必须立刻拉回控制通道 —— 否则等于页面假死",
            t.canOpen(80_000L)
        )

        t.controlSuccess(83_000L)
        assertEquals(LinkState.CONTROL_READY, t.state())

        UiSessionRegistry.onSurfaceHidden()
        t.uiVisible(false, 90_000L)
        assertFalse("关掉界面后不再有'在用'状态", UiSessionRegistry.isAnySurfaceVisible())
    }

    @Test
    fun `空闲恢复连续 5 次失败停手，用户再开界面即解除`() {
        val t = LinkTimeline()
        t.systemLink(true, 0L)
        t.controlDrop(LinkDropReason.CONTROL_EOF, 1_000L)

        repeat(5) { i ->
            val now = 2_000L + i * 1_000L
            assertTrue("第 ${i + 1} 次尝试前仍在 60 秒宽限内，应允许", t.canOpen(now))
            t.attemptFailed(now)
        }
        assertTrue(
            "连续 5 次失败 → 停手，不再唤醒盒里的耳机（否则后台会一直耗电）",
            t.policy.isRecoveryStopped()
        )
        assertFalse("停手后即使宽限未过也不许开", t.canOpen(8_000L))
        assertEquals(
            "停手时三态仍是 SYSTEM_ONLY：用户看到'系统已连接'，而不是'未连接'",
            LinkState.SYSTEM_ONLY,
            t.state()
        )

        // 用户重新打开界面：这是新授权，必须立刻解除停手。
        UiSessionRegistry.onSurfaceVisible()
        t.uiVisible(true, 9_000L)
        assertFalse(
            "打开界面=新授权，必须解除停手；否则页面显示'重连'但点了没反应",
            t.policy.isRecoveryStopped()
        )
        assertTrue("前台允许重试", t.canOpen(9_000L))

        t.controlSuccess(12_000L)
        assertEquals(LinkState.CONTROL_READY, t.state())
        UiSessionRegistry.onSurfaceHidden()
    }

    @Test
    fun `让出后真实重连也不算授权，必须等用户请求`() {
        val t = LinkTimeline()
        t.systemLink(true, 0L)
        t.controlSuccess(5_000L)

        // 另一台设备（iPad）拿走音频：模块主动让出控制权，随后控制 socket 死掉。
        t.policy.cancel(LinkDropReason.YIELDED)
        t.controlDrop(LinkDropReason.SYSTEM_LINK_LOST, 5_100L)
        assertFalse("让出后不许自动重开（会把对端音频抢回来）", t.canOpen(6_000L))
        assertTrue("界面要知道是'让出给对端'，不是普通掉线", t.policy.isCancelled())

        // 同一条链路的续报 true：不是新授权。
        repeat(10) { i -> t.systemLink(true, 7_000L + i * 1_000L) }
        assertTrue("续报不能解开 yield，否则轮询 1 秒内就把用户的操作抹掉", t.policy.isCancelled())
        assertFalse(t.canOpen(17_000L))

        // 真实 false→true：本轮安全边界 —— 只清停手/失败，**不**解除 cancel。
        t.systemLink(false, 20_000L)
        t.systemLink(true, 21_000L)
        assertTrue(
            "让出/用户断开后，链路自己连回来同样不能替用户决定（新安全边界）",
            t.policy.isCancelled()
        )
        assertFalse(
            "blocked 优先于 linkUp 宽限：真实重连也不许自动拉回控制通道",
            t.canOpen(21_000L)
        )

        // 用户点「抢占/重连」：唯一能解禁的主动路径（另一条是打开界面）。
        t.policy.request(30_000L)
        assertTrue("用户显式请求必须立刻能开", t.canOpen(30_000L))

        t.controlSuccess(33_000L)
        assertEquals(LinkState.CONTROL_READY, t.state())
    }

    @Test
    fun `用户主动断开后的静默期，不会被链路反复 true 续报打穿`() {
        val t = LinkTimeline()
        t.systemLink(true, 0L)
        t.controlSuccess(1_000L)

        // 用户在系统里点断开 / 服务被要求停止。
        t.policy.cancel(LinkDropReason.USER_DISCONNECTED)
        t.controlDrop(LinkDropReason.USER_DISCONNECTED, 1_100L)

        // 轮询里每轮都会续报同一条链路 true —— 这些都不能算新授权。
        repeat(10) { i -> t.systemLink(true, 2_000L + i * 1_000L) }
        assertTrue(
            "用户断开后只有显式请求/开界面能回来，否则轮询会在 1 秒内把用户操作抹掉",
            t.policy.isCancelled()
        )
        assertFalse(t.canOpen(12_000L))

        t.policy.request(13_000L)
        assertTrue("用户请求是新授权", t.canOpen(13_000L))
    }

    @Test
    fun `本地播放是最高优先级：空闲待命期间开始播歌立刻开控制通道`() {
        val t = LinkTimeline()
        t.systemLink(true, 0L)
        t.controlDrop(LinkDropReason.CONTROL_EOF, 1_000L)
        assertFalse("宽限过期后空闲待命", t.canOpen(70_000L))
        assertTrue(
            "开始播歌 = 音频回到本机，音量/降噪必须立刻可控；播放判据压过空闲",
            t.canOpen(70_000L, playback = true)
        )
    }

    @Test
    fun `控制掉线宽限与真实链路新连宽限是两段独立的有界窗口`() {
        val t = LinkTimeline()
        t.systemLink(true, 0L)
        // ACL 一直在，只是配件通道 EOF（OI-K39 现场）：掉线宽限从这一刻起算。
        t.controlDrop(LinkDropReason.CONTROL_EOF, 10_000L)
        assertTrue("掉线 55 s 内仍应自愈", t.canOpen(65_000L))
        assertFalse(
            "掉线已 61 s、且没有新事件：回到空闲待命 —— 旧实现「20 s 后永久被动」已废，但宽限仍有界",
            t.canOpen(71_000L)
        )

        // ACL 真断一下又回来：这是另一段独立窗口（冷启动/进程重建同理）。
        t.systemLink(false, 72_000L)
        t.systemLink(true, 73_000L)
        assertTrue(
            "真实 false→true 给新的 linkUp 宽限，与旧的掉线宽限无关",
            t.canOpen(73_000L)
        )
        assertFalse("linkUp 宽限同样有界（60 s）", t.canOpen(133_001L))
    }
}
