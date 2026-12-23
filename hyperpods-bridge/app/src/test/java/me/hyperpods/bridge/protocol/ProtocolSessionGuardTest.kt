package me.hyperpods.bridge.protocol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/**
 * 20261021-protofix1：AACP 会话的三处「停不下来 / 看不到」+ 两处跨线程字段。
 *
 * 没有 androidTest / Robolectric，会话线程与蓝牙栈都跑不起来，所以钉源码结构 ——
 * 与 `RenameCommitWiringTest` / `WidgetSurfaceTest` 同一手法。
 */
class ProtocolSessionGuardTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private fun source(rel: String): String = File(module(), "src/main/java/me/hyperpods/bridge/" + rel).readText()

    @Test fun identityRecoveryRetainsItsProductionReplays() {
        val replay = File(module(), "src/renderTest/java/me/hyperpods/bridge/protocol/ProtocolAdmissionReplayTest.kt").readText()
        for (scenario in listOf("identityTimeoutAndBlankReportRemainRetryableWithinTheExistingBudget",
            "legacyMixedRejectionAllowsFreshVerificationWithoutLosingSettings",
            "identityTimeoutRecoversOnANewSocketWithoutReselectingTheDevice")) {
            assertTrue("production identity replay missing: $scenario", replay.contains("@Test fun $scenario("))
        }
        val session = SourceTree.unit(SourceUnit.PROTOCOL_SESSION)
        val deadline = body(session, "private fun startIdentityDeadline(")
        assertTrue(deadline.contains("failCurrentIdentity(sock, sessionId)"))
        assertFalse(deadline.contains("rejectCurrentDevice"))
        val activityReplay = File(module(), "src/renderTest/java/me/hyperpods/bridge/ui/PairedAirPodsSelectionLifecycleTest.kt").readText()
        assertTrue(activityReplay.contains("@Test fun automaticIdentityRecoveryClearsTheSelectedDevicesOldFailure("))
        assertTrue(activityReplay.contains("@Test fun rejectedDispatchCannotBeClearedByAnUnrelatedSuccessfulConnection("))
    }

    private fun body(text: String, sig: String): String {
        val i = text.indexOf(sig)
        assertTrue("找不到 " + sig, i >= 0)
        val j = Regex("(?m)^ {4}(?:///|/\\*\\*|@|private |internal |override |fun )")
            .find(text, i + sig.length)?.range?.first ?: text.length
        return text.substring(i, j)
    }

    /** 查找充电盒的扫描/GATT 只有 FindMyCaseSound.stop() 能取消，会话停止时必须调用。 */
    @Test
    fun stoppingTheSessionAlsoStopsTheCaseFindScan() {
        val session = SourceTree.unit(SourceUnit.PROTOCOL_SESSION)
        val stop = body(session, "fun stop() {")
        assertTrue("stop() 必须关闭当前模块会话", stop.contains("closeSocket()"))
        assertTrue("关闭会话必须停掉查找充电盒",
            body(session, "private fun closeSocket(").contains("findMyCaseSound.stop()"))
    }

    /** 空闲退避最长 120s，期间系统链路恢复必须能唤醒它，否则控制通道要等两分钟。 */
    @Test
    fun theIdleBackoffWakesUpWhenTheSystemLinkComesBack() {
        val session = SourceTree.unit(SourceUnit.PROTOCOL_SESSION)
        assertTrue(
            "睡眠分片里要复查系统链路",
            session.contains("系统链路恢复，跳过剩余空闲等待")
        )
        val loop = body(session, "private fun tryConnectLoop(loopGeneration: Long) {")
        val wait = loop.substringAfter("val waitStarted =").substringBefore("private fun awaitIdleConnectionEvent(")
        assertTrue("等待内重新读取真实状态", wait.contains("device?.let { queryDeviceConnected(it) }"))
        assertTrue("只在确认恢复后缩短等待", wait.contains("reading == true && !systemLinkUp"))
        assertTrue("同时观察真实断开，未知保持原状", wait.contains("updateSystemLink(reading)"))
    }

    /** 出队的设置动作返回失败时，至少要留痕（调用方早已拿到 OK）。 */
    @Test
    fun queuedControlsReportTheirReturnCode() {
        val session = SourceTree.unit(SourceUnit.PROTOCOL_SESSION)
        assertTrue("排队动作的返回码要落日志", session.contains("queued control failed after handshake: code="))
    }

    /** 跨线程读的字段必须 volatile：普通字段在 JMM 下可能读到旧 socket / 旧所有权。 */
    @Test
    fun crossThreadSessionFieldsAreVolatile() {
        val manager = source("protocol/bluetooth/BluetoothConnectionManager.kt")
        assertTrue("aacpSocket 要 volatile", manager.contains("@Volatile var aacpSocket"))
        val aacp = source("protocol/bluetooth/AACPManager.kt")
        assertTrue("owns 要 volatile", aacp.contains("@Volatile var owns"))
        assertTrue("audioSource 要 volatile", aacp.contains("@Volatile var audioSource"))
    }

    /**
     * 建链的兜底不能把 **stdout（fd=1）** 当成"已 accept 的蓝牙 fd" 交给 BluetoothSocket：
     * 那样写包会写进 stdout、`close()` 会关掉 stdout，而日志仍打 "created via constructor #N"。
     * 旧平台正常出站构造器需要 fd=-1（尚无描述符）；它的可用性由
     * ClassicSocketPlatformReplayTest 通过真实 API29 构造器与 close 验证。
     */
    @Test
    fun theSocketFallbacksNeverAdoptStdout() {
        val manager = source("protocol/bluetooth/BluetoothConnectionManager.kt")
        assertFalse("不许再传 fd=1 的构造器兜底", manager.contains("to arrayOf(device, type, 1,"))
        assertFalse("不许再传 fd=1 的构造器兜底（另一条签名）", manager.contains("to arrayOf(type, 1,"))
        assertFalse("Classic channels cannot fall back to LE CoC", manager.contains("device.createL2capChannel(psm)"))
        assertTrue(manager.contains("Classic L2CAP socket construction unavailable"))
    }
}
