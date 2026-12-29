package me.hyperpods.bridge.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [ControlConnectionPolicy] 的判据边界（纯逻辑，无 Android，可直接在 JVM 单测里跑）。
 *
 * 背景（2026-10-18 connect1 重写）：旧实现是「用户请求 20 s + 掉线恢复 20 s」两个窗口，
 * 窗口一过就**永久被动** —— 真机上表现为「戴一下、取一下就一直断着」。新实现换成状态判据：
 *
 *  1. 单设备模式、或本地正在播放 → 恒允许（播放压过 cancel）；
 *  2. 用户刚请求过 → 20 s 有界窗口；
 *  3. 被 cancel（让出 / 用户断开 / 服务停止）后**拒绝**，只有两条路能解禁：
 *     用户 request、或界面 [ControlConnectionPolicy.observeInUse] false→true；
 *  4. 系统链路在 + 界面在前台 → 允许；
 *  5. 系统链路在 + **真实** false→true 后的 60 s 宽限（[ControlConnectionPolicy] 的
 *     linkUpGraceMs）→ 允许（冷启动 / 蓝牙进程重建时靠它自己回来；**不**解除 cancel）；
 *  6. 系统链路在 + 控制通道刚掉线的 60 s 宽限（idleGraceMs）→ 允许（「摘下又戴上」自愈）；
 *  7. 其余（链路在但空闲）→ 拒绝，避免反复唤醒盒里的耳机；
 *  8. 有界性：空闲恢复连续 5 次失败 / 超 300 s 预算停手；成功、真实恢复、用户动作都重置；
 *     退避 1 s→2 s→4 s…→60 s 封顶。
 *
 * **2026-10-18 第二轮安全边界**：真实 ACS/ACL false→true **不再**解除 cancel —— 用户主动
 * 断开 / 让出之后，链路自己连回来也不能替用户决定；此前的"真实重连即授权"已被推翻。
 *
 * 这些用例是行为契约：任何一条挂掉，都意味着真机上会出现「一直断着」「点了没反应」
 * 或「盒里的耳机被反复唤醒」之一。允许重开控制通道**不等于**取得媒体权（媒体权由
 * routing.mayAttachAudioForControl / 握手分支独立把关）。
 */
class ControlConnectionPolicyTest {

    @Test fun automaticConnectionOffRejectsForegroundPlaybackSingleDeviceAndProbes() {
        val p = policy()
        p.observeSystemLink(true, 1_000L)
        assertTrue(p.requestProbe(1_001L))
        p.observeInUse(true, 1_002L)
        for (multi in listOf(false, true)) {
            for (playing in listOf(false, true)) {
                assertFalse(p.canOpen(multi, playing, 1_003L, automaticConnection = false))
            }
        }
        assertEquals(0L, p.probeConnectBudgetMs(1_003L, automaticConnection = false))
    }

    @Test fun explicitConnectStillWorksWithAutomaticConnectionOffAndExpires() {
        val p = policy()
        p.request(1_000L)
        assertTrue(p.canOpen(true, false, 1_001L, automaticConnection = false))
        assertNull(p.probeConnectBudgetMs(1_001L, automaticConnection = false))
        assertFalse(p.canOpen(false, true, 21_000L, automaticConnection = false))
        assertEquals(0L, p.probeConnectBudgetMs(21_000L, automaticConnection = false))
    }

    @Test fun successfulExplicitConnectionDoesNotAuthorizeLaterAutomaticRecovery() {
        val p = policy()
        p.request(1_000L)
        p.noteAttemptSucceeded(1_010L)
        p.noteControlDropped(LinkDropReason.CONTROL_EOF, 1_020L)
        p.observeSystemLink(true, 1_021L)
        assertFalse(p.canOpen(true, true, 1_022L, automaticConnection = false))
        p.request(1_030L)
        assertTrue(p.canOpen(true, false, 1_030L, automaticConnection = false))
    }

    /** 只改关心的参数，其余用生产默认值。注意 linkUpGraceMs 是第 3 个构造参数。 */
    private fun policy(
        requestWindowMs: Long = 20_000L,
        idleGraceMs: Long = 60_000L,
        linkUpGraceMs: Long = 60_000L,
        maxIdleAttempts: Int = 5,
        recoveryBudgetMs: Long = 300_000L,
        minRetryMs: Long = 1_000L,
        maxRetryMs: Long = 60_000L,
        probeWindowMs: Long = 15_000L,
        probeCooldownMs: Long = 180_000L
    ) = ControlConnectionPolicy(
        requestWindowMs = requestWindowMs,
        idleGraceMs = idleGraceMs,
        linkUpGraceMs = linkUpGraceMs,
        maxIdleAttempts = maxIdleAttempts,
        recoveryBudgetMs = recoveryBudgetMs,
        minRetryMs = minRetryMs,
        maxRetryMs = maxRetryMs,
        probeWindowMs = probeWindowMs,
        probeCooldownMs = probeCooldownMs
    )

    private fun ControlConnectionPolicy.canOpenAt(
        nowMs: Long,
        multiDevice: Boolean = true,
        localPlayback: Boolean = false
    ): Boolean = canOpen(multiDevice, localPlayback, nowMs)

    /**
     * 把系统链路置为「已在」，但**不**产生 linkUp 宽限：t=0 是 linkUpAt 的哨兵值
     * （真机 elapsedRealtime 不会为 0），这样本用例只考察它自己要验证的那条判据。
     */
    private fun ControlConnectionPolicy.linkUpWithoutGrace() {
        observeSystemLink(true, 0L)
    }

    // ── 初始态 / 被动 ───────────────────────────────────────────────────────

    @Test
    fun `未观测、未请求时保持被动，时间流逝本身不是授权`() {
        val p = policy()
        assertFalse(
            "ACL 未知时绝不能凭空开控制通道：否则每轮轮询都会去唤醒盒里的耳机",
            p.canOpenAt(0L)
        )
        assertFalse(
            "旧实现「窗口过期即被动」的 20 s 概念已作废，但「没有事件就不开」仍成立：干等不会产生授权",
            p.canOpenAt(600_000L)
        )
        assertEquals("初始掉线原因必须是 NONE，界面据此显示普通状态", LinkDropReason.NONE, p.lastDropReason())
        assertEquals("初始没有失败计数", 0, p.recoveryAttempts())
        assertEquals("初始没有掉线时刻", 0L, p.lastDropAtMs())
        assertFalse("初始没有被 cancel（否则重连按钮语义全错）", p.isCancelled())
        assertFalse("初始没有停手", p.isRecoveryStopped())
    }

    // ── 请求窗口 / 单设备 / 播放 ─────────────────────────────────────────────

    @Test
    fun `用户请求只开 20 秒窗口，到点即失效`() {
        val p = policy()
        p.linkUpWithoutGrace()
        p.request(1_000L)
        assertTrue("显式请求有效时不能套用盒内慢重试", p.hasControlRequest(1_000L))
        assertTrue("最后一毫秒仍保留用户请求的重试节奏", p.hasControlRequest(20_999L))
        assertFalse("请求到期后恢复空闲重试节奏", p.hasControlRequest(21_000L))
        assertTrue("请求当刻必须允许尝试（用户刚点完，不能要求他再等）", p.canOpenAt(1_000L))
        assertTrue("窗口内（含最后一毫秒）允许", p.canOpenAt(20_999L))
        assertFalse(
            "20 秒是硬边界：21_000 已不在窗口内，且没有别的授权。窗口不收口就会退化成常开",
            p.canOpenAt(21_000L)
        )
    }

    @Test
    fun `主动取消和连接成功立即结束请求重试豁免`() {
        val p = policy()
        assertFalse("初始不是显式请求", p.hasControlRequest(1_000L))
        p.request(1_000L)
        p.cancel()
        assertFalse("主动断开优先，不等请求窗自然到期", p.hasControlRequest(1_001L))
        p.request(2_000L)
        p.noteAttemptSucceeded(2_001L)
        assertFalse("连接成功后不把请求窗留到后续掉线", p.hasControlRequest(2_001L))
        p.request(3_000L)
        p.clearRequest()
        assertFalse("合盖提前清场应清掉在途请求窗口", p.hasControlRequest(3_001L))
        assertFalse("清掉请求窗口不能置 blocked，否则开盖无法自动重连", p.isCancelled())
    }

    @Test
    fun `同一段链路的重复 true 续报不能续期请求窗口`() {
        val p = policy()
        p.linkUpWithoutGrace()
        p.request(1_000L)
        // 同一段链路的续报，不是新事件。
        p.observeSystemLink(true, 15_000L)
        p.observeSystemLink(true, 19_500L)
        assertFalse(
            "续报若续期，轮询会无限延长窗口，状态机就退化成「永远允许」",
            p.canOpenAt(21_000L)
        )
    }

    @Test
    fun `请求窗口可以越过 ACL 不在（connect 本身负责把 ACL 拉起来）`() {
        val p = policy()
        p.observeSystemLink(false, 0L)
        p.request(1_000L)
        assertTrue(
            "页面点「重连」时 ACL 往往正断着；若只允许 ACL 在时尝试，用户永远点不回来",
            p.canOpenAt(1_000L)
        )
        assertFalse(
            "窗口过期后回到「先等 ACL」的被动状态，不能把一次请求变成常开",
            p.canOpenAt(21_000L)
        )
    }

    @Test
    fun `单设备模式恒允许，连 cancel 也不挡`() {
        val p = policy()
        p.cancel(LinkDropReason.USER_DISCONNECTED)
        assertTrue(
            "单设备没有「让出给另一台设备」的语义，开控制通道不会惊动第三方。这里是第 1 条判据、优先级最高",
            p.canOpenAt(0L, multiDevice = false)
        )
        assertTrue(
            "单设备也不受 ACL 未知影响：socket connect 本身会把 ACL 拉起来",
            p.canOpenAt(10_000L, multiDevice = false)
        )
    }

    @Test
    fun `本地正在播放且系统链路在线时恒允许，且压过 cancel`() {
        val p = policy()
        p.observeSystemLink(true, 1_000L)
        p.cancel(LinkDropReason.YIELDED)
        assertTrue(
            "耳机链路在线且开始播歌代表用户已把音频拿回本机，控制通道必须跟上音量/降噪操作",
            p.canOpenAt(5_000L, localPlayback = true)
        )
        assertTrue(
            "播放且链路在线时不看空闲 / 宽限：优先恢复控制通道",
            p.canOpenAt(10_000L, localPlayback = true)
        )
    }

    @Test
    fun `耳机未连接时外放音乐不得触发控制通道重连风暴`() {
        val p = policy()
        p.observeSystemLink(false, 1_000L)
        assertFalse(
            "systemLinkConnected=false 时 localPlayback=true 只是手机扬声器外放，不能触发 AACP 重连",
            p.canOpenAt(5_000L, localPlayback = true)
        )
        p.cancel(LinkDropReason.YIELDED)
        assertFalse(
            "耳机已断开且处于 cancel 状态时，外放音乐同样不能触发重连",
            p.canOpenAt(10_000L, localPlayback = true)
        )
    }

    // ── cancel 与新授权 ─────────────────────────────────────────────────────

    @Test
    fun `cancel 之后必须等新授权，同一段链路的 true 续报不算`() {
        val p = policy()
        p.observeSystemLink(true, 1_000L)
        p.request(2_000L)
        assertTrue("请求窗口内允许", p.canOpenAt(2_000L))

        p.cancel(LinkDropReason.YIELDED)
        assertFalse(
            "让出后必须立刻拒绝，不能等下一次轮询又偷偷把控制通道拉回来（那样会把 iPad 的音频抢回来）",
            p.canOpenAt(2_001L)
        )
        assertTrue("cancel 必须可观测：界面要据此显示「等用户动作」而不是普通掉线", p.isCancelled())

        p.observeSystemLink(true, 3_000L)
        assertFalse(
            "同一条链路的 true 续报不是新授权，否则 yield 会被轮询瞬间抹掉",
            p.canOpenAt(3_000L)
        )

        p.request(4_000L)
        assertFalse("用户请求是两条新授权路径之一，必须解开 cancel 禁令", p.isCancelled())
        assertTrue("用户点「重连」必须立刻有效（历史缺陷就是点了没反应）", p.canOpenAt(4_000L))
    }

    // ── 真实链路重连：只给宽限，不解除 cancel ────────────────────────────────

    @Test
    fun `冷启动：真实 false 到 true 在未 cancel 时给 60 秒可开宽限`() {
        val p = policy()
        p.observeSystemLink(false, 0L)
        p.observeSystemLink(true, 5_000L)

        assertFalse("冷启动不是 cancel 状态", p.isCancelled())
        assertTrue(
            "冷启动 / 蓝牙进程重建：ACL 已连接且刚真实连上，应自己把控制通道接回来（旧实现 20 s 窗口覆盖的就是这个场景）",
            p.canOpenAt(5_000L)
        )
        assertTrue("60 秒是闭区间：正好 60_000 ms 仍允许", p.canOpenAt(65_000L))
        assertFalse(
            "60_001 ms 拒绝：linkUp 宽限同样必须有界，否则空闲时也会一直唤醒耳机",
            p.canOpenAt(65_001L)
        )

        // 链路断开会清零 linkUp 宽限；重新连上从新时刻重新起算。
        p.observeSystemLink(false, 70_000L)
        assertFalse("链路断开后直接拒绝（ACL 不在）", p.canOpenAt(70_001L))
        p.observeSystemLink(true, 71_000L)
        assertTrue("新的真实 false→true 重新给宽限", p.canOpenAt(71_000L))
        assertFalse("从新时刻起算 60 s 后仍拒绝", p.canOpenAt(131_001L))
    }

    @Test
    fun `同一段链路的重复 true 续报不能续期 linkUp 宽限`() {
        val p = policy()
        p.observeSystemLink(false, 0L)
        p.observeSystemLink(true, 5_000L)
        assertTrue(p.canOpenAt(65_000L))

        // 同一段链路的续报：没有 false→true 过渡，不能当新的事件。
        p.observeSystemLink(true, 65_001L)
        p.observeSystemLink(true, 100_000L)
        assertFalse(
            "续报若刷新 linkUp 时间，宽限就永不结束 —— 又回到旧实现「窗口无限续期」的坑",
            p.canOpenAt(100_001L)
        )
    }

    @Test
    fun `cancel 之后即使真实 false 到 true 仍拒绝，直到 request 或开界面`() {
        // 场景 A：让出 / 用户断开后，链路自己又连上 —— 新安全边界：不能替用户决定。
        val p = policy()
        p.observeSystemLink(true, 0L)
        p.request(1_000L)
        p.cancel(LinkDropReason.YIELDED)
        // 静默期里的失败计数/停手照常累计；真实重连只负责清掉它们，不动 blocked。
        repeat(5) { i -> p.noteAttemptFailed(1_100L + i * 100L) }
        assertTrue("先造出停手状态", p.isRecoveryStopped())

        p.observeSystemLink(false, 2_000L)
        p.observeSystemLink(true, 3_000L) // 真实 false→true
        assertFalse("真实重连会清掉停手（用户把耳机戴回来了就该重新试）", p.isRecoveryStopped())
        assertEquals("同时清空失败计数", 0, p.recoveryAttempts())
        assertTrue(
            "但 blocked 必须保留：让出 / 用户断开后，链路自己连回来不能替用户决定（本轮安全边界）",
            p.isCancelled()
        )
        assertFalse(
            "blocked 优先于 linkUp 宽限：真实重连也不许自动把控制通道拉回来",
            p.canOpenAt(3_000L)
        )

        p.request(4_000L)
        assertFalse("用户请求才解除", p.isCancelled())
        assertTrue("解除后请求窗口内允许", p.canOpenAt(4_000L))

        // 场景 B：打开界面（observeInUse false→true）是另一条授权路径。
        val q = policy()
        q.observeSystemLink(true, 0L)
        q.cancel(LinkDropReason.USER_DISCONNECTED)
        q.observeSystemLink(false, 1_000L)
        q.observeSystemLink(true, 2_000L)
        assertFalse("真实重连同样不解禁", q.canOpenAt(2_000L))
        q.observeInUse(true, 3_000L)
        assertFalse("界面 false→true 是新的授权", q.isCancelled())
        assertTrue("用户正看着界面，必须允许", q.canOpenAt(3_000L))
    }

    @Test
    fun `界面从不可见变可见也是一次新授权，但已在前台时重复 true 不算`() {
        val p = policy()
        p.observeSystemLink(true, 1_000L)
        p.request(2_000L)
        p.cancel(LinkDropReason.USER_DISCONNECTED)
        assertFalse(
            "blocked 判定在 inUse 之前：用户断开后即使界面开着也不许自动开",
            p.canOpenAt(2_100L)
        )

        p.observeInUse(false, 3_000L)
        assertTrue("从未见过 true 时，报 false 不构成新授权", p.isCancelled())

        p.observeInUse(true, 4_000L)
        assertFalse("界面 false→true 是两条新授权路径之一", p.isCancelled())
        assertTrue(
            "用户正盯着界面（电量/模式就在等），必须立刻把控制通道拉回来",
            p.canOpenAt(4_000L)
        )

        // 已在前台时再报 true 没有 false→true 过渡，不能当新授权。
        p.cancel(LinkDropReason.USER_DISCONNECTED)
        p.observeInUse(true, 5_000L)
        assertTrue("已在前台时的续报不能解开 cancel", p.isCancelled())
        assertFalse(
            "否则界面一直开着就等于永久绕过「用户断开」，用户点断开也断不掉",
            p.canOpenAt(5_000L)
        )
    }

    @Test
    fun `cancel 默认记为让出，NONE 不会污染诊断原因`() {
        val p = policy()
        p.cancel()
        assertEquals(
            "默认 cancel 是「让出给对端」（多点场景最常见）：界面要能说出真实原因",
            LinkDropReason.YIELDED,
            p.lastDropReason()
        )
        assertTrue(p.isCancelled())

        val q = policy()
        q.cancel(LinkDropReason.NONE)
        assertEquals(
            "NONE 表示「没有具体原因」，不能覆盖已有原因（服务停止等路径可能没有原因可给）",
            LinkDropReason.NONE,
            q.lastDropReason()
        )
    }

    // ── ACL / 掉线宽限 / 空闲 ───────────────────────────────────────────────

    @Test
    fun `系统链路不在时前台也不尝试，要等 ACL 回来`() {
        val p = policy()
        p.observeSystemLink(false, 0L)
        p.observeInUse(true, 1_000L) // 用户打开界面（授权 + 置前台）
        assertFalse(
            "ACL 不在时前台也不尝试：socket connect 会去 page 一台不在的手机，白耗电",
            p.canOpenAt(2_000L)
        )

        p.observeSystemLink(true, 3_000L)
        assertTrue(
            "真实 false→true + 前台：这是「用户打开页面时耳机刚好连上」的常见路径",
            p.canOpenAt(3_001L)
        )

        p.observeSystemLink(false, 4_000L)
        assertEquals(
            "ACL 掉线要记成 SYSTEM_LINK_LOST，界面/日志才能区分「耳机走了」和「配件通道 EOF」",
            LinkDropReason.SYSTEM_LINK_LOST,
            p.lastDropReason()
        )
        assertFalse("ACL 再次掉线必须立刻拒绝", p.canOpenAt(4_001L))
    }

    /**
     * 用户的显式请求必须活过 ACL 掉线。
     *
     * 这正是那个自相矛盾的旧用例的正解：旧断言要求 ACL 一掉就撤掉窗口，理由是"不能空转"。
     * 但 `connect()` 本身就是能把 ACL 拉起来的那个操作（见上面 `请求窗口可以越过 ACL 不在`
     * 那条用例），而用户点重连后连接循环每轮都会调 `observeSystemLink` —— 若 ACL 此刻正断着，
     * true→false 的边沿就会把刚设好的窗口抹掉，用户表现为「点了重连没反应」。
     * 窗口本身已由 requestWindowMs 限死，留着不会无限空转。
     */
    @Test
    fun `ACL 掉线不会撤掉用户刚点下的请求窗口`() {
        val p = policy()
        p.linkUpWithoutGrace()
        p.request(1_000L)
        assertTrue(p.canOpenAt(1_500L))
        p.observeSystemLink(false, 2_000L)
        assertTrue(
            "用户刚点重连后 ACL 掉一下，意图不能被他自己的重连尝试反向撤销",
            p.canOpenAt(2_001L)
        )
        // 仍然有界：过了请求窗口就必须回到被动状态。
        assertFalse("窗口本身仍受 requestWindowMs 限制", p.canOpenAt(21_000L))
    }

    /** 断线只结束探测，不结束用户请求：探测预算归零，请求窗口照旧。 */
    @Test
    fun `ACL 掉线只撤掉探测窗口，不碰用户请求窗口`() {
        val p = policy()
        p.linkUpWithoutGrace()
        assertTrue(p.requestProbe(1_000L))
        p.request(5_000L)
        p.observeSystemLink(false, 6_000L)
        // 探测已被 finishProbe 清空：既不再有探测预算，也不是“探测被拒”（0 表示后者）。
        assertNull("探测在断线后已被结束", p.probeConnectBudgetMs(6_001L))
        assertTrue("但用户的显式请求窗口仍在", p.canOpenAt(6_001L))
    }

    @Test
    fun `控制通道刚掉线有 60 秒宽限，过点回落到空闲待命`() {
        val p = policy()
        p.linkUpWithoutGrace()
        assertFalse("没掉线时是空闲，不该开", p.canOpenAt(1_000L))

        p.noteControlDropped(LinkDropReason.CONTROL_EOF, 10_000L)
        assertEquals(
            "诊断要能说出是配件通道 EOF（ACL 还在），而不是 ACL 掉线",
            LinkDropReason.CONTROL_EOF,
            p.lastDropReason()
        )
        assertEquals("掉线时刻要记下来供宽限判定", 10_000L, p.lastDropAtMs())

        assertTrue(
            "刚掉线立即允许重开（OI-K39：戴/取耳机时耳机侧关配件通道，靠这条自愈）",
            p.canOpenAt(10_000L)
        )
        assertTrue("宽限期内允许", p.canOpenAt(69_999L))
        assertTrue("60 秒是闭区间：正好 60_000 ms 仍允许（与真机「走了几步又回来」对齐）", p.canOpenAt(70_000L))
        assertFalse(
            "超过 60 秒不再自动唤醒：盒里的耳机不能被每轮重试唤醒，续航和发热都受不了",
            p.canOpenAt(70_001L)
        )
    }

    @Test
    fun `系统链路在但空闲时不自动开，保护耳机盒里的耳机`() {
        val p = policy()
        p.linkUpWithoutGrace()
        p.request(1_000L)
        assertTrue("请求窗口内允许", p.canOpenAt(1_000L))
        assertFalse(
            "请求窗口过期后，链路在但空闲 → 拒绝（这正是旧实现「窗口过期即永久被动」的合法部分）",
            p.canOpenAt(21_000L)
        )
        assertFalse("再久也一样，必须等前台/播放/新事件", p.canOpenAt(3_600_000L))
    }

    // ── 有界性：停手 / 重置 / 预算 / 退避 ───────────────────────────────────

    @Test
    fun `空闲恢复连续 5 次失败就停手，成功把状态全部重置`() {
        val p = policy()
        p.linkUpWithoutGrace()
        p.noteControlDropped(LinkDropReason.CONTROL_EOF, 100L)
        assertTrue("掉线宽限内先允许", p.canOpenAt(200L))

        repeat(4) { i -> p.noteAttemptFailed(1_000L + i * 1_000L) }
        assertFalse("4 次失败还没到上限，继续试（差一次就放弃会太脆）", p.isRecoveryStopped())
        assertEquals(4, p.recoveryAttempts())

        p.noteAttemptFailed(5_000L)
        assertTrue(
            "连续 5 次失败必须停手：否则后台每轮重试都在唤醒盒里的耳机",
            p.isRecoveryStopped()
        )
        assertEquals("停手原因要能被界面解释（IDLE_STOP）", LinkDropReason.IDLE_STOP, p.lastDropReason())
        assertEquals(5, p.recoveryAttempts())
        assertFalse("停手后即使还在 60 秒宽限内也不许再开", p.canOpenAt(5_001L))

        // 一次成功必须把计数、停手、掉线时刻全部清掉。
        p.noteAttemptSucceeded(6_000L)
        assertFalse("成功必须解除停手", p.isRecoveryStopped())
        assertEquals("成功把失败计数清零", 0, p.recoveryAttempts())
        assertEquals("成功清掉掉线诊断", LinkDropReason.NONE, p.lastDropReason())
        assertEquals("成功清掉掉线时刻：空闲不再被旧宽限影响", 0L, p.lastDropAtMs())
        assertFalse("成功之后不再需要 canOpen（通道已好），也不该凭空返回 true", p.canOpenAt(6_001L))

        // 新一轮失败要重新数满 5 次才停 —— 计数确实归零了。
        repeat(4) { i -> p.noteAttemptFailed(7_000L + i * 1_000L) }
        assertFalse("计数已重置：再 4 次仍不停", p.isRecoveryStopped())
        p.noteAttemptFailed(11_000L)
        assertTrue("重置后仍需 5 次才停", p.isRecoveryStopped())
    }

    @Test
    fun `界面在前台时连续失败不停手，退到后台后恢复空闲规则`() {
        val p = policy()
        p.observeInUse(true, 0L)
        p.linkUpWithoutGrace()
        p.noteControlDropped(LinkDropReason.CONTROL_EOF, 100L)

        repeat(10) { i -> p.noteAttemptFailed(1_000L + i * 1_000L) }
        assertFalse(
            "前台时不能停手：用户就在等电量/模式，停了等于页面假死（他会以为模块坏了）",
            p.isRecoveryStopped()
        )
        assertTrue("前台仍然允许重试", p.canOpenAt(20_000L))

        // 用户退回后台：下一次失败按空闲规则计满上限，立即停手。
        p.observeInUse(false, 30_000L)
        p.noteAttemptFailed(31_000L)
        assertTrue("回到后台后失败达到上限即停手", p.isRecoveryStopped())
        assertFalse("停手后前台标志也已撤掉，不再开（省电优先）", p.canOpenAt(31_001L))
    }

    @Test
    fun `恢复总耗时超过 300 秒预算也会停手（即使没到失败次数）`() {
        val p = policy(maxIdleAttempts = 100, recoveryBudgetMs = 300_000L)
        p.linkUpWithoutGrace()
        p.noteControlDropped(LinkDropReason.CONNECT_FAILED, 10_000L)

        p.noteAttemptFailed(20_000L)
        assertFalse("才 1 次失败，不停", p.isRecoveryStopped())

        p.noteAttemptFailed(310_000L)
        assertFalse(
            "正好 300 s 边界上不停：判据是严格大于预算，边界值属于「还在预算内」",
            p.isRecoveryStopped()
        )

        p.noteAttemptFailed(310_001L)
        assertTrue(
            "超过预算是第二条停手线：避免慢速失败几小时地持续唤醒耳机",
            p.isRecoveryStopped()
        )
        assertEquals("超预算停手同样记 IDLE_STOP", LinkDropReason.IDLE_STOP, p.lastDropReason())
    }

    @Test
    fun `用户请求也能从停手中解禁（页面点重连必须有效）`() {
        val p = policy()
        p.observeSystemLink(true, 1_000L)
        repeat(5) { i -> p.noteAttemptFailed(2_000L + i * 1_000L) }
        assertTrue(p.isRecoveryStopped())

        p.request(10_000L)
        assertFalse(
            "用户显式请求必须清掉停手，否则「点了重连没反应」——本项目最恼人的一类假成功",
            p.isRecoveryStopped()
        )
        assertTrue("请求窗口内允许", p.canOpenAt(10_000L))
        assertEquals("解禁后失败计数归零，下一次失败重新数", 0, p.recoveryAttempts())
    }

    @Test
    fun `真实链路恢复会清停手并给出 linkUp 宽限，但不解除 cancel`() {
        val p = policy()
        p.observeSystemLink(true, 1_000L)
        repeat(5) { i -> p.noteAttemptFailed(2_000L + i * 1_000L) }
        assertTrue(p.isRecoveryStopped())

        p.observeSystemLink(false, 10_000L)
        p.observeSystemLink(true, 20_000L)
        assertFalse(
            "真实 false→true 会清掉停手/失败计数（用户把耳机戴回来了就该重新试）",
            p.isRecoveryStopped()
        )
        assertEquals("同时清空失败计数", 0, p.recoveryAttempts())
        assertFalse("并没有 cancel，所以不在静默期", p.isCancelled())
        assertTrue("真实重连给出 linkUp 宽限：冷启动/进程重建靠它自恢复", p.canOpenAt(20_000L))
        assertTrue("linkUp 宽限 60 秒是闭区间", p.canOpenAt(80_000L))
        assertFalse("从 linkUp 时刻起算 60_001 ms 后拒绝", p.canOpenAt(80_001L))
    }

    @Test
    fun `退避从 1 秒指数增长并封顶 60 秒，成功重置`() {
        val p = policy()
        assertEquals("第一次失败前用最小间隔 1 s（与既有 250 ms 快重试取较大值，不覆盖 page-timeout 调优）", 1_000L, p.nextDelayMs())
        p.noteAttemptFailed(1_000L)
        assertEquals("失败 1 次 → 2 s", 2_000L, p.nextDelayMs())
        p.noteAttemptFailed(2_000L)
        assertEquals("失败 2 次 → 4 s", 4_000L, p.nextDelayMs())
        p.noteAttemptFailed(3_000L)
        assertEquals("失败 3 次 → 8 s", 8_000L, p.nextDelayMs())
        p.noteAttemptFailed(4_000L)
        assertEquals("失败 4 次 → 16 s", 16_000L, p.nextDelayMs())
        p.noteAttemptFailed(5_000L)
        assertEquals("失败 5 次 → 32 s", 32_000L, p.nextDelayMs())
        p.noteAttemptFailed(6_000L)
        assertEquals(
            "2^6 s 超过上限，必须夹到 60 s —— 不封顶的话退避会无限变长，恢复遥不可及",
            60_000L,
            p.nextDelayMs()
        )
        repeat(20) { i -> p.noteAttemptFailed(7_000L + i * 1_000L) }
        assertEquals("失败再多也不能把间隔撑破 60 s", 60_000L, p.nextDelayMs())

        p.noteAttemptSucceeded(30_000L)
        assertEquals("成功必须把退避重置回 1 s", 1_000L, p.nextDelayMs())
    }

    // ── 2026-10-22 batteryprobe1：连上耳机 / 亮屏时读一次电量 ──
    // 官方「设备电量」小组件读 AACP 电量；不播放、不开页面时没有电量，小组件只能空着。
    // 探针 = 有界窗口：读到或超时就关，不常驻唤醒；用户主动断开优先。

    /** 空闲（链路在、没人用、不在播放）本应拒绝；探针窗口内允许开。 */
    @Test
    fun probeOpensTheChannelWhileIdle() {
        val p = policy()
        p.observeSystemLink(true, 0L)
        assertFalse("空闲时默认不开", p.canOpenAt(120_000L))
        assertTrue("探针请求被接受", p.requestProbe(120_000L))
        assertTrue("窗口内允许开", p.canOpenAt(121_000L))
    }

    /** 用户主动断开后，探针不能替他决定（R17 同款误判防线）。 */
    @Test
    fun probeDoesNotOverrideUserCancel() {
        val p = policy()
        p.observeSystemLink(true, 0L)
        p.cancel()
        assertFalse("被 cancel 后请求探针不生效", p.requestProbe(120_000L))
        assertFalse("也不能开通道", p.canOpenAt(121_000L))
    }

    /** 读到电量后只关一次，且不会因为链路宽限又被拉回来。 */
    @Test
    fun satisfiedProbeClosesOnceAndStaysClosed() {
        val p = policy()
        p.observeSystemLink(true, 0L)
        assertTrue(p.requestProbe(120_000L))
        p.noteBatteryReceived(122_000L)
        assertTrue("下一轮该关", p.shouldCloseProbeSession(122_100L))
        assertFalse("只关一次", p.shouldCloseProbeSession(122_200L))
        assertFalse("关掉后链路宽限不该把它拉回来", p.canOpenAt(122_300L))
        assertTrue("文案要知道刚为电量让出", p.probeRecentlyFinished(125_000L))
        assertFalse("10 s 后不再算刚让出", p.probeRecentlyFinished(140_000L))
    }

    @Test fun retainedSatisfiedProbeKeepsItsCloseTokenUntilObservationEnds() {
        val p = policy()
        p.observeSystemLink(true, 0L)
        assertTrue(p.requestProbe(120_000L))
        p.noteBatteryReceived(122_000L)
        repeat(3) { assertTrue(p.shouldCloseProbeSession(122_100L + it, preservePending = true)) }
        assertTrue("removing ear/head retention must still retire the probe", p.shouldCloseProbeSession(123_000L))
        assertFalse("retirement commits once", p.shouldCloseProbeSession(123_001L))
    }

    @Test fun retainedExpiredProbeKeepsItsCloseTokenUntilObservationEnds() {
        val p = policy(probeWindowMs = 15_000L)
        p.observeSystemLink(true, 0L)
        assertTrue(p.requestProbe(120_000L))
        assertTrue(p.shouldCloseProbeSession(135_001L, preservePending = true))
        assertTrue(p.shouldCloseProbeSession(140_000L, preservePending = true))
        assertTrue(p.shouldCloseProbeSession(140_001L))
        assertFalse(p.shouldCloseProbeSession(140_002L))
    }

    @Test fun userControlPromotionClearsARetainedProbeCloseTokenPermanently() {
        for (foreground in listOf(false, true)) {
            val p = policy()
            p.observeSystemLink(true, 0L)
            assertTrue(p.requestProbe(120_000L))
            p.noteBatteryReceived(122_000L)
            assertTrue(p.shouldCloseProbeSession(122_100L, preservePending = true))
            if (foreground) p.observeInUse(true, 123_000L) else p.noteControlRequested(123_000L)
            assertFalse(p.shouldCloseProbeSession(123_100L, preservePending = true))
            if (foreground) p.observeInUse(false, 124_000L)
            assertFalse("an old read-only probe cannot close promoted control", p.shouldCloseProbeSession(200_000L))
        }
    }

    /** 窗口超时同样收手（读不到也不能一直占着通道）。 */
    @Test
    fun probeTimesOutAndReleases() {
        val p = policy(probeWindowMs = 15_000L)
        p.observeSystemLink(true, 0L)
        assertTrue(p.requestProbe(120_000L))
        assertFalse("窗口内不关", p.shouldCloseProbeSession(130_000L))
        assertTrue("到点就关", p.shouldCloseProbeSession(135_001L))
        assertFalse("之后保持被动", p.canOpenAt(140_000L))
    }

    /** 冷却期内不重复开：连上 + 亮屏可能连着来。 */
    @Test
    fun probeRespectsCooldown() {
        val p = policy(probeCooldownMs = 180_000L)
        p.observeSystemLink(true, 0L)
        assertTrue(p.requestProbe(120_000L))
        p.noteBatteryReceived(121_000L)
        assertTrue(p.shouldCloseProbeSession(121_100L))
        assertFalse("冷却期内不再开", p.requestProbe(122_000L))
        assertTrue("冷却结束可以再开", p.requestProbe(121_000L + 180_000L + 1L))
    }

    @Test fun openingBypassesOnlyOrdinaryProbeCooldown() {
        val p = policy()
        p.observeSystemLink(true, 0L)
        assertTrue(p.requestProbe(120_000L))
        p.noteBatteryReceived(121_000L)
        assertTrue(p.shouldCloseProbeSession(121_001L))
        assertFalse(p.requestProbe(122_000L))
        assertTrue(p.requestOpeningProbe(122_000L, 137_000L))
        assertFalse(p.requestOpeningProbe(123_000L, 138_000L))
        assertEquals(14_000L, p.probeConnectBudgetMs(123_000L))
        p.cancelOpeningProbe(123_000L)
        assertEquals(0L, p.probeConnectBudgetMs(123_000L))
        assertTrue(p.shouldCloseProbeSession(123_001L))
        assertFalse(p.probeRecentlyFinished(123_001L))
        assertFalse(p.canOpenAt(123_001L))
        p.cancel()
        assertFalse(p.requestOpeningProbe(124_000L, 139_000L))
        assertTrue(p.isCancelled())
    }

    @Test fun openingRejectsInvalidDeadlineAndCannotClosePromotedControl() {
        val p = policy()
        assertFalse(p.requestOpeningProbe(120_000L, 120_000L))
        assertFalse(p.requestOpeningProbe(120_000L, 135_001L))
        assertTrue(p.requestOpeningProbe(120_000L, 135_000L))
        p.request(121_000L)
        p.cancelOpeningProbe(122_000L)
        assertNull(p.probeConnectBudgetMs(122_000L))
        assertFalse(p.shouldCloseProbeSession(122_000L))
        assertTrue(p.canOpenAt(122_000L))
    }

    @Test fun transientAclLossRetiresProbeAndDoesNotGrantRecovery() {
        val p = policy()
        p.observeSystemLink(true, 1_000L)
        assertTrue(p.requestProbe(120_000L))
        p.observeSystemLink(false, 121_000L)
        assertEquals(0L, p.probeConnectBudgetMs(121_000L))
        assertFalse(p.canOpenAt(121_000L))
        p.observeSystemLink(true, 122_000L)
        assertFalse(p.canOpenAt(122_000L))
        assertEquals(0L, p.probeConnectBudgetMs(122_000L))
        assertEquals(0L, p.probeConnectBudgetMs(135_000L))
        assertFalse(p.canOpenAt(135_000L))
        assertFalse(p.shouldCloseProbeSession(135_000L))
        assertFalse(p.canOpenAt(135_001L))
        assertFalse(p.requestProbe(136_000L))
        assertTrue(p.requestProbe(301_000L))
        assertTrue(p.canOpenAt(301_000L))
        assertEquals(15_000L, p.probeConnectBudgetMs(301_000L))
    }

    @Test fun aclRecoveryDoesNotReopenSatisfiedProbe() {
        val p = policy()
        p.observeSystemLink(true, 1_000L)
        assertTrue(p.requestProbe(120_000L))
        p.noteBatteryReceived(121_000L)
        p.observeSystemLink(false, 122_000L)
        p.observeSystemLink(true, 123_000L)
        assertEquals(0L, p.probeConnectBudgetMs(123_000L))
        assertFalse(p.canOpenAt(123_000L))
        assertFalse(p.shouldCloseProbeSession(123_000L))
        assertFalse(p.shouldCloseProbeSession(123_001L))
        assertFalse(p.canOpenAt(123_001L))
    }

    @Test fun realUserRequestCanPromoteProbeAfterAclLoss() {
        val p = policy()
        p.observeSystemLink(true, 1_000L)
        assertTrue(p.requestProbe(120_000L))
        p.observeSystemLink(false, 121_000L)
        p.observeSystemLink(true, 122_000L)
        p.request(123_000L)
        assertNull(p.probeConnectBudgetMs(136_000L))
        assertFalse(p.shouldCloseProbeSession(136_000L))
        assertTrue(p.canOpenAt(136_000L))
    }
}
