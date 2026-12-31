package me.hyperpods.bridge.utils

import android.Manifest
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRouting
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.time.Duration
import java.util.IdentityHashMap
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAudioManager
import org.robolectric.shadows.ShadowAudioTrack
import org.robolectric.shadows.ShadowProcess

/** Real player and Handler lifetime; only Android's audio endpoints are controllable. No sound. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    shadows = [FindPlayerLifetimeReplayTest.Track::class,
        FindPlayerLifetimeReplayTest.Manager::class, FindPlayerLifetimeReplayTest.Device::class])
@LooperMode(LooperMode.Mode.PAUSED)
class FindPlayerLifetimeReplayTest {
    @Test fun aRouteFirstObservedAfterTheDeadlineCannotUnmute() {
        val token = start()
        idle()
        val player = Track.created.last()
        val listener = player.listeners.single()
        val uptime = SystemClock.uptimeMillis()
        org.robolectric.shadows.ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(2))
        assertEquals(uptime, SystemClock.uptimeMillis())
        Track.route = device
        listener.onRoutingChanged(null)
        assertFalse("route timeout is elapsed time, not remaining awake Handler time",
            AudioPlayer.isPlayingSession(token))
        assertEquals(0f, player.gain)
        assertEquals(1, player.releases)
        assertTrue(Manager.callbacks.isEmpty())
        assertTrue(AudioPlayer.lastFailureReason.orEmpty().contains("route not confirmed"))
    }

    @Test fun aRouteStillInsideItsElapsedDeadlineCanConfirmAfterSleep() {
        val token = start()
        idle()
        val player = Track.created.last()
        org.robolectric.shadows.ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(1400))
        Track.route = device
        player.listeners.single().onRoutingChanged(null)
        assertEquals(FindToneSession.Phase.PLAYING, AudioPlayer.sessionPhase(token))
        assertEquals(1f, player.gain)
        advance(1600)
        assertTrue(AudioPlayer.isPlayingSession(token))
    }

    @Test fun aBlockedMainQueueCannotLetItsEarlierRouteCallbackBeatTheTimeout() {
        val token = start()
        idle()
        val player = Track.created.last()
        val listener = player.listeners.single()
        // The foreground page stays alive; time passes while its main callback is blocked.
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
        Track.route = device
        listener.onRoutingChanged(null)
        assertFalse(AudioPlayer.isPlayingSession(token))
        assertEquals(0f, player.gain)
        assertEquals(1, player.releases)
    }

    @Implements(AudioDeviceInfo::class)
    class Device {
        @Implementation fun getType() = AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        @Implementation fun getId() = 41
        @Implementation fun getAddress() = ADDRESS
    }

    @Implements(AudioTrack::class)
    class Track : ShadowAudioTrack() {
        companion object {
            var route: AudioDeviceInfo? = null
            var reads = 0
            var preferredAccepted = true
            var writeAccepted = true
            val created = mutableListOf<Track>()
        }
        var releases = 0
        var stops = 0
        var gain = -1f
        val listeners = mutableListOf<AudioRouting.OnRoutingChangedListener>()
        val removed = mutableListOf<AudioRouting.OnRoutingChangedListener>()
        init { created += this }
        @Implementation fun setPreferredDevice(device: AudioDeviceInfo?): Boolean = preferredAccepted
        @Implementation fun setVolume(value: Float): Int { gain = value; return AudioTrack.SUCCESS }
        @Implementation fun write(data: ShortArray, offset: Int, size: Int, mode: Int): Int =
            if (writeAccepted) size else AudioTrack.ERROR_INVALID_OPERATION
        @Implementation fun setLoopPoints(start: Int, end: Int, count: Int): Int = AudioTrack.SUCCESS
        @Implementation public override fun play() {}
        @Implementation fun stop() { stops++ }
        @Implementation fun release() { releases++ }
        @Implementation public override fun getRoutedDevice(): AudioDeviceInfo? { reads++; return route }
        @Implementation public override fun addOnRoutingChangedListener(
            listener: AudioRouting.OnRoutingChangedListener, handler: Handler
        ) { listeners += listener }
        @Implementation public override fun removeOnRoutingChangedListener(
            listener: AudioRouting.OnRoutingChangedListener
        ) { removed += listener; listeners.remove(listener) }
    }

    @Implements(AudioManager::class)
    class Manager : ShadowAudioManager() {
        companion object {
            var target: AudioDeviceInfo? = null
            val callbacks = IdentityHashMap<AudioDeviceCallback, Handler>()
            var removes = 0
            var modeUnavailable = false
        }
        @Implementation public override fun getMode(): Int {
            if (modeUnavailable) throw IllegalStateException("audio mode query unavailable")
            return super.getMode()
        }
        @Implementation override fun getDevices(flags: Int): Array<AudioDeviceInfo> =
            target?.let { arrayOf(it) } ?: emptyArray()
        @Implementation public override fun registerAudioDeviceCallback(callback: AudioDeviceCallback, handler: Handler) {
            callbacks[callback] = handler
        }
        @Implementation public override fun unregisterAudioDeviceCallback(callback: AudioDeviceCallback) {
            if (callbacks.remove(callback) != null) removes++
        }
    }

    private class ControlledContext(base: Context) : ContextWrapper(base) {
        val sent = mutableListOf<Intent>()
        var peerPlaying = true
        var receiver: BroadcastReceiver? = null
        var registeredBeforeSend = true
        override fun getApplicationContext(): Context = this
        override fun sendBroadcast(intent: Intent) {
            registeredBeforeSend = registeredBeforeSend && receiver != null
            sent += Intent(intent)
            // Offline peer endpoint: the real receiver ends its active session on this action.
            if (intent.action == "me.hyperpods.bridge.action.STOP_FIND_TONE") peerPlaying = false
        }
        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter, flags: Int): Intent? {
            this.receiver = requireNotNull(receiver)
            return null
        }
    }

    private lateinit var context: ControlledContext
    private lateinit var device: AudioDeviceInfo

    @Before fun setup() {
        AudioPlayer.stopAll()
        ShadowProcess.setPid(42_000)
        Track.created.clear(); Track.reads = 0; Track.route = null
        Track.preferredAccepted = true; Track.writeAccepted = true
        Manager.callbacks.clear(); Manager.removes = 0; Manager.modeUnavailable = false
        AudioPlayer::class.java.getDeclaredField("peerReceiverRegistered").apply { isAccessible = true }
            .setBoolean(AudioPlayer, false)
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        context = ControlledContext(app)
        device = Shadow.newInstanceOf(AudioDeviceInfo::class.java)
        Manager.target = device
        advance(100)
    }

    @After fun cleanup() { AudioPlayer.stopAll() }

    @Test fun rejectedPreferredRouteCannotStopThePeersExistingFind() {
        // The output was enumerated, but Android rejects it when assigning the new track.
        Track.preferredAccepted = false
        assertNull(AudioPlayer.playFindMyToneSession(context, ADDRESS, 1f, 0f))
        assertFalse(AudioPlayer.isPlaying)
        assertEquals(1, Track.created.single().releases)
        assertTrue(Manager.callbacks.isEmpty())
        assertEquals("rejected route must publish no peer-stop broadcasts", 0, context.sent.size)
        assertTrue("the other host's existing find must remain active", context.peerPlaying)
    }

    @Test fun failedMutedLoadCannotStopThePeersExistingFind() {
        Track.writeAccepted = false
        assertNull(AudioPlayer.playFindMyToneSession(context, ADDRESS, 1f, 0f))
        assertFalse(AudioPlayer.isPlaying)
        val player = Track.created.single()
        assertEquals(0f, player.gain)
        assertEquals(1, player.releases)
        assertTrue(Manager.callbacks.isEmpty())
        assertEquals("failed muted load must publish no peer-stop broadcasts", 0, context.sent.size)
        assertTrue("the other host's existing find must remain active", context.peerPlaying)
    }

    @Test fun acceptedStartStillStopsThePeerBeforeItsOwnRouteCanUnmute() {
        val token = start()
        assertEquals(FindToneSession.Phase.PENDING, AudioPlayer.sessionPhase(token))
        assertEquals(0f, Track.created.single().gain)
        assertEquals(2, context.sent.size)
        assertFalse(context.peerPlaying)
        assertTrue(context.registeredBeforeSend)
        Track.route = device
        idle()
        assertEquals(FindToneSession.Phase.PLAYING, AudioPlayer.sessionPhase(token))
        assertEquals(1f, Track.created.single().gain)
    }

    @Test fun unavailableCallStateRejectsFindBeforeTrackCreationOrPeerInterruption() {
        Manager.modeUnavailable = true
        assertNull(AudioPlayer.playFindMyToneSession(context, ADDRESS, 1f, 0f))
        assertTrue(Track.created.isEmpty())
        assertTrue(context.sent.isEmpty())
        assertEquals("communication state unavailable", AudioPlayer.lastFailureReason)
    }

    @Test fun unavailableCallStateCannotUnmuteAnOtherwiseMatchingRoute() {
        val token = start()
        idle()
        val player = Track.created.last()
        Manager.modeUnavailable = true
        Track.route = device
        player.listeners.single().onRoutingChanged(null)
        assertFalse(AudioPlayer.isPlayingSession(token))
        assertEquals(0f, player.gain)
        assertEquals(1, player.releases)
        assertTrue(Manager.callbacks.isEmpty())
        assertEquals("communication state unavailable", AudioPlayer.lastFailureReason)
    }

    @Test fun losingCallStateStopsPlaybackAndRecoveryRequiresANewExplicitStart() {
        Track.route = device
        val token = start()
        idle()
        val player = Track.created.last()
        Manager.modeUnavailable = true
        advance(501)
        assertFalse(AudioPlayer.isPlayingSession(token))
        assertEquals(0f, player.gain)
        assertEquals(1, player.releases)
        assertTrue(Manager.callbacks.isEmpty())
        assertEquals("communication state unavailable", AudioPlayer.lastFailureReason)
        Manager.modeUnavailable = false
        advance(600)
        assertFalse(AudioPlayer.isPlayingSession(token))
        assertEquals(1, Track.created.size)
        val fresh = start()
        idle()
        assertEquals(FindToneSession.Phase.PLAYING, AudioPlayer.sessionPhase(fresh))
        assertNull(AudioPlayer.lastFailureReason)
    }

    @Test fun thirtyCancelRestartCyclesReleaseEachTrackAndStopPolling() {
        repeat(30) {
            val token = start()
            idle()
            assertEquals(FindToneSession.Phase.PENDING, AudioPlayer.sessionPhase(token))
            assertEquals(0f, Track.created.last().gain)
            assertTrue(AudioPlayer.stopSession(token))
            assertFalse(AudioPlayer.stopSession(token))
            val reads = Track.reads
            advance(2_000)
            assertEquals("cancelled route poll and deadline cannot wake again", reads, Track.reads)
            assertTrue(Manager.callbacks.isEmpty())
        }
        assertEquals(30, Track.created.size)
        assertEquals(30, Manager.removes)
        Track.created.forEach { assertEquals(1, it.releases); assertEquals(1, it.stops); assertTrue(it.listeners.isEmpty()) }
    }

    @Test fun routeTimeoutReleasesEverythingAndOldObserversCannotTouchTheNewTrack() {
        val oldToken = start()
        val oldTrack = Track.created.last()
        val oldListeners = oldTrack.listeners.toList()
        val oldDevices = Manager.callbacks.keys.toList()
        advance(1_501)
        assertFalse(AudioPlayer.isPlayingSession(oldToken))
        assertEquals(1, oldTrack.releases)
        assertTrue(Manager.callbacks.isEmpty())
        val fresh = start()
        val current = Track.created.last()
        Track.route = device
        idle()
        assertEquals(FindToneSession.Phase.PLAYING, AudioPlayer.sessionPhase(fresh))
        assertEquals(1f, current.gain)
        oldListeners.forEach { it.onRoutingChanged(null) }
        oldDevices.forEach { it.onAudioDevicesRemoved(arrayOf(device)); it.onAudioDevicesAdded(arrayOf(device)) }
        advance(1_600)
        assertTrue(AudioPlayer.isPlayingSession(fresh))
        assertEquals(0, current.releases)
        assertEquals(1f, current.gain)
        assertTrue(AudioPlayer.stopSession(fresh))
        val reads = Track.reads
        advance(2_000)
        assertEquals(reads, Track.reads)
        assertEquals(1, current.releases)
    }

    @Test fun permissionRevocationStopsConfirmedPlaybackAndItsFuturePolls() {
        Track.route = device
        val token = start()
        idle()
        assertEquals(FindToneSession.Phase.PLAYING, AudioPlayer.sessionPhase(token))
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        advance(501)
        assertFalse(AudioPlayer.isPlayingSession(token))
        assertEquals(0f, Track.created.last().gain)
        assertEquals(1, Track.created.last().releases)
        assertTrue(Manager.callbacks.isEmpty())
        val reads = Track.reads
        advance(3_000)
        assertEquals(reads, Track.reads)
    }

    @Test fun incomingRingingRejectsFindBeforeAConfirmedRouteCanMakeSound() {
        val app = RuntimeEnvironment.getApplication()
        app.getSystemService(AudioManager::class.java).mode = AudioManager.MODE_RINGTONE
        assertNull("ringing must not start an audible find session",
            AudioPlayer.playFindMyToneSession(context, ADDRESS, 1f, 0f))
        assertTrue(Track.created.isEmpty())
        assertEquals("communication active", AudioPlayer.lastFailureReason)
        assertTrue("a rejected find must not stop another process's playback", context.sent.isEmpty())
    }

    @Test fun anActiveFindStopsWhenRingingBeginsEvenIfTheBluetoothRouteRemains() {
        Track.route = device
        val token = start()
        idle()
        assertTrue(AudioPlayer.isPlayingSession(token))
        RuntimeEnvironment.getApplication().getSystemService(AudioManager::class.java).mode =
            AudioManager.MODE_RINGTONE
        advance(501)
        assertFalse(AudioPlayer.isPlayingSession(token))
        assertEquals(1, Track.created.last().releases)
        assertEquals("communication active", AudioPlayer.lastFailureReason)
        RuntimeEnvironment.getApplication().getSystemService(AudioManager::class.java).mode =
            AudioManager.MODE_NORMAL
        advance(600)
        assertFalse("ending the call does not authorize automatic find playback",
            AudioPlayer.isPlayingSession(token))
        assertEquals(1, Track.created.size)
    }

    @Test fun peerCallBeforeRouteCallbackCannotUnmuteAMatchingOutput() {
        var occupancy = "remote_media"
        val token = requireNotNull(AudioPlayer.playFindMyToneSession(context, ADDRESS, 1f, 0f) {
            me.hyperpods.bridge.backend.FindWearSafety.mayUnmute(
                me.hyperpods.bridge.backend.ControlUiSnapshot(3, 0, ADDRESS, true, 0,
                    mapOf("peer_occupancy" to occupancy)), ADDRESS, 3, true, 10)
        })
        idle()
        val player = Track.created.last()
        occupancy = "remote_call"
        Track.route = device
        player.listeners.single().onRoutingChanged(null)
        assertFalse(AudioPlayer.isPlayingSession(token))
        assertEquals(0f, player.gain)
        assertEquals(1, player.releases)
    }

    @Test fun aCallBetweenStartAndRouteConfirmationCannotUnmuteFromTheRouteCallback() {
        val token = start()
        idle()
        val player = Track.created.last()
        val listener = player.listeners.single()
        RuntimeEnvironment.getApplication().getSystemService(AudioManager::class.java).mode =
            AudioManager.MODE_IN_CALL
        Track.route = device
        listener.onRoutingChanged(null)
        assertFalse(AudioPlayer.isPlayingSession(token))
        assertEquals(0f, player.gain)
        assertEquals(1, player.releases)
        assertEquals("communication active", AudioPlayer.lastFailureReason)
    }

    @Test fun phoneAndVoipCallsBlockFindButAnExplicitStartAfterTheCallStillWorks() {
        val audio = RuntimeEnvironment.getApplication().getSystemService(AudioManager::class.java)
        for (mode in listOf(AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION)) {
            audio.mode = mode
            assertNull(AudioPlayer.playFindMyToneSession(context, ADDRESS, 1f, 0f))
            assertEquals("communication active", AudioPlayer.lastFailureReason)
        }
        assertTrue(Track.created.isEmpty())
        audio.mode = AudioManager.MODE_NORMAL
        Track.route = device
        val token = start()
        idle()
        assertEquals(FindToneSession.Phase.PLAYING, AudioPlayer.sessionPhase(token))
        assertNull(AudioPlayer.lastFailureReason)
    }

    @Test fun aDelayedPeerStartFromBeforeThisPlaybackCannotCancelTheNewerFind() {
        start()
        val peerStart = Intent(context.sent.first()).putExtra("peer_pid", android.os.Process.myPid() + 10)
        // Model a legitimately sent peer start whose broadcast delivery was delayed.
        advance(200)
        val fresh = start()
        assertTrue(AudioPlayer.isPlayingSession(fresh))
        requireNotNull(context.receiver).onReceive(context, peerStart)
        assertTrue("a prior peer start must not cancel the user's newer explicit start",
            AudioPlayer.isPlayingSession(fresh))
    }

    @Test fun aNewerPeerStartReleasesTheOldTrackAndStopsItsPolls() {
        Track.route = device
        val token = start(); idle()
        advance(200)
        peerMessage(SystemClock.elapsedRealtimeNanos()).let { context.receiver!!.onReceive(context, it) }
        assertFalse(AudioPlayer.isPlayingSession(token))
        assertEquals(0f, Track.created.last().gain)
        assertEquals(1, Track.created.last().releases)
        assertTrue(Manager.callbacks.isEmpty())
        val reads = Track.reads
        advance(2_000)
        assertEquals(reads, Track.reads)
    }

    @Test fun sameTimestampHasOneDeterministicWinnerAndOwnMessagesStayInert() {
        val token = start()
        val time = context.sent.last().getLongExtra("peer_started_elapsed_ns", 0L)
        assertTrue("new senders carry their start clock", time > 0)
        context.receiver!!.onReceive(context, peerMessage(time, android.os.Process.myPid() - 1))
        assertTrue(AudioPlayer.isPlayingSession(token))
        context.receiver!!.onReceive(context, peerMessage(time, android.os.Process.myPid()))
        assertTrue(AudioPlayer.isPlayingSession(token))
        context.receiver!!.onReceive(context, peerMessage(time, android.os.Process.myPid() + 1))
        assertFalse(AudioPlayer.isPlayingSession(token))
        assertEquals(1, Track.created.last().releases)
    }

    @Test fun legacyPeerStopsRemainCompatibleAndFirstStartRegistersBeforePublishing() {
        val token = start()
        assertTrue("both hosts must be listening before announcing their first play", context.registeredBeforeSend)
        val legacy = peerMessage(0L).apply { removeExtra("peer_started_elapsed_ns") }
        context.receiver!!.onReceive(context, legacy)
        assertFalse(AudioPlayer.isPlayingSession(token))
        assertEquals(1, Track.created.last().releases)
    }

    private fun peerMessage(time: Long, pid: Int = android.os.Process.myPid() + 10): Intent =
        Intent(context.sent.first()).putExtra("peer_pid", pid).putExtra("peer_started_elapsed_ns", time)
    private fun start(): Long = requireNotNull(AudioPlayer.playFindMyToneSession(context, ADDRESS, 1f, 0f))
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    companion object { const val ADDRESS = "AA:BB:CC:DD:EE:FF" }
}
