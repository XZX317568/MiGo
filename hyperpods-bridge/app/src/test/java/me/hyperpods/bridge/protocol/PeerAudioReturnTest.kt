package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.protocol.bluetooth.AACPManager.Companion.AudioSource
import me.hyperpods.bridge.protocol.bluetooth.AACPManager.Companion.AudioSourceType
import me.hyperpods.bridge.protocol.bluetooth.AACPManager.Companion.ConnectedDevice
import org.junit.Assert.*
import org.junit.Test

class PeerAudioReturnTest {
    private val peer = "11:22:33:44:55:66"
    private fun remote(f: SessionMediaCoordinatorTest.Fixture, type: AudioSourceType = AudioSourceType.MEDIA) {
        f.connectedDevices = listOf(ConnectedDevice(peer, 0, 1, null))
        f.audioSource = AudioSource(peer, type)
        f.coordinator.onAudioSourceReceived(byteArrayOf())
    }
    private fun request(f: SessionMediaCoordinatorTest.Fixture) = f.coordinator.returnAudio(
        f.deviceAddress!!, f.state.controlSessionId, f.state.peerAudio.generation)

    @Test fun repeatedSourceKeepsOneOccupancyGenerationAndUnknownName() {
        val f = SessionMediaCoordinatorTest.Fixture(); remote(f)
        val generation = f.state.peerAudio.generation
        repeat(3) { remote(f) }
        assertEquals(generation, f.state.peerAudio.generation)
        assertEquals("", f.state.peerAudio.name)
        remote(f, AudioSourceType.CALL)
        assertEquals(generation, f.state.peerAudio.generation)
        assertFalse(f.state.peerAudio.canReturn)
        remote(f); assertTrue(f.state.peerAudio.canReturn)
    }

    @Test fun admissionIsNotCompletionAndDuplicateDoesNotExtendDeadline() {
        val f = SessionMediaCoordinatorTest.Fixture(); remote(f)
        assertEquals(AirPodsResult.OK, request(f))
        val deadline = f.state.peerAudio.deadline
        assertEquals("requesting", f.state.peerAudio.phase)
        assertEquals(AirPodsResult.ERR_BUSY, request(f))
        assertEquals(deadline, f.state.peerAudio.deadline)
        assertTrue(f.commands.isEmpty()); assertEquals(0, f.playCount)
    }

    @Test fun staleButtonsAndBothCallsCannotDispatch() {
        val f = SessionMediaCoordinatorTest.Fixture(); remote(f)
        for ((address, session, generation) in listOf(Triple("00:00:00:00:00:01", 17L, f.state.peerAudio.generation),
            Triple(f.deviceAddress!!, 16L, f.state.peerAudio.generation), Triple(f.deviceAddress!!, 17L, -1L))) {
            assertEquals(AirPodsResult.ERR_INVALID_ARG, f.coordinator.returnAudio(address, session, generation))
        }
        f.call = true; assertEquals(AirPodsResult.ERR_NOT_READY, request(f))
        assertEquals(AirPodsResult.ERR_BUSY, f.coordinator.takeOverAudio())
        f.call = false; remote(f, AudioSourceType.CALL)
        assertEquals(AirPodsResult.ERR_NOT_READY, request(f)); assertTrue(f.commands.isEmpty())
    }

    @Test fun writeFailureShowsRetryWithoutPlayback() {
        val f = SessionMediaCoordinatorTest.Fixture(); remote(f); f.accepted = false
        assertEquals(0, request(f)); f.run("peer-return")
        assertEquals("failed", f.state.peerAudio.phase); assertTrue(f.state.peerAudio.canReturn)
        assertEquals(0, f.playCount); assertEquals(1, f.commands.size)
    }

    @Test fun localMusicAndLocallyWrittenOwnsNeverConfirmAndDeadlineIsTwentySeconds() {
        val f = SessionMediaCoordinatorTest.Fixture(); remote(f)
        f.music = true; f.owns = true; f.activeRoute = true
        val start = f.clock
        request(f); f.run("peer-return")
        assertEquals(start + 20_000, f.clock)
        assertEquals("failed", f.state.peerAudio.phase)
        assertEquals(4, f.commands.size); assertEquals(0, f.playCount)
    }

    @Test fun headsetReportAndTargetRouteAreBothRequired() {
        for (route in listOf(false, true)) {
            val f = SessionMediaCoordinatorTest.Fixture(); remote(f)
            f.activeRoute = route
            request(f)
            f.onSleep = { f.coordinator.onOwnershipChangeReceived(true) }
            f.run("peer-return")
            assertEquals(if (route) "confirmed" else "failed", f.state.peerAudio.phase)
            assertEquals(0, f.playCount)
        }
    }

    @Test fun newerContradictoryRemoteReportInvalidatesLocalConfirmation() {
        val f = SessionMediaCoordinatorTest.Fixture(); remote(f); request(f)
        f.activeRoute = true
        f.onSleep = { f.coordinator.onOwnershipChangeReceived(true); remote(f) }
        f.run("peer-return")
        assertEquals("failed", f.state.peerAudio.phase)
    }

    @Test fun sessionOrSocketReplacementCancelsOldRequest() {
        for (change in listOf("session", "socket", "stop", "disabled", "call", "remoteCall")) {
            val f = SessionMediaCoordinatorTest.Fixture(); remote(f); request(f)
            f.onSleep = {
                when (change) {
                    "session" -> f.state.controlSessionId++
                    "socket" -> f.socketIdentity = Any()
                    "stop" -> { f.state.connected = false; f.coordinator.resetPeerAudio() }
                    "disabled" -> f.coordinator.setMultiDeviceEnabled(false)
                    "call" -> f.call = true
                    else -> remote(f, AudioSourceType.CALL)
                }
            }
            f.run("peer-return")
            assertEquals(change, 1, f.commands.size); assertEquals(0, f.playCount)
            assertNotEquals("confirmed", f.state.peerAudio.phase)
        }
    }

    @Test fun resumesOnlyTheExactInterruptionOnceAndWithdrawsSuccess() {
        val f = SessionMediaCoordinatorTest.Fixture(); f.wearOne(); remote(f)
        f.coordinator.onOwnershipChangeReceived(false)
        val token = f.state.peerAudio.interruption
        assertNotNull(token)
        f.activeRoute = true; request(f)
        f.onSleep = { f.coordinator.onOwnershipChangeReceived(true) }
        f.run("peer-return")
        assertEquals(listOf(token), f.resumedTokens)
        assertNull(f.state.peerAudio.interruption)
        f.run("peer-confirmed"); assertFalse(f.state.peerAudio.visible)
    }

    @Test fun callSeenOnlyByRouteReplyRevokesTheInterruptedPlayerBeforeTheNextPoll() {
        val f = SessionMediaCoordinatorTest.Fixture(); f.wearOne(); remote(f)
        f.coordinator.onOwnershipChangeReceived(false)
        val token = requireNotNull(f.state.peerAudio.interruption)
        assertEquals(AirPodsResult.OK, request(f))
        f.coordinator.onOwnershipChangeReceived(true)
        f.activeRoute = true
        f.routeQuery = { reply ->
            f.routeQuery = null
            f.onSleep = {
                f.onSleep = {}
                f.call = true
                reply(true)
                f.call = false
            }
        }
        f.run("peer-return")

        assertEquals("resume commands after the call", 0, f.resumedTokens.size)
        assertTrue(token in f.cancelledTokens)
        assertEquals("idle", f.state.peerAudio.phase)
        assertEquals(1, f.routeAddresses.size)
    }

    @Test fun lateRouteReplyFromCancelledReturnCannotConfirmOrCancelItsReplacement() {
        val f = SessionMediaCoordinatorTest.Fixture(); remote(f)
        assertEquals(AirPodsResult.OK, request(f))
        f.coordinator.onOwnershipChangeReceived(true)
        lateinit var oldReply: (Boolean) -> Unit
        f.routeQuery = { reply -> oldReply = reply; f.coordinator.onPlaybackPaused() }
        f.run("peer-return")
        assertEquals("idle", f.state.peerAudio.phase)

        f.clock += 1_000L
        assertEquals(AirPodsResult.OK, request(f))
        f.coordinator.onOwnershipChangeReceived(true)
        f.call = true
        oldReply(true)
        f.call = false
        assertEquals("requesting", f.state.peerAudio.phase)
        f.routeQuery = { it(true) }
        f.run("peer-return")
        assertEquals("confirmed", f.state.peerAudio.phase)
        assertTrue(f.resumedTokens.isEmpty())
    }

    @Test fun shortCallOnStaleEvidenceStillCancelsCurrentReturn() {
        val f = SessionMediaCoordinatorTest.Fixture(); f.wearOne(); remote(f)
        f.coordinator.onOwnershipChangeReceived(false)
        val token = requireNotNull(f.state.peerAudio.interruption)
        assertEquals(AirPodsResult.OK, request(f))
        f.coordinator.onOwnershipChangeReceived(true)
        f.activeRoute = true
        f.routeQuery = { reply ->
            f.routeQuery = null
            f.onSleep = {
                f.onSleep = {}
                // The same peer clears evidence without replacing the request or its token.
                remote(f)
                f.call = true
                reply(true)
                f.call = false
                // Fresh ownership after the short call must not revive the old return.
                f.coordinator.onOwnershipChangeReceived(true)
            }
        }
        f.run("peer-return")

        assertEquals("resume commands after the short call", 0, f.resumedTokens.size)
        assertTrue(token in f.cancelledTokens)
        assertNull(f.state.peerAudio.interruption)
        assertEquals("idle", f.state.peerAudio.phase)
    }

    @Test fun callSeenByRouteReplyRestoresPassiveProtectionBeforeNextMediaCallback() {
        val f = SessionMediaCoordinatorTest.Fixture(); remote(f)
        f.music = false
        assertEquals(AirPodsResult.OK, request(f))
        f.audioSource = AudioSource(f.state.localMac, AudioSourceType.MEDIA)
        f.coordinator.onAudioSourceReceived(byteArrayOf())
        assertFalse(f.state.peerHoldsAudio)
        assertEquals("peer:false:false", f.events.last { it.startsWith("peer:") })
        f.routeQuery = { reply ->
            f.call = true
            reply(true)
            f.call = false
        }
        f.run("peer-return")

        assertEquals("idle", f.state.peerAudio.phase)
        assertTrue(f.resumedTokens.isEmpty())
        assertEquals("peer:false:true", f.events.last { it.startsWith("peer:") })
    }

    @Test fun noResumeForOriginallyPausedUnobservedRemovedOrChangedSession() {
        for (change in listOf("paused", "unobserved", "ear", "session", "call")) {
            val f = SessionMediaCoordinatorTest.Fixture(); f.wearOne(); remote(f)
            if (change == "paused") f.music = false
            if (change == "unobserved") f.exactPause = false
            f.coordinator.onOwnershipChangeReceived(false)
            when (change) {
                "ear" -> f.ear(2, 2)
                "session" -> f.coordinator.resetEarSessionWear()
                "call" -> { f.call = true; f.coordinator.refreshPeerCallState(); f.call = false }
            }
            f.coordinator.refreshPeerCallState()
            assertNull(change, f.state.peerAudio.interruption)
            assertTrue(f.resumedTokens.isEmpty())
        }
    }

    @Test fun samePeerReclaimsDuringSuccessAndOldCleanupCannotWithdrawIt() {
        for (type in listOf(AudioSourceType.MEDIA, AudioSourceType.CALL)) {
            val f = SessionMediaCoordinatorTest.Fixture(); remote(f); f.activeRoute = true
            val oldGeneration = f.state.peerAudio.generation
            request(f); f.onSleep = { f.coordinator.onOwnershipChangeReceived(true) }
            f.run("peer-return"); assertEquals("confirmed", f.state.peerAudio.phase)
            remote(f, type)
            f.onSleep = {}; f.run("peer-confirmed")
            assertTrue(f.state.peerAudio.generation > oldGeneration)
            assertEquals("idle", f.state.peerAudio.phase)
            assertTrue(f.state.peerAudio.visible)
            assertEquals(type == AudioSourceType.MEDIA, f.state.peerAudio.canReturn)
        }
    }

    @Test fun ownsAndIdleA2dpCannotEndRemoteCall() {
        val f = SessionMediaCoordinatorTest.Fixture(); remote(f, AudioSourceType.CALL)
        f.activeRoute = true; f.coordinator.onOwnershipChangeReceived(true)
        assertEquals("remote_call", f.state.peerAudio.occupancy)
        assertFalse(f.state.peerAudio.canReturn)
        remote(f); assertTrue(f.state.peerAudio.canReturn)
    }

    @Test fun unconfirmedLocalOrNoneTimeoutStaysVisibleAndRetryable() {
        for (type in listOf(AudioSourceType.MEDIA, AudioSourceType.NONE)) {
            val f = SessionMediaCoordinatorTest.Fixture(); remote(f); request(f)
            f.onSleep = {
                f.audioSource = AudioSource(f.state.localMac, type)
                f.coordinator.onAudioSourceReceived(byteArrayOf())
            }
            f.run("peer-return")
            assertEquals("failed", f.state.peerAudio.phase)
            assertTrue(f.state.peerAudio.visible); assertTrue(f.state.peerAudio.canReturn)
            assertEquals(if (type == AudioSourceType.MEDIA) "local" else "unknown", f.state.peerAudio.occupancy)
            assertEquals(AirPodsResult.OK, request(f))
        }
    }

    @Test fun chargingRemovalAndLateFailedPauseCannotResumeOrPauseAgain() {
        val f = SessionMediaCoordinatorTest.Fixture(); f.wearOne(); remote(f)
        var reply: ((Boolean) -> Unit)? = null
        f.pauseQuery = { reply = it }; f.coordinator.onOwnershipChangeReceived(false)
        val token = f.state.peerAudio.interruption; assertNotNull(token)
        f.state.appBatteryReport = f.state.appBatteryReport.copy(left =
            me.hyperpods.bridge.backend.AppBatterySnapshot.Slot(80, true))
        f.coordinator.onEarChargingChanged(); assertNull(f.state.peerAudio.interruption)
        reply!!(false)
        assertTrue(token in f.cancelledTokens); assertEquals(0, f.pauseCount)
        assertTrue(f.resumedTokens.isEmpty())
    }

    @Test fun passiveReturnNeedsCurrentRouteEvidenceAndNameUpdateKeepsGeneration() {
        val f = SessionMediaCoordinatorTest.Fixture(); remote(f)
        val generation = f.state.peerAudio.generation
        f.connectedDevices.single().reliableDisplayName = "我的 iPhone"
        f.coordinator.onPeerIdentityChanged()
        assertEquals("我的 iPhone", f.state.peerAudio.name)
        assertEquals(generation, f.state.peerAudio.generation)
        var callback: ((Boolean) -> Unit)? = null
        f.routeQuery = { callback = it }
        f.coordinator.onOwnershipChangeReceived(true)
        remote(f); callback!!(true)
        assertTrue(f.state.peerAudio.visible)
        f.coordinator.onOwnershipChangeReceived(true); callback!!(true)
        assertFalse(f.state.peerAudio.visible)
    }

    private fun idle(f: SessionMediaCoordinatorTest.Fixture) {
        f.audioSource = AudioSource("00:00:00:00:00:00", AudioSourceType.NONE)
        f.coordinator.onAudioSourceReceived(byteArrayOf())
    }

    @Test fun idleAfterFreshOwnershipConfirmsOnFirstRouteCheckWithoutRetry() {
        val f = SessionMediaCoordinatorTest.Fixture(); remote(f); f.activeRoute = true
        val start = f.clock
        request(f)
        f.onSleep = {
            f.onSleep = {}
            f.coordinator.onOwnershipChangeReceived(true)
            idle(f)
        }
        f.run("peer-return")
        assertEquals("confirmed", f.state.peerAudio.phase)
        assertTrue("must not wait for the 20 second deadline", f.clock - start <= 1_000)
        assertEquals(1, f.commands.size)
        assertEquals(0, f.playCount)
    }

    @Test fun idleWhileRouteReplyIsPendingKeepsFreshOwnershipEvidence() {
        val f = SessionMediaCoordinatorTest.Fixture(); remote(f); request(f)
        f.routeQuery = { reply ->
            f.onSleep = { f.onSleep = {}; idle(f); reply(true) }
        }
        f.onSleep = { f.onSleep = {}; f.coordinator.onOwnershipChangeReceived(true) }
        f.run("peer-return")
        assertEquals("confirmed", f.state.peerAudio.phase)
        assertEquals(1, f.commands.size)
    }

    @Test fun idleCannotPromoteOwnershipFromBeforeThisRequest() {
        val f = SessionMediaCoordinatorTest.Fixture(); remote(f)
        f.coordinator.onOwnershipChangeReceived(true) // inactive route: occupancy stays remote
        f.activeRoute = true; request(f)
        f.onSleep = { f.onSleep = {}; idle(f) }
        f.run("peer-return")
        assertEquals("failed", f.state.peerAudio.phase)
    }

    @Test fun idleWithoutOwnershipCannotConfirmAnEndedLocalSource() {
        val f = SessionMediaCoordinatorTest.Fixture(); remote(f); f.activeRoute = true; request(f)
        f.onSleep = {
            f.onSleep = {}
            f.audioSource = AudioSource(f.state.localMac, AudioSourceType.MEDIA)
            f.coordinator.onAudioSourceReceived(byteArrayOf())
            idle(f)
        }
        f.run("peer-return")
        assertEquals("failed", f.state.peerAudio.phase)
    }

    @Test fun contradictoryReportsInvalidatePendingRouteEvenWhenFollowedByIdle() {
        for (change in listOf("remote", "ownershipLost", "hijack", "remoteCall", "localCall")) {
            val f = SessionMediaCoordinatorTest.Fixture(); remote(f); request(f)
            var queried = false
            f.routeQuery = { reply ->
                queried = true
                when (change) {
                    "remote" -> remote(f)
                    "ownershipLost" -> f.coordinator.onOwnershipChangeReceived(false)
                    "hijack" -> f.coordinator.onOwnershipToFalseRequest(peer, true)
                    "remoteCall" -> remote(f, AudioSourceType.CALL)
                    else -> { f.call = true; f.coordinator.refreshPeerCallState(); f.call = false }
                }
                idle(f)
                reply(true)
            }
            f.onSleep = { f.onSleep = {}; f.coordinator.onOwnershipChangeReceived(true) }
            f.run("peer-return")
            assertTrue(change, queried)
            assertNotEquals(change, "confirmed", f.state.peerAudio.phase)
            assertTrue(change, f.resumedTokens.isEmpty())
        }
    }

    @Test fun timeoutAndRetryRequireNewOwnershipEvenAfterIdleReports() {
        val f = SessionMediaCoordinatorTest.Fixture(); remote(f); request(f)
        f.onSleep = { f.onSleep = {}; f.coordinator.onOwnershipChangeReceived(true); idle(f) }
        f.run("peer-return") // fresh ownership alone cannot replace the route check
        assertEquals("failed", f.state.peerAudio.phase)
        f.activeRoute = true; assertEquals(AirPodsResult.OK, request(f))
        f.onSleep = { f.onSleep = {}; idle(f) }
        f.run("peer-return")
        assertEquals("failed", f.state.peerAudio.phase)
    }

    @Test fun idleAfterOwnershipStillResumesOnlyTheSingleRecordedInterruption() {
        val f = SessionMediaCoordinatorTest.Fixture(); f.wearOne(); remote(f)
        f.coordinator.onOwnershipChangeReceived(false)
        val token = f.state.peerAudio.interruption; assertNotNull(token)
        val genericPlaysBeforeRequest = f.playCount // wearOne already exercises ordinary ear resume
        f.activeRoute = true; request(f)
        f.onSleep = { f.onSleep = {}; f.coordinator.onOwnershipChangeReceived(true); idle(f) }
        f.run("peer-return")
        assertEquals("confirmed", f.state.peerAudio.phase)
        assertEquals(listOf(token), f.resumedTokens)
        assertEquals(genericPlaysBeforeRequest, f.playCount)
        assertNull(f.state.peerAudio.interruption)
    }
}
