package me.hyperpods.bridge.protocol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/**
 * connect1 的**接线守卫**：纯策略测试证明"判定对不对"，这里只证明"该接线的地方真的接上了"。
 *
 * 为什么需要：本项目历史上出过"策略写好了、但调用点没接/接在永不执行的分支里"的问题
 * （OI-K39 的 controlLinkLost 分支本身就是这么废掉的）。这类缺陷单测抓不到，只能扫源码。
 */
class ConnectionRecoveryWiringTest {

    private fun source(path: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val file = File(dir, "src/main/java/me/hyperpods/bridge/$path")
            if (file.isFile) return file.readText()
            dir = dir.parentFile
        }
        error("Android source not found: $path")
    }

    private fun body(text: String, marker: String, next: String): String {
        val start = text.indexOf(marker)
        assertTrue("missing $marker", start >= 0)
        val end = text.indexOf(next, start + marker.length)
        assertTrue("missing next boundary $next", end > start)
        return text.substring(start, end)
    }

    @Test
    fun `connect loop tells the policy whether a surface is in the foreground`() {
        val text = SourceTree.unit(SourceUnit.PROTOCOL_SESSION)
        val loop = body(text, "private fun tryConnectLoop(loopGeneration: Long)", "private fun aclLooksGone()")
        assertTrue(
            "界面在前台必须算作『在用』，否则控制通道只会在播放时回来",
            loop.contains("isSurfaceInUse()")
        )
        assertTrue(loop.contains("connectionPolicy.observeInUse("))
        assertTrue(loop.contains("connectionPolicy.canOpen("))
        // inUse 只由 observeInUse 维护，canOpen 不再收同义形参（两份输入迟早不一致）。
        assertTrue(
            "canOpen must use the same multipoint playback policy as the foreground check",
            loop.contains("multiDeviceDesired, mediaCoordinator.playbackRequestsControl(),")
        )
        val surface = body(text, "private fun isSurfaceInUse()", "fun requestBatteryProbe(")
        assertTrue(surface.contains("mediaCoordinator.playbackRequestsControl()"))
        assertTrue(body(text, "private fun publishSupportLease()", "private fun tryControlAdmission(")
            .contains("mediaCoordinator.onSupportLeaseRenewed()"))
    }

    @Test
    fun `every control drop is reported with a reason`() {
        val text = SourceTree.unit(SourceUnit.PROTOCOL_SESSION)
        assertFalse(
            "旧的 controlLinkLost 已删除，残留就是漏报掉线原因",
            text.contains("connectionPolicy.controlLinkLost(")
        )
        val f = AacpSessionTransportTest.Fixture(); val socket = f.active!!
        f.transport.admit(socket); f.transport.startReader(socket, f.session)
        f.jobs.getValue("HyperPods-aacp-read")()
        org.junit.Assert.assertEquals(listOf(LinkDropReason.CONTROL_EOF), f.failures)
        assertTrue(text.contains("LinkDropReason.SYSTEM_LINK_LOST"))
        // 让出必须带原因（界面据此显示"音频在另一设备"而不是"未连接"）。
        val media = SessionMediaCoordinatorTest.Fixture()
        media.coordinator.onOwnershipToFalseRequest("peer", false)
        org.junit.Assert.assertEquals(LinkDropReason.YIELDED, media.state.connectionPolicy.lastDropReason())
        assertTrue(media.state.connectionPolicy.isCancelled())
        assertTrue(media.state.peerHoldsAudio)
    }

    @Test
    fun `socket connect is bounded instead of blocking the only reconnect thread`() {
        val f = AacpSessionTransportTest.Fixture(); val socket = AacpSessionTransportTest.Socket()
        assertFalse(f.transport.connect(socket) { 0L })
        org.junit.Assert.assertEquals(0, socket.connects)
        org.junit.Assert.assertEquals(1, socket.closes)
    }

    @Test
    fun `recovery decisions never attach the media route in multipoint`() {
        // 状态机允许重开控制通道，**不等于**允许抢音频：这条边界必须仍然由
        // mayAttachAudioForControl 把关（R21 的教训：别为了"修断音"把通话/HFP 一起动了）。
        val text = SourceTree.unit(SourceUnit.PROTOCOL_SESSION)
        val connect = body(text, "private fun connectDevice(", "private fun isCurrentControlSession(")
        assertFalse(connect.contains("AudioProfileControl.connectAudio"))
        val admission = body(text, "private fun tryControlAdmission(", "private fun startHandshake(")
        assertTrue(admission.indexOf("controlReady = true") < admission.indexOf("if (mayAttachCurrentAudio())"))
        assertTrue(admission.contains("AudioProfileControl.connectAudio"))
        val attach = body(text, "private fun mayAttachCurrentAudio()", "val connectedDeviceAddress:")
        assertTrue(attach.contains("!mayAttachAudioForControl(multiDeviceDesired)"))
        assertTrue(attach.contains("!state.identityHandshakeComplete"))
        assertTrue(attach.contains("!AirPodsModels.isKnown(modelNumber)"))
        assertFalse(connect.contains("ensurePhoneSignal"))
        assertFalse(connect.contains("takeOverAudio("))
    }

    @Test
    fun `the service publishes one shared link state to every surface`() {
        val service = source("service/AirPodsControlService.kt")
        assertTrue("三态由同一事务租约读取", service.contains("override fun getLinkState(): Int = withBackend"))
        assertTrue("回调要能推三态", service.contains("cb.onLinkState("))
        assertTrue("AIDL 读取口要接上", service.contains("override fun getLinkState(): Int"))
        val query = body(service, "override fun getLinkState(): Int", "override fun getForegroundState()")
        assertFalse(query.contains("getOrDefault("))
        assertFalse(service.contains("LinkState.UNKNOWN_CODE"))
        assertTrue(service.contains("cb.onLinkState(state.code())"))
        // 通知文案也要读同一份，否则会出现"通知说待命、App 说未连接"。
        val notification = body(service, "private fun notificationCard()", "private fun buildServiceNotification(")
        assertTrue(notification.contains("LinkState.SYSTEM_ONLY"))
    }

    @Test
    fun `cross process surface visibility goes through binder`() {
        // R17 的同款坑：注入页在 settings 进程，进程内单例传不过去。
        val session = SourceTree.unit(SourceUnit.PROTOCOL_SESSION)
        assertTrue(session.contains("fun notifyUiSurface("))
        val injector = SourceTree.unit(SourceUnit.SETTINGS_INJECTOR)
        assertTrue(
            "注入页必须走 Binder 上报可见性",
            injector.contains("notifySurfaceAsync(true)")
        )
        assertTrue(injector.contains("notifySurfaceAsync(false)"))
        val visibility = body(injector, "private fun notifySurfaceAsync(", "private fun unregisterStateCallbackAsync(")
        assertTrue(visibility.contains("serviceWorker.execute"))
        assertTrue(visibility.contains("api.notifyUiSurfaceOwned(callback, active)"))
        assertTrue(visibility.contains("control !== api || stateCallback !== callback || !uiSurfaceTracked"))
        val service = source("service/AirPodsControlService.kt")
        assertTrue(service.contains("override fun notifyUiSurface("))
    }

    @Test
    fun `app surfaces pair their visibility registration`() {
        val main = SourceTree.unit(SourceUnit.MAIN_ACTIVITY)
        assertTrue("onStart 必须登记", main.contains("UiSessionRegistry.onSurfaceVisible()"))
        assertTrue("onStop 必须成对注销", main.contains("UiSessionRegistry.onSurfaceHidden()"))
        val onResumeBlock = body(main, "override fun onResume()", "override fun onStop()")
        assertTrue(
            "onResume 里不能再登记一次，否则瞬态覆盖会让计数永久残留",
            !onResumeBlock.contains("onSurfaceVisible()")
        )
    }
}
