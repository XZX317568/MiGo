package me.hyperpods.bridge.protocol

import android.app.Application
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.protocol.bluetooth.AACPManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Actual restoration/publication and return worker; no device, route or playback side effects. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class MediaTimeBoundaryReplayTest {
    @Test fun aLargeClockRollbackDoesNotMakePeerMemoryPermanent() {
        val recorded = 1_800_000_000_000L
        assertFalse(PeerHoldPolicy.active(true, recorded, recorded - 86_400_000L))
        assertTrue("retain the existing one-minute small-skew tolerance",
            PeerHoldPolicy.active(true, recorded, recorded - PeerHoldPolicy.CLOCK_TOLERANCE_MS))
        assertTrue(PeerHoldPolicy.active(true, recorded, recorded + PeerHoldPolicy.TTL_MS))
        assertFalse(PeerHoldPolicy.active(true, recorded, recorded + PeerHoldPolicy.TTL_MS + 1))
    }

    @Test fun processRestorationClearsAnImplausiblyFuturePeerHoldBeforePublishing() {
        val f = SessionMediaCoordinatorTest.Fixture()
        f.music = false
        f.prefs.saved[ProtocolSession.KEY_MULTI_DEVICE] = true
        f.prefs.saved[ProtocolSession.KEY_PEER_HOLDS_AUDIO] = true
        f.prefs.saved[ProtocolSession.KEY_PEER_HOLDS_AT] = System.currentTimeMillis() + 86_400_000L
        f.coordinator.restoreMultipointPreferences()
        f.coordinator.syncPeerHoldsAudioToBridge()
        assertFalse("a restored wall-clock stamp must not turn into a new live hold", f.state.peerHoldsAudio)
        assertEquals(false, f.prefs.saved[ProtocolSession.KEY_PEER_HOLDS_AUDIO])
        assertEquals(0L, f.prefs.saved[ProtocolSession.KEY_PEER_HOLDS_AT])
        assertTrue(f.events.contains("peer:false:true"))
        assertTrue(f.commands.isEmpty())
        assertEquals(0, f.playCount)
        assertEquals("unknown", f.state.peerAudio.occupancy)
    }

    @Test fun returnWorkerWakingPastItsDeadlineDoesNotClaimOrResume() {
        val f = SessionMediaCoordinatorTest.Fixture()
        f.audioSource = AACPManager.Companion.AudioSource("11:22:33:44:55:66",
            AACPManager.Companion.AudioSourceType.MEDIA)
        f.coordinator.onAudioSourceReceived(byteArrayOf())
        assertEquals(AirPodsResult.OK, f.coordinator.returnAudio(f.deviceAddress!!,
            f.state.controlSessionId, f.state.peerAudio.generation))
        f.clock += 60_000L
        f.run("peer-return")
        assertEquals("failed", f.state.peerAudio.phase)
        assertTrue(f.commands.isEmpty())
        assertTrue(f.resumedTokens.isEmpty())
        assertEquals(0, f.playCount)
    }
}
