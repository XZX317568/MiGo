package me.hyperpods.bridge.protocol

import android.app.Application
import android.media.AudioManager
import android.os.Looper
import android.view.KeyEvent
import java.time.Duration
import me.hyperpods.bridge.protocol.bluetooth.AACPManager
import me.hyperpods.bridge.utils.CommunicationModeFixture
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Real wear coordinator and playback permissions; only Android audio and time are controlled. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    shadows = [CommunicationModeFixture::class])
@LooperMode(LooperMode.Mode.PAUSED)
class EarCallPlaybackReplayTest {
    private val monitors = mutableListOf<MediaActions>()
    private inner class Fixture {
        val platform = RuntimeEnvironment.getApplication().getSystemService(AudioManager::class.java)
        val f = SessionMediaCoordinatorTest.Fixture()
        val media: MediaActions
        val coordinator: SessionMediaCoordinator
        private var exactPauses = 0
        private var exactPlays = 0
        private var owned: String? = null
        var deferPauseReply = false
        private var pendingPauseReply: ((Boolean) -> Unit)? = null
        init {
            platform.mode = AudioManager.MODE_NORMAL
            f.owns = true // Ordinary local ear tests must not model an unreported remote owner.
            shadowOf(platform).setIsMusicActive(true)
            media = MediaActions(RuntimeEnvironment.getApplication()).also { monitors += it }
            media.earControl = object : EarPlaybackControl {
                override fun pause(token: String, address: String, reply: (Boolean) -> Unit) {
                    exactPauses++; owned = token
                    if (deferPauseReply) pendingPauseReply = reply else reply(true)
                }
                override fun resume(token: String, address: String) {
                    if (owned == token) { owned = null; exactPlays++ }
                }
                override fun cancel(token: String, address: String) { if (owned == token) owned = null }
            }
            coordinator = SessionMediaCoordinator(f.state, { f.prefs.api }, f,
                AndroidSessionMediaPlayback { media }, f,
                object : SessionMediaHost by f { override val earPlaybackAvailable = true },
                now = { f.clock },
                launch = { name, action -> f.jobs[name] = action; Thread({}, name) },
                sleep = { f.clock += it; f.onSleep(it) })
            coordinator.bindCallbacks()
            media.start()
            ear(2, 2); ear(0, 0); f.run("ear-dwell")
            assertTrue(f.state.leftStablyWorn && f.state.rightStablyWorn)
        }
        fun ear(left: Int, right: Int) = coordinator.handleEarDetectionPacket(
            byteArrayOf(left.toByte(), right.toByte()))
        fun removeOne() = ear(2, 0)
        fun pauseFromEar() {
            removeOne(); f.run("ear-pause")
            assertEquals(1, keys(KeyEvent.KEYCODE_MEDIA_PAUSE))
            shadowOf(platform).setIsMusicActive(false)
        }
        fun wearAgain() { ear(0, 0); f.run("ear-dwell") }
        fun finishPause(accepted: Boolean = true) {
            val reply = checkNotNull(pendingPauseReply)
            pendingPauseReply = null
            reply(accepted)
        }
        fun keys(code: Int) = (when (code) {
            KeyEvent.KEYCODE_MEDIA_PAUSE -> exactPauses
            KeyEvent.KEYCODE_MEDIA_PLAY -> exactPlays
            else -> 0
        }) + shadowOf(platform).dispatchedMediaKeyEvents.count {
            it.action == KeyEvent.ACTION_DOWN && it.keyCode == code
        }
        fun callback() {
            val callback = MediaActions::class.java.getDeclaredField("cb").apply { isAccessible = true }
                .get(media) as AudioManager.AudioPlaybackCallback
            callback.onPlaybackConfigChanged(mutableListOf())
        }
        fun advance(ms: Long) {
            f.clock += ms
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        }
        fun remoteOwner(reportSource: Boolean = true) {
            f.owns = false
            if (reportSource) {
                f.audioSource = AACPManager.Companion.AudioSource("11:22:33:44:55:66",
                    AACPManager.Companion.AudioSourceType.MEDIA)
                coordinator.onAudioSourceReceived(byteArrayOf())
            }
            coordinator.onOwnershipChangeReceived(false)
            shadowOf(platform).setIsMusicActive(false)
        }
        fun ownershipClaims() = f.commands.count {
            it.first == (AACPManager.Companion.ControlCommandIdentifiers.OWNS_CONNECTION.value.toInt() and 255) &&
                it.second == listOf(1)
        }
        fun aacpCall(active: Boolean) {
            f.audioSource = AACPManager.Companion.AudioSource(f.state.localMac,
                if (active) AACPManager.Companion.AudioSourceType.CALL
                else AACPManager.Companion.AudioSourceType.NONE)
            coordinator.onAudioSourceReceived(byteArrayOf())
        }
    }

    @Before fun setup() { CommunicationModeFixture.unavailable = false }
    @After fun cleanup() { CommunicationModeFixture.unavailable = false; monitors.forEach { it.stop() } }

    @Test fun remoteOwnerStemPlayQueuesOneReclaimInsideSelfActionWindowWithoutAnInactiveCallback() {
        val f = Fixture(); f.remoteOwner()
        // No inactive callback: the stem's own live read must preserve this real edge.
        f.media.sendPlayPause()
        shadowOf(f.platform).setIsMusicActive(true)
        f.callback(); f.callback()
        assertEquals("yield's quiet window still applies", 0, f.ownershipClaims())
        f.advance(3_101L)
        assertEquals("one explicit stem edge admits exactly one takeover", 1, f.ownershipClaims())
        assertEquals("requesting", f.f.state.peerAudio.phase)
        assertFalse("a successful write cannot forge an ownership readback", f.f.owns)
        assertTrue(f.f.state.peerAudio.remote)
        f.callback(); f.advance(1_000L); f.callback()
        assertEquals("repeated active callbacks never re-admit the edge", 1, f.ownershipClaims())
        assertEquals(1, f.f.events.count { it == "hijack" })
        assertFalse("self PLAY must not be mistaken for an ear-resume override", f.f.state.earPauseHeldByUser)
    }

    @Test fun nonOwnedStemPlayCanReclaimBeforeARemoteSourceReportArrives() {
        val f = Fixture(); f.remoteOwner(reportSource = false)
        assertFalse(f.f.state.peerAudio.remote)
        f.media.sendPlayPause()
        shadowOf(f.platform).setIsMusicActive(true)
        f.callback(); f.advance(3_101L)
        assertEquals(1, f.ownershipClaims())
        assertEquals("requesting", f.f.state.peerAudio.phase)
        assertFalse(f.f.owns)
    }

    @Test fun ordinaryLocalSelfPlayDoesNotReclaimOrGrantAnEarResumeOverride() {
        val f = Fixture()
        shadowOf(f.platform).setIsMusicActive(false)
        f.media.sendPlayPause()
        shadowOf(f.platform).setIsMusicActive(true)
        f.callback(); f.callback(); f.advance(3_101L)
        assertEquals(0, f.ownershipClaims())
        assertFalse(f.f.state.earPauseHeldByUser)
        assertFalse(f.f.jobs.containsKey("HyperPods-takeover"))
    }

    @Test fun ordinaryPlaybackCannotUseNonOwnershipAfterOccupancyDisappearsAtHandoff() {
        val f = Fixture()
        f.f.owns = false
        f.f.audioSource = AACPManager.Companion.AudioSource("11:22:33:44:55:66",
            AACPManager.Companion.AudioSourceType.MEDIA)
        f.coordinator.onAudioSourceReceived(byteArrayOf())
        shadowOf(f.platform).setIsMusicActive(false); f.callback()
        val boundTakeover = checkNotNull(f.media.onMusicTakeOver)
        f.media.onMusicTakeOver = { epoch ->
            f.f.audioSource = AACPManager.Companion.AudioSource(f.f.state.localMac,
                AACPManager.Companion.AudioSourceType.NONE)
            f.coordinator.onAudioSourceReceived(byteArrayOf())
            boundTakeover(epoch)
        }
        shadowOf(f.platform).setIsMusicActive(true); f.callback()
        assertFalse(f.f.state.peerAudio.remote)
        assertFalse(f.f.owns)
        assertEquals("ordinary autoplay still needs live occupancy under the session lock", 0, f.ownershipClaims())
    }

    @Test fun pauseAndPolicyRevocationCancelAQueuedSelfPlayReclaimRatherThanReplayIt() {
        for (boundary in listOf("pause", "automatic-off", "call")) {
            val f = Fixture(); f.remoteOwner()
            f.media.sendPlayPause()
            shadowOf(f.platform).setIsMusicActive(true); f.callback()
            when (boundary) {
                "pause" -> f.media.sendPause(force = true)
                "automatic-off" -> f.coordinator.setAutomaticAudioReturnEnabled(false)
                "call" -> { f.platform.mode = AudioManager.MODE_IN_CALL; f.callback() }
            }
            f.advance(3_101L)
            assertEquals(boundary, 0, f.ownershipClaims())
            assertFalse(boundary, f.f.jobs.containsKey("HyperPods-takeover"))
        }
    }

    @Test fun replacedSessionAddressOrSocketCannotContinueAnAdmittedSelfPlayTakeover() {
        for (boundary in listOf("session", "address", "socket")) {
            val f = Fixture(); f.remoteOwner()
            f.media.sendPlayPause()
            shadowOf(f.platform).setIsMusicActive(true); f.callback(); f.advance(3_101L)
            assertEquals(1, f.ownershipClaims())
            when (boundary) {
                "session" -> f.f.state.advanceControlSession()
                "address" -> f.f.deviceAddress = "AA:BB:CC:DD:EE:00"
                "socket" -> f.f.socketIdentity = Any()
            }
            val before = f.f.commands.size
            f.f.run("takeover")
            assertEquals(boundary, before, f.f.commands.size)
            assertEquals(boundary, "idle", f.f.state.peerAudio.phase)
            assertTrue(boundary, f.f.resumedTokens.isEmpty())
        }
    }

    @Test fun programmaticSendPlayDoesNotTriggerStemContinueReclaim() {
        val f = Fixture(); f.remoteOwner()
        f.media.sendPlay(replayWhenPaused = false, force = true)
        shadowOf(f.platform).setIsMusicActive(true); f.callback()
        f.advance(1_200L)
        f.callback()
        f.advance(5_000L)
        assertEquals("non-stem sendPlay must remain suppressed inside self-action window", 0, f.ownershipClaims())
    }

    @Test fun unavailableModeCancelsQueuedEarPauseAndDoesNotReplayAfterRecovery() {
        val f = Fixture(); f.removeOne()
        CommunicationModeFixture.unavailable = true
        f.coordinator.refreshPeerCallState()
        assertFalse("unavailable is not a positive call observation", f.f.state.peerAudio.localCall)
        CommunicationModeFixture.unavailable = false
        f.coordinator.refreshPeerCallState()
        f.f.run("ear-pause")
        assertEquals(0, f.keys(KeyEvent.KEYCODE_MEDIA_PAUSE))
        f.wearAgain()
        assertEquals(0, f.keys(KeyEvent.KEYCODE_MEDIA_PLAY))
    }

    @Test fun unavailableModeRevokesSavedEarResumeAndRecoveryNeedsANewWearCycle() {
        val f = Fixture(); f.pauseFromEar()
        CommunicationModeFixture.unavailable = true
        f.callback()
        CommunicationModeFixture.unavailable = false
        f.wearAgain(); f.media.playIfWePaused()
        assertEquals(0, f.keys(KeyEvent.KEYCODE_MEDIA_PLAY))
        shadowOf(f.platform).setIsMusicActive(true)
        f.removeOne(); f.f.run("ear-pause")
        shadowOf(f.platform).setIsMusicActive(false)
        f.wearAgain()
        assertEquals("a new valid cycle remains usable", 1, f.keys(KeyEvent.KEYCODE_MEDIA_PLAY))
    }

    @Test fun unavailableModeRejectsAutomaticMediaButKeepsExplicitMediaKeysUsable() {
        val f = Fixture()
        CommunicationModeFixture.unavailable = true
        assertFalse(f.media.pauseIfPlaying(resumeOnWear = false))
        assertFalse(f.media.pauseIfPlaying(resumeOnWear = true))
        assertEquals(0, f.keys(KeyEvent.KEYCODE_MEDIA_PAUSE))
        f.media.sendPlayPause()
        assertEquals(1, f.keys(KeyEvent.KEYCODE_MEDIA_PAUSE))
        shadowOf(f.platform).setIsMusicActive(false)
        f.media.forcePlay()
        assertEquals(1, f.keys(KeyEvent.KEYCODE_MEDIA_PLAY))
    }

    @Test fun unavailableModeRefusesAppReturnAndCancelsAnAlreadyQueuedReturn() {
        val f = Fixture()
        f.f.audioSource = AACPManager.Companion.AudioSource("11:22:33:44:55:66",
            AACPManager.Companion.AudioSourceType.MEDIA)
        f.coordinator.onAudioSourceReceived(byteArrayOf())
        CommunicationModeFixture.unavailable = true
        assertNotEquals(me.hyperpods.bridge.AirPodsResult.OK, f.coordinator.returnAudio(
            f.f.deviceAddress!!, f.f.state.controlSessionId, f.f.state.peerAudio.generation))
        assertFalse(f.f.state.peerAudio.localCall)
        assertFalse(f.f.state.peerAudio.canReturn)
        CommunicationModeFixture.unavailable = false
        assertEquals(me.hyperpods.bridge.AirPodsResult.OK, f.coordinator.returnAudio(
            f.f.deviceAddress!!, f.f.state.controlSessionId, f.f.state.peerAudio.generation))
        val before = f.f.commands.size
        CommunicationModeFixture.unavailable = true
        f.coordinator.refreshPeerCallState()
        assertEquals("idle", f.f.state.peerAudio.phase)
        CommunicationModeFixture.unavailable = false
        f.coordinator.refreshPeerCallState()
        f.f.run("peer-return")
        assertEquals("old job cannot issue a claim after recovery", before, f.f.commands.size)
        assertTrue("a fresh explicit request remains available", f.f.state.peerAudio.canReturn)
        assertTrue(f.f.resumedTokens.isEmpty())
    }

    @Test fun modeReadFailureInvalidatesARenderedReturnEvenAfterRecovery() {
        val f = Fixture()
        f.f.audioSource = AACPManager.Companion.AudioSource("11:22:33:44:55:66",
            AACPManager.Companion.AudioSourceType.MEDIA)
        f.coordinator.onAudioSourceReceived(byteArrayOf())
        val renderedGeneration = f.f.state.peerAudio.generation
        CommunicationModeFixture.unavailable = true
        f.coordinator.refreshPeerCallState()
        CommunicationModeFixture.unavailable = false
        f.coordinator.refreshPeerCallState()
        assertEquals(me.hyperpods.bridge.AirPodsResult.ERR_INVALID_ARG, f.coordinator.returnAudio(
            f.f.deviceAddress!!, f.f.state.controlSessionId, renderedGeneration))
        assertEquals(me.hyperpods.bridge.AirPodsResult.OK, f.coordinator.returnAudio(
            f.f.deviceAddress!!, f.f.state.controlSessionId, f.f.state.peerAudio.generation))
    }

    @Test fun telephoneCallRevokesEarResumeBeforeTheEarReturns() {
        val f = Fixture(); f.pauseFromEar()
        f.platform.mode = AudioManager.MODE_IN_CALL
        f.coordinator.refreshPeerCallState()
        f.wearAgain()
        assertEquals(0, f.keys(KeyEvent.KEYCODE_MEDIA_PLAY))
        f.platform.mode = AudioManager.MODE_NORMAL
        f.media.playIfWePaused()
        assertEquals(0, f.keys(KeyEvent.KEYCODE_MEDIA_PLAY))
    }

    @Test fun incomingRingingRevokesTheSavedEarResumeBeforeAnswering() {
        val f = Fixture(); f.pauseFromEar()
        f.platform.mode = AudioManager.MODE_RINGTONE
        f.wearAgain()
        assertEquals("putting the earbud back must not play over an incoming call",
            0, f.keys(KeyEvent.KEYCODE_MEDIA_PLAY))
        f.platform.mode = AudioManager.MODE_NORMAL
        f.media.playIfWePaused()
        assertEquals("rejecting the call does not revive the old ear pause",
            0, f.keys(KeyEvent.KEYCODE_MEDIA_PLAY))
    }

    @Test fun voipCallbackRevokesEarResumeEvenWhenCallEndsBeforeWear() {
        val f = Fixture(); f.pauseFromEar()
        f.platform.mode = AudioManager.MODE_IN_COMMUNICATION
        f.callback()
        f.platform.mode = AudioManager.MODE_NORMAL
        f.wearAgain()
        assertEquals(0, f.keys(KeyEvent.KEYCODE_MEDIA_PLAY))
    }

    @Test fun callTransitionCancelsQueuedPauseEvenAfterTheCallEnds() {
        val f = Fixture(); f.removeOne()
        f.platform.mode = AudioManager.MODE_IN_CALL
        f.coordinator.refreshPeerCallState()
        f.platform.mode = AudioManager.MODE_NORMAL
        f.coordinator.refreshPeerCallState()
        f.f.run("ear-pause")
        assertEquals(0, f.keys(KeyEvent.KEYCODE_MEDIA_PAUSE))
        f.wearAgain()
        assertEquals(0, f.keys(KeyEvent.KEYCODE_MEDIA_PLAY))
    }

    @Test fun queuedPauseChecksCallModeAtDispatchWithoutACallback() {
        val f = Fixture(); f.removeOne()
        f.f.onSleep = { f.platform.mode = AudioManager.MODE_IN_COMMUNICATION }
        f.f.run("ear-pause")
        assertEquals(0, f.keys(KeyEvent.KEYCODE_MEDIA_PAUSE))
        f.platform.mode = AudioManager.MODE_NORMAL
        f.media.playIfWePaused()
        assertEquals(0, f.keys(KeyEvent.KEYCODE_MEDIA_PLAY))
    }

    @Test fun wearResumeChecksCallModeAtDispatchWithoutACallback() {
        val f = Fixture(); f.pauseFromEar()
        f.platform.mode = AudioManager.MODE_IN_COMMUNICATION
        f.wearAgain()
        assertEquals(0, f.keys(KeyEvent.KEYCODE_MEDIA_PLAY))
        f.platform.mode = AudioManager.MODE_NORMAL
        f.media.playIfWePaused()
        assertEquals(0, f.keys(KeyEvent.KEYCODE_MEDIA_PLAY))
    }

    @Test fun aacpCallRevokesEarPermissionWithMultipointDisabled() {
        val f = Fixture()
        f.coordinator.setMultiDeviceEnabled(false)
        f.pauseFromEar(); f.aacpCall(true); f.aacpCall(false); f.wearAgain()
        assertEquals(0, f.keys(KeyEvent.KEYCODE_MEDIA_PLAY))
    }

    @Test fun aacpCallCancelsPendingPauseWithMultipointDisabled() {
        val f = Fixture()
        f.coordinator.setMultiDeviceEnabled(false)
        f.removeOne(); f.aacpCall(true); f.aacpCall(false); f.f.run("ear-pause")
        assertEquals(0, f.keys(KeyEvent.KEYCODE_MEDIA_PAUSE))
    }

    @Test fun pauseProbeRevokesEarPermissionWhenItObservesACall() {
        val f = Fixture(); f.pauseFromEar()
        f.platform.mode = AudioManager.MODE_IN_COMMUNICATION
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        f.platform.mode = AudioManager.MODE_NORMAL
        f.media.playIfWePaused()
        assertEquals(0, f.keys(KeyEvent.KEYCODE_MEDIA_PLAY))
    }

    @Test fun automaticMediaEntryPointsCheckModeWithoutBlockingExplicitKeys() {
        val f = Fixture()
        f.platform.mode = AudioManager.MODE_IN_CALL
        assertFalse(f.media.pauseIfPlaying(resumeOnWear = false))
        assertFalse(f.media.pauseIfPlaying(resumeOnWear = true))
        assertEquals(0, f.keys(KeyEvent.KEYCODE_MEDIA_PAUSE))
        f.media.sendPlayPause()
        assertEquals(1, f.keys(KeyEvent.KEYCODE_MEDIA_PAUSE))
        shadowOf(f.platform).setIsMusicActive(false)
        f.media.forcePlay()
        assertEquals(1, f.keys(KeyEvent.KEYCODE_MEDIA_PLAY))
    }

    @Test fun observedContinueBeforePauseReplyRevokesTheTokenAndHoldsTheNextRemoval() {
        val f = Fixture(); f.deferPauseReply = true; f.pauseFromEar()
        f.callback() // The host pause has taken effect, but its success reply is still in transit.
        shadowOf(f.platform).setIsMusicActive(true)
        f.callback()
        f.finishPause()
        assertFalse(f.media.iPausedTheMedia)
        assertTrue(f.f.state.earPauseHeldByUser)
        f.ear(2, 2); f.f.run("ear-pause")
        assertEquals("removing the remaining bud respects Continue", 1, f.keys(KeyEvent.KEYCODE_MEDIA_PAUSE))
        f.media.playIfWePaused()
        assertEquals("the late success cannot recreate a resume token", 0, f.keys(KeyEvent.KEYCODE_MEDIA_PLAY))
    }

    @Test fun stemContinueBeforePauseReplyHoldsTheNextRemovalWithoutAnInactiveCallback() {
        val f = Fixture(); f.deferPauseReply = true; f.pauseFromEar()
        f.media.sendPlayPause()
        shadowOf(f.platform).setIsMusicActive(true)
        f.callback()
        f.finishPause()
        assertFalse(f.media.iPausedTheMedia)
        assertTrue(f.f.state.earPauseHeldByUser)
        f.ear(2, 2); f.f.run("ear-pause")
        assertEquals(1, f.keys(KeyEvent.KEYCODE_MEDIA_PAUSE))
        assertEquals("only the user's stem Continue plays", 1, f.keys(KeyEvent.KEYCODE_MEDIA_PLAY))
    }

    @Test fun repeatedActiveBeforeHostPauseIsNotAUserContinue() {
        val f = Fixture(); f.deferPauseReply = true
        f.removeOne(); f.f.run("ear-pause") // Audio deliberately remains active here.
        f.callback(); f.callback()
        assertFalse(f.f.state.earPauseHeldByUser)
        assertFalse(f.media.iPausedTheMedia)
        shadowOf(f.platform).setIsMusicActive(false)
        f.callback(); f.finishPause()
        assertTrue("the valid pending pause still owns its receipt", f.media.iPausedTheMedia)
        f.wearAgain()
        assertEquals(1, f.keys(KeyEvent.KEYCODE_MEDIA_PLAY))
    }

    @Test fun pauseProbeCanSupplyTheStoppedEdgeBeforeADelayedReply() {
        val f = Fixture(); f.deferPauseReply = true; f.pauseFromEar()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        shadowOf(f.platform).setIsMusicActive(true)
        f.callback(); f.finishPause()
        assertFalse(f.media.iPausedTheMedia)
        assertTrue(f.f.state.earPauseHeldByUser)
        f.ear(2, 2); f.f.run("ear-pause")
        assertEquals(1, f.keys(KeyEvent.KEYCODE_MEDIA_PAUSE))
    }

    @Test fun ordinaryWearBeforePauseReplyStillResumesExactlyOnce() {
        val f = Fixture(); f.deferPauseReply = true; f.pauseFromEar()
        f.callback(); f.wearAgain()
        assertEquals("wear waits for the exact host pause receipt", 0, f.keys(KeyEvent.KEYCODE_MEDIA_PLAY))
        f.finishPause(); f.media.playIfWePaused()
        assertEquals(1, f.keys(KeyEvent.KEYCODE_MEDIA_PLAY))
        assertFalse(f.f.state.earPauseHeldByUser)
    }

    @Test fun directCancellationBeforePauseReplyCannotRecreateResumePermission() {
        for (cancel in listOf("clear", "pause", "stop", "disable")) {
            val f = Fixture(); f.deferPauseReply = true; f.pauseFromEar()
            when (cancel) {
                "clear" -> f.media.clearEarPause()
                "pause" -> f.media.sendPause(force = true)
                "stop" -> f.media.stop()
                "disable" -> f.coordinator.updateEarDetection(false)
            }
            f.finishPause(); f.wearAgain(); f.media.playIfWePaused()
            assertFalse(cancel, f.media.iPausedTheMedia)
            assertEquals(cancel, 0, f.keys(KeyEvent.KEYCODE_MEDIA_PLAY))
        }
    }

    @Test fun normalEarReturnStillResumesOnceAndCallsPreserveUserSuppression() {
        val f = Fixture(); f.pauseFromEar(); f.wearAgain(); f.media.playIfWePaused()
        assertEquals(1, f.keys(KeyEvent.KEYCODE_MEDIA_PLAY))
        f.coordinator.onUserResumedAfterOurPause()
        assertTrue(f.f.state.earPauseHeldByUser)
        f.platform.mode = AudioManager.MODE_IN_CALL
        f.coordinator.refreshPeerCallState()
        assertTrue(f.f.state.earPauseHeldByUser)
    }
}
