package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.protocol.bluetooth.AACPManager
import org.junit.Assert.*
import org.junit.Test

/** The independently decoded source/owner reports can straddle an asynchronous route read. */
class PassiveReturnRecoveryTest {
    private fun dispatcher(f: SessionMediaCoordinatorTest.Fixture) = SessionPacketDispatcher(
        battery = {}, ear = {}, conversation = {}, control = {}, information = {},
        proximity = {}, stem = {}, audioSource = f.coordinator::onAudioSourceReceived,
        ownership = f.coordinator::onOwnershipChangeReceived,
        connectedDevices = f.coordinator::onConnectedDevicesReceived,
        yieldRequest = f.coordinator::onOwnershipToFalseRequest, nearby = {}, equalizer = {})

    private fun source(f: SessionMediaCoordinatorTest.Fixture, local: Boolean) {
        f.audioSource = AACPManager.Companion.AudioSource(
            if (local) f.state.localMac else PEER, AACPManager.Companion.AudioSourceType.MEDIA)
        dispatcher(f).onAudioSourceReceived(byteArrayOf())
    }

    private fun yielded() = SessionMediaCoordinatorTest.Fixture().also {
        it.connectedDevices = listOf(AACPManager.Companion.ConnectedDevice(PEER, 0, 1, null))
        source(it, local = false)
        dispatcher(it).onOwnershipChangeReceived(false)
        assertTrue(it.state.otherDeviceTookOver)
    }

    @Test fun sourceBeforeOwnershipReleasesTheOldYieldAndAllowsTheNextRealHandoff() {
        val f = yielded()
        f.activeRoute = true
        source(f, local = true)
        f.owns = true
        dispatcher(f).onOwnershipChangeReceived(true)
        assertFalse("confirmed local sound must end the previous yield", f.state.otherDeviceTookOver)
        assertFalse("a later playback edge must not reclaim an already local route", f.coordinator.peerOwnsAudio())
        assertEquals("local", f.state.peerAudio.occupancy)
        assertEquals(listOf(listOf(0)), f.commands.map { it.second })
        assertEquals(0, f.playCount)

        f.clock += 1_000
        source(f, local = false)
        assertEquals("source alone must not reuse the old yield to pause again", 1, f.yielded)
        f.owns = false
        dispatcher(f).onOwnershipChangeReceived(false)
        assertEquals("the next actual handoff is not a duplicate of the previous one",
            listOf(listOf(0), listOf(0)), f.commands.map { it.second })
        assertEquals(2, f.yielded)
        assertFalse(f.prefs.saved.containsKey(ProtocolSession.KEY_MULTI_DEVICE))
        assertFalse(f.prefs.saved.containsKey(SessionMediaCoordinator.KEY_AUTOMATIC_AUDIO_RETURN))
    }

    @Test fun newerLocalSourceSupersedesThePendingOwnershipRouteReadWithoutLosingRecovery() {
        val f = yielded()
        val replies = mutableListOf<(Boolean) -> Unit>()
        f.routeQuery = { replies += it }
        f.owns = true
        dispatcher(f).onOwnershipChangeReceived(true)
        assertEquals(1, replies.size)
        source(f, local = true)
        replies.first()(true)
        assertTrue("the older report's callback cannot consume a newer report", f.state.otherDeviceTookOver)
        assertEquals("the latest local evidence must have its own route confirmation", 2, replies.size)
        replies.last()(true)
        assertFalse(f.state.otherDeviceTookOver)
        assertFalse(f.coordinator.peerOwnsAudio())
        assertEquals(listOf(listOf(0)), f.commands.map { it.second })
        assertEquals(0, f.playCount)
    }

    @Test fun anotherOutputCannotEndTheYieldButANewLocalReportCanConfirmTheRecoveredRoute() {
        val f = yielded()
        f.activeRoute = false
        source(f, local = true)
        f.owns = true
        dispatcher(f).onOwnershipChangeReceived(true)
        assertTrue("speaker or another headset is not local AirPods recovery", f.state.otherDeviceTookOver)
        f.activeRoute = true
        source(f, local = true)
        assertFalse(f.state.otherDeviceTookOver)
        assertFalse(f.coordinator.peerOwnsAudio())
        assertEquals(0, f.playCount)
    }

    @Test fun aNewRemoteReportInvalidatesThePendingLocalSourceConfirmation() {
        val f = yielded()
        var reply: ((Boolean) -> Unit)? = null
        f.routeQuery = { reply = it }
        source(f, local = true)
        assertNotNull(reply)
        source(f, local = false)
        reply!!(true)
        assertTrue(f.state.otherDeviceTookOver)
        assertEquals("remote_media", f.state.peerAudio.occupancy)
        assertEquals(0, f.playCount)
    }

    @Test fun localSourceDuringAnExplicitReturnRemainsOwnedByThatRequest() {
        val f = yielded()
        f.activeRoute = true
        assertEquals(AirPodsResult.OK, f.coordinator.returnAudio(
            f.deviceAddress!!, f.state.controlSessionId, f.state.peerAudio.generation))
        source(f, local = true)
        assertEquals("requesting", f.state.peerAudio.phase)
        assertTrue(f.state.otherDeviceTookOver)
        f.run("peer-return")
        assertEquals("confirmed", f.state.peerAudio.phase)
        assertFalse(f.state.otherDeviceTookOver)
        assertEquals(0, f.playCount)
    }

    /**
     * 自动抢回只认耳机回报的占用证据。
     *
     * `peerOwnsAudio()` 带 `!aacp.owns` 兜底，本机正常播放时也可能为真；若把那个值接到
     * `ReclaimDecision.peerOccupiesAudio`，本机刷视频就会每次换片都误判成「该抢回」，
     * 于是白弹一次「正在切回」。这里钉住：没有远端占用回报时，该证据必须为 false。
     */
    @Test fun aLocalSourceIsNotPeerOccupancy() {
        val f = yielded()
        f.activeRoute = true
        source(f, local = true)
        f.owns = true
        dispatcher(f).onOwnershipChangeReceived(true)
        assertEquals("local", f.state.peerAudio.occupancy)
        assertFalse("本机在放不是对端占用", f.coordinator.peerOccupiesAudio())
    }

    @Test fun aRemoteSourceIsPeerOccupancy() {
        val f = yielded()
        assertEquals("remote_media", f.state.peerAudio.occupancy)
        assertTrue("耳机回报对端在放，才允许自动抢回", f.coordinator.peerOccupiesAudio())
    }

    companion object { private const val PEER = "11:22:33:44:55:66" }
}
