package me.hyperpods.bridge.protocol

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class WearRouteWiringTest {
    private fun root(): File {
        var f = File(System.getProperty("user.dir") ?: ".")
        while (!File(f, "app/src/main/AndroidManifest.xml").isFile) f = f.parentFile ?: error("root")
        return f
    }
    private fun source(path: String) = File(root(), "app/src/main/java/me/hyperpods/bridge/$path.kt").readText()
    @Test fun productionReplayIsInFullGate() {
        org.junit.Assume.assumeTrue(File(root(), "tools/verify.ps1").isFile)
        assertTrue(File(root(), "tools/state-regression/run.ps1").readText().contains("WearRouteRegression"))
    }
    @Test fun bridgeInstallsAutomaticSelectorAndAuthenticatesState() {
        assertTrue(source("xposed/BluetoothA2dpBridge").contains("WearAudioRouting.install(context.applicationContext)"))
        val routing = source("xposed/WearAudioRouting")
        assertTrue(routing.contains("\"setA2dpActiveDevice\""))
        assertTrue(routing.contains("ModuleContract.A2DP_CONTROL_PERMISSION"))
        assertTrue(routing.contains("A2dpServiceBinder"))
        assertTrue(routing.contains("policy.selectionEpoch != epoch"))
        assertTrue(routing.contains("policy.canSelectDeferred(address)"))
        assertFalse(routing.contains("disconnectAudio"))
        assertFalse(routing.contains("setConnectionPolicy"))
    }
    @Test fun backendRecoversThroughExistingAuthenticatedBinderNotExportedStart() {
        val routing = source("xposed/WearAudioRouting")
        assertTrue(routing.contains("Context.BIND_AUTO_CREATE"))
        assertTrue(routing.contains("IAirPodsControl.Stub.asInterface(binder)?.isServiceReady"))
        assertTrue(routing.contains("onBindingDied"))
        assertFalse(routing.contains("startService("))
    }
    @Test fun anIdleBatteryProbeDoesNotDropTheOnlyWearSensorStream() {
        val session = source("protocol/ProtocolSession")
        assertTrue(session.contains("val keepObservation = keepProbeObservation()"))
        assertTrue(session.contains("retainedObservation = connected && keepProbeObservation()"))
        assertTrue(session.contains("keepWearObservation() && (!connectionPolicy.isOpeningProbe() || headTracking.isActive)"))
        assertTrue(session.contains("connectionPolicy.shouldCloseProbeSession(now, preservePending = keepObservation)"))
        assertTrue(session.contains("if (!finished || keepObservation || !connected) return@synchronized false"))
        assertTrue(session.contains("keepWearObservation(): Boolean = (earDetection && systemLinkUp) || headTracking.isActive"))
    }
    @Test fun everyRoutePublisherUsesTheCompleteWearSnapshot() {
        val f = SessionMediaCoordinatorTest.Fixture(); f.ear(2, 2)
        assertTrue(f.wear.last().bothOut)
        f.coordinator.onPlaybackPaused()
        assertTrue(f.wear.last().bothOut); assertFalse(f.wear.last().worn)
        f.coordinator.syncPeerHoldsAudioToBridge()
        assertTrue(f.wear.last().bothOut); assertFalse(f.wear.last().select)
        f.coordinator.takeOverAudio()
        val selected = f.wear.first { it.select }
        assertEquals(f.deviceAddress, selected.address); assertFalse(selected.peer)
        assertTrue(selected.bothOut); assertFalse(selected.inCase)
    }
    @Test fun caseReturnReleasesOnlyMatchingMediaOutputAndRechecksQueuedState() {
        val routing = source("xposed/WearAudioRouting")
        assertTrue(routing.contains("active?.address?.uppercase() != address"))
        assertTrue(routing.contains("!policy.shouldReleaseToPhone(address)"))
        assertTrue(routing.contains("releaseUnwornOutput(target)"))
        assertTrue(routing.contains("}, EarWearPolicy.OUTPUT_RELEASE_DELAY_MS)"))
        assertTrue(routing.contains("XposedBridge.hookAllConstructors(cls"))
        val f = SessionMediaCoordinatorTest.Fixture()
        f.state.appBatteryReport = me.hyperpods.bridge.backend.AppBatterySnapshot(17L, 2L,
            me.hyperpods.bridge.backend.AppBatterySnapshot.Slot(80, true),
            me.hyperpods.bridge.backend.AppBatterySnapshot.Slot(75, true),
            me.hyperpods.bridge.backend.AppBatterySnapshot.Slot(60, false))
        f.ear(0, 0)
        assertTrue(f.wear.last().inCase); assertTrue(f.wear.last().bothOut)
        assertFalse(f.wear.last().worn)
        f.state.controlSessionId++
        f.coordinator.publishWearRoute()
        assertFalse("old battery cannot label the new session in-case", f.wear.last().inCase)
    }
}
