package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.protocol.bluetooth.AACPManager.Companion.AudioSource
import me.hyperpods.bridge.protocol.bluetooth.AACPManager.Companion.AudioSourceType
import org.junit.Assert.*
import org.junit.Test

/** Real return engine: ordinary playback/cancellation must not leave an unsolicited failure island. */
class PeerReturnFailureLifecycleTest {
    private fun source(f: SessionMediaCoordinatorTest.Fixture, local: Boolean) {
        f.audioSource = AudioSource(if (local) f.state.localMac else "11:22:33:44:55:66",
            AudioSourceType.MEDIA)
        f.coordinator.onAudioSourceReceived(byteArrayOf())
    }

    private fun failedWithoutYield() = SessionMediaCoordinatorTest.Fixture().also {
        it.accepted = false
        assertEquals(AirPodsResult.ERR_PROTOCOL, it.coordinator.takeOverAudio())
        assertEquals("failed", it.state.peerAudio.phase)
        assertFalse(it.state.otherDeviceTookOver)
    }

    @Test fun aFreshLocalReportAndExactRouteClearFailureEvenWithoutEarlierYield() {
        val f = failedWithoutYield()
        val commands = f.commands.toList()
        f.activeRoute = true
        source(f, local = true)
        assertEquals("local", f.state.peerAudio.occupancy)
        assertEquals("idle", f.state.peerAudio.phase)
        assertFalse(f.state.peerAudio.visible)
        assertEquals(commands, f.commands)
        assertEquals(0, f.playCount)
        assertTrue(f.resumedTokens.isEmpty())
    }

    @Test fun speakerOrOtherHeadsetCannotClearARealManualFailure() {
        val f = failedWithoutYield()
        f.activeRoute = false
        source(f, local = true)
        assertEquals("failed", f.state.peerAudio.phase)
        assertTrue(f.state.peerAudio.visible)
        assertTrue(f.state.peerAudio.canReturn)
        assertEquals(0, f.playCount)
    }

    @Test fun anOldPassiveRecoveryReplyCannotClearAReplacementSessionOrPeer() {
        for (change in listOf("session", "socket", "target", "remote", "call", "access", "newRequest", "stop")) {
            val f = failedWithoutYield()
            var reply: ((Boolean) -> Unit)? = null
            f.routeQuery = { reply = it }
            source(f, local = true)
            assertNotNull("recovery must first have queried the target route", reply)
            when (change) {
                "session" -> f.state.controlSessionId++
                "socket" -> f.socketIdentity = Any()
                "target" -> f.deviceAddress = "AA:BB:CC:DD:EE:11"
                "remote" -> source(f, local = false)
                "call" -> f.call = true
                "access" -> f.enhancementAccess = false
                "newRequest" -> { f.accepted = true; f.coordinator.takeOverAudio() }
                "stop" -> f.state.running.set(false)
            }
            val phase = f.state.peerAudio.phase
            val occupancy = f.state.peerAudio.occupancy
            reply!!(true)
            assertEquals(change, phase, f.state.peerAudio.phase)
            assertEquals(change, occupancy, f.state.peerAudio.occupancy)
            assertTrue(f.resumedTokens.isEmpty())
        }
    }

    @Test fun normalPauseAndCallCancelWithoutFailureOrLateClaims() {
        for (manual in listOf(false, true)) for (reason in listOf("pause", "call", "epoch")) {
            val f = SessionMediaCoordinatorTest.Fixture()
            assertEquals(AirPodsResult.OK, f.coordinator.takeOverAudio(manual))
            val commands = f.commands.toList()
            when (reason) {
                "pause" -> f.coordinator.onPlaybackPaused()
                "call" -> { f.call = true; f.coordinator.refreshPeerCallState() }
                "epoch" -> f.epoch++
            }
            f.run("takeover")
            assertEquals("$manual/$reason", "idle", f.state.peerAudio.phase)
            assertFalse("$manual/$reason", f.state.peerAudio.visible)
            assertEquals(commands, f.commands)
            assertEquals(0, f.playCount)
        }
    }

    @Test fun backgroundTransportFailureDoesNotCreateAFailureIsland() {
        val f = SessionMediaCoordinatorTest.Fixture()
        f.accepted = false
        assertEquals(AirPodsResult.ERR_PROTOCOL, f.coordinator.takeOverAudio(false))
        assertEquals("idle", f.state.peerAudio.phase)
        assertFalse(f.state.peerAudio.visible)
        assertNotEquals("已切回手机", f.state.statusMessage)
    }

    @Test fun backgroundTimeoutKeepsRemoteOccupancyWithoutFailurePresentation() {
        val f = SessionMediaCoordinatorTest.Fixture()
        source(f, local = false)
        assertEquals(AirPodsResult.OK, f.coordinator.takeOverAudio(false))
        f.run("takeover")
        assertEquals("idle", f.state.peerAudio.phase)
        assertEquals("remote_media", f.state.peerAudio.occupancy)
        assertTrue(f.state.peerAudio.visible)
        assertTrue(f.state.peerAudio.canReturn)
        assertNotEquals("已切回手机", f.state.statusMessage)
    }

    @Test fun timeoutChecksExistingFreshEvidenceOnceWhenRouteHasJustRecovered() {
        val f = SessionMediaCoordinatorTest.Fixture()
        assertEquals(AirPodsResult.OK, f.coordinator.takeOverAudio())
        var supplied = false
        f.onSleep = {
            if (!supplied) { supplied = true; source(f, local = true) }
            if (f.clock >= f.state.peerAudio.deadline) f.activeRoute = true
        }
        f.run("takeover")
        assertEquals("idle", f.state.peerAudio.phase)
        assertEquals("local", f.state.peerAudio.occupancy)
        assertFalse(f.state.peerAudio.visible)
        assertEquals(0, f.playCount)
        assertTrue(f.resumedTokens.isEmpty())
    }

    @Test fun laterIdleSourceKeepsIndependentFreshOwnershipForPassiveRecovery() {
        val f = SessionMediaCoordinatorTest.Fixture()
        assertEquals(AirPodsResult.OK, f.coordinator.takeOverAudio())
        var supplied = false
        f.onSleep = {
            if (!supplied) {
                supplied = true
                f.coordinator.onOwnershipChangeReceived(true)
                f.audioSource = AudioSource("00:00:00:00:00:00", AudioSourceType.NONE)
                f.coordinator.onAudioSourceReceived(byteArrayOf())
            }
            if (f.clock >= f.state.peerAudio.deadline) f.activeRoute = true
        }
        f.run("takeover")
        assertEquals("idle", f.state.peerAudio.phase)
        assertEquals("local", f.state.peerAudio.occupancy)
        assertFalse(f.state.peerAudio.visible)
        assertTrue(f.resumedTokens.isEmpty())
        assertEquals(0, f.playCount)
    }

    @Test fun noFreshHeadsetEvidenceStillLeavesManualTimeoutAsFailureOnTheCorrectRoute() {
        val f = SessionMediaCoordinatorTest.Fixture()
        f.activeRoute = true
        assertEquals(AirPodsResult.OK, f.coordinator.takeOverAudio())
        f.run("takeover")
        assertEquals("failed", f.state.peerAudio.phase)
        assertTrue(f.state.peerAudio.visible)
        assertTrue("route alone cannot create a passive recovery", f.routeAddresses.isEmpty())
        assertNotEquals("已切回手机", f.state.statusMessage)
    }

    @Test fun zeroSequenceCannotFabricateLocalRecovery() {
        val peer = PeerAudioState()
        assertNotNull(peer.begin(10_000L, requireRemote = false))
        peer.fail()
        assertFalse(peer.reconcileLocal(0L))
        assertEquals("failed", peer.phase)
    }

    @Test fun hijackRetiresTheOldWorkerBeforeTheNewHandoffRecordsItsPause() {
        for (manual in listOf(false, true)) {
            val f = SessionMediaCoordinatorTest.Fixture()
            f.wearOne()
            f.connectedDevices = listOf(
                me.hyperpods.bridge.protocol.bluetooth.AACPManager.Companion.ConnectedDevice(
                    "11:22:33:44:55:66", 0, 1, null))
            source(f, local = false)
            assertEquals(AirPodsResult.OK, f.coordinator.takeOverAudio(manual))
            f.coordinator.onOwnershipToFalseRequest("11:22:33:44:55:66", false)
            assertEquals("idle", f.state.peerAudio.phase)
            val token = f.state.peerAudio.interruption
            assertNotNull("the new handoff must retain its own pause receipt", token)
            val commands = f.commands.toList()
            val status = f.state.statusMessage
            f.run("takeover")
            assertEquals(status, f.state.statusMessage)
            assertEquals(token, f.state.peerAudio.interruption)
            assertFalse(token in f.cancelledTokens)
            assertEquals(commands, f.commands)
            assertTrue(f.resumedTokens.isEmpty())
            f.clock += 1_000L
            assertEquals(AirPodsResult.OK, f.coordinator.takeOverAudio())
            f.activeRoute = true
            f.onSleep = { f.onSleep = {}; f.coordinator.onOwnershipChangeReceived(true) }
            f.run("takeover")
            assertEquals("confirmed", f.state.peerAudio.phase)
            assertEquals(listOf(token), f.resumedTokens)
        }
    }
}
