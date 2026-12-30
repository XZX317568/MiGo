package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.protocol.SessionMediaCoordinatorTest.Fixture
import me.hyperpods.bridge.protocol.bluetooth.AACPManager.Companion.AudioSource
import me.hyperpods.bridge.protocol.bluetooth.AACPManager.Companion.AudioSourceType
import me.hyperpods.bridge.protocol.bluetooth.AACPManager.Companion.ConnectedDevice
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/** The tablet keeps playing even when Android reports activity on the phone. */
class PeerPlaybackContinuityTest {
    private val tablet = "11:22:33:44:55:66"

    private fun Fixture.report(source: String, type: AudioSourceType = AudioSourceType.MEDIA) {
        audioSource = AudioSource(source, type)
        coordinator.onAudioSourceReceived(byteArrayOf())
    }

    private fun shared(automatic: Boolean = false) = Fixture().apply {
        state.automaticAudioReturn = automatic
        connectedDevices = listOf(ConnectedDevice(tablet, 0, 1, null))
        coordinator.onConnectedDevicesReceived(connectedDevices)
        events.clear()
        wear.clear()
    }

    private fun awaitStream() {
        val worker = SessionMediaCoordinator::class.java.getDeclaredField("streamingWorker")
            .apply { isAccessible = true }.get(null) as ExecutorService
        worker.submit {}.get(5, TimeUnit.SECONDS)
    }

    private fun Fixture.stream(active: Boolean) {
        music = active
        coordinator.onMediaStreamingChanged(active)
        awaitStream()
    }

    @Test fun manualModeKeepsTheWatchdogPassiveBeforeTheFirstSourceReport() {
        val f = shared()
        f.stream(true)
        assertTrue(f.events.toString(), "peer:false:true" in f.events)
        assertFalse("stream:true" in f.events)
        assertTrue(f.commands.isEmpty())
    }

    @Test fun androidActivityIsNotAnIndependentPlaybackClaimWhileTheTabletIsPlaying() {
        for (automatic in listOf(false, true)) {
            val f = shared(automatic)
            f.report(tablet)
            repeat(3) {
                f.stream(true)
                f.stream(false)
                f.clock += 4_000
            }
            assertFalse("automatic=$automatic: " + f.events, "stream:true" in f.events)
            assertTrue("stream:false" in f.events)
            assertFalse("hijack" in f.events || "route:connect" in f.events)
            assertTrue(f.wear.all { it.peer && !it.select })
        }
    }

    @Test fun freshPeerReportAfterTenMinutesMustNotReleaseTheTablet() {
        val f = shared()
        f.report(tablet)
        f.state.peerHoldsAudioAtMs = PeerHoldPolicy.nowMs() - PeerHoldPolicy.TTL_MS - 1
        f.events.clear()
        f.report(tablet)
        assertTrue(f.state.peerHoldsAudio)
        assertTrue(f.wear.last().peer)
        assertFalse(f.events.any { it.startsWith("peer:false:") })
        assertTrue(PeerHoldPolicy.active(true, f.state.peerHoldsAudioAtMs, PeerHoldPolicy.nowMs()))
    }

    @Test fun expiryOfSavedStateCannotOverrideALiveSourceOrOutliveIt() {
        val f = shared()
        f.report(tablet)
        f.state.peerHoldsAudioAtMs = PeerHoldPolicy.nowMs() - PeerHoldPolicy.TTL_MS - 1
        f.events.clear()
        f.coordinator.syncPeerHoldsAudioToBridge()
        f.coordinator.publishWearRoute()
        assertTrue(f.events.any { it.startsWith("peer:true:") })
        assertTrue(f.wear.last().peer)
        f.coordinator.resetEarSessionWear()
        f.coordinator.syncPeerHoldsAudioToBridge()
        assertFalse("a passive refresh cannot renew stale disk memory", f.wear.last().peer)
    }

    @Test fun onlyAnAdmittedReturnCanAdvertisePhonePlaybackOverThePeer() {
        for (automatic in listOf(false, true)) {
            val f = shared(automatic)
            f.report(tablet)
            f.stream(true)
            assertEquals(AirPodsResult.OK, f.coordinator.takeOverAudio(userInitiated = !automatic))
            f.activeRoute = true
            f.onSleep = { f.onSleep = {}; f.report(f.state.localMac) }
            f.run("takeover")
            assertEquals("confirmed", f.state.peerAudio.phase)
            assertEquals(1, f.events.count { it == "hijack" })
            assertEquals(1, f.events.count { it == "stream:true" })
            f.events.clear()
            f.stream(true)
            assertTrue("local playback must still be reported", "stream:true" in f.events)
        }
    }

    @Test fun aLongVideoKeepsTheBluetoothGuardWithoutReplayingAnyCommands() {
        val f = shared()
        f.report(tablet)
        f.events.clear()
        // The host expires its guard after ten minutes. Renew from an existing
        // session heartbeat well before then, not from a new timer or playback.
        repeat(3) {
            f.clock += PeerHoldPolicy.TTL_MS / 2
            repeat(2) { f.coordinator.onSupportLeaseRenewed() }
        }
        assertEquals(3, f.events.count { it == "peer:true:true" })
        assertTrue(f.commands.isEmpty())
        assertFalse(f.events.any { it.startsWith("stream:") || it.startsWith("route:") })
        f.state.connected = false
        f.events.clear()
        f.clock += PeerHoldPolicy.TTL_MS
        f.coordinator.onSupportLeaseRenewed()
        assertTrue(f.events.isEmpty())
    }

    @Test fun manualYieldCannotBeReopenedByBackgroundPlaybackButExplicitControlStillWorks() {
        val f = shared()
        val policy = f.state.connectionPolicy
        policy.observeSystemLink(true, f.clock)
        f.report(tablet)
        f.coordinator.onOwnershipChangeReceived(false)
        val hint = f.coordinator.playbackRequestsControl()
        assertFalse(hint)
        policy.observeInUse(hint, f.clock)
        assertFalse(policy.canOpen(true, hint, f.clock))
        policy.request(f.clock)
        assertTrue(policy.canOpen(true, hint, f.clock))
        assertTrue(shared(automatic = true).apply { report(tablet) }.coordinator.playbackRequestsControl())
    }

    @Test fun aQueuedPositiveHintMustYieldToANewerSourceBeforeDelivery() {
        val f = shared(automatic = true)
        synchronized(f.state.pendingControls) {
            f.coordinator.onMediaStreamingChanged(true)
            f.report(tablet)
        }
        awaitStream()
        assertFalse("stream:true" in f.events)
    }

    @Test fun aSecondConnectionNeedsNoPlaybackOrVendorHookToVetoAutomaticRecovery() {
        val f = Fixture().apply {
            music = false
            state.multiDeviceDesired = true
            state.multiDeviceEnabled = false
            state.automaticAudioReturn = false
            multipointAvailable = false
            preciseRoutingAvailable = false
            state.localMac = ""
        }
        val links = listOf("00:11:22:33:44:55", tablet).map { ConnectedDevice(it, 0, 1, null) }
        f.coordinator.onConnectedDevicesReceived(listOf(links.first(), links.first()))
        assertTrue(f.events.isEmpty())
        repeat(3) { f.coordinator.onConnectedDevicesReceived(links) }
        assertEquals(1, f.events.count { it == "shared:idle" })
        assertFalse(f.state.peerAudio.remote)
        assertFalse(f.state.multiDeviceEnabled)
        assertTrue(f.commands.isEmpty())
        assertTrue(f.wear.isEmpty())
        assertFalse(f.events.any { it.startsWith("route:") || it.startsWith("tipi:") })
    }
}
