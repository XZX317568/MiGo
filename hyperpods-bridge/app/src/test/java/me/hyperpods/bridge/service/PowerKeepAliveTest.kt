package me.hyperpods.bridge.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/**
 * 「别被划掉 + 别费电」这两件事的结构守卫（20261017-power1）。
 *
 * 背景：开盖弹窗的真电量只在 App 进程里（模块把 L2CAP PSM 4097 留给 App），进程一死弹窗必然空。
 * 所以要让进程活得久：主界面不进最近任务、服务显式不随任务停止、服务本身已经 START_STICKY。
 *
 * 省电则是另一半：曾经有一个**无条件**的 10 秒 Handler 循环（断开、灭屏都在跑），
 * 以及连接循环在空闲时用 250ms 切片睡眠（每秒 4 次唤醒）。这里把两条都钉住。
 */
class PowerKeepAliveTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录（user.dir=" + System.getProperty("user.dir") + "）")
    }

    private fun read(rel: String): String = File(module(), rel).readText()

    private val manifest: String get() = read("src/main/AndroidManifest.xml")
    private val service: String get() = read("src/main/java/me/hyperpods/bridge/service/AirPodsControlService.kt")
    private val session: String get() = SourceTree.unit(SourceUnit.PROTOCOL_SESSION)

    @Test fun theAppSurvivesTaskRemoval() {
        val activity = manifest.substringAfter("android:name=\".ui.MainActivity\"").substringBefore("</activity>")
        assertTrue(
            "主界面必须 excludeFromRecents：最近任务里划掉它等于把真电量一起划掉",
            activity.contains("android:excludeFromRecents=\"true\""),
        )
        val svc = manifest.substringAfter("android:name=\".service.AirPodsControlService\"")
            .substringBefore("</service>")
        assertTrue(
            "服务必须显式 stopWithTask=\"false\"：任务被移除不该停掉服务",
            svc.contains("android:stopWithTask=\"false\""),
        )
        assertTrue("服务必须保持 START_STICKY", service.contains("return START_STICKY"))
    }

    @Test fun theScreenStateReceiverIsRegisteredAndReleased() {
        assertTrue(
            "必须注册亮灭屏接收器（灭屏停表、亮屏立刻补推）",
            service.contains("registerScreenStateReceiver()") &&
                service.contains("Intent.ACTION_SCREEN_ON"),
        )
        assertTrue(
            "onDestroy 必须注销亮灭屏接收器",
            service.contains("screenStateReceiver?.let { receiver ->") &&
                service.contains("unregisterReceiver(receiver)"),
        )
    }

    @Test fun theIdleTickNeverRunsUnconditionally() {
        val tick = service.substringAfter("private val chargingTick = object : Runnable {")
            .substringBefore("private fun armChargingTick")
        assertTrue(
            "补推 tick 必须先问 BatteryPushPolicy.shouldTick(连接态, 亮屏态)",
            tick.contains("BatteryPushPolicy.shouldTick(backend.isConnected(), screenInteractive())"),
        )
        assertTrue(
            "补推按连接亮屏时间选择自适应周期，重新上弦仍由 armChargingTick 管理",
            tick.contains("stateHandler.postDelayed(this,") &&
                tick.contains("BatteryPushPolicy.nextDelayMs(connectedBatteryEpochMs, android.os.SystemClock.elapsedRealtime())") &&
                service.contains("private fun armChargingTick(") &&
                service.contains("if (delayMs <= 0L || firstVisible)"),
        )
        assertFalse(
            "不得再出现无条件的 postDelayed(chargingTick, …)",
            Regex("""postDelayed\(chargingTick,\s*(CHARGING_PUSH_MS|10_000L)""").containsMatchIn(service),
        )
        assertTrue(
            "后端未初始化时不得继续排下一次（等状态回调重新上弦）",
            tick.contains("if (!backendHolder.isInitialized()) return"),
        )
    }

    @Test fun theConnectLoopDoesNotPollFourTimesASecondWhileIdle() {
        assertTrue(
            "等待按既有重试期限和连接态选择，实际唤醒必须接入事件",
            session.contains("ConnectionWaitPolicy.nextWaitMs(idleMs - slept, connected, probeBudget)") &&
                session.contains("connectionWake.awaitChange(wakeCheckpoint, waitMs)"),
        )
        assertTrue(
            "本地页面和已有音频回调必须真正唤醒循环",
            session.contains("UiSessionRegistry.observeVisibility {") &&
                session.contains("mediaActions.onPlaybackActivityChanged = { active ->"),
        )
        assertFalse("不再按 1 秒轮询发现设备", session.contains("IDLE_POLL_SLICE_MS"))
        org.junit.Assert.assertEquals(30_000L,
            me.hyperpods.bridge.protocol.ConnectionWaitPolicy.IDLE_FALLBACK_MS)
        org.junit.Assert.assertEquals(
            8_000L,
            me.hyperpods.bridge.protocol.ConnectionWaitPolicy.CONNECTED_POLL_MS
        )
    }
}
