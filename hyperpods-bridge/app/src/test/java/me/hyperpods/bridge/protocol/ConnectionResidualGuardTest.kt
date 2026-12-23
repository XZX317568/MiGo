package me.hyperpods.bridge.protocol

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 连接层复核：执行真实媒体协调；dump 字段保留静态接线检查。 */
class ConnectionResidualGuardTest {

    private val root = File("src/main/java/me/hyperpods/bridge")

    private fun text(rel: String) = File(root, rel).readText()

    @Test fun newerPeerOwnershipDoesNotStartAnotherClaimLoop() {
        val f = SessionMediaCoordinatorTest.Fixture()
        org.junit.Assert.assertEquals(0, f.coordinator.takeOverAudio())
        f.commands.clear()
        f.coordinator.onOwnershipChangeReceived(false)
        assertTrue(f.commands.none { it.second == listOf(1) })
        assertTrue(f.state.otherDeviceTookOver)
        org.junit.Assert.assertEquals(1, f.yielded)
        assertTrue(f.state.connectionPolicy.isCancelled())
    }

    @Test fun theCooldownIsNotReportedAsSuccess() {
        val f = SessionMediaCoordinatorTest.Fixture()
        org.junit.Assert.assertEquals(0, f.coordinator.takeOverAudio())
        val count = f.commands.size
        org.junit.Assert.assertEquals(me.hyperpods.bridge.AirPodsResult.ERR_BUSY, f.coordinator.takeOverAudio())
        org.junit.Assert.assertEquals(count, f.commands.size)
    }

    @Test fun aFailedYieldReleaseStillCompletesLocalSettlement() {
        val f = SessionMediaCoordinatorTest.Fixture(); f.writeError = java.io.IOException("wire unavailable")
        f.coordinator.onOwnershipChangeReceived(false)
        assertTrue(f.state.peerHoldsAudio)
        assertTrue(f.events.contains("route:hfp"))
        org.junit.Assert.assertEquals("音频在另一设备", f.state.statusMessage)
        assertTrue(f.commands.any { it.second == listOf(0) })
    }

    @Test fun connectionDiagnosticsReachTheDump() {
        val service = text("service/AirPodsControlService.kt")
        assertTrue(service.contains("linkDropReason="))
        assertTrue(service.contains("controlRecoveryAttempts="))
        assertTrue(service.contains("controlRecoveryStopped="))
        assertTrue(service.contains("controlBlockedByUser="))
    }
}