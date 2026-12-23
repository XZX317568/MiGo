package me.hyperpods.bridge.protocol

import android.app.Application
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Looper
import android.os.SystemClock
import java.time.Duration
import me.hyperpods.bridge.protocol.bluetooth.AACPManager
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

/** Real coordinator and playback monitor, with missing or partial playback transitions. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class HostPauseReclaimReplayTest {
    private val monitors = mutableListOf<MediaActions>()
    private val a = 101
    private val b = 102
    private val c = 103

    private inner class Fixture(yieldInitially: Boolean = true) {
        val platform = RuntimeEnvironment.getApplication().getSystemService(AudioManager::class.java)
        val f = SessionMediaCoordinatorTest.Fixture()
        val media: MediaActions
        val coordinator: SessionMediaCoordinator
        val replies = mutableListOf<(Boolean) -> Unit>()
        init {
            platform.mode = AudioManager.MODE_NORMAL
            shadowOf(platform).setIsMusicActive(true)
            media = MediaActions(RuntimeEnvironment.getApplication()).also { monitors += it }
            f.state.settings.earDetection = false
            f.owns = !yieldInitially
            f.connectedDevices = listOf(AACPManager.Companion.ConnectedDevice("11:22:33:44:55:66", 0, 1, null))
            f.pauseQuery = { replies += it }
            coordinator = SessionMediaCoordinator(f.state, { f.prefs.api }, f,
                AndroidSessionMediaPlayback { media }, f, f,
                now = { SystemClock.uptimeMillis() + 10_000 },
                launch = { name, action -> f.jobs[name] = action; Thread({}, name) },
                sleep = { advance(it) })
            coordinator.bindCallbacks(); media.start()
            if (yieldInitially) yieldToPeer()
            assertEquals(true, media.mediaState().lastKnownActive)
        }
        fun peerMedia() {
            f.audioSource = AACPManager.Companion.AudioSource(f.connectedDevices.single().mac, AACPManager.Companion.AudioSourceType.MEDIA)
            coordinator.onAudioSourceReceived(byteArrayOf())
        }
        fun yieldToPeer() {
            peerMedia()
            f.owns = false
            coordinator.onOwnershipChangeReceived(false)
            assertEquals(1, replies.size)
        }
        private val cb: AudioManager.AudioPlaybackCallback get() = ReflectionHelpers.getField(media, "cb")
        fun silentPause() { shadowOf(platform).setIsMusicActive(false) }
        fun callback(active: Boolean) {
            shadowOf(platform).setIsMusicActive(active)
            cb.onPlaybackConfigChanged(mutableListOf())
        }
        fun tracks(vararg ids: Int) {
            val attrs = ids.map {
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
            }
            // Each report creates fresh players. Fix the shadow's shared default ID before dispatch.
            shadowOf(platform).setActivePlaybackConfigurationsFor(attrs, false)
            val configs = platform.activePlaybackConfigurations.toMutableList()
            configs.forEachIndexed { i, config -> ReflectionHelpers.setField(config, "mPlayerIId", ids[i]) }
            val live = platform.activePlaybackConfigurations
            assertEquals(attrs, live.map { it.audioAttributes })
            assertEquals(ids.toList(), live.map { ReflectionHelpers.getField<Int>(it, "mPlayerIId") })
            assertTrue(platform.isMusicActive)
            cb.onPlaybackConfigChanged(configs)
        }
        fun claims() = f.commands.count { it.second == listOf(1) }
        fun assertContinueReclaimsOnce() {
            callback(true); advance(3_500)
            assertEquals(1, claims())
            callback(true); advance(350)
            assertEquals(1, claims())
        }
    }

    @After fun cleanup() { monitors.forEach { it.stop() } }

    private fun localPauseBeforePeerMedia() = Fixture(yieldInitially = false).apply {
        tracks(a, b); advance(350); tracks(b)
        advance(578); peerMedia()
        advance(1_825)
        assertTrue(replies.isEmpty())
        assertEquals(0, claims())
    }

    private fun quickResumeAfterYield() = Fixture(yieldInitially = false).apply {
        tracks(a, b); advance(350); yieldToPeer()
        replies.single()(true)
        tracks(b); advance(100); tracks(a, b)
        assertEquals(0, claims())
    }

    private fun Fixture.assertAutomaticReturnOnce() {
        assertEquals(1, claims())
        assertFalse(f.state.peerAudio.requestWasUserInitiated)
        advance(350); tracks(a, b); advance(3_500)
        assertEquals(1, claims())
        assertTrue(shadowOf(platform).dispatchedMediaKeyEvents.isEmpty())
    }

    @Test fun resumedPlayerReclaimsAfterLatePeerMediaWithoutOwnershipLoss() {
        val f = localPauseBeforePeerMedia()
        f.tracks(a, b)
        f.assertAutomaticReturnOnce()
    }

    @Test fun quickPlayerResumeSurvivesDebounceButWaitsForYieldQuietWindow() {
        val f = quickResumeAfterYield()
        advance(2_900)
        assertEquals(0, f.claims())
        advance(1)
        f.assertAutomaticReturnOnce()
    }

    @Test fun tenFastHandOffsNeedExactlyOneReturnPerResumeWithoutAnotherCallback() {
        val f = Fixture(yieldInitially = false)
        f.tracks(a, b)
        f.f.activeRoute = true
        repeat(10) { round ->
            // No extra A+B snapshot between the previous confirmation and the next pause.
            f.tracks(b)
            advance(50)
            f.peerMedia()
            advance(50)
            f.tracks(b, a)
            advance(850)
            assertEquals("return count after resume " + round, round + 1, f.claims())
            f.coordinator.onOwnershipChangeReceived(true)
            f.f.run("takeover")
            assertEquals("confirmed", f.f.state.peerAudio.phase)
            assertEquals(round + 1, f.f.events.count { it == "route:connect" })
        }
        assertTrue(shadowOf(f.platform).dispatchedMediaKeyEvents.isEmpty())
    }

    @Test fun secondTapInsideTakeoverCooldownWaitsAndOnlyReclaimsIfStillPlaying() {
        val f = localPauseBeforePeerMedia()
        f.tracks(a, b)
        assertEquals(1, f.claims())
        advance(50); f.tracks(b)
        advance(50); f.tracks(a, b)
        advance(100); f.tracks(b)
        advance(100); f.tracks(a, b)
        advance(499)
        assertEquals(1, f.claims())
        advance(100)
        assertEquals(2, f.claims())
    }

    @Test fun expiredOrCrossPeerPlayerHistoryCannotStartAReturn() {
        val f = localPauseBeforePeerMedia()
        advance(5_100); f.tracks(a, b)
        assertEquals(0, f.claims())
        f.tracks(b)
        f.f.audioSource = AACPManager.Companion.AudioSource("11:22:33:44:55:77", AACPManager.Companion.AudioSourceType.MEDIA)
        f.coordinator.onAudioSourceReceived(byteArrayOf())
        advance(50); f.tracks(a, b); advance(3_500)
        assertEquals(0, f.claims())
    }

    @Test fun preloadReorderAndDuplicateReportsCannotReplaceThePausedPlayer() {
        val f = localPauseBeforePeerMedia()
        f.tracks(b, c); advance(350)
        f.tracks(c, b); advance(350)
        f.tracks(c, b); advance(3_500)
        assertEquals(0, f.claims())
        assertTrue(shadowOf(f.platform).dispatchedMediaKeyEvents.isEmpty())
    }

    @Test fun secondPlayerPauseDuringQuietWindowCancelsReturnDespiteOtherMusic() {
        val f = quickResumeAfterYield()
        advance(100); f.tracks(b); advance(3_500)
        assertEquals(0, f.claims())
    }

    @Test fun callDuringQuietWindowCancelsReturnEvenAfterHangup() {
        val f = quickResumeAfterYield()
        f.platform.mode = AudioManager.MODE_IN_COMMUNICATION
        f.coordinator.refreshPeerCallState()
        f.platform.mode = AudioManager.MODE_NORMAL
        f.coordinator.refreshPeerCallState()
        advance(3_500)
        assertEquals(0, f.claims())
    }

    @Test fun disablingAutomaticReturnDuringQuietWindowDropsPlayerResume() {
        val f = quickResumeAfterYield()
        f.coordinator.setAutomaticAudioReturnEnabled(false)
        f.coordinator.setAutomaticAudioReturnEnabled(true)
        advance(3_500)
        assertEquals(0, f.claims())
    }

    @Test fun playerResumeInManualModeDoesNotStartOrQueueReturn() {
        val f = localPauseBeforePeerMedia()
        f.coordinator.setAutomaticAudioReturnEnabled(false)
        f.tracks(a, b); advance(350)
        f.coordinator.setAutomaticAudioReturnEnabled(true)
        f.tracks(a, b); advance(3_500)
        assertEquals(0, f.claims())
        assertFalse(f.f.jobs.containsKey("HyperPods-takeover"))
    }

    @Test fun losingTheResumedPlayerCancelsInFlightRouteRetries() {
        val f = localPauseBeforePeerMedia()
        f.tracks(a, b)
        assertEquals(1, f.claims())
        assertEquals("requesting", f.f.state.peerAudio.phase)
        advance(100); f.tracks(b)
        f.f.run("takeover")
        assertEquals("idle", f.f.state.peerAudio.phase)
        assertEquals(1, f.claims())
        assertEquals(1, f.f.events.count { it == "route:connect" })
        assertTrue(shadowOf(f.platform).dispatchedMediaKeyEvents.isEmpty())
    }

    @Test fun enablingAutomaticReturnDoesNotReplayMediaStartedInManualMode() {
        val f = Fixture()
        f.replies.single()(true)
        f.callback(false); advance(3_500)
        f.coordinator.setAutomaticAudioReturnEnabled(false)
        f.callback(true)
        advance(1_000)
        f.coordinator.setAutomaticAudioReturnEnabled(true)
        advance(3_500)
        assertEquals("changing settings is not a new play", 0, f.claims())
        f.callback(false); f.assertContinueReclaimsOnce()
    }

    @Test fun aPlayDuringAPeerCallCannotReclaimOnHangup() {
        val f = Fixture()
        f.replies.single()(true); f.callback(false)
        fun source(type: AACPManager.Companion.AudioSourceType) {
            f.f.audioSource = AACPManager.Companion.AudioSource("11:22:33:44:55:66", type)
            f.coordinator.onAudioSourceReceived(byteArrayOf())
        }
        source(AACPManager.Companion.AudioSourceType.CALL)
        advance(300); f.callback(true)
        advance(300); source(AACPManager.Companion.AudioSourceType.MEDIA)
        advance(3_500); f.callback(true)
        assertEquals("hangup is not a fresh local play", 0, f.claims())
        assertEquals(1, f.replies.size)
        f.callback(false); f.assertContinueReclaimsOnce()
    }

    @Test fun repeatedSourceForTheSamePeerCannotSwallowTheOnlyPlayEdge() {
        val f = Fixture()
        f.replies.single()(true)
        f.callback(false); advance(500); f.callback(true)
        repeat(3) {
            advance(750)
            f.coordinator.onAudioSourceReceived(byteArrayOf())
        }
        advance(500)
        assertEquals(1, f.replies.size)
        assertEquals(1, f.claims())
        assertTrue(shadowOf(f.platform).dispatchedMediaKeyEvents.isEmpty())
    }

    @Test fun missingPauseCallbackStillAllowsTheNextContinueToReclaim() {
        val f = Fixture(); f.replies.single()(true)
        f.silentPause(); advance(300)
        assertEquals(false, f.media.mediaState().lastKnownActive)
        f.assertContinueReclaimsOnce()
    }

    @Test fun ordinaryHostPauseWithNegativeReceiptStillRepairsTheBaseline() {
        val f = Fixture(); f.replies.single()(false)
        f.silentPause(); advance(300)
        assertEquals(false, f.media.mediaState().lastKnownActive)
        f.assertContinueReclaimsOnce()
    }

    @Test fun missingReceiptAndRepeatedYieldsKeepTheOriginalProbeWithoutPausingAgain() {
        val f = Fixture()
        advance(100); f.coordinator.onOwnershipChangeReceived(false)
        advance(100); f.coordinator.onAudioSourceReceived(byteArrayOf())
        f.silentPause(); advance(100)
        assertEquals(1, f.replies.size)
        assertEquals(false, f.media.mediaState().lastKnownActive)
        assertTrue(shadowOf(f.platform).dispatchedMediaKeyEvents.isEmpty())
        f.assertContinueReclaimsOnce()
    }

    @Test fun probeIsBoundedAndALateReceiptDoesNotRestartItOrInventAPause() {
        val f = Fixture(); advance(3_100)
        assertEquals(true, f.media.mediaState().lastKnownActive)
        f.replies.single()(false); f.silentPause(); advance(500)
        assertEquals(true, f.media.mediaState().lastKnownActive)
        assertTrue(shadowOf(f.platform).dispatchedMediaKeyEvents.isEmpty())
    }

    @Test fun sessionBoundariesAndCallsCancelTheProbeBeforeALateReceipt() {
        for (boundary in listOf("disconnect", "target", "disable", "call")) {
            val f = Fixture()
            when (boundary) {
                "disconnect" -> { f.f.state.connected = false; f.coordinator.resetEarSessionWear() }
                "target" -> { f.f.deviceAddress = "22:33:44:55:66:77"; f.coordinator.selectTarget(f.f.deviceAddress!!) }
                "disable" -> f.coordinator.setMultiDeviceEnabled(false)
                "call" -> {
                    f.platform.mode = AudioManager.MODE_IN_COMMUNICATION
                    f.coordinator.refreshPeerCallState()
                    f.platform.mode = AudioManager.MODE_NORMAL
                    f.coordinator.refreshPeerCallState()
                }
            }
            f.replies.single()(true)
            f.silentPause(); advance(400)
            assertEquals(boundary, true, f.media.mediaState().lastKnownActive)
            assertTrue(boundary, shadowOf(f.platform).dispatchedMediaKeyEvents.isEmpty())
            f.media.stop()
        }
    }

    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
}
