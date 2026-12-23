package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.protocol.bluetooth.AACPManager
import org.junit.Assert.*
import org.junit.Test

/** Replay the actual decoded-event entry before its queued preference reconciliation runs. */
class PeerYieldRevocationTest {
    private fun dispatcher(f: SessionMediaCoordinatorTest.Fixture) = SessionPacketDispatcher(
        battery = {}, ear = {}, conversation = {}, control = {}, information = {},
        proximity = {}, stem = {}, audioSource = f.coordinator::onAudioSourceReceived,
        ownership = f.coordinator::onOwnershipChangeReceived,
        connectedDevices = f.coordinator::onConnectedDevicesReceived,
        yieldRequest = f.coordinator::onOwnershipToFalseRequest, nearby = {}, equalizer = {})

    private fun assertRevoked(change: (SessionMediaCoordinatorTest.Fixture) -> Unit) {
        val f = SessionMediaCoordinatorTest.Fixture()
        f.audioSource = AACPManager.Companion.AudioSource("11:22:33:44:55:66",
            AACPManager.Companion.AudioSourceType.MEDIA)
        f.connectedDevices = listOf(AACPManager.Companion.ConnectedDevice("11:22:33:44:55:66", 0, 1, null))
        change(f)
        // SharedPreferences publishes memory before a queued main-thread listener recomputes this.
        assertTrue(f.state.multiDeviceEnabled)
        val generation = f.state.peerAudio.generation
        dispatcher(f).onOwnershipToFalseRequest("11:22:33:44:55:66", false)
        assertTrue("revoked peer must not send OWNS=0", f.commands.isEmpty())
        assertEquals(generation, f.state.peerAudio.generation)
        assertEquals(0L, f.state.peerAudio.reportSequence)
        assertTrue(f.events.isEmpty())
        assertTrue(f.prefs.saved.isEmpty())
        assertTrue(f.jobs.isEmpty())
        assertEquals(0, f.pauseCount)
        assertEquals(0, f.playCount)
        assertTrue(f.state.connected)
    }

    @Test fun clearingSupportBlocksLatePeerYieldBeforeListenerReconciliation() =
        assertRevoked { it.enhancementAccess = false }

    @Test fun pausingEnhancementsBlocksLatePeerYieldBeforeListenerReconciliation() =
        assertRevoked { it.enhancementPaused = true }

    @Test fun lostRouteHostBlocksLatePeerYieldBeforeCachedStateReconciliation() =
        assertRevoked { it.multipointAvailable = false }

    @Test fun aCurrentAuthorizedPeerStillYieldsWithoutStartingPlayback() {
        val f = SessionMediaCoordinatorTest.Fixture()
        dispatcher(f).onOwnershipToFalseRequest("11:22:33:44:55:66", false)
        assertTrue(f.commands.isNotEmpty())
        assertTrue(f.commands.all { it.second == listOf(0) })
        assertEquals(1, f.yielded)
        assertEquals(0, f.playCount)
        assertTrue(f.state.connected)
    }
}
