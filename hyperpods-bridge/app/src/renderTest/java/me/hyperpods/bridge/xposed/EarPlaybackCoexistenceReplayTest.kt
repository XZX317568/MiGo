package me.hyperpods.bridge.xposed

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import android.os.SystemClock
import android.view.KeyEvent
import java.time.Duration
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.ModuleContract
import me.hyperpods.bridge.diagnostics.WearRouteTrace
import me.hyperpods.bridge.protocol.*
import me.hyperpods.bridge.utils.CommunicationModeFixture
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.PlaybackInfoBuilder
import org.robolectric.shadows.ShadowMediaSessionManager

/** Real wear coordinator -> App sender -> registered host -> addressed player effects. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    shadows = [EarPlaybackCoexistenceReplayTest.AddressedSessions::class, CommunicationModeFixture::class,
        FrameworkResultReceiverTransport::class])
@LooperMode(LooperMode.Mode.PAUSED)
class EarPlaybackCoexistenceReplayTest {
    @Implements(MediaSessionManager::class)
    class AddressedSessions : ShadowMediaSessionManager() {
        var target: MediaSession.Token? = null
        var addressedListener: MediaSessionManager.OnMediaKeyEventSessionChangedListener? = null
        var listenerExecutor: Executor? = null
        @Implementation fun getMediaKeyEventSession(): MediaSession.Token? = target
        @Implementation fun addOnMediaKeyEventSessionChangedListener(executor: Executor,
            listener: MediaSessionManager.OnMediaKeyEventSessionChangedListener) {
            listenerExecutor = executor; addressedListener = listener
        }
        @Implementation fun addOnMediaKeyEventDispatchedListener(executor: Executor,
            @ClassName("android.media.session.MediaSessionManager\$OnMediaKeyEventDispatchedListener") listener: Any) = Unit
        fun address(value: MediaSession.Token?) {
            target = value
            listenerExecutor?.execute { addressedListener?.onMediaKeyEventSessionChanged("player", value) }
        }
    }
    class ActiveProfile : BluetoothProfile {
        var address: String? = TARGET
        fun getActiveDevice(): BluetoothDevice? = address?.let { BluetoothAdapter.getDefaultAdapter().getRemoteDevice(it) }
        override fun getConnectedDevices() = listOfNotNull(getActiveDevice())
        override fun getDevicesMatchingConnectionStates(states: IntArray) = connectedDevices
        override fun getConnectionState(device: BluetoothDevice) = BluetoothProfile.STATE_CONNECTED
    }
    private data class Registration(val receiver: BroadcastReceiver, val filter: IntentFilter,
        val permission: String?)
    private class Host(base: Context) : ContextWrapper(base) {
        val registrations = mutableListOf<Registration>()
        override fun getApplicationContext(): Context = this
        override fun getPackageName() = PeerAudioBridge.HOST
        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter): Intent? {
            registrations += Registration(requireNotNull(receiver), filter, null)
            return super.registerReceiver(receiver, filter)
        }
        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter, permission: String?,
            scheduler: Handler?, flags: Int): Intent? {
            registrations += Registration(requireNotNull(receiver), filter, permission)
            return super.registerReceiver(receiver, filter, permission, scheduler, flags)
        }
    }
    private inner class Sender(base: Context) : ContextWrapper(base) {
        var delivered = true
        var delayPause = false
        val queued = mutableListOf<Intent>()
        val commands = mutableListOf<String>()
        override fun getApplicationContext(): Context = this
        override fun sendBroadcast(intent: Intent) {
            if (intent.action != PeerAudioBridge.ACTION) return
            commands += intent.getStringExtra("command").orEmpty()
            if (!delivered) return
            if (delayPause && intent.getStringExtra("command") == "ear_pause") queued += Intent(intent)
            else deliver(intent)
        }
        fun deliver(intent: Intent) = host.registrations.single { it.filter.hasAction(PeerAudioBridge.ACTION) }
            .receiver.onReceive(host, intent)
        fun release() { queued.toList().forEach(::deliver); queued.clear(); idle() }
    }
    private lateinit var host: Host
    private lateinit var sender: Sender
    private lateinit var audio: AudioManager
    private lateinit var manager: AddressedSessions
    private lateinit var session: MediaSession
    private lateinit var controller: MediaController
    private lateinit var profile: ActiveProfile
    private lateinit var media: MediaActions
    private lateinit var f: SessionMediaCoordinatorTest.Fixture
    private lateinit var coordinator: SessionMediaCoordinator
    private var ready = true
    private var installedBefore = false
    private var listenersBefore = emptySet<Any>()
    private var sequence = 17L
    private var publisher = 0L

    @Before fun setup() {
        CommunicationModeFixture.unavailable = false
        val app = RuntimeEnvironment.getApplication()
        SystemEnhancementGateFixture.enable(app)
        invoke("cancel"); invoke("cancelEar", "reset")
        for (name in listOf("revoked", "earRevoked")) (field(name) as MutableMap<*, *>).clear()
        for (name in listOf("pending", "earPending")) senderPending(name).clear()
        installedBefore = DeviceSupport::class.java.getDeclaredField("installed").apply { isAccessible = true }.getBoolean(DeviceSupport)
        listenersBefore = listeners().toSet()
        setField("installed", false); setField("lastMediaKeyAt", 0L)
        (field("earBoundaryAt") as java.util.concurrent.atomic.AtomicLong).set(0L)
        host = Host(app)
        PeerMediaSessionBridge.install(host)
        assertEquals(ModuleContract.A2DP_CONTROL_PERMISSION,
            host.registrations.single { it.filter.hasAction(PeerAudioBridge.ACTION) }.permission)
        audio = app.getSystemService(AudioManager::class.java)
        audio.mode = AudioManager.MODE_NORMAL
        shadowOf(audio).setIsMusicActive(true)
        manager = Shadow.extract(app.getSystemService(MediaSessionManager::class.java))
        session = MediaSession(app, "ear-exact-player")
        controller = session.controller
        manager.addController(controller); manager.target = controller.sessionToken
        shadowOf(controller).setPlaybackInfo(PlaybackInfoBuilder.newBuilder()
            .setVolumeType(MediaController.PlaybackInfo.PLAYBACK_TYPE_LOCAL)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()).build())
        playback(PlaybackState.STATE_PLAYING, report = false)
        profile = ActiveProfile(); setField("profile", profile)
        sender = Sender(app)
        SupportLeaseFixture.resetPublisher(sender)
        DeviceSupportChannel.publish(sender, TARGET, "A3049", sequence, true)
        publisher = requireNotNull(DeviceSupportChannel.token(TARGET)).publisher
        SupportLeaseFixture.resetHost()
        SupportLeaseFixture.grant(TARGET, sequence, publisher = publisher)
        f = SessionMediaCoordinatorTest.Fixture()
        media = MediaActions(sender)
        coordinator = SessionMediaCoordinator(f.state, { f.prefs.api }, f,
            AndroidSessionMediaPlayback { media }, f,
            object : SessionMediaHost by f { override val earPlaybackAvailable get() = ready },
            now = { f.clock }, launch = { name, action -> f.jobs[name] = action; Thread({}, name) },
            sleep = { f.clock += it; f.onSleep(it) })
        coordinator.bindCallbacks(); media.start()
        ear(2, 2); ear(0, 0); f.run("ear-dwell")
        assertTrue(PeerMediaSessionBridge.runtimeReady)
    }

    @After fun cleanup() {
        CommunicationModeFixture.unavailable = false
        manager.address(null); idle()
        media.stop(); invoke("cancel"); invoke("cancelEar", "reset"); session.release()
        host.registrations.forEach { runCatching { host.unregisterReceiver(it.receiver) } }
        setField("installed", false)
        DeviceSupport::class.java.getDeclaredField("installed").apply { isAccessible = true }
            .setBoolean(DeviceSupport, installedBefore)
        listeners().retainAll(listenersBefore)
        for (name in listOf("pending", "earPending")) senderPending(name).clear()
    }

    @Test fun earRemovalNeverPausesAnotherBluetoothHeadsetOrSpeaker() {
        for (address in listOf(OTHER, null)) {
            profile.address = address
            removeOne()
            assertNotEquals(PlaybackState.ACTION_PAUSE, action())
            assertFalse(media.iPausedTheMedia)
            wearAgain()
            assertNotEquals(PlaybackState.ACTION_PLAY, action())
        }
        assertTrue(shadowOf(audio).dispatchedMediaKeyEvents.isEmpty())
    }

    @Test fun exactPauseNeedsReadbackAndResumesOnlyOnce() {
        removeOne()
        assertEquals(PlaybackState.ACTION_PAUSE, action())
        assertFalse(media.iPausedTheMedia)
        playback(PlaybackState.STATE_PAUSED)
        assertTrue(media.iPausedTheMedia)
        wearAgain()
        assertEquals(PlaybackState.ACTION_PLAY, action())
        controller.transportControls.stop()
        media.playIfWePaused()
        assertEquals(PlaybackState.ACTION_STOP, action())
        assertTrue(shadowOf(audio).dispatchedMediaKeyEvents.isEmpty())
    }

    @Test fun activeCallbackDuringConfirmedPauseFadeDoesNotCancelRightBudResume() {
        rightBudPauseDuringFade()
        shadowOf(audio).setIsMusicActive(false)
        audioCallback()
        wearAgain()
        assertEquals(listOf("ear_pause", "ear_resume"), sender.commands)
        assertEquals(PlaybackState.ACTION_PLAY, action())
        assertTrue(shadowOf(audio).dispatchedMediaKeyEvents.isEmpty())
    }

    @Test fun pairedPausePositionCorrectionRetainsRightBudResume() {
        rightBudPauseAcknowledged()
        pauseUpdate(3, 43_137)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_030))
        shadowOf(audio).setIsMusicActive(false)
        audioCallback()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5_026))
        wearAgain()
        assertEquals(listOf("ear_pause", "ear_resume"), sender.commands)
        assertEquals(PlaybackState.ACTION_PLAY, action())
        assertTrue(shadowOf(audio).dispatchedMediaKeyEvents.isEmpty())
    }

    @Test fun rightBudResumeSurvivesFourteenMsAdvanceAcrossSixteenMsPauseSamples() {
        // AVRCP 16:53:22: update 60458278 -> 60458294; host confirmed at +136, ended at +144.
        ear(0, 1); f.run("ear-pause"); idle()
        assertEquals(PlaybackState.ACTION_PAUSE, action())
        pauseUpdate(136, 147_784, age = 29)
        assertTrue(media.iPausedTheMedia)
        pauseUpdate(8, 147_798, age = 21)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_000))
        shadowOf(audio).setIsMusicActive(false)
        audioCallback()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(3_264))
        wearAgain()
        assertEquals(listOf("ear_pause", "ear_resume"), sender.commands)
        assertEquals(PlaybackState.ACTION_PLAY, action())
        assertTrue(shadowOf(audio).dispatchedMediaKeyEvents.isEmpty())
    }

    // Host log times are relative to confirmed; position and sample age are synthetic.
    @Test fun rightBudResumesAfterNetease172844TriplePause() {
        rightBudPauseAcknowledged()
        pauseUpdate(20, 43_148, age = 11) // 16 ms on the player clock, 14 ms advance
        pauseUpdate(3, 43_148)
        finishFadeAndWear(3_201)
    }

    @Test fun rightBudResumesAfterNetease172854TriplePause() {
        rightBudPauseAcknowledged()
        pauseUpdate(3, 43_137)
        pauseUpdate(9, 43_146)
        finishFadeAndWear(6_431)
    }

    private fun finishFadeAndWear(afterLastPause: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(660))
        audioCallback() // track still active while fading
        shadowOf(audio).setIsMusicActive(false) // no stop callback: let the pause probe observe it
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(afterLastPause - 660))
        wearAgain()
        assertEquals(listOf("ear_pause", "ear_resume"), sender.commands)
        assertEquals(PlaybackState.ACTION_PLAY, action())
        assertTrue(shadowOf(audio).dispatchedMediaKeyEvents.isEmpty())
    }

    @Test fun wearTraceSeparatesNoPauseFromTheEarlierRevocationOnTheSameToken() {
        rightBudPauseAcknowledged()
        pauseUpdate(250, 43_134) // a stationary pause outside the settling window still revokes
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(4_300))
        wearAgain()
        assertEquals(PlaybackState.ACTION_PAUSE, action())
        val writer = WearRouteTrace::class.java.getDeclaredField("writer\$delegate")
            .apply { isAccessible = true }.get(WearRouteTrace) as Lazy<*>
        (writer.value as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
        val events = sender.getSharedPreferences("hyperpods_wear_trace", Context.MODE_PRIVATE)
            .getString("events", "")!!.lines()
        assertTrue(events.last().endsWith("ear_media command=ear_resume result=host_rejected:reason=no_pause " +
            "ended=repeat_pause host_build=current"))
        assertFalse(events.last().contains(TARGET))
    }

    @Test fun oldOrUnexpectedHostRepliesCannotPutArbitraryTextIntoWearTrace() {
        assertEquals("host_rejected:reason=unknown host_build=unknown", EarMediaReply.describe("host_rejected", null))
        val data = Bundle().apply {
            putString("reason", "no_pause\n$TARGET")
            putString("ended", "unrecognized")
            putString("build", TARGET)
        }
        assertEquals("host_rejected:reason=unknown host_build=different", EarMediaReply.describe("host_rejected", data))
    }

    @Test fun settlingSamplesCanStopOrAdvanceWithinTheOriginalBudget() {
        for (kind in listOf("stationary", "third", "drift", "ahead", "outside_pair", "limit")) {
            playback(PlaybackState.STATE_PLAYING, report = false)
            rightBudPauseAcknowledged()
            when (kind) {
                "stationary" -> pauseUpdate(3, 43_134)
                "third" -> { pauseUpdate(3, 43_137); pauseUpdate(3, 43_140) }
                "drift" -> pauseUpdate(16, 43_147)
                "ahead" -> pauseUpdate(16, 43_151)
                "outside_pair" -> pauseUpdate(17, 43_151)
                "limit" -> { pauseUpdate(70, 43_204); pauseUpdate(70, 43_274); pauseUpdate(60, 43_334) }
            }
            wearAgain()
            assertEquals(kind, PlaybackState.ACTION_PLAY, action())
            assertTrue(shadowOf(audio).dispatchedMediaKeyEvents.isEmpty())
        }
    }

    @Test fun pauseCorrectionNeverMasksAnotherPauseOrMediaKey() {
        for (kind in listOf("duplicate", "seek", "later", "key", "changed_actions", "delayed",
            "stale", "ahead", "backwards")) {
            playback(PlaybackState.STATE_PLAYING, report = false)
            rightBudPauseAcknowledged()
            when (kind) {
                "duplicate" -> pauseUpdate(3, 43_134, age = 10) // no new player timestamp
                "seek" -> pauseUpdate(3, 43_200)
                "later" -> pauseUpdate(250, 43_384)
                "key" -> {
                    invoke("onMediaKey", KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE))
                    pauseUpdate(3, 43_137)
                }
                "changed_actions" -> pauseUpdate(3, 43_137, actions = PlaybackState.ACTION_PLAY)
                "delayed" -> pauseUpdate(250, 43_137, age = 254)
                "stale" -> pauseUpdate(60, 43_150, age = 51)
                "ahead" -> pauseUpdate(16, 43_153)
                "backwards" -> pauseUpdate(16, 43_120)
            }
            wearAgain()
            assertEquals(kind, PlaybackState.ACTION_PAUSE, action())
            assertTrue(shadowOf(audio).dispatchedMediaKeyEvents.isEmpty())
        }
    }

    @Test fun pauseBurstCannotExtendItsWindowOrHideUserInput() {
        for (kind in listOf("late", "count", "distance", "seek", "rollback", "pause", "toggle", "rewind", "restart")) {
            playback(PlaybackState.STATE_PLAYING, report = false)
            rightBudPauseAcknowledged()
            pauseUpdate(20, 43_154)
            assertNotNull(kind, field("ear"))
            when (kind) {
                "late" -> pauseUpdate(181, 43_155)
                "count" -> { pauseUpdate(3, 43_157); pauseUpdate(3, 43_160); pauseUpdate(3, 43_163) }
                "distance" -> pauseUpdate(180, 43_335)
                "seek" -> pauseUpdate(3, 83_154)
                "rollback" -> pauseUpdate(3, 43_153)
                "restart" -> { playback(PlaybackState.STATE_PLAYING); pauseUpdate(3, 43_157) }
                else -> {
                    val key = when (kind) {
                        "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
                        "toggle" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                        else -> KeyEvent.KEYCODE_MEDIA_REWIND
                    }
                    invoke("onMediaKey", KeyEvent(KeyEvent.ACTION_DOWN, key))
                    assertNull(kind, field("ear"))
                    pauseUpdate(3, 43_157)
                }
            }
            assertNull(kind, field("ear"))
            wearAgain()
            assertEquals(kind, PlaybackState.ACTION_PAUSE, action())
            assertTrue(shadowOf(audio).dispatchedMediaKeyEvents.isEmpty())
        }
    }

    private fun rightBudPauseAcknowledged() {
        ear(0, 1); f.run("ear-pause"); idle()
        assertEquals(PlaybackState.ACTION_PAUSE, action())
        pauseUpdate(58, 43_134)
        assertTrue(media.iPausedTheMedia)
    }

    private fun pauseUpdate(delay: Long, position: Long, actions: Long = 822, age: Long = 7) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(delay))
        val state = PlaybackState.Builder().setActions(actions)
            .setState(PlaybackState.STATE_PAUSED, position, 1f, SystemClock.elapsedRealtime() - age).build()
        shadowOf(controller).setPlaybackState(state)
        shadowOf(controller).executeOnPlaybackStateChanged(state)
        idle()
    }

    @Test fun realContinueThenManualPauseAfterFadeStillBlocksEarResume() {
        rightBudPauseDuringFade()
        shadowOf(audio).setIsMusicActive(false)
        audioCallback()
        playback(PlaybackState.STATE_PLAYING)
        audioCallback()
        assertTrue(f.state.earPauseHeldByUser)
        playback(PlaybackState.STATE_PAUSED)
        wearAgain()
        assertEquals(listOf("ear_pause", "ear_cancel"), sender.commands)
        assertEquals(PlaybackState.ACTION_PAUSE, action())
        assertTrue(shadowOf(audio).dispatchedMediaKeyEvents.isEmpty())
    }

    private fun rightBudPauseDuringFade() {
        ear(0, 1); f.run("ear-pause"); idle()
        assertEquals(PlaybackState.ACTION_PAUSE, action())
        // The session can acknowledge PAUSED before the underlying track finishes fading.
        // Another player's stop triggers a config callback while music is still active.
        val paused = PlaybackState.Builder().setState(PlaybackState.STATE_PAUSED, 125110, 1f).build()
        shadowOf(controller).setPlaybackState(paused)
        shadowOf(controller).executeOnPlaybackStateChanged(paused)
        idle()
        assertTrue(media.iPausedTheMedia)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(700))
        assertTrue(audio.isMusicActive)
        audioCallback()
        assertFalse("an ongoing fade is not a user Continue", f.state.earPauseHeldByUser)
        assertTrue(media.iPausedTheMedia)
    }

    private fun audioCallback() {
        val cb = MediaActions::class.java.getDeclaredField("cb").apply { isAccessible = true }
            .get(media) as AudioManager.AudioPlaybackCallback
        cb.onPlaybackConfigChanged(mutableListOf())
        idle()
    }

    @Test fun rightBudRemovalSurvivesBluetoothHostWithoutAppClasses() {
        // A direct onReceive(intent) in the same VM skips the host's Parcelable lookup.
        sender.delayPause = true
        ear(0, 1)
        f.run("ear-pause")
        val received = RuntimeHostParcelFixture.deliver(sender.queued.single())
        sender.deliver(received.intent)
        assertTrue(received.loader.rejected.isEmpty())
        idle()
        assertEquals(PlaybackState.ACTION_PAUSE, action())
        assertFalse(media.iPausedTheMedia)
        playback(PlaybackState.STATE_PAUSED)
        assertTrue(media.iPausedTheMedia)
        wearAgain()
        assertEquals(PlaybackState.ACTION_PLAY, action())
        assertTrue(shadowOf(audio).dispatchedMediaKeyEvents.isEmpty())
    }

    @Test fun projectedPlayingPositionAfterIpcStillPausesAndResumesTheSamePlayer() {
        queueRightRemoval()
        // MediaSessionRecord.getStateWithUpdatedPosition(): a read advances position and
        // updateTime together, without the player publishing a new PlaybackState callback.
        val previous = requireNotNull(controller.playbackState)
        val now = SystemClock.elapsedRealtime()
        assertTrue(now > sender.queued.single().getLongExtra("sent", -1))
        shadowOf(controller).setPlaybackState(PlaybackState.Builder(previous)
            .setState(PlaybackState.STATE_PLAYING, previous.position + now - previous.lastPositionUpdateTime, 1f, now)
            .build())
        sender.release()
        assertEquals(PlaybackState.ACTION_PAUSE, action())
        assertFalse(media.iPausedTheMedia)
        playback(PlaybackState.STATE_PAUSED)
        assertTrue(media.iPausedTheMedia)
        wearAgain()
        assertEquals(PlaybackState.ACTION_PLAY, action())
        assertTrue(shadowOf(audio).dispatchedMediaKeyEvents.isEmpty())
    }

    @Test fun actualRestartInSamePlayerRejectsDelayedEarPauseEvenAtReadTime() {
        queueRightRemoval()
        playback(PlaybackState.STATE_PAUSED)
        playback(PlaybackState.STATE_PLAYING)
        sender.release()
        assertNotEquals(PlaybackState.ACTION_PAUSE, action())
        wearAgain()
        assertNotEquals(PlaybackState.ACTION_PLAY, action())
        assertTrue(shadowOf(audio).dispatchedMediaKeyEvents.isEmpty())
    }

    @Test fun playerUpdateBetweenSendAndReadIsNotAProjection() {
        queueRightRemoval()
        playback(PlaybackState.STATE_PLAYING, report = false)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5))
        sender.release()
        assertNotEquals(PlaybackState.ACTION_PAUSE, action())
        assertFalse(media.iPausedTheMedia)
    }

    @Test fun unobservedPlayerCannotBorrowAProjectedPosition() {
        sender.delayPause = true
        removeOne()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(18))
        playback(PlaybackState.STATE_PLAYING, report = false)
        sender.release()
        assertNotEquals(PlaybackState.ACTION_PAUSE, action())
        assertFalse(media.iPausedTheMedia)
    }

    @Test fun newlyPlayingSessionWithoutPriorPlayingEvidenceIsNotAProjection() {
        playback(PlaybackState.STATE_PAUSED, report = false)
        shadowOf(audio).setIsMusicActive(true) // another audio track can keep music active
        queueRightRemoval()
        playback(PlaybackState.STATE_PLAYING, report = false)
        sender.release()
        assertNotEquals(PlaybackState.ACTION_PAUSE, action())
        assertFalse(media.iPausedTheMedia)
    }

    private fun queueRightRemoval() {
        manager.address(controller.sessionToken)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        sender.delayPause = true
        ear(0, 1)
        f.run("ear-pause")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(18))
        assertEquals("ear_pause", sender.queued.single().getStringExtra("command"))
    }

    @Test fun freeEarControlWorksWithPausedEnhancements() {
        SystemEnhancementGateFixture.setPaused(true)
        f.enhancementAccess = false; f.preciseRoutingAvailable = false; f.multipointAvailable = false
        pauseConfirmed(); wearAgain()
        assertEquals(PlaybackState.ACTION_PLAY, action())
        assertFalse(sender.commands.any { it == "pause" || it == "resume" || it == "route" })
    }

    @Test fun pausingEnhancementsDuringEarPauseRetainsTheFreeExactResume() {
        pauseConfirmed()
        SystemEnhancementGateFixture.setPaused(true)
        f.enhancementAccess = false; f.preciseRoutingAvailable = false; f.multipointAvailable = false
        coordinator.refreshRuntimeCapabilities()
        wearAgain()
        assertEquals(PlaybackState.ACTION_PLAY, action())
    }

    @Test fun lostEarCapabilityRevokesSavedPlaybackWithoutChangingThePreference() {
        pauseConfirmed()
        ready = false; coordinator.refreshRuntimeCapabilities(); wearAgain()
        assertEquals(PlaybackState.ACTION_PAUSE, action())
        assertTrue(f.state.settings.earDetection)
        assertFalse(media.iPausedTheMedia)
    }

    @Test fun outputSelectionAwayAndBackRevokesTheSavedPlayer() {
        pauseConfirmed()
        profile.address = OTHER
        PeerMediaSessionBridge.noteOutputSelection()
        profile.address = TARGET
        // The epoch is visible before the queued cancellation callback.
        wearAgain()
        assertEquals(PlaybackState.ACTION_PAUSE, action())
    }

    @Test fun activeOutputBroadcastRevokesEvenWhenTheOutputReturnsBeforeReceipt() {
        pauseConfirmed()
        val receiver = host.registrations.single { it.filter.hasAction("android.bluetooth.a2dp.profile.action.ACTIVE_DEVICE_CHANGED") }
        receiver.receiver.onReceive(host, Intent("android.bluetooth.a2dp.profile.action.ACTIVE_DEVICE_CHANGED")
            .putExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothAdapter.getDefaultAdapter().getRemoteDevice(OTHER)))
        profile.address = TARGET
        wearAgain()
        assertEquals(PlaybackState.ACTION_PAUSE, action())
    }

    @Test fun addressedPlayerChangeAndReturnCannotReviveEarResume() {
        pauseConfirmed()
        manager.address(null); manager.address(controller.sessionToken); idle()
        wearAgain()
        assertEquals(PlaybackState.ACTION_PAUSE, action())
    }

    @Test fun manualPauseMetadataAndSessionDestructionRevokeOwnedResume() {
        for (kind in listOf("pause", "key", "metadata", "destroy")) {
            playback(PlaybackState.STATE_PLAYING, report = false)
            removeOne(); playback(PlaybackState.STATE_PAUSED)
            when (kind) {
                "pause" -> playback(PlaybackState.STATE_PAUSED)
                "key" -> invoke("onMediaKey", KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE))
                "metadata" -> shadowOf(controller).executeOnMetadataChanged(MediaMetadata.Builder().putString("track", "new").build())
                else -> shadowOf(controller).executeOnSessionDestroyed()
            }
            idle(); wearAgain()
            assertEquals(kind, PlaybackState.ACTION_PAUSE, action())
        }
    }

    @Test fun shortRingingEdgeRevokesEarPauseEvenAfterModeReturnsToNormal() {
        pauseConfirmed()
        audio.mode = AudioManager.MODE_RINGTONE; audio.mode = AudioManager.MODE_NORMAL
        idle(); wearAgain()
        assertEquals(PlaybackState.ACTION_PAUSE, action())
    }

    @Test fun noReadbackCannotBecomeAResumePermission() {
        removeOne(); wearAgain()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_501))
        playback(PlaybackState.STATE_PAUSED)
        assertEquals(PlaybackState.ACTION_PAUSE, action())
        assertFalse(media.iPausedTheMedia)
    }

    @Test fun earlyWearWaitsForActualPauseThenResumesTheSamePlayer() {
        removeOne(); wearAgain()
        assertEquals(PlaybackState.ACTION_PAUSE, action())
        playback(PlaybackState.STATE_PAUSED)
        assertEquals(PlaybackState.ACTION_PLAY, action())
    }

    @Test fun disabledEarBeforeDelayedHostPausePreventsTheEffect() {
        sender.delayPause = true; removeOne()
        media.clearEarPause()
        sender.release()
        assertNotEquals(PlaybackState.ACTION_PAUSE, action())
        assertFalse(media.iPausedTheMedia)
    }

    @Test fun unavailableHostModeRefusesDelayedFreeEarPauseAndItsDuplicate() {
        sender.delayPause = true; removeOne()
        val old = sender.queued.single()
        CommunicationModeFixture.unavailable = true
        sender.release()
        assertNotEquals(PlaybackState.ACTION_PAUSE, action())
        assertFalse(media.iPausedTheMedia)
        CommunicationModeFixture.unavailable = false
        sender.deliver(old); idle()
        assertNotEquals("a previously refused ear request remains stale", PlaybackState.ACTION_PAUSE, action())
        assertTrue(shadowOf(audio).dispatchedMediaKeyEvents.isEmpty())
    }

    @Test fun existingFreeEarMonitorRevokesOnUnavailableModeAndCannotResumeAfterRecovery() {
        pauseConfirmed()
        CommunicationModeFixture.unavailable = true
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        assertNull(field("ear"))
        CommunicationModeFixture.unavailable = false
        wearAgain()
        assertEquals(PlaybackState.ACTION_PAUSE, action())
        assertTrue(shadowOf(audio).dispatchedMediaKeyEvents.isEmpty())
    }

    @Test fun outputAwayAndBackBeforeDelayedPauseCannotInterruptTheNewChoice() {
        sender.delayPause = true; removeOne()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
        PeerMediaSessionBridge.noteOutputSelection()
        sender.release()
        assertNotEquals(PlaybackState.ACTION_PAUSE, action())
    }

    @Test fun playerAwayAndBackBeforeDelayedPauseCannotInterruptTheNewChoice() {
        sender.delayPause = true; removeOne()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
        manager.address(null); manager.address(controller.sessionToken); idle()
        sender.release()
        assertNotEquals(PlaybackState.ACTION_PAUSE, action())
    }

    @Test fun shortCallBeforeDelayedPauseRevokesTheOriginalWearIntent() {
        sender.delayPause = true; removeOne()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
        audio.mode = AudioManager.MODE_RINGTONE; audio.mode = AudioManager.MODE_NORMAL; idle()
        sender.release()
        assertNotEquals(PlaybackState.ACTION_PAUSE, action())
    }

    @Test fun explicitMediaKeyInTheSameMillisecondRevokesDelayedEarIntent() {
        sender.delayPause = true; removeOne()
        invoke("onMediaKey", KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE))
        sender.release()
        assertNotEquals(PlaybackState.ACTION_PAUSE, action())
    }

    @Test fun sameAddressReconnectInvalidatesTheOriginalRequest() {
        sender.delayPause = true; removeOne()
        sequence++
        DeviceSupportChannel.publish(sender, TARGET, "A3049", sequence, true)
        SupportLeaseFixture.grant(TARGET, sequence, publisher = publisher)
        sender.release()
        assertNotEquals(PlaybackState.ACTION_PAUSE, action())
    }

    @Test fun oldHostKeepsExplicitControlsAndNeverFallsBackToGlobalAutomaticKeys() {
        ready = false
        removeOne(); wearAgain()
        assertTrue(sender.commands.isEmpty())
        assertTrue(shadowOf(audio).dispatchedMediaKeyEvents.isEmpty())
        assertTrue(f.state.settings.earDetection)
        media.sendPlayPause()
        assertEquals(KeyEvent.KEYCODE_MEDIA_PAUSE, shadowOf(audio).dispatchedMediaKeyEvents.last().keyCode)
        shadowOf(audio).setIsMusicActive(false); media.forcePlay()
        assertEquals(KeyEvent.KEYCODE_MEDIA_PLAY, shadowOf(audio).dispatchedMediaKeyEvents.last().keyCode)
    }

    @Test fun lostHostAfterReadinessCannotProduceGlobalKeysOrLateResume() {
        sender.delivered = false
        removeOne()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2_501))
        wearAgain()
        assertTrue(shadowOf(audio).dispatchedMediaKeyEvents.isEmpty())
        assertFalse(media.iPausedTheMedia)
        assertFalse(sender.commands.contains("ear_resume"))
    }

    @Test fun earAndPeerPurposeCannotConsumeEachOthersResume() {
        pauseConfirmed()
        val earToken = requireNotNull(field("ear"))
        val token = earToken.javaClass.getDeclaredField("token").apply { isAccessible = true }.get(earToken) as String
        PeerAudioBridge.send(sender, "resume", token, TARGET)
        assertEquals(PlaybackState.ACTION_PAUSE, action())
        wearAgain()
        assertEquals(PlaybackState.ACTION_PLAY, action())
        playback(PlaybackState.STATE_PLAYING, report = false)
        PeerAudioBridge.send(sender, "pause", "peer-token", TARGET) {}
        playback(PlaybackState.STATE_PAUSED)
        PeerAudioBridge.send(sender, "ear_resume", "peer-token", TARGET)
        assertEquals(PlaybackState.ACTION_PAUSE, action())
        PeerAudioBridge.send(sender, "resume", "peer-token", TARGET)
        assertEquals(PlaybackState.ACTION_PLAY, action())
    }

    private fun ear(left: Int, right: Int) = coordinator.handleEarDetectionPacket(byteArrayOf(left.toByte(), right.toByte()))
    private fun removeOne() { shadowOf(audio).setIsMusicActive(true); ear(2, 0); f.run("ear-pause"); idle() }
    private fun wearAgain() { ear(0, 0); f.run("ear-dwell"); idle() }
    private fun pauseConfirmed() { removeOne(); playback(PlaybackState.STATE_PAUSED); assertTrue(media.iPausedTheMedia) }
    private fun action() = shadowOf(controller.transportControls).lastPerformedAction
    private fun playback(state: Int, report: Boolean = true) {
        val value = PlaybackState.Builder().setState(state, 0, 1f, SystemClock.elapsedRealtime()).build()
        shadowOf(controller).setPlaybackState(value)
        shadowOf(audio).setIsMusicActive(state == PlaybackState.STATE_PLAYING)
        if (report) shadowOf(controller).executeOnPlaybackStateChanged(value)
        idle()
    }
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun senderPending(name: String) = PeerAudioBridge.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.get(PeerAudioBridge) as MutableMap<*, *>
    @Suppress("UNCHECKED_CAST") private fun listeners() = DeviceSupport::class.java.getDeclaredField("listeners")
        .apply { isAccessible = true }.get(DeviceSupport) as MutableCollection<Any>
    private fun field(name: String): Any? = PeerMediaSessionBridge::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.get(PeerMediaSessionBridge)
    private fun setField(name: String, value: Any?) = PeerMediaSessionBridge::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.set(PeerMediaSessionBridge, value)
    private fun invoke(name: String, vararg values: Any): Any? = PeerMediaSessionBridge::class.java.declaredMethods
        .single { it.name == name && it.parameterCount == values.size }.apply { isAccessible = true }
        .invoke(PeerMediaSessionBridge, *values)
    companion object { const val TARGET = "AA:BB:CC:DD:EE:FF"; const val OTHER = "11:22:33:44:55:66" }
}
