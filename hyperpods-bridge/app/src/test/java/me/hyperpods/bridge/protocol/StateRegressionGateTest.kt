package me.hyperpods.bridge.protocol

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/** The behavioral replay is part of verify/deliver, not a one-off audit that silently rots. */
class StateRegressionGateTest {
    private fun root(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "app/src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        error("Project root not found")
    }

    @Test fun productionStateReplayIsGated() {
        org.junit.Assume.assumeTrue(File(root(), "tools/verify.ps1").isFile)
        val verify = File(root(), "tools/verify.ps1").readText()
        assertTrue(verify.contains("state-regression\\run.ps1"))
        assertTrue(verify.contains("FAIL: 生产状态迁移回归未通过"))
        assertTrue(File(root(), "tools/state-regression/StateRegression.java").isFile)
        assertTrue(File(root(), "tools/state-regression/run.ps1").readText().contains("EarMediaRegression"))
        assertTrue(File(root(), "tools/state-regression/run.ps1").readText().contains("ConnectionSessionRegression"))
        assertTrue(File(root(), "tools/state-regression/run.ps1").readText().contains("AacpReservationRegression"))
        assertTrue(File(root(), "tools/state-regression/AacpReservationRegression.java").isFile)
        assertTrue(File(root(), "tools/state-regression/run.ps1").readText().contains("IdleWakeRegression"))
        assertTrue(File(root(), "tools/state-regression/run.ps1").readText().contains("ConnectionWaitRegression"))
        assertTrue(File(root(), "tools/state-regression/run.ps1").readText().contains("SettingsReportRegression"))
        assertTrue(File(root(), "tools/state-regression/run.ps1").readText().contains("Studio3ModeRegression"))
        assertTrue(File(root(), "tools/state-regression/ConnectionSessionRegression.java").isFile)
        assertTrue(File(root(), "tools/state-regression/SettingsReportRegression.java").isFile)
        assertTrue(File(root(), "tools/state-regression/run.ps1").readText().contains("TakeoverPlaybackRegression"))
        assertTrue(File(root(), "tools/state-regression/run.ps1").readText().contains("MultipointReclaimRegression"))
        assertTrue(File(root(), "tools/state-regression/MultipointReclaimRegression.java").isFile)
        assertTrue(File(root(), "tools/state-regression/run.ps1").readText().contains("tools\\daily-regression\\run.ps1"))
    }

    @Test fun singleDeviceStillObservesPlaybackAndDisablingClearsResumeOwnership() {
        val session = SourceTree.unit(SourceUnit.PROTOCOL_SESSION)
        val start = session.substringAfter("fun start() {").substringBefore("fun stop() {")
        assertTrue(start.contains("mediaActions.start()"))
        assertFalse(start.contains("if (multiDeviceEnabled) mediaActions.start()"))
        val f = SessionMediaCoordinatorTest.Fixture()
        f.coordinator.setMultiDeviceEnabled(false)
        assertTrue(f.events.contains("clear:multipoint")); assertTrue(f.events.contains("media:start"))
        f.coordinator.updateEarDetection(false)
        org.junit.Assert.assertEquals(1, f.cleared)
    }

    @Test fun lidTimingAndIdentityRecoveryRemainInTheProductionGate() {




        val replay = File(root(), "tools/state-regression/LidIntentRegression.java").readText()
        assertTrue(replay.contains("connect starts before the popup client is registered"))
        assertTrue(replay.contains("lid connect uses native cached-device action without button scan pause"))
        assertTrue(replay.contains("closing during native connection dismisses without waiting for handshake"))
        assertTrue(replay.contains("call started before queued connect still vetoes it"))
        val repair = File(root(), "app/src/main/java/me/hyperpods/bridge/xposed/NativeFastConnectRepair.kt").readText()
        val connect = repair.substringAfter("private fun startConnectOnHostThread(")
            .substringBefore("internal inline fun safely(")
        assertTrue(connect.contains("lidConnectionBlocked(context)"))
        assertTrue(connect.contains("\"getDeviceConnectState\""))
        assertTrue(connect.contains("\"connect\", true"))
        assertFalse(connect.contains("\"startPairAndConnectLocal\""))
        assertFalse(connect.contains("\"stopBleScan\""))
    }

    @Test fun delayedTakeoverCannotPlayOrClaimAfterPlaybackIntentIsRevoked() {
        for (cancel in listOf("pause", "player", "session")) {
            val f = SessionMediaCoordinatorTest.Fixture()
            org.junit.Assert.assertEquals(0, f.coordinator.takeOverAudio())
            f.onSleep = { when (cancel) {
                "pause" -> f.coordinator.onPlaybackPaused()
                "player" -> f.epoch++
                "session" -> f.state.controlSessionId++
            } }
            f.run("takeover")
            org.junit.Assert.assertEquals(cancel, 0, f.playCount)
            org.junit.Assert.assertEquals(cancel, 1, f.commands.size)
        }
    }

    @Test fun playbackReclaimRequiresCurrentEpochAndWearEligibility() {
        val f = SessionMediaCoordinatorTest.Fixture()
        // 真实耳机报告：先把占用置为远端。否则下面两个负例会被入口的 remote 预检挡掉，
        // 从而在没验证佩戴/epoch 的情况下"碰巧通过"。
        val peer = "11:22:33:44:55:66"
        f.state.peerAudio.source(peer, "media", f.state.localMac)
        assertTrue(f.state.peerAudio.remote)
        org.junit.Assert.assertEquals(peer, f.state.peerAudio.peer)
        // 负例一：占用是真的、epoch 也是当前的，唯一不合格的是佩戴。
        assertTrue(f.isMusicReclaimCurrent(f.epoch))
        assertTrue(f.state.settings.earDetection)
        assertFalse(f.state.leftStablyWorn || f.state.rightStablyWorn)
        f.coordinator.onMusicReclaimRequested(f.epoch)
        assertTrue("unworn playback cannot claim", f.commands.isEmpty())
        assertTrue(f.jobs.isEmpty())
        org.junit.Assert.assertEquals("idle", f.state.peerAudio.phase)
        // 负例二：佩戴门槛已关闭，唯一不合格的是 epoch 落后。
        f.state.settings.earDetection = false
        assertFalse(f.isMusicReclaimCurrent(f.epoch - 1))
        f.coordinator.onMusicReclaimRequested(f.epoch - 1)
        assertTrue("old playback cannot claim", f.commands.isEmpty())
        assertTrue(f.jobs.isEmpty())
        org.junit.Assert.assertEquals("idle", f.state.peerAudio.phase)
        // 占用在两个负例之间没有被撤销，所以拦截确实来自佩戴/epoch。
        assertTrue(f.state.peerAudio.remote)
        f.coordinator.onMusicReclaimRequested(f.epoch)
        org.junit.Assert.assertEquals(listOf(listOf(1)), f.commands.map { it.second })
        assertTrue(f.state.holdOwnershipUntilMs == 0L)
        // 同一真实占用下，唯一被放行的就是"当前 epoch + 佩戴达标"那次。
        assertTrue(f.state.peerAudio.remote)
        assertTrue(f.jobs.containsKey("HyperPods-takeover"))
    }

    @Test fun playbackReclaimRequiresActualRemoteOccupancy() {
        for (source in listOf("local", "unknown")) {
            val f = SessionMediaCoordinatorTest.Fixture()
            f.state.settings.earDetection = false
            f.state.peerAudio.source(if (source == "local") f.state.localMac else null,
                "media", f.state.localMac)
            // 佩戴门槛已关闭、epoch 也是当前的，唯一挡得住的就是"没有真实远端占用"。
            assertFalse("$source is not remote occupancy", f.state.peerAudio.remote)
            f.coordinator.onMusicReclaimRequested(f.epoch)
            assertTrue("$source cannot claim despite the legacy non-owner state", f.commands.isEmpty())
            org.junit.Assert.assertEquals("idle", f.state.peerAudio.phase)
            assertTrue(f.jobs.isEmpty())
        }
    }

    @Test fun initializationRestoresNormalizedMultipointPreferencesBeforeBroadcast() {
        val session = SourceTree.unit(SourceUnit.PROTOCOL_SESSION)
        val init = session.substringAfter("    init {").substringBefore("fun start() {")
        assertTrue(init.indexOf("restoreMultipointPreferences()") >= 0)
        assertFalse(init.contains("syncPeerHoldsAudioToBridge()"))
        val admission = session.substringAfter("private fun tryControlAdmission(")
            .substringBefore("private fun startHandshake(")
        assertTrue(admission.indexOf("controlReady = true") >= 0)
        assertTrue(admission.indexOf("controlReady = true") < admission.indexOf("syncPeerHoldsAudioToBridge()"))
    }

    @Test fun mediaClassificationAndConversationBoundariesRemainGated() {
        val media = File(root(), "app/src/main/java/me/hyperpods/bridge/protocol/MediaActions.kt").readText()
        val classification = media.substringAfter("private fun hasMusicOrMovie(").substringBefore("private fun dispatch(")
        assertTrue(classification.contains("USAGE_MEDIA"))
        assertTrue(classification.contains("USAGE_GAME"))
        assertFalse(classification.trimEnd().endsWith("return audioManager.isMusicActive\n    }"))
        val replay = File(root(), "tools/state-regression/MultipointReclaimRegression.java").readText()
        assertTrue(replay.contains("officialSwitchingBoundaries();"))
        assertTrue(replay.contains("peer_call_packet_revokes_unworn_play_even_after_call_ends"))
        assertTrue(replay.contains("third_host_handoff_does_not_create_parallel_reclaims"))
    }

    @Test fun batteryApplicationUsesOneNormalizedReport() {
        val session = SourceTree.unit(SourceUnit.PROTOCOL_SESSION)
        val apply = session.substringAfter("private fun applyBatteryList(")
            .substringBefore("private fun publishBatteryFeed()")
        assertTrue(apply.contains("AppBatterySnapshot.fromReport("))
        assertTrue(apply.contains("batteryLeft = report.left.level"))
        assertTrue(apply.contains("appBatteryReport = report"))
        assertFalse(apply.contains("coerceIn"))
    }
}
