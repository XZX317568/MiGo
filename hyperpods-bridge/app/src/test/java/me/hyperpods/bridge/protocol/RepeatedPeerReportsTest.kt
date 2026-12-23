package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.protocol.bluetooth.AACPManager
import org.junit.Assert.*
import org.junit.Test

/** Ordinary repeated decoded reports, with real coordination and recorded platform/wire edges. */
class RepeatedPeerReportsTest {
    private fun dispatcher(f: SessionMediaCoordinatorTest.Fixture) = SessionPacketDispatcher(
        battery = {}, ear = f.coordinator::handleEarDetectionPacket,
        conversation = {}, control = {}, information = {}, proximity = {}, stem = {},
        audioSource = f.coordinator::onAudioSourceReceived,
        ownership = f.coordinator::onOwnershipChangeReceived,
        connectedDevices = f.coordinator::onConnectedDevicesReceived,
        yieldRequest = f.coordinator::onOwnershipToFalseRequest, nearby = {}, equalizer = {})

    private fun remote() = SessionMediaCoordinatorTest.Fixture().also { f ->
        f.audioSource = AACPManager.Companion.AudioSource(PEER, AACPManager.Companion.AudioSourceType.MEDIA)
        f.connectedDevices = listOf(AACPManager.Companion.ConnectedDevice(PEER, 0, 1, null))
        dispatcher(f).onAudioSourceReceived(byteArrayOf())
    }

    @Test fun repeatedOwnershipLossDoesNotEchoTheSameReleaseAfterTheOldQuietWindow() {
        val f = remote()
        val events = dispatcher(f)
        events.onOwnershipChangeReceived(false)
        repeat(4) {
            f.clock += 1_000
            events.onOwnershipChangeReceived(false)
        }
        assertEquals("same remote occupancy must not create a write/report feedback loop",
            listOf(listOf(0)), f.commands.map { it.second })
        assertEquals(1, f.events.count { it == "stream:false" })
        assertEquals(1, f.events.count { it == "route:hfp" })
        assertEquals(1, f.yielded)
        assertEquals(4, f.yieldedAgain)
        assertEquals(0, f.pauseCount)
        assertEquals(0, f.playCount)
        assertTrue(f.jobs.isEmpty())
        assertFalse(f.coordinator.autoReclaimAllowed())
        f.clock += 3_001
        assertTrue(f.coordinator.autoReclaimAllowed())
    }

    @Test fun firstPeerRequestAndItsEchoSendExactlyOneRelease() {
        val f = remote()
        val events = dispatcher(f)
        events.onOwnershipToFalseRequest(PEER, false)
        events.onOwnershipChangeReceived(false)
        assertEquals(listOf(listOf(0)), f.commands.map { it.second })
        assertEquals(1, f.events.count { it == "stream:false" })
        assertEquals(1, f.events.count { it == "route:hfp" })
        assertEquals(1, f.events.count { it == "pause:observe" })
    }

    @Test fun aNewExplicitPeerRequestStillGetsOneAcknowledgementWhileAlreadyYielded() {
        val f = remote()
        val events = dispatcher(f)
        events.onOwnershipChangeReceived(false)
        f.clock += 1_000
        events.onOwnershipToFalseRequest(PEER, false)
        assertEquals("explicit request needs its ACK, not a second release",
            listOf(listOf(0), listOf(0)), f.commands.map { it.second })
        assertEquals(1, f.events.count { it == "stream:false" })
        assertEquals(1, f.yielded)
        assertEquals(1, f.yieldedAgain)
    }

    @Test fun aReplacementControlSessionCanPerformItsFirstYieldImmediately() {
        val f = remote()
        val events = dispatcher(f)
        events.onOwnershipChangeReceived(false)
        f.state.controlSessionId++
        f.socketIdentity = Any()
        f.coordinator.resetPeerAudio()
        // Same elapsed millisecond, but a new physical control session is not a duplicate.
        events.onOwnershipChangeReceived(false)
        assertEquals(listOf(listOf(0), listOf(0)), f.commands.map { it.second })
        assertEquals(2, f.yielded)
        assertEquals(0, f.yieldedAgain)
    }

    @Test fun aConfirmedLocalRouteAllowsTheNextRealPeerHandoff() {
        val f = remote()
        val events = dispatcher(f)
        events.onOwnershipChangeReceived(false)
        f.activeRoute = true
        events.onOwnershipChangeReceived(true)
        assertFalse(f.state.otherDeviceTookOver)
        assertEquals("local", f.state.peerAudio.occupancy)
        f.clock += 1_000
        events.onAudioSourceReceived(byteArrayOf())
        events.onOwnershipChangeReceived(false)
        assertEquals(listOf(listOf(0), listOf(0)), f.commands.map { it.second })
        assertEquals(2, f.yielded)
    }

    @Test fun duplicateLossStillCancelsAnUnconfirmedReturnBeforeAnyFurtherClaim() {
        val f = remote()
        val events = dispatcher(f)
        events.onOwnershipChangeReceived(false)
        f.clock += 1_000
        assertEquals(0, f.coordinator.returnAudio(f.deviceAddress!!, f.state.controlSessionId,
            f.state.peerAudio.generation))
        assertEquals("requesting", f.state.peerAudio.phase)
        events.onOwnershipChangeReceived(false)
        assertEquals("idle", f.state.peerAudio.phase)
        f.run("peer-return")
        assertEquals(listOf(listOf(0)), f.commands.map { it.second })
        assertTrue(f.resumedTokens.isEmpty())
        assertEquals(0, f.playCount)
    }

    private fun devices(f: SessionMediaCoordinatorTest.Fixture, vararg addresses: String) {
        f.oldConnectedDevices = f.connectedDevices
        f.connectedDevices = addresses.map { AACPManager.Companion.ConnectedDevice(it, 0, 1, null) }
        dispatcher(f).onConnectedDevicesReceived(f.connectedDevices)
    }

    @Test fun confirmedLastPeerDepartureClearsTheHoldWithoutPlayingOrClaiming() {
        for (type in listOf(AACPManager.Companion.AudioSourceType.MEDIA, AACPManager.Companion.AudioSourceType.CALL)) {
            val f = remote()
            f.audioSource = AACPManager.Companion.AudioSource(PEER, type)
            dispatcher(f).onAudioSourceReceived(byteArrayOf())
            dispatcher(f).onOwnershipChangeReceived(false)
            assertTrue(f.state.peerHoldsAudio)
            val writes = f.commands.toList()
            val token = f.state.peerAudio.interruption
            val generation = f.state.peerAudio.generation
            devices(f, f.state.localMac)
            assertNull(f.audioSource)
            assertFalse(f.state.peerHoldsAudio)
            assertFalse(f.state.otherDeviceTookOver)
            assertFalse(f.state.peerAudio.visible)
            assertEquals(false, f.prefs.saved[ProtocolSession.KEY_PEER_HOLDS_AUDIO])
            assertTrue(f.state.peerAudio.generation > generation)
            if (token != null) assertTrue(token in f.cancelledTokens)
            assertEquals(writes, f.commands)
            assertTrue(f.events.any { it.startsWith("peer:false:") })
            assertFalse(f.events.contains("route:connect"))
            assertEquals(0, f.playCount)
            assertTrue(f.resumedTokens.isEmpty())
        }
    }

    @Test fun departingCallerDoesNotLeaveAPhantomCallAcrossPeerReplacement() {
        val f = remote()
        val events = dispatcher(f)
        f.audioSource = AACPManager.Companion.AudioSource(PEER, AACPManager.Companion.AudioSourceType.CALL)
        events.onAudioSourceReceived(byteArrayOf())
        assertFalse(f.coordinator.autoReclaimEnabled())
        devices(f, PEER, "11:22:33:44:55:77")
        assertFalse(f.coordinator.autoReclaimEnabled())
        devices(f, "11:22:33:44:55:77")
        assertNull(f.audioSource)
        assertTrue(f.state.peerHoldsAudio)
        devices(f)
        assertFalse(f.state.peerHoldsAudio)
        assertTrue(f.coordinator.autoReclaimEnabled())
        assertTrue(f.commands.isEmpty())
        assertEquals(0, f.coordinator.takeOverAudio(true))
    }

    @Test fun lastPeerLeavesAfterIdleAndLateLegacyReplyCannotConfirm() {
        val f = remote()
        val events = dispatcher(f)
        events.onOwnershipChangeReceived(false)
        f.audioSource = AACPManager.Companion.AudioSource(PEER, AACPManager.Companion.AudioSourceType.NONE)
        events.onAudioSourceReceived(byteArrayOf())
        assertTrue(f.state.peerAudio.peer.isEmpty())
        assertEquals(0, f.coordinator.takeOverAudio(true))
        f.onSleep = { f.onSleep = {}; events.onOwnershipChangeReceived(true) }
        f.routeQuery = { reply -> devices(f); reply(true) }
        f.run("takeover")
        assertEquals(1, f.routeAddresses.size)
        assertEquals("idle", f.state.peerAudio.phase)
        assertFalse(f.state.otherDeviceTookOver)
        assertFalse(f.state.peerHoldsAudio)
        assertNotEquals("已切回手机", f.state.statusMessage)
        assertTrue(f.resumedTokens.isEmpty())
    }

    @Test fun silenceInitialDiscoveryAndRemainingPeersDoNotReleaseTheHold() {
        val f = remote()
        dispatcher(f).onOwnershipChangeReceived(false)
        f.audioSource = AACPManager.Companion.AudioSource(PEER, AACPManager.Companion.AudioSourceType.NONE)
        dispatcher(f).onAudioSourceReceived(byteArrayOf())
        assertTrue(f.state.peerHoldsAudio)
        devices(f, "11:22:33:44:55:77")
        assertTrue(f.state.peerHoldsAudio)
        devices(f)
        assertFalse(f.state.peerHoldsAudio)
        val initial = remote()
        initial.connectedDevices = emptyList()
        devices(initial, initial.state.localMac)
        assertTrue(initial.state.peerHoldsAudio)
    }

    @Test fun peerDisconnectWhileReturningCancelsLateRepliesAndAllowsAFreshHandoff() {
        val f = remote()
        val events = dispatcher(f)
        events.onOwnershipChangeReceived(false)
        assertEquals(0, f.coordinator.returnAudio(f.deviceAddress!!, f.state.controlSessionId, f.state.peerAudio.generation))
        f.onSleep = { f.onSleep = {}; events.onOwnershipChangeReceived(true) }
        f.routeQuery = { reply -> devices(f); reply(true) }
        f.run("peer-return")
        assertEquals("idle", f.state.peerAudio.phase)
        assertFalse(f.state.peerHoldsAudio)
        assertFalse(f.state.otherDeviceTookOver)
        assertNotEquals("正在切回手机…", f.state.statusMessage)
        assertNotEquals("已切回手机", f.state.statusMessage)
        assertTrue(f.resumedTokens.isEmpty())
        assertEquals(1, f.events.count { it == "hijack" })
        devices(f, PEER)
        f.audioSource = AACPManager.Companion.AudioSource(PEER, AACPManager.Companion.AudioSourceType.MEDIA)
        events.onAudioSourceReceived(byteArrayOf())
        events.onOwnershipChangeReceived(false)
        assertEquals(2, f.yielded)
        assertTrue(f.state.peerHoldsAudio)
    }

    @Test fun disablingAndReenablingDoesNotCarryTheOldYieldIntoANewHandoff() {
        val f = remote()
        val events = dispatcher(f)
        events.onOwnershipChangeReceived(false)
        f.coordinator.setMultiDeviceEnabled(false)
        assertFalse(f.state.otherDeviceTookOver)
        f.coordinator.setMultiDeviceEnabled(true)
        events.onAudioSourceReceived(byteArrayOf())
        assertEquals(1, f.yielded)
        events.onOwnershipChangeReceived(false)
        assertEquals(2, f.yielded)
        assertEquals(2, f.commands.count { it.second == listOf(0) })
    }

    @Test fun aNegativePassiveReplyChecksNewerReportsOnceAndReleasesTheSlot() {
        val f = remote()
        val replies = mutableListOf<(Boolean) -> Unit>()
        f.routeQuery = { replies += it }
        repeat(6) { dispatcher(f).onOwnershipChangeReceived(true) }
        assertEquals(1, replies.size)
        replies.single()(false)
        assertEquals(2, replies.size)
        replies.last()(false)
        assertEquals(2, replies.size)
        assertTrue(f.state.peerAudio.remote)
        dispatcher(f).onOwnershipChangeReceived(true)
        assertEquals(3, replies.size)
        replies.last()(true)
        assertEquals("local", f.state.peerAudio.occupancy)
        assertTrue(f.commands.isEmpty())
    }

    @Test fun passiveReturnCannotConsumeAReplyFromBeforeALocalCall() {
        val f = remote()
        val replies = mutableListOf<(Boolean) -> Unit>()
        f.routeQuery = { replies += it }
        dispatcher(f).onOwnershipChangeReceived(true)
        f.call = true; f.coordinator.refreshPeerCallState()
        f.call = false; f.coordinator.refreshPeerCallState()
        replies.single()(true)
        assertTrue(f.state.peerAudio.remote)
        dispatcher(f).onOwnershipChangeReceived(true)
        replies.last()(true)
        assertEquals("local", f.state.peerAudio.occupancy)
    }

    companion object { private const val PEER = "11:22:33:44:55:66" }
}
