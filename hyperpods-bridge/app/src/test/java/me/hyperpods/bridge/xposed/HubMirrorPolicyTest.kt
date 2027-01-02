package me.hyperpods.bridge.xposed

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 阶段 1B：融合设备中心「噪声控制」卡片的高亮镜像节奏。
 *
 * 这个判据的价值在于**两个方向都不能错**：
 * - 太快 → 主线程上周期性跨进程调用（用户报的"手机变卡"）
 * - 太慢 / 兜底丢了 → 在别处切了模式，这张卡片永远不跟
 */
class HubMirrorPolicyTest {

    @Test
    fun withoutPushTheHeartbeatKeepsTheOldCadence() {
        // 没注册上推送时必须和改动前完全一致 —— 加了推送反而更不跟手是不可接受的回归。
        assertEquals(1200L, HubMirrorPolicy.pollIntervalMs(pushRegistered = false))
    }

    @Test
    fun withPushTheHeartbeatRelaxes() {
        val withPush = HubMirrorPolicy.pollIntervalMs(pushRegistered = true)
        val without = HubMirrorPolicy.pollIntervalMs(pushRegistered = false)
        assertEquals(30_000L, withPush)
        assertTrue("拿到推送后心跳必须明显变慢，否则优化等于没做", withPush >= without * 3)
    }

    @Test
    fun theHeartbeatStillReadsTheBinder() {
        // 心跳拍的意义就是"推送断了要能自己发现"。把兜底也省掉，推送一断卡片就永远停在旧高亮上。
        assertTrue("心跳拍必须真的读 Binder", HubMirrorPolicy.needsBinderRead())
    }

    @Test
    fun aPushWithAnInvalidModeIsIgnored() {
        for (bad in listOf(-1, 4, 99)) {
            assertFalse(
                "越界的模式值不许镜像（会把高亮画到不存在的格子上）",
                HubMirrorPolicy.shouldMirrorOnPush(bad, lastMirrored = 1, sinceTapMs = 10_000)
            )
        }
    }

    @Test
    fun aPushRightAfterATapIsIgnored() {
        // 用户刚点完，服务状态可能还没回来：这时候按推送回拉会把用户刚点的高亮拽回去。
        assertFalse(
            HubMirrorPolicy.shouldMirrorOnPush(2, lastMirrored = 1, sinceTapMs = 200)
        )
        assertTrue(
            "宽限期过了就该镜像",
            HubMirrorPolicy.shouldMirrorOnPush(2, lastMirrored = 1, sinceTapMs = HubMirrorPolicy.TAP_GRACE_MS + 1)
        )
    }

    @Test
    fun aPushThatRepeatsTheMirroredModeDoesNothing() {
        // 服务每次电池/状态 tick 都推一条；模式没变就不该重画（重画会打断用户正在看的选中动画）。
        assertFalse(HubMirrorPolicy.shouldMirrorOnPush(1, lastMirrored = 1, sinceTapMs = 10_000))
        assertTrue(HubMirrorPolicy.shouldMirrorOnPush(2, lastMirrored = 1, sinceTapMs = 10_000))
    }

    @Test
    fun theFirstPushOnAFreshCardIsHonoured() {
        // lastMode 还没有记录（null）：第一条推送必须镜像，否则卡片首帧停在错误高亮上。
        assertTrue(HubMirrorPolicy.shouldMirrorOnPush(1, lastMirrored = null, sinceTapMs = 10_000))
    }

    @Test
    fun theTapGraceIsUnchangedFromBefore() {
        // 1.5 秒是 2026-10-19 定的，实测够用；阶段 1B 不许顺手改它。
        assertEquals(1500L, HubMirrorPolicy.TAP_GRACE_MS)
    }

    // ── 接线守卫 ────────────────────────────────────────────────────────

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录（user.dir=" + System.getProperty("user.dir") + "）")
    }

    private val injector: String
        get() = File(module(), "src/main/java/me/hyperpods/bridge/xposed/CirculateInjector.kt").readText()

    @Test
    fun theInjectorUsesThePolicyForTheHeartbeat() {
        assertTrue("心跳间隔必须问策略", injector.contains("HubMirrorPolicy.pollIntervalMs(pushRegistered)"))
    }

    @Test
    fun theInjectorRegistersThePushChannel() {
        assertTrue("必须注册状态推送", injector.contains("registerCallback(stateCallback)"))
        assertTrue("断连要清掉推送标志，否则心跳会一直以为有推送", injector.contains("pushRegistered = false"))
    }

    @Test
    fun aFailedRegistrationNeverClaimsThePushChannel() {
        // 降级路径**行为**断言（不是查源码字符串 —— 第一版就是那么写的，变异逃过去了）：
        // 注册失败时通道必须回到 NONE，间隔必须回到 1.2 秒。
        val failed = HubMirrorPolicy.fromAttempt(ok = false)
        assertEquals(HubMirrorPolicy.PushState.NONE, failed)
        assertFalse("注册失败不许声称推送可用", failed.registered)
        assertFalse("注册失败不许记成已绑定回调", failed.callbackBound)
        assertEquals(
            "注册失败后心跳必须回到改动前的 1.2 秒",
            HubMirrorPolicy.POLL_WITHOUT_PUSH_MS,
            HubMirrorPolicy.pollIntervalMs(failed.registered)
        )
    }

    @Test
    fun aSuccessfulRegistrationRelaxesTheHeartbeat() {
        val ok = HubMirrorPolicy.fromAttempt(ok = true)
        assertTrue(ok.registered)
        assertTrue(ok.callbackBound)
        assertEquals(
            HubMirrorPolicy.POLL_WITH_PUSH_MS,
            HubMirrorPolicy.pollIntervalMs(ok.registered)
        )
    }

    @Test
    fun theInjectorDerivesPushStateFromThePolicy() {
        // 接线守卫：状态必须从 fromAttempt 派生，而不是在 if/else 里各赋一次。
        assertTrue(injector.contains("HubMirrorPolicy.fromAttempt("))
        assertTrue(injector.contains("pushRegistered = state.registered"))
    }

    @Test
    fun thePushCallbackDoesNotTouchViewsOffTheMainThread() {
        // onStateChanged 跑在 binder 线程：只合并通知并投递，不许直接碰视图。
        val callback = injector.substringAfter("object : me.hyperpods.bridge.IAirPodsCallback.Stub()")
            .substringBefore("override fun onLinkState")
        assertTrue("回调通过合并器投递主线程", callback.contains("requestPushMirror(support)"))
        val scheduler = injector.substringAfter("private fun requestPushMirror(").substringBefore("private val stateCallback")
        assertTrue("合并任务仍由主线程Handler执行", scheduler.contains("handler.post(pushRefresh)"))
        val task = injector.substringAfter("private val pushRefresh = Runnable").substringBefore("private fun requestPushMirror(")
        assertTrue("合并任务调度后台快照镜像", task.contains("refreshRootsFromPush()"))
        assertTrue("绘制前释放队列，保留重入的新事件", task.indexOf("pushCoalescer.fired()") in 0 until task.indexOf("refreshRootsFromPush()"))
        assertFalse("推送任务不在主线程回退同步 Binder 全量读取", task.contains("mirrorAllRoots()"))
        assertFalse("回调里不许直接镜像视图", callback.contains("mirrorSelection("))
        assertFalse("回调里不许直接查视图树", callback.contains("findSectionTitle("))
    }

    @Test
    fun theFallbackRowIsMirroredWhenTheHostOmitsItsOwn() {
        // 20261028-hubmirror1：当前宿主不画「噪声控制」，那一排是我们补的。
        // 镜像原来只认宿主标题 → 这里等于 NONE，别处切模式时卡片高亮不跟。
        assertEquals(
            HubMirrorPolicy.MirrorTarget.FALLBACK,
            HubMirrorPolicy.mirrorTarget(hostRowPresent = false, fallbackRowPresent = true)
        )
    }

    @Test
    fun theHostRowWinsWhenItIsPresent() {
        // 与 attach 一致：宿主自己画了就用宿主那组（attach 随后会摘掉补行）。
        assertEquals(
            HubMirrorPolicy.MirrorTarget.HOST,
            HubMirrorPolicy.mirrorTarget(hostRowPresent = true, fallbackRowPresent = true)
        )
        assertEquals(
            HubMirrorPolicy.MirrorTarget.HOST,
            HubMirrorPolicy.mirrorTarget(hostRowPresent = true, fallbackRowPresent = false)
        )
    }

    @Test
    fun noRowMeansNothingToMirror() {
        assertEquals(
            HubMirrorPolicy.MirrorTarget.NONE,
            HubMirrorPolicy.mirrorTarget(hostRowPresent = false, fallbackRowPresent = false)
        )
    }

    @Test
    fun bothMirrorPathsResolveCellsThroughTheSharedLookup() {
        // 接线守卫：推送与心跳都必须走 mirrorCells，不许各自只认宿主标题。
        val src = injector.replace("\r\n", "\n")
        fun body(signature: String): String {
            assertTrue("找不到 $signature", src.contains(signature))
            return src.substringAfter(signature).substringBefore("\n    }\n")
        }
        // Both heartbeat and authenticated worker delivery use exactly the same renderer.
        val heartbeat = body("private fun mirrorOnce(root: View) {")
        assertTrue(heartbeat.contains("mirrorPollers[root]?.requestFromPush()"))
        assertFalse("heartbeat must never synchronously query Binder", heartbeat.contains("DeviceSupport.snapshot("))
        val request = body("fun requestFromPush() {")
        assertTrue("push must use the background reader", request.contains("peerSnapshotReader.subscribe(api)"))
        assertTrue("accepted push capture must use the shared renderer", request.contains("paintModeSnapshot(current, api, support, epoch, snapshot)"))
        assertFalse("push must not synchronously query Binder", request.contains("DeviceSupport.snapshot("))
        val paint = body("private fun paintModeSnapshot(root: View, api: IAirPodsControl, support: DeviceSupportRegistry.Lease,")
        assertTrue("both paths must resolve fallback and host cells", paint.contains("mirrorCells(root)"))
        assertFalse("shared paint cannot only recognize host titles", paint.contains("findSectionTitle("))
        val lookup = body("private fun mirrorCells(root: View): List<Pair<String, View>> {")
        assertTrue("找格子要问策略", lookup.contains("HubMirrorPolicy.mirrorTarget("))
        assertTrue("补行要按标记找", lookup.contains("TAG_FALLBACK_SECTION"))
    }
}
