package me.hyperpods.bridge.service

import me.hyperpods.bridge.protocol.HeadTrackingController
import me.hyperpods.bridge.protocol.HeadTrackingState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Structural and behavioral guards for Batch 1 (20261223-poweropt1) power optimizations. */
class PowerOptimizationRegressionTest {

    private fun read(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val candidate = File(dir, rel)
            if (candidate.isFile) return candidate.readText()
            val nested = File(dir, "app/$rel")
            if (nested.isFile) return nested.readText()
            dir = dir.parentFile
        }
        error("Could not find $rel from ${System.getProperty("user.dir")}")
    }

    @Test
    fun wechatNativePumpUsesEventfdAndExitsOnTerminal() {
        org.junit.Assume.assumeFalse(File(System.getProperty("user.dir") ?: ".", "../PUBLIC_SOURCE").isFile || File(System.getProperty("user.dir") ?: ".", "PUBLIC_SOURCE").isFile)
        val cpp = read("src/main/cpp/wechat_owned/owned/platform/android_platform.cpp")
        assertTrue("WeChat pump must use eventfd/poll instead of 20Hz infinite loop",
            cpp.contains("eventfd") && cpp.contains("::poll("))
        assertFalse("Unbounded 50ms infinite loop must be removed",
            cpp.contains("for(;;) {pump();std::this_thread::sleep_for(std::chrono::milliseconds(50));}"))
    }

    @Test
    fun deviceSupportOnlyRewritesPrefsWhenIdentitiesChange() {
        val src = read("src/main/java/me/hyperpods/bridge/xposed/DeviceSupport.kt")
        assertTrue(src.contains("val previousIdentities = registry.identities()"))
        assertTrue(src.contains("if (currentIdentities != previousIdentities)"))
    }

    @Test
    fun officialWidgetBatterySkipsXiaomiBluetoothHelperProcess() {
        val src = read("src/main/java/me/hyperpods/bridge/xposed/OfficialWidgetBattery.kt")
        assertTrue(src.contains("""if (context.packageName == "com.xiaomi.bluetooth") return"""))
    }

    @Test
    fun notificationTargetDoesNotRetainFullNotificationAndFiltersOngoing() {
        val src = read("src/main/java/me/hyperpods/bridge/head/comms/HeadGestureNotificationListener.kt")
        assertFalse("NotificationTarget must not retain Notification as a member property",
            src.contains("private val notification = sbn.notification"))
        assertTrue("Ongoing notifications must be ignored",
            src.contains("sbn.isOngoing") && src.contains("FLAG_ONGOING_EVENT"))
    }

    @Test
    fun orphanHeadTrackingStreamTriggersThrottledStop() {
        var stops = 0
        var stopSucceeds = false
        val controller = HeadTrackingController(
            sendStart = { true },
            sendStop = { stops++; stopSucceeds }
        )
        val ready = HeadTrackingState(
            address = "AA:BB:CC:DD:EE:FF", sessionId = 1L, ready = true,
            worn = true, localAudio = true, support = true, wearGeneration = 1L
        )
        assertTrue(controller.start(ready))
        controller.stop(ready.address, ready.sessionId)
        assertEquals("Initial failed stop attempt", 1, stops)
        val dummy = ByteArray(12)
        controller.receive(dummy, ready, 1_000L)
        assertEquals("Immediate trailing packet arms retry timer without spamming", 1, stops)
        controller.receive(dummy, ready, 2_500L)
        assertEquals("Throttled within 2s", 1, stops)
        stopSucceeds = true
        controller.receive(dummy, ready, 3_000L)
        assertEquals("Retries stop after 2s if orphan stream persists", 2, stops)
        controller.receive(dummy, ready, 6_000L)
        assertEquals("No further retries once stop succeeds", 2, stops)
    }

    @Test
    fun scoreRingStopsInfiniteAnimatorWhenHidden() {
        val src = read("src/main/java/me/hyperpods/bridge/ui/DiagnosticsView.kt")
        assertTrue(src.contains("override fun onVisibilityChanged("))
        assertTrue(src.contains("override fun onWindowVisibilityChanged("))
    }

    @Test
    fun protocolSessionWaitsOnBluetoothOffWithoutSpinning() {
        val src = read("src/main/java/me/hyperpods/bridge/protocol/ProtocolSession.kt")
        assertTrue(src.contains("awaitBluetoothEnabledEvent(iterationWake)"))
        assertTrue(src.contains("0x17.toByte() -> Unit"))
    }

    @Test
    fun stateChangeCoalescingCannotStickWhileBackendIsStillInitializing() {
        val service = read("src/main/java/me/hyperpods/bridge/service/AirPodsControlService.kt")
        val listener = service.substringAfter("owner.setOnStateChanged {").substringBefore("owner.onStart()")
        assertTrue("Readiness helper must check the lazy backend holder",
            service.contains("private fun backendReadyForStateRead(): Boolean = !destroyed && backendHolder.isInitialized()"))
        val guardAt = listener.indexOf("if (!backendReadyForStateRead())")
        assertTrue("State-change listener must handle the lazy backend not being ready yet", guardAt >= 0)
        val guardBlock = listener.substring(guardAt)
        assertTrue("Backend-not-ready path must release stateChangeQueued",
            guardBlock.substringBefore("return@setOnStateChanged").contains("stateChangeQueued.set(false)"))
        assertTrue("Ready backend must still schedule the state capture",
            listener.contains("readState { backend ->"))
    }

    @Test
    fun peerIslandSupportsScreenInteractiveGating() {
        val src = read("src/main/java/me/hyperpods/bridge/service/PeerIslandPublisher.kt")
        assertTrue(src.contains("fun onScreenStateChanged(interactive: Boolean)"))
        val service = read("src/main/java/me/hyperpods/bridge/service/AirPodsControlService.kt")
        assertTrue(service.contains("peerIsland.onScreenStateChanged(false)"))
        assertTrue(service.contains("peerIsland.onScreenStateChanged(true)"))
    }
}
