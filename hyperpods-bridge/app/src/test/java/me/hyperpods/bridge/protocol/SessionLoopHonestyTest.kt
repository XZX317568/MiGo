package me.hyperpods.bridge.protocol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/** 20261021-sessionloop1：握手的假成功、连接循环的死线程、主动停止被记成掉线。 */
class SessionLoopHonestyTest {

    private val src: String
        get() = SourceTree.unit(SourceUnit.PROTOCOL_SESSION)

    /** 握手的每一轮都要看写结果：第 1 轮之后写失败时 sendPacket 返回 false 而不抛。 */
    @Test
    fun everyHandshakeWriteIsChecked() {
        for (step in 1..6) {
            val transport = AacpSessionTransportTest.Fixture(); transport.failAt = step
            transport.runHandshake()
            org.junit.Assert.assertEquals("write $step", 0, transport.ready)
            org.junit.Assert.assertEquals(listOf(LinkDropReason.CONNECT_FAILED), transport.failures)
        }
        val f = SessionSettingsControllerTest.Fixture(); f.wire.accepted = false
        val failure = runCatching { f.controller.replaySavedSettings() }.exceptionOrNull()
        org.junit.Assert.assertNull(failure)
        assertTrue(f.wire.commands.isEmpty())
        org.junit.Assert.assertEquals(0, f.prefs.commits)
    }

    /** 连接循环被异常打死时必须复位 running，否则 start() 的 CAS 永久 no-op。 */
    @Test
    fun aCrashedConnectLoopReleasesTheFlag() {
        val start = src.substringAfter("fun start() {").substringBefore("fun stop() {")
        assertTrue("要有 finally 复位", start.contains("running.set(false)"))
        assertTrue("要留崩溃日志", start.contains("connect loop crashed"))
        assertTrue("蓝牙服务重启时的属性读取要兜住", src.contains("runCatching { adapter.isEnabled }"))
        assertTrue(src.contains("runCatching { adapter.bondedDevices }"))
    }

    /** 被动待命使用保留事件和低频兜底，不能恢复为周期性发现设备。 */
    @Test
    fun thePassiveBranchBacksOff() {
        val passive = src.substringAfter("if (!canOpenNow)")
            .substringBefore("loggedIdleStop = false")
        assertTrue(src.contains("val canOpenNow = !earlyLidClosedActive("))
        assertTrue(src.contains("connectionPolicy.canOpen("))
        assertTrue(passive.contains("awaitIdleConnectionEvent(iterationWake)"))
        assertFalse(passive.contains("Thread.sleep("))
        assertTrue(src.contains("connectionWake.awaitChange(checkpoint, ConnectionWaitPolicy.IDLE_FALLBACK_MS)"))
    }

    @Test
    fun anInUseEdgeInterruptsAnExistingBackoffWithoutMakingContinuousUseSpin() {
        val sleep = src.substringAfter("val waitStarted = android.os.SystemClock.elapsedRealtime()")
            .substringBefore("private fun awaitIdleConnectionEvent(")
        assertTrue(sleep.contains("val becameActive = inUse && !observedInUse"))
        assertTrue(sleep.contains("observedInUse = inUse"))
        assertTrue(sleep.contains("if (becameInUse) break"))
        assertFalse(sleep.contains("if (isSurfaceInUse()) break"))
    }

    /** 主动 stop 之后 reader 不许再记一次"刚掉线"。 */
    @Test
    fun stoppingIsNotRecordedAsADrop() {
        val stop = src.substringAfter("fun stop() {").substringBefore("fun setNoiseMode(")
        val close = stop.indexOf("closeSocket()")
        val cancel = stop.indexOf("connectionPolicy.cancel(LinkDropReason.NONE)")
        assertTrue("先关 socket 再 cancel", close >= 0 && cancel > close)
        val guard = src.substringAfter("private fun isCurrentControlSession(")
            .substringBefore("private fun failCurrentControlSession(")
        assertTrue("reader/handshake 只接受当前仍运行的代次", guard.contains("running.get() && connected && socket === sock && controlSessionId == sessionId"))
        val f = AacpSessionTransportTest.Fixture(); val socket = f.active!!
        f.transport.admit(socket); f.transport.startReader(socket, f.session)
        f.active = null; f.session++; f.transport.close()
        f.jobs.getValue("HyperPods-aacp-read")()
        assertTrue(f.failures.isEmpty())
        org.junit.Assert.assertEquals(1, socket.closes)
    }
}
