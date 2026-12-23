package me.hyperpods.bridge.xposed

import android.app.Application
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
import android.os.Looper
import android.os.Bundle
import android.os.Handler
import android.os.ResultReceiver
import android.os.SystemClock
import android.view.KeyEvent
import java.time.Duration
import java.util.concurrent.Executor
import me.hyperpods.bridge.ModuleContract
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.protocol.AndroidSessionMediaPlayback
import me.hyperpods.bridge.protocol.AndroidSessionMediaRoutes
import me.hyperpods.bridge.protocol.AudioReturnRouteChannel
import me.hyperpods.bridge.protocol.FrameworkResultReceiverTransport
import me.hyperpods.bridge.protocol.MediaActions
import me.hyperpods.bridge.protocol.PeerAudioBridge
import me.hyperpods.bridge.protocol.DeviceSupportChannel
import me.hyperpods.bridge.protocol.SessionMediaCoordinator
import me.hyperpods.bridge.protocol.SessionMediaCoordinatorTest
import me.hyperpods.bridge.protocol.bluetooth.AACPManager
import me.hyperpods.bridge.utils.CommunicationModeFixture
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ClassName
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.PlaybackInfoBuilder
import org.robolectric.shadows.ShadowMediaSessionManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    shadows = [PeerMediaSessionBridgeTest.AddressedSessions::class, CommunicationModeFixture::class,
        FrameworkResultReceiverTransport::class])
@LooperMode(LooperMode.Mode.PAUSED)
class PeerMediaSessionBridgeTest {
    @Implements(MediaSessionManager::class)
    class AddressedSessions : ShadowMediaSessionManager() {
        var target: MediaSession.Token? = null
        var addressedReads = 0
        var keyObserverRegistered = false
        @Implementation fun getMediaKeyEventSession(): MediaSession.Token? { addressedReads++; return target }
        // Only replace privileged platform registrations. The production install() continues
        // through them and registers its real AudioManager mode observer.
        @Implementation fun addOnMediaKeyEventSessionChangedListener(executor: Executor,
            listener: MediaSessionManager.OnMediaKeyEventSessionChangedListener) = Unit
        @Implementation fun addOnMediaKeyEventDispatchedListener(executor: Executor,
            @ClassName("android.media.session.MediaSessionManager\$OnMediaKeyEventDispatchedListener") listener: Any) {
            keyObserverRegistered = true
        }
    }

    private lateinit var audio: AudioManager
    private lateinit var sessions: AddressedSessions
    private lateinit var session: MediaSession
    private lateinit var controller: MediaController
    private lateinit var support: DeviceSupportRegistry.Lease
    private var supportGrantedAt = 0L
    private var registeredHost: HostContext? = null
    private var supportWasInstalled = false
    private var supportListenersBefore = emptySet<Any>()

    private data class Registration(val receiver: BroadcastReceiver, val filter: IntentFilter,
        val permission: String?, val flags: Int)

    private class HostContext(base: Context) : ContextWrapper(base) {
        val registrations = mutableListOf<Registration>()
        override fun getPackageName() = PeerAudioBridge.HOST
        override fun getApplicationContext(): Context = this
        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter,
            permission: String?, scheduler: Handler?, flags: Int): Intent? {
            registrations += Registration(requireNotNull(receiver), filter, permission, flags)
            return super.registerReceiver(receiver, filter, permission, scheduler, flags)
        }
    }

    /** Keep the real sender and registered host; delay only the transport of its success receipt. */
    private inner class AppSender(base: Context) : ContextWrapper(base) {
        val sent = mutableListOf<Intent>()
        val allSent = mutableListOf<Intent>()
        val delayed = mutableListOf<() -> Unit>()
        var delayReply = true
        var failAfterPauseDelivery = false
        override fun getApplicationContext(): Context = this
        override fun sendBroadcast(intent: Intent) {
            allSent += Intent(intent)
            if (intent.action != PeerAudioBridge.ACTION) return
            sent += Intent(intent)
            val host = requireNotNull(registeredHost)
            val delivered = Intent(intent)
            @Suppress("DEPRECATION") val original = intent.getParcelableExtra<ResultReceiver>("reply")
            if (original != null && intent.getStringExtra("command") == "pause") {
                delivered.putExtra("reply", object : ResultReceiver(null) {
                    override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                        val reply = { original.send(resultCode, resultData) }
                        if (delayReply) delayed += reply else reply()
                    }
                })
            }
            host.registrations.single { it.filter.hasAction(PeerAudioBridge.ACTION) }.receiver.onReceive(host, delivered)
            if (failAfterPauseDelivery && intent.getStringExtra("command") == "pause")
                throw IllegalStateException("transport failed after host accepted pause")
        }
        fun commands() = sent.map { it.getStringExtra("command") }
        fun releaseReplies() { delayed.toList().forEach { it() }; delayed.clear(); idle() }
    }

    class ActiveProfile : android.bluetooth.BluetoothProfile {
        fun getActiveDevice(): android.bluetooth.BluetoothDevice = android.bluetooth.BluetoothAdapter
            .getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:FF")
        override fun getConnectedDevices() = listOf(getActiveDevice())
        override fun getDevicesMatchingConnectionStates(states: IntArray) = connectedDevices
        override fun getConnectionState(device: android.bluetooth.BluetoothDevice) = android.bluetooth.BluetoothProfile.STATE_CONNECTED
    }

    @Before fun setup() {
        CommunicationModeFixture.unavailable = false
        val app = RuntimeEnvironment.getApplication()
        SystemEnhancementGateFixture.enable(app)
        audio = app.getSystemService(AudioManager::class.java)
        shadowOf(audio).setIsMusicActive(true)
        val manager = app.getSystemService(MediaSessionManager::class.java)
        sessions = Shadow.extract(manager)
        session = MediaSession(app, "peer-interruption")
        controller = session.controller
        sessions.addController(controller); sessions.target = controller.sessionToken
        shadowOf(controller).setPlaybackInfo(PlaybackInfoBuilder.newBuilder()
            .setVolumeType(MediaController.PlaybackInfo.PLAYBACK_TYPE_LOCAL)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()).build())
        setPlayback(PlaybackState.STATE_PLAYING)
        senderPending().clear()
        invoke("cancel")
        field("revoked").let { (it as MutableMap<*, *>).clear() }
        setField("audio", audio); setField("sessions", manager)
        setField("keyObserver", Any()); setField("lastMediaKeyAt", 0L)
        supportGrantedAt = SystemClock.elapsedRealtime()
        support = SupportLeaseFixture.grant("AA:BB:CC:DD:EE:FF")
        setField("profile", ActiveProfile())
    }

    @After fun cleanup() {
        CommunicationModeFixture.unavailable = false
        invoke("cancel"); session.release()
        senderPending().clear()
        registeredHost?.let { host ->
            host.registrations.forEach { host.unregisterReceiver(it.receiver) }
            setField("installed", false)
            DeviceSupport::class.java.getDeclaredField("installed").apply { isAccessible = true }
                .setBoolean(DeviceSupport, supportWasInstalled)
            supportListeners().retainAll(supportListenersBefore)
        }
    }

    @Test fun exactPauseCanResumeOnlyOnce() {
        assertTrue(pause())
        assertEquals(PlaybackState.ACTION_PAUSE, shadowOf(controller.transportControls).lastPerformedAction)
        report(PlaybackState.STATE_PAUSED)
        invoke("resume", "one")
        assertEquals(PlaybackState.ACTION_PLAY, shadowOf(controller.transportControls).lastPerformedAction)
        controller.transportControls.stop()
        invoke("resume", "one")
        assertEquals(PlaybackState.ACTION_STOP, shadowOf(controller.transportControls).lastPerformedAction)
        assertNull(field("token"))
    }

    @Test fun unavailableModeRejectsARegisteredHostPauseWithoutThrowing() {
        installReceiver()
        controller.transportControls.stop()
        CommunicationModeFixture.unavailable = true
        assertEquals(0, command("pause", "unavailable"))
        assertNull(field("token"))
        assertEquals(PlaybackState.ACTION_STOP, shadowOf(controller.transportControls).lastPerformedAction)
        CommunicationModeFixture.unavailable = false
        assertEquals("the refused request stays revoked", 0, command("pause", "unavailable"))
        assertEquals("fresh explicit request after recovery", 1, command("pause", "fresh"))
    }

    @Test fun unavailableModeRevokesAnOldHostResumeEvenIfTheQueryRecovers() {
        installReceiver()
        assertEquals(1, command("pause", "one")); report(PlaybackState.STATE_PAUSED)
        CommunicationModeFixture.unavailable = true
        command("resume", "one")
        assertNull(field("token"))
        CommunicationModeFixture.unavailable = false
        command("resume", "one")
        assertEquals(PlaybackState.ACTION_PAUSE, shadowOf(controller.transportControls).lastPerformedAction)
    }

    @Test fun unavailableModeCannotAcknowledgeADuplicatePauseOrKeepItsResume() {
        installReceiver()
        assertEquals(1, command("pause", "one")); report(PlaybackState.STATE_PAUSED)
        CommunicationModeFixture.unavailable = true
        assertEquals(0, command("pause", "one"))
        assertNull(field("token"))
        CommunicationModeFixture.unavailable = false
        command("resume", "one")
        assertEquals(PlaybackState.ACTION_PAUSE, shadowOf(controller.transportControls).lastPerformedAction)
    }

    @Test fun existingHostMonitorRevokesAnUnavailableModeWithoutAnUncaughtException() {
        assertTrue(pause()); report(PlaybackState.STATE_PAUSED)
        CommunicationModeFixture.unavailable = true
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        assertNull(field("token"))
        CommunicationModeFixture.unavailable = false
        invoke("resume", "one")
        assertEquals(PlaybackState.ACTION_PAUSE, shadowOf(controller.transportControls).lastPerformedAction)
    }

    @Test fun originallyPausedRemoteOrUnobservedPlayerNeverGetsResumePermission() {
        setPlayback(PlaybackState.STATE_PAUSED); assertFalse(pause())
        invoke("resume", "one"); assertNotEquals(PlaybackState.ACTION_PLAY,
            shadowOf(controller.transportControls).lastPerformedAction)
        setPlayback(PlaybackState.STATE_PLAYING)
        shadowOf(controller).setPlaybackInfo(PlaybackInfoBuilder.newBuilder()
            .setVolumeType(MediaController.PlaybackInfo.PLAYBACK_TYPE_REMOTE).build())
        assertFalse(pause("remote"))
        shadowOf(controller).setPlaybackInfo(PlaybackInfoBuilder.newBuilder()
            .setVolumeType(MediaController.PlaybackInfo.PLAYBACK_TYPE_LOCAL).build())
        setField("keyObserver", null)
        assertFalse(pause("unobserved"))
        assertEquals(PlaybackState.ACTION_PAUSE, shadowOf(controller.transportControls).lastPerformedAction)
        invoke("resume", "unobserved")
        assertEquals(PlaybackState.ACTION_PAUSE, shadowOf(controller.transportControls).lastPerformedAction)
    }

    @Test fun userPlaybackMetadataAndMediaKeysRevokeTheInterruption() {
        val events = listOf("pause", "play", "stop", "metadata", "key", "destroy")
        for (event in events) {
            setPlayback(PlaybackState.STATE_PLAYING); assertTrue(pause(event)); report(PlaybackState.STATE_PAUSED)
            when (event) {
                "pause" -> report(PlaybackState.STATE_PAUSED)
                "play" -> report(PlaybackState.STATE_PLAYING)
                "stop" -> report(PlaybackState.STATE_STOPPED)
                "metadata" -> shadowOf(controller).executeOnMetadataChanged(MediaMetadata.Builder().putString("track", "new").build())
                "key" -> invoke("onMediaKey", KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE))
                else -> shadowOf(controller).executeOnSessionDestroyed()
            }
            idle(); controller.transportControls.stop(); invoke("resume", event)
            assertEquals(event, PlaybackState.ACTION_STOP, shadowOf(controller.transportControls).lastPerformedAction)
            assertNull(field("token"))
        }
    }

    @Test fun noPauseConfirmationCallAndAddressedSessionReplacementCancel() {
        for (reason in listOf("timeout", "call", "session")) {
            setPlayback(PlaybackState.STATE_PLAYING); assertTrue(pause(reason))
            if (reason != "timeout") report(PlaybackState.STATE_PAUSED)
            if (reason == "call") audio.mode = AudioManager.MODE_IN_COMMUNICATION
            if (reason == "session") sessions.target = null
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_501))
            assertNull(reason, field("token"))
            controller.transportControls.stop(); invoke("resume", reason)
            assertEquals(PlaybackState.ACTION_STOP, shadowOf(controller.transportControls).lastPerformedAction)
            audio.mode = AudioManager.MODE_NORMAL; sessions.target = controller.sessionToken
        }
    }

    @Test fun incomingRingingCannotCreateOrConsumeAPlaybackResumePermission() {
        audio.mode = AudioManager.MODE_RINGTONE
        assertFalse("peer takeover must not pause while a call is ringing", pause("ringing-pause"))
        assertNull(field("token"))
        audio.mode = AudioManager.MODE_NORMAL
        assertTrue(pause("before-ring")); report(PlaybackState.STATE_PAUSED)
        audio.mode = AudioManager.MODE_RINGTONE
        invoke("resume", "before-ring")
        assertEquals("an old pause cannot resume into ringing", PlaybackState.ACTION_PAUSE,
            shadowOf(controller.transportControls).lastPerformedAction)
        assertNull(field("token"))
    }

    @Test fun shortCallEdgeRevokesPeerPauseEvenAfterTheSystemModeReturnedToNormal() {
        installReceiver()
        assertTrue("the real install must get beyond privileged media-key registration",
            sessions.keyObserverRegistered)
        assertEquals(1, command("pause", "before-call"))
        report(PlaybackState.STATE_PAUSED)
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        audio.mode = AudioManager.MODE_NORMAL
        idle()
        command("resume", "before-call")
        assertEquals("the registered mode observer must use its edge, not the later current mode",
            PlaybackState.ACTION_PAUSE, shadowOf(controller.transportControls).lastPerformedAction)
        assertNull(field("token"))
    }

    @Test fun cancellationBeforeDelayedPauseAndOldCommandsCannotAffectNewPlayer() {
        invoke("revoke", "late"); assertFalse(pause("late"))
        assertTrue(pause("new")); report(PlaybackState.STATE_PAUSED)
        invoke("revoke", "old"); invoke("resume", "old")
        assertEquals("new", field("token"))
        invoke("resume", "new")
        assertEquals(PlaybackState.ACTION_PLAY, shadowOf(controller.transportControls).lastPerformedAction)
    }

    @Test fun registeredReceiverHonorsCancelBeforePauseWithoutAnEstablishedInterruption() {
        installReceiver()
        assertNull(field("support"))
        controller.transportControls.stop()
        command("cancel", "delayed")
        assertEquals(0, command("pause", "delayed"))
        assertNull(field("token"))
        assertEquals(PlaybackState.ACTION_STOP, shadowOf(controller.transportControls).lastPerformedAction)
    }

    @Test fun registeredReceiverOldTokenCannotCancelOrResumeNewInterruption() {
        installReceiver()
        command("cancel", "old")
        assertEquals(1, command("pause", "current"))
        report(PlaybackState.STATE_PAUSED)
        command("cancel", "old")
        command("resume", "old")
        assertEquals("current", field("token"))
        assertEquals(PlaybackState.ACTION_PAUSE, shadowOf(controller.transportControls).lastPerformedAction)
        command("resume", "current")
        assertEquals(PlaybackState.ACTION_PLAY, shadowOf(controller.transportControls).lastPerformedAction)
    }

    @Test fun registeredReceiverRejectsWrongSessionBeforeRecordingCancellation() {
        installReceiver()
        command("cancel", "current", sessionId = support.session + 1)
        command("cancel", "current", publisher = support.publisher + 1)
        assertEquals(1, command("pause", "current"))
        report(PlaybackState.STATE_PAUSED)
        command("cancel", "current", sessionId = support.session + 1)
        command("resume", "current", publisher = support.publisher + 1)
        assertEquals("current", field("token"))
        assertEquals(PlaybackState.ACTION_PAUSE, shadowOf(controller.transportControls).lastPerformedAction)
        command("resume", "current")
        assertEquals(PlaybackState.ACTION_PLAY, shadowOf(controller.transportControls).lastPerformedAction)
    }

    @Test fun sameAddressNewSessionCannotResumePriorPause() {
        assertTrue(pause()); report(PlaybackState.STATE_PAUSED)
        SupportLeaseFixture.grant(support.address, session = support.session + 1)
        controller.transportControls.stop(); invoke("resume", "one")
        assertEquals(PlaybackState.ACTION_STOP, shadowOf(controller.transportControls).lastPerformedAction)
        assertFalse(pause("stale"))
    }

    @Test fun naturalLeaseExpiryCancelsConfirmedPauseAndDeniesLaterResume() {
        assertTrue(pause()); report(PlaybackState.STATE_PAUSED)
        val deadline = supportGrantedAt + DeviceSupportRegistry.LEASE_MS
        shadowOf(Looper.getMainLooper()).idleFor(
            Duration.ofMillis(deadline - SystemClock.elapsedRealtime() - 1))

        // The 1.5-second confirmation timeout has run; a confirmed pause remains valid.
        assertEquals("one", field("token"))
        assertEquals(true, field("paused"))
        assertSame("keep the original lease without renewal or replacement", support, field("support"))
        assertTrue(DeviceSupport.isCurrent(support))

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
        assertFalse("the original lease expires exactly at 30 seconds", DeviceSupport.isCurrent(support))
        // Allow the consumer's next 500 ms monitor tick regardless of its phase.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        assertNull("the media monitor must withdraw the expired interruption", field("token"))
        assertNull(field("support"))
        assertEquals(PlaybackState.ACTION_PAUSE, shadowOf(controller.transportControls).lastPerformedAction)

        controller.transportControls.stop(); invoke("resume", "one")
        assertEquals(PlaybackState.ACTION_STOP, shadowOf(controller.transportControls).lastPerformedAction)
        assertFalse(pause("expired"))
    }

    @Test fun senderTimeoutCancelsTheRegisteredHostsPauseAndStopsItsMonitor() {
        val sender = prepareSender()
        val results = mutableListOf<Boolean>()
        PeerAudioBridge.send(sender, "pause", "delayed-receipt", support.address) { results += it }
        assertEquals("delayed-receipt", field("token"))
        report(PlaybackState.STATE_PAUSED)
        assertTrue(results.isEmpty())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2_501))

        assertEquals(listOf(false), results)
        assertEquals(listOf("pause", "cancel"), sender.commands())
        assertNull("timeout must deliver cancellation to the actual host", field("token"))
        assertNull(field("callback"))
        assertNull(field("support"))
        val reads = sessions.addressedReads
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertEquals("an orphan pause must not keep polling every 500 ms", reads, sessions.addressedReads)

        sender.releaseReplies()
        assertEquals("late success cannot recreate a completed sender request", listOf(false), results)
        controller.transportControls.stop()
        PeerAudioBridge.send(sender, "resume", "delayed-receipt", support.address)
        assertEquals(listOf("pause", "cancel"), sender.commands())
        assertEquals(PlaybackState.ACTION_STOP, shadowOf(controller.transportControls).lastPerformedAction)
    }

    @Test fun senderExceptionAfterHostDeliveryStillCancelsWithTheOriginalCapability() {
        val sender = prepareSender().apply { failAfterPauseDelivery = true }
        val results = mutableListOf<Boolean>()
        PeerAudioBridge.send(sender, "pause", "failed-send", support.address) { results += it }
        assertEquals(listOf(false), results)
        assertEquals(listOf("pause", "cancel"), sender.commands())
        assertNull(field("token")); assertNull(field("callback"))
        val pause = sender.sent.first()
        val cancel = sender.sent.last()
        assertEquals(pause.getLongExtra("support_publisher", -1), cancel.getLongExtra("support_publisher", -2))
        assertEquals(pause.getLongExtra("support_session", -1), cancel.getLongExtra("support_session", -2))
        sender.releaseReplies()
        assertEquals(listOf(false), results)
        assertNull(field("token"))
    }

    @Test fun rejectedPauseReplyIsCancelledWithoutAnExtraPlaybackCommand() {
        val sender = prepareSender().apply { delayReply = false }
        setField("keyObserver", null)
        val results = mutableListOf<Boolean>()
        PeerAudioBridge.send(sender, "pause", "rejected", support.address) { results += it }
        idle()
        assertEquals(listOf(false), results)
        assertEquals(listOf("pause", "cancel"), sender.commands())
        assertNull(field("token"))
        assertEquals(PlaybackState.ACTION_PAUSE, shadowOf(controller.transportControls).lastPerformedAction)
    }

    @Test fun senderTimeoutDoesNotCancelAgainAfterTheCallerConsumedItsCapability() {
        val sender = prepareSender()
        val results = mutableListOf<Boolean>()
        PeerAudioBridge.send(sender, "pause", "caller-cancelled", support.address) { results += it }
        report(PlaybackState.STATE_PAUSED)
        PeerAudioBridge.send(sender, "cancel", "caller-cancelled", support.address)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2_501))
        sender.releaseReplies()
        assertEquals(listOf("pause", "cancel"), sender.commands())
        assertEquals(listOf(false), results)
        assertNull(field("token")); assertNull(field("callback"))
    }

    /**
     * Real playback callback -> coordinator -> real sender -> receiver registered by install().
     * The wire and worker clock are controlled; profile mutations are recorded broadcasts.
     */
    private inner class ReturnReplay : AutoCloseable {
        val sender: AppSender
        val f = SessionMediaCoordinatorTest.Fixture()
        val media: MediaActions
        val coordinator: SessionMediaCoordinator
        val peer get() = f.state.peerAudio

        init {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
            sender = prepareSender().apply { delayReply = false }
            media = MediaActions(sender)
            val device = android.bluetooth.BluetoothAdapter.getDefaultAdapter().getRemoteDevice(support.address)
            coordinator = SessionMediaCoordinator(f.state, { f.prefs.api }, f,
                AndroidSessionMediaPlayback { media },
                AndroidSessionMediaRoutes({ sender }, { device }, { true }), f,
                now = { SystemClock.elapsedRealtime() },
                launch = { name, action -> f.jobs[name] = action; Thread({}, name) },
                sleep = { millis ->
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis))
                    f.onSleep(millis)
                })
            coordinator.bindCallbacks()
            media.start()
            coordinator.handleEarDetectionPacket(byteArrayOf(2, 2))
            coordinator.handleEarDetectionPacket(byteArrayOf(0, 2))
            f.run("ear-dwell")
            assertTrue(f.state.leftStablyWorn)
        }

        fun yieldAndRecordPause(): String {
            val remote = "11:22:33:44:55:66"
            f.connectedDevices = listOf(AACPManager.Companion.ConnectedDevice(remote, 0, 1, null, "iPad"))
            f.audioSource = AACPManager.Companion.AudioSource(remote,
                AACPManager.Companion.AudioSourceType.MEDIA)
            coordinator.onAudioSourceReceived(byteArrayOf())
            coordinator.onOwnershipChangeReceived(false)
            idle()
            val token = requireNotNull(peer.interruption)
            assertEquals("the registered host owns the same pause", token, field("token"))
            return token
        }

        fun playback(state: Int, callback: Boolean = true) {
            shadowOf(audio).setIsMusicActive(state == PlaybackState.STATE_PLAYING)
            setPlayback(state)
            report(state)
            if (callback) playbackCallback()
        }

        fun playbackCallback() {
            (MediaActions::class.java.getDeclaredField("cb").apply { isAccessible = true }.get(media)
                as AudioManager.AudioPlaybackCallback).onPlaybackConfigChanged(mutableListOf())
            idle()
        }

        fun startAutomaticAfterUserResumes(): String {
            val token = yieldAndRecordPause()
            playback(PlaybackState.STATE_PAUSED)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(3_100))
            // The host's genuine PLAYING callback withdraws its pause. The App still has
            // the original successful receipt when this fresh playback edge reaches it.
            playback(PlaybackState.STATE_PLAYING, callback = false)
            assertNull(field("token"))
            assertEquals(token, peer.interruption)
            playbackCallback()
            assertEquals("the real playback edge starts an automatic return", "requesting", peer.phase)
            assertFalse(peer.requestWasUserInitiated)
            return token
        }

        fun routeCommands(command: String) = sender.allSent.filter {
            it.action == AudioReturnRouteChannel.ACTION && it.getStringExtra("command") == command
        }
        fun freshLocalReport() {
            f.owns = true
            coordinator.onOwnershipChangeReceived(true)
        }
        override fun close() {
            coordinator.resetPeerAudio()
            media.stop()
        }
    }

    @Test fun revokedHostPauseCannotHideALaterUserPauseFromAutomaticReturn() {
        ReturnReplay().use { replay ->
            val token = replay.startAutomaticAfterUserResumes()
            val connects = replay.routeCommands("connect").size
            assertTrue(connects > 0)
            replay.playback(PlaybackState.STATE_PAUSED)
            assertEquals("later PAUSE must cancel before the worker resumes", "idle", replay.peer.phase)
            assertNull(replay.peer.interruption)
            assertTrue(replay.sender.sent.any {
                it.getStringExtra("command") == "cancel" && it.getStringExtra("token") == token
            })
            replay.f.run("takeover")
            replay.freshLocalReport()
            idle()
            assertNotEquals("late correct route and new report cannot revive return", "confirmed", replay.peer.phase)
            assertEquals(connects, replay.routeCommands("connect").size)
            assertTrue(replay.routeCommands("cancel").isNotEmpty())
            assertFalse(replay.sender.commands().contains("resume"))
            assertTrue(shadowOf(audio).dispatchedMediaKeyEvents.isEmpty())
        }
    }

    @Test fun workerReadbackCancelsAutomaticReturnWhenThePauseCallbackWasMissed() {
        ReturnReplay().use { replay ->
            replay.startAutomaticAfterUserResumes()
            val connects = replay.routeCommands("connect").size
            // Android may omit a playback callback. The live worker check still observes it.
            replay.playback(PlaybackState.STATE_PAUSED, callback = false)
            replay.f.run("takeover")
            assertEquals("idle", replay.peer.phase)
            assertNull(replay.peer.interruption)
            assertEquals(connects, replay.routeCommands("connect").size)
            assertTrue(replay.routeCommands("cancel").isNotEmpty())
            assertFalse(replay.sender.commands().contains("resume"))
        }
    }

    @Test fun theNextRealPlayCanReclaimAfterWorkerObservedASilentPause() {
        ReturnReplay().use { replay ->
            replay.startAutomaticAfterUserResumes()
            val first = replay.routeCommands("connect")
            replay.playback(PlaybackState.STATE_PAUSED, callback = false)
            replay.f.run("takeover")
            assertEquals("idle", replay.peer.phase)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_000))
            replay.playback(PlaybackState.STATE_PLAYING)
            assertEquals("requesting", replay.peer.phase)
            replay.playbackCallback()
            // One logical return is broadcast once to each supported Bluetooth package.
            val second = replay.routeCommands("connect").drop(first.size)
            assertEquals(first.map { it.`package` }.toSet(), second.map { it.`package` }.toSet())
            assertEquals(second.size, second.distinctBy { it.`package` }.size)
            fun requestId(messages: List<Intent>) = messages.map {
                requireNotNull(AudioReturnRouteChannel.read(it)).request.id
            }.distinct().single()
            assertNotEquals(requestId(first), requestId(second))
            assertFalse(replay.sender.commands().contains("resume"))
        }
    }

    @Test fun automaticReturnConsumesOldPauseAndOnlyRoutesTheNewPlayback() {
        ReturnReplay().use { replay ->
            val token = replay.startAutomaticAfterUserResumes()
            assertNull("new playback owns its intent; the old pause receipt is consumed", replay.peer.interruption)
            assertTrue(replay.sender.sent.any {
                it.getStringExtra("command") == "cancel" && it.getStringExtra("token") == token
            })
            replay.f.onSleep = {
                if (replay.peer.localEvidence <= replay.peer.requestSequence) replay.freshLocalReport()
            }
            replay.f.run("takeover")
            assertEquals("confirmed", replay.peer.phase)
            assertTrue("the registered host supplied the target-route result", replay.sender.commands().contains("route"))
            assertFalse(replay.sender.commands().contains("resume"))
            assertTrue(shadowOf(audio).dispatchedMediaKeyEvents.isEmpty())
        }
    }

    @Test fun manualReturnKeepsTheExactPauseThroughItsLateAcknowledgement() {
        ReturnReplay().use { replay ->
            val token = replay.yieldAndRecordPause()
            assertEquals(AirPodsResult.OK, replay.coordinator.returnAudio(
                replay.f.deviceAddress!!, replay.f.state.controlSessionId, replay.peer.generation))
            replay.playback(PlaybackState.STATE_PAUSED)
            assertEquals("requesting", replay.peer.phase)
            assertEquals(token, replay.peer.interruption)
            replay.f.onSleep = {
                if (replay.peer.localEvidence <= replay.peer.requestSequence) replay.freshLocalReport()
            }
            replay.f.run("peer-return")
            assertEquals("confirmed", replay.peer.phase)
            assertEquals(1, replay.sender.commands().count { it == "resume" })
            assertEquals(PlaybackState.ACTION_PLAY, shadowOf(controller.transportControls).lastPerformedAction)
            assertTrue(shadowOf(audio).dispatchedMediaKeyEvents.isEmpty())
        }
    }

    private fun prepareSender(): AppSender {
        installReceiver()
        val sender = AppSender(RuntimeEnvironment.getApplication())
        SupportLeaseFixture.resetPublisher(sender)
        DeviceSupportChannel.publish(sender, "AA:BB:CC:DD:EE:FF", "A3049", 17, true)
        val token = requireNotNull(DeviceSupportChannel.token("AA:BB:CC:DD:EE:FF"))
        SupportLeaseFixture.resetHost()
        support = SupportLeaseFixture.grant(token.address, token.session, publisher = token.publisher)
        return sender
    }
    private fun senderPending() = PeerAudioBridge.javaClass.getDeclaredField("pending")
        .apply { isAccessible = true }.get(PeerAudioBridge) as MutableMap<*, *>

    private fun pause(token: String = "one") = invoke("pause", token, SystemClock.elapsedRealtime(), support) as Boolean
    private fun installReceiver() {
        supportWasInstalled = DeviceSupport::class.java.getDeclaredField("installed")
            .apply { isAccessible = true }.getBoolean(DeviceSupport)
        supportListenersBefore = supportListeners().toSet()
        val host = HostContext(RuntimeEnvironment.getApplication())
        registeredHost = host
        setField("installed", false)
        PeerMediaSessionBridge.install(host)
        val registration = host.registrations.single { it.filter.hasAction(PeerAudioBridge.ACTION) }
        assertEquals(ModuleContract.A2DP_CONTROL_PERMISSION, registration.permission)
        assertEquals(Context.RECEIVER_EXPORTED, registration.flags)
        // Platform observer registration is outside this replay; preserve the existing session fixture.
        setField("keyObserver", Any())
        setField("profile", ActiveProfile())
    }
    private fun command(command: String, token: String,
        publisher: Long = support.publisher, sessionId: Long = support.session): Int? {
        val host = requireNotNull(registeredHost)
        var result: Int? = null
        val reply = object : ResultReceiver(null) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) { result = resultCode }
        }
        val intent = Intent(PeerAudioBridge.ACTION).putExtra("command", command)
            .putExtra("token", token).putExtra("address", support.address)
            .putExtra("sent", SystemClock.elapsedRealtime()).putExtra("support_publisher", publisher)
            .putExtra("support_session", sessionId).putExtra("reply", reply)
        // Exercise the receiver created and registered by install(), including its authorization gates.
        host.registrations.single { it.filter.hasAction(PeerAudioBridge.ACTION) }.receiver.onReceive(host, intent)
        return result
    }
    @Suppress("UNCHECKED_CAST")
    private fun supportListeners() = DeviceSupport::class.java.getDeclaredField("listeners")
        .apply { isAccessible = true }.get(DeviceSupport) as MutableCollection<Any>
    private fun setPlayback(state: Int) = shadowOf(controller).setPlaybackState(playback(state))
    private fun report(state: Int) {
        shadowOf(controller).executeOnPlaybackStateChanged(playback(state)); idle()
    }
    private fun playback(state: Int) = PlaybackState.Builder().setState(state, 0, 1f, SystemClock.elapsedRealtime()).build()
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun field(name: String): Any? = PeerMediaSessionBridge::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.get(PeerMediaSessionBridge)
    private fun setField(name: String, value: Any?) = PeerMediaSessionBridge::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.set(PeerMediaSessionBridge, value)
    private fun invoke(name: String, vararg values: Any): Any? = PeerMediaSessionBridge::class.java.declaredMethods
        .single { it.name == name && it.parameterCount == values.size }.apply { isAccessible = true }
        .invoke(PeerMediaSessionBridge, *values)
}
