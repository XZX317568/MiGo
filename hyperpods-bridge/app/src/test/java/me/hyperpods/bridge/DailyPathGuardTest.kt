package me.hyperpods.bridge

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/** 20261021-daily2 的接线守卫。纯逻辑在各自的测试里，这里只钉「调用点真的走了新判据」。 */
class DailyPathGuardTest {
    @Test
    fun theVerifiedPathsUseTheNewGuards() {
        val media = source("src/main/java/me/hyperpods/bridge/protocol/MediaActions.kt")
        val widget = source("src/main/java/me/hyperpods/bridge/widget/AirPodsModeWidgetProvider.kt")
        val graph = source("src/main/java/me/hyperpods/bridge/ui/IosEqGraph.kt")
        val page = source("src/main/java/me/hyperpods/bridge/xposed/NativeFeaturePageSession.kt")
        val renderer = source("src/main/java/me/hyperpods/bridge/xposed/NativeFeatureStateRenderer.kt")
        val battery = source("src/main/java/me/hyperpods/bridge/xposed/BatteryUiInjector.kt")
        val internal = source("src/main/java/me/hyperpods/bridge/service/InternalControlService.kt")

        assertTrue(media.contains("fun pauseIfPlaying(resumeOnWear: Boolean = true)"))
        // Automatic ear playback now addresses the verified host player; global media
        // keys would also pause a speaker or another headset (R34 coexistence contract).
        val earPause = media.substringAfter("fun pauseIfPlaying(resumeOnWear: Boolean = true): Boolean {")
            .substringBefore("fun playIfWePaused()")
        assertTrue("摘耳只作用于本次已确认的目标", earPause.contains("earPlaybackTarget?.invoke() ?: return false"))
        assertTrue("摘耳暂停走带令牌的宿主路径", earPause.contains("earControl.pause(request.token, address)"))
        assertTrue("恢复资格来自宿主暂停确认", earPause.contains("request.confirmed = true"))
        assertTrue("保留一耳仍戴着时的恢复策略", earPause.contains("iPausedTheMedia = request.resumeOnWear"))
        assertFalse("自动摘耳不退回全局暂停键", earPause.contains("sendPause("))
        assertFalse("自动摘耳不直接发送全局媒体键", earPause.contains("dispatch("))
        val removed = me.hyperpods.bridge.protocol.SessionMediaCoordinatorTest.Fixture()
        removed.wearOne(); removed.ear(2, 2); removed.run("ear-pause")
        org.junit.Assert.assertEquals(listOf(false), removed.resumeOnWear)
        val oneStillWorn = me.hyperpods.bridge.protocol.SessionMediaCoordinatorTest.Fixture()
        oneStillWorn.wearOne(); oneStillWorn.ear(0, 0); oneStillWorn.run("ear-dwell")
        oneStillWorn.ear(2, 0); oneStillWorn.run("ear-pause")
        org.junit.Assert.assertEquals(listOf(true), oneStillWorn.resumeOnWear)
        val claim = me.hyperpods.bridge.protocol.SessionMediaCoordinatorTest.Fixture()
        claim.state.peerHoldsAudio = true; claim.accepted = false
        org.junit.Assert.assertEquals(me.hyperpods.bridge.AirPodsResult.ERR_PROTOCOL, claim.coordinator.takeOverAudio())
        assertTrue(claim.state.peerHoldsAudio)
        org.junit.Assert.assertEquals(0L, claim.state.lastTakeOverAtMs)
        claim.accepted = true
        org.junit.Assert.assertEquals(0, claim.coordinator.takeOverAudio())
        assertTrue("accepted claim is not proof of a returned route", claim.state.peerHoldsAudio)
        org.junit.Assert.assertEquals(claim.clock, claim.state.lastTakeOverAtMs)
        claim.activeRoute = true
        claim.onSleep = { claim.onSleep = {}; claim.coordinator.onOwnershipChangeReceived(true) }
        claim.run("takeover")
        assertFalse(claim.state.peerHoldsAudio)
        assertTrue(widget.contains("WidgetPresentation.showStandby(fresh, snapshot.systemLinkUp)"))
        assertTrue(widget.contains("putExtra(\"request_connect\", true)"))
        assertTrue(graph.contains("if (dragging >= 0) return"))
        assertTrue(renderer.contains("findIncludingCollapsed(screen, key)"))
        assertTrue(page.contains("pendingFeatureApply"))
        assertTrue(page.contains("ScopedBooleanEdit(token.address, token.session, id, enabled)"))
        assertTrue(internal.contains("generation != noiseGeneration"))
        val reset = battery.substringAfter("private fun shouldReportReset(")
            .substringBefore("private fun reportReset(")
        assertTrue(reset.indexOf("RESET_REPORT_MIN_INTERVAL_MS") < reset.indexOf("resetReported.add"))
    }

    /** Reconnect never turns a previous phone value into a headset write. */
    @Test
    fun reconnectLeavesRememberedStrengthAndEqOnTheHeadset() {
        val f = me.hyperpods.bridge.protocol.SessionSettingsControllerTest.Fixture()
        f.state.automaticConnectionEnabled = false
        f.controller.replaySavedSettings()
        assertTrue(f.wire.commands.isEmpty())
        assertTrue(f.wire.eq.isEmpty())

        f.prefs.saved["adaptive_anc_strength"] = 32
        f.prefs.saved["custom_eq_enabled"] = true
        f.state.customEqEnabled = true
        f.state.customEqLow = 20
        f.state.customEqMid = 40
        f.state.customEqHigh = 80
        f.controller.replaySavedSettings()
        assertTrue(f.wire.commands.isEmpty())
        assertTrue(f.wire.eq.isEmpty())
        org.junit.Assert.assertEquals(0, f.prefs.commits)
    }

    /**
     * 会话内的时长判断（让出后的静默窗口、接管冷却、所有权持有窗口）全部在内存里，
     * 只能用单调时钟。用墙钟的话，NTP 校时或手动改一次时间就会让冷却判据恒真/恒假：
     * 前者把用户按下的播放静默吞掉却仍返回 OK，后者让音乐在 iPad 与手机之间反复被来回抢。
     */
    @Test
    fun protocolTimingUsesTheMonotonicClock() {
        val f = me.hyperpods.bridge.protocol.SessionMediaCoordinatorTest.Fixture()
        f.state.lastYieldAtMs = f.clock
        f.clock += 3_000
        assertFalse(f.coordinator.autoReclaimAllowed())
        f.clock++
        assertTrue(f.coordinator.autoReclaimAllowed())
        f.owns = true
        org.junit.Assert.assertEquals(0, f.coordinator.takeOverAudio())
        val acceptedAt = f.clock
        org.junit.Assert.assertEquals(acceptedAt + 5_000, f.state.holdOwnershipUntilMs)
        f.clock = acceptedAt + 799
        org.junit.Assert.assertEquals(me.hyperpods.bridge.AirPodsResult.ERR_BUSY, f.coordinator.takeOverAudio())
        f.music = false
        f.clock = acceptedAt + 4_999
        f.coordinator.syncPeerHoldsAudioToBridge()
        assertTrue(f.events.contains("peer:false:false"))
        f.events.clear()
        f.clock = acceptedAt + 5_000
        f.coordinator.syncPeerHoldsAudioToBridge()
        assertTrue("an admitted return stays active until its bounded terminal result",
            f.events.contains("peer:false:false"))
        f.coordinator.onPlaybackPaused()
        f.events.clear()
        f.coordinator.syncPeerHoldsAudioToBridge()
        assertTrue(f.events.contains("peer:false:true"))
    }

    /** Session decisions use uptime; only persistence TTL and diagnostic labels use wall time. */
    @Test
    fun protocolWallClockIsolatedToThePersistenceTtl() {
        val dir = java.io.File("src/main/java/me/hyperpods/bridge/protocol")
        val offenders = dir.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".kt") }
            .filter { it.readText().contains("System.currentTimeMillis()") }
            .map { it.name }
        org.junit.Assert.assertEquals(
            "墙钟只允许用于持久化 TTL 与只读连接记录",
            listOf("ConnectionTrace.kt", "PeerHoldPolicy.kt"),
            offenders.sorted()
        )
    }

    /**
     * 20261021-bindfix1：设置页控制通道的三处"静默失效"。
     *  · 服务进程重启后，框架自己补的连接回调原来被判成"已释放"丢掉，bound 又被重试置回 true →
     *    control == null 却永远不再 bind，点模式只有一句「控制连接中」。
     *  · 页面打开后 0/400/500ms 的迟到同步会按 Binder 回读重画，把用户刚点的乐观选择清掉。
     *  · 二级页开关 select() 返回 false、动态页构建抛异常，两条都是既无日志也无提示。
     *  · 换屏动画的整屏快照 + clipChildren，在 preDraw 启动器没跑到时没人回收。
     */
    @Test
    fun theSettingsPageControlChannelFailsVisibly() {
        val injector = SourceTree.unit(SourceUnit.SETTINGS_INJECTOR)
        val nav = source("src/main/java/me/hyperpods/bridge/xposed/NativePreferenceNavigator.kt")
        assertTrue("连接回调不能拿 boundContext 当有效性判据", injector.contains("if (!bindingActive) return"))
        assertFalse(
            "boundContext 为 null 就丢回调 = 服务重启后永久死锁",
            injector.contains("if (boundContext == null) return")
        )
        assertTrue("绑上了但没拿到控制接口时必须重绑", injector.contains("if (bound && control != null) return"))
        assertTrue("迟到同步不能覆盖用户刚点的模式", injector.contains("skip exclusive sync: pending="))
        assertTrue("开关切换失败要留日志", nav.contains("切换返回 false"))
        assertTrue("动态页构建失败要留日志", nav.contains("动态页构建失败"))
        assertTrue("换屏现场要能被兜底回收", nav.contains("retireSwapArtifacts()"))
        assertTrue("只有本次的现场才回收，别拆更新的那次", nav.contains("if (swapOverlay === overlay) retireSwapArtifacts()"))
    }

    private fun source(relative: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val nested = File(dir, relative)
            if (nested.isFile) return nested.readText()
            val underApp = File(dir, "app/$relative")
            if (underApp.isFile) return underApp.readText()
            dir = dir.parentFile
        }
        throw AssertionError("找不到 $relative")
    }
}
