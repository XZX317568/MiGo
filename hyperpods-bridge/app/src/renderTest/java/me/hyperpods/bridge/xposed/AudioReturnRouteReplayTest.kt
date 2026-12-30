package me.hyperpods.bridge.xposed

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.ModuleContract
import me.hyperpods.bridge.protocol.*
import me.hyperpods.bridge.protocol.routing.WearRoutePolicy
import me.hyperpods.bridge.protocol.bluetooth.AACPManager.Companion.AudioSource
import me.hyperpods.bridge.protocol.bluetooth.AACPManager.Companion.AudioSourceType
import me.hyperpods.bridge.protocol.bluetooth.AACPManager.Companion.ConnectedDevice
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBluetoothAdapter

/** Real coordinator → serialized App broadcasts → registered host receiver → delayed profile proxy. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    shadows = [AudioReturnRouteReplayTest.DelayedAdapter::class, CommunicationModeFixture::class])
@LooperMode(LooperMode.Mode.PAUSED)
class AudioReturnRouteReplayTest {
    @Implements(BluetoothAdapter::class)
    class DelayedAdapter : ShadowBluetoothAdapter() {
        data class Pending(val profile: Int, val listener: BluetoothProfile.ServiceListener)
        val pending = mutableListOf<Pending>()
        @Implementation override fun getProfileProxy(context: Context, listener: BluetoothProfile.ServiceListener,
            profile: Int): Boolean {
            pending += Pending(profile, listener)
            return true
        }
        @Implementation override fun closeProfileProxy(profile: Int, proxy: BluetoothProfile) {}
    }

    class Profile(var policy: Int = 0) : BluetoothProfile {
        val writes = mutableListOf<Int>()
        var connects = 0
        var disconnects = 0
        override fun getConnectedDevices() = emptyList<BluetoothDevice>()
        override fun getDevicesMatchingConnectionStates(states: IntArray) = emptyList<BluetoothDevice>()
        override fun getConnectionState(device: BluetoothDevice) = BluetoothProfile.STATE_DISCONNECTED
        fun getConnectionPolicy(device: BluetoothDevice) = policy
        fun setConnectionPolicy(device: BluetoothDevice, value: Int): Boolean {
            writes += value; policy = value; return true
        }
        fun connect(device: BluetoothDevice): Boolean { connects++; return true }
        fun disconnect(device: BluetoothDevice): Boolean { disconnects++; return true }
        fun assertUntouched() { assertTrue(writes.isEmpty()); assertEquals(0, connects); assertEquals(0, disconnects) }
    }

    class ActiveOwner {
        @JvmField val mHandler = Handler(Looper.getMainLooper())
        var selections = 0
        var selected: BluetoothDevice? = null
        fun setA2dpActiveDevice(device: BluetoothDevice?, stopAudio: Boolean): Boolean {
            selections++; selected = device; return true
        }
    }

    private data class Registration(val receiver: BroadcastReceiver, val filter: IntentFilter,
        val permission: String?, val flags: Int)
    private class HostContext(base: Context) : ContextWrapper(base) {
        val registrations = mutableListOf<Registration>()
        var failBridge = false
        override fun getPackageName() = "com.android.bluetooth"
        override fun getApplicationContext(): Context = this
        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter, permission: String?,
            scheduler: Handler?, flags: Int): Intent? {
            if (failBridge && filter.hasAction(BluetoothA2dpBridge.ACTION)) error("host not ready")
            registrations += Registration(requireNotNull(receiver), filter, permission, flags)
            return null
        }
        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter): Intent? {
            registrations += Registration(requireNotNull(receiver), filter, null, 0)
            return null
        }
    }
    private class AppContext(base: Context) : ContextWrapper(base) {
        val broadcasts = mutableListOf<Intent>()
        override fun getApplicationContext(): Context = this
        override fun sendBroadcast(intent: Intent) { broadcasts += Intent(intent) }
    }

    private lateinit var host: HostContext
    private lateinit var app: AppContext
    private lateinit var adapter: DelayedAdapter
    private lateinit var audio: AudioManager
    private lateinit var receiver: BroadcastReceiver
    private lateinit var support: DeviceSupportChannel.Token
    private var supportWasInstalled = false
    private var supportListenersBefore = emptySet<Any>()
    private val address = "AA:BB:CC:DD:EE:FF"
    private val peer = "11:22:33:44:55:66"

    @Before fun setup() {
        CommunicationModeFixture.unavailable = false
        val base = RuntimeEnvironment.getApplication()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
        app = AppContext(base); host = HostContext(base)
        SystemEnhancementGateFixture.enable(base)
        SupportLeaseFixture.resetPublisher(base)
        SupportLeaseFixture.resetHost()
        DeviceSupportChannel.publish(app, address, "A3049", 17, true)
        support = requireNotNull(DeviceSupportChannel.token(address))
        SupportLeaseFixture.grant(address, 17, publisher = support.publisher)
        audio = base.getSystemService(AudioManager::class.java)
        audio.mode = AudioManager.MODE_NORMAL
        adapter = Shadow.extract(base.getSystemService(BluetoothManager::class.java).adapter)
        supportWasInstalled = field(DeviceSupport, "installed") as Boolean
        supportListenersBefore = supportListeners().toSet()
        setField(BluetoothA2dpBridge, "installed", false)
        setField(BluetoothA2dpBridge, "supportListener", null)
        setField(BluetoothA2dpBridge, "targetAddress", null)
        setField(BluetoothA2dpBridge, "targetLease", null)
        setField(BluetoothA2dpBridge, "peerHoldsAudioAtMs", 0L)
        setField(BluetoothA2dpBridge, "passiveControlAtMs", 0L)
        setField(BluetoothA2dpBridge, "sharedIdleAtMs", 0L)
        listOf("pendingReconnects", "backoffUntilMs", "upAtMs").forEach {
            (field(BluetoothA2dpBridge, it) as MutableMap<*, *>).clear()
        }
        setField(AudioReturnRouteGate, "installed", false)
        setField(AudioReturnRouteGate, "lastCallAt", -1L)
        resetIntentBoundaries()
        setField(WearAudioRouting, "installed", false)
        setField(WearAudioRouting, "manager", null)
        wearPolicy().update("", false, false, false)
        (field(BluetoothA2dpBridge, "watchdogInstalled") as AtomicBoolean).set(false)
        invoke(BluetoothA2dpBridge, "register", host)
        val registration = host.registrations.single { it.filter.hasAction(AudioReturnRouteChannel.ACTION) }
        assertEquals(ModuleContract.A2DP_CONTROL_PERMISSION, registration.permission)
        assertEquals(Context.RECEIVER_EXPORTED, registration.flags)
        receiver = registration.receiver
        adapter.pending.clear()
        app.broadcasts.clear()
    }

    @After fun cleanup() {
        CommunicationModeFixture.unavailable = false
        (field(BluetoothA2dpBridge, "watchdogHandler\$delegate") as Lazy<*>).value.let {
            (it as Handler).removeCallbacksAndMessages(null)
        }
        supportListeners().retainAll(supportListenersBefore)
        setField(DeviceSupport, "installed", supportWasInstalled)
        setField(BluetoothA2dpBridge, "installed", false)
        setField(BluetoothA2dpBridge, "supportListener", null)
        setField(BluetoothA2dpBridge, "policyContext", null)
        setField(BluetoothA2dpBridge, "targetAddress", null)
        setField(BluetoothA2dpBridge, "targetLease", null)
        setField(PeerMediaSessionBridge, "installed", false)
        setField(WearAudioRouting, "installed", false)
        setField(WearAudioRouting, "manager", null)
        for (name in listOf("proxyTickets", "changedPolicies", "disconnectGenerations",
            "reconnectEpochs", "reconnectAttempts")) (field(BluetoothA2dpBridge, name) as MutableMap<*, *>).clear()
        (field(BluetoothA2dpBridge, "proxyRequests") as MutableSet<*>).clear()
        (field(field(BluetoothA2dpBridge, "profileCommands")!!, "entries") as MutableMap<*, *>).clear()
        (field(field(AudioReturnRouteGate, "ledger")!!, "entries") as MutableMap<*, *>).clear()
        adapter.pending.clear()
    }

    @Test fun laterPickerChoiceSurvivesEveryRetryAndDelayedPlatformCallback() {
        for (choice in listOf(null, "AA:BB:CC:DD:EE:11")) {
            val f = Fixture()
            val owner = ActiveOwner()
            setField(WearAudioRouting, "manager", owner)
            val request = f.request()
            deliver(request)
            val profiles = adapter.pending.toList()
            // This is the same policy method invoked by both real output-picker hooks.
            wearPolicy().selectedManually(choice)
            repeat(3) { deliver(request) }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("a retry must not replace the later picker choice $choice", 0, owner.selections)
            assertTrue(wearPolicy().blockAutomatic(address))
            for (item in profiles) {
                val profile = Profile()
                item.listener.onServiceConnected(item.profile, profile)
                profile.assertUntouched()
            }
            f.coordinator.resetPeerAudio()
            deliver(f.cancel())
            adapter.pending.clear()
            app.broadcasts.clear()
        }
    }

    @Test fun cancelRemovesOnlyTheRequestsTemporaryRoutePermission() {
        val f = Fixture()
        val owner = ActiveOwner()
        setField(WearAudioRouting, "manager", owner)
        val request = f.request()
        deliver(request)
        val command = requireNotNull(AudioReturnRouteChannel.read(request))
        wearPolicy().update(address, command.enabled, command.worn, true, command.inCase, command.bothOut)
        assertFalse("the active request can select its target", wearPolicy().blockAutomatic(address))
        f.coordinator.onPlaybackPaused()
        deliver(f.cancel())
        assertTrue("cancel must restore the remote-occupancy guard", wearPolicy().blockAutomatic(address))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, owner.selections)
    }

    @Test fun cancelDoesNotEraseALaterRealHeadphonePickerDecision() {
        val f = Fixture()
        deliver(f.request())
        wearPolicy().selectedManually(address)
        f.coordinator.onPlaybackPaused()
        deliver(f.cancel())
        wearPolicy().update(address, true, false, true)
        assertFalse("the real picker decision survives an older return's cleanup",
            wearPolicy().blockAutomatic(address))
    }

    @Test fun completedSelectionCleanupKeepsTheCurrentTargetOutput() {
        val f = Fixture()
        val owner = ActiveOwner()
        setField(WearAudioRouting, "manager", owner)
        deliver(f.request())
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(address, owner.selected?.address)
        assertEquals(1, owner.selections)
        f.coordinator.onPlaybackPaused()
        deliver(f.cancel())
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("revoking a request is not an output-disconnect operation", address, owner.selected?.address)
        assertEquals(1, owner.selections)
    }

    @Test fun laterLocalDisconnectInvalidatesTheWholeRequestIncludingItsRetries() {
        val f = Fixture()
        val request = f.request()
        deliver(request)
        val profiles = adapter.pending.toList()
        invoke(BluetoothA2dpBridge, "noteLocalDisconnect", address, "test-user")
        repeat(3) { deliver(request) }
        for (item in profiles) {
            val profile = Profile()
            item.listener.onServiceConnected(item.profile, profile)
            profile.assertUntouched()
        }
    }

    @Test fun expiredReturnLosesItsTemporaryPermissionEvenWithoutACancelDelivery() {
        val f = Fixture()
        val request = f.request()
        deliver(request)
        val command = requireNotNull(AudioReturnRouteChannel.read(request))
        wearPolicy().update(address, command.enabled, command.worn, true, command.inCase, command.bothOut)
        shadowOf(Looper.getMainLooper()).idleFor(
            Duration.ofMillis(command.request.deadline - SystemClock.elapsedRealtime()))
        assertTrue("an expired request cannot remain a permanent picker override",
            wearPolicy().blockAutomatic(address))
    }

    private inner class Fixture {
        val f = SessionMediaCoordinatorTest.Fixture()
        val routes = AndroidSessionMediaRoutes({ app },
            { BluetoothAdapter.getDefaultAdapter().getRemoteDevice(f.deviceAddress) },
            { f.enhancementAccessAvailable() && f.multipointAvailable })
        val coordinator = SessionMediaCoordinator(f.state, { f.prefs.api }, f, f, routes, f,
            now = { SystemClock.elapsedRealtime() },
            launch = { name, action -> f.jobs[name] = action; Thread({}, name) },
            sleep = { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(it)); f.onSleep(it) })
        init { remote(peer) }
        fun remote(mac: String, type: AudioSourceType = AudioSourceType.MEDIA) {
            f.audioSource = AudioSource(mac, type)
            f.connectedDevices = listOf(ConnectedDevice(mac, 0, 1, null))
            coordinator.onAudioSourceReceived(byteArrayOf())
        }
        fun request(manual: Boolean = true): Intent {
            assertEquals(AirPodsResult.OK, coordinator.takeOverAudio(manual))
            return commands(AudioReturnRouteChannel.CONNECT).last()
        }
        fun cancel(): Intent = commands(AudioReturnRouteChannel.CANCEL).last()
    }

    private fun idleTablet(f: Fixture) {
        f.f.music = false
        f.f.state.automaticAudioReturn = false
        f.coordinator.resetPeerAudio()
        f.f.state.peerHoldsAudio = false
        f.f.state.peerHoldsAudioAtMs = 0L
        f.f.audioSource = null
        app.broadcasts.clear()
        f.coordinator.syncPeerHoldsAudioToBridge()
        f.coordinator.onConnectedDevicesReceived(f.f.connectedDevices)
        app.broadcasts.filter { it.action == BluetoothA2dpBridge.ACTION && it.`package` == host.packageName }
            .forEach(::deliver)
        assertFalse("connected does not mean playing", f.f.state.peerAudio.remote)
        assertTrue(f.f.commands.isEmpty())
    }

    private fun profileDrop(action: String) {
        val watcher = host.registrations.single { it.filter.hasAction(BluetoothDevice.ACTION_ACL_DISCONNECTED) &&
            it.filter.hasAction(BluetoothAdapter.ACTION_STATE_CHANGED) }.receiver
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(address)
        watcher.onReceive(host, Intent(action).putExtra(BluetoothDevice.EXTRA_DEVICE, device)
            .putExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(150))
    }

    @Test fun silentTabletDoesNotCauseThePhoneToPageItBackThroughHfpAfterAclLoss() {
        idleTablet(Fixture())
        profileDrop(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        assertTrue("unexpected profile requests: " + adapter.pending.map { it.profile }, adapter.pending.isEmpty())
    }

    @Test fun silentTabletDoesNotStartAHeadsetRetryBurst() {
        idleTablet(Fixture())
        profileDrop(android.bluetooth.BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
        assertTrue("unexpected profile requests: " + adapter.pending.map { it.profile }, adapter.pending.isEmpty())
    }

    @Test fun delayedKeepAliveCannotReopenTheLinkButAnExplicitReturnStillWorks() {
        val keepAlive = support.attachTo(Intent(BluetoothA2dpBridge.ACTION_HFP)
            .putExtra("address", address).putExtra("connect", true))
        deliver(keepAlive)
        val pending = adapter.pending.single()
        val f = Fixture()
        idleTablet(f)
        val profile = Profile(100)
        pending.listener.onServiceConnected(pending.profile, profile)
        profile.assertUntouched()
        adapter.pending.clear()
        deliver(keepAlive)
        assertTrue(adapter.pending.isEmpty())
        deliver(f.request())
        assertEquals(setOf(BluetoothProfile.A2DP, BluetoothProfile.HEADSET), adapter.pending.map { it.profile }.toSet())
        for (request in adapter.pending.toList()) {
            val selected = Profile(100)
            request.listener.onServiceConnected(request.profile, selected)
            assertEquals(1, selected.connects)
        }
    }

    @Test fun idleSharingCancelsAnOlderRetryButDoesNotDisableSinglePhoneRecovery() {
        val f = Fixture()
        val action = android.bluetooth.BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED
        AudioProfileControl.announcePeerHoldsAudio(app, address, false, true)
        deliver(app.broadcasts.last { it.action == BluetoothA2dpBridge.ACTION && it.`package` == host.packageName })
        profileDrop(action)
        val previous = adapter.pending.single { it.profile == BluetoothProfile.HEADSET }
        idleTablet(f)
        val profile = Profile()
        previous.listener.onServiceConnected(previous.profile, profile)
        profile.assertUntouched()
        assertTrue(BluetoothA2dpBridge.deferSharedReconnect())
        f.f.oldConnectedDevices = f.f.connectedDevices
        f.f.connectedDevices = emptyList()
        f.coordinator.onConnectedDevicesReceived(emptyList())
        deliver(app.broadcasts.last { it.action == BluetoothA2dpBridge.ACTION && it.`package` == host.packageName })
        assertFalse(BluetoothA2dpBridge.deferSharedReconnect())
    }

    @Test fun failedReceiverSetupCannotArmTheWatchdogAndCanBeRetriedOnce() {
        val lateHost = HostContext(host.baseContext).apply { failBridge = true }
        setField(BluetoothA2dpBridge, "installed", false)
        val watch = field(BluetoothA2dpBridge, "watchdogInstalled") as AtomicBoolean
        watch.set(false)
        invoke(BluetoothA2dpBridge, "register", lateHost)
        assertFalse(field(BluetoothA2dpBridge, "installed") as Boolean)
        assertFalse(watch.get())
        lateHost.failBridge = false
        repeat(2) { invoke(BluetoothA2dpBridge, "register", lateHost) }
        assertEquals(1, lateHost.registrations.count { it.filter.hasAction(BluetoothA2dpBridge.ACTION) })
        assertTrue(watch.get())
    }

    @Test fun validManualReturnWithAutomaticDisabledExecutesOnlyTheTargetProfiles() {
        val f = Fixture()
        assertEquals(AirPodsResult.OK, f.coordinator.setAutomaticAudioReturnEnabled(false))
        deliver(f.request())
        assertEquals(setOf(BluetoothProfile.A2DP, BluetoothProfile.HEADSET), adapter.pending.map { it.profile }.toSet())
        for (pending in adapter.pending.toList()) {
            val profile = Profile()
            pending.listener.onServiceConnected(pending.profile, profile)
            assertEquals(listOf(100), profile.writes)
            assertEquals(0, profile.disconnects)
        }
        assertEquals("requesting", f.f.state.peerAudio.phase) // Applying a profile is never a success receipt.
    }

    @Test fun unavailableHostModeRejectsAdmissionAndRevokesTheOldRequest() {
        val f = Fixture()
        val old = f.request()
        CommunicationModeFixture.unavailable = true
        deliver(old)
        assertTrue(adapter.pending.isEmpty())
        CommunicationModeFixture.unavailable = false
        deliver(old)
        assertTrue("recovery cannot revive the refused request", adapter.pending.isEmpty())
        f.coordinator.onPlaybackPaused()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
        deliver(f.request())
        assertEquals("a new request can proceed", 2, adapter.pending.size)
    }

    @Test fun unavailableHostModeStopsQueuedProfilesAndSelectionWithoutThrowing() {
        val f = Fixture()
        val owner = ActiveOwner()
        setField(WearAudioRouting, "manager", owner)
        val old = f.request(); deliver(old)
        val pending = adapter.pending.toList()
        assertEquals(2, pending.size)
        CommunicationModeFixture.unavailable = true
        for (item in pending) {
            val profile = Profile(100)
            item.listener.onServiceConnected(item.profile, profile)
            profile.assertUntouched()
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, owner.selections)
        CommunicationModeFixture.unavailable = false
        deliver(old)
        assertEquals("revoked work creates no replacement proxies", 2, adapter.pending.size)
        for (item in pending) {
            val profile = Profile(100)
            item.listener.onServiceConnected(item.profile, profile)
            profile.assertUntouched()
        }
    }

    @Test fun callAfterAdmissionBeforeProfileCallbackDoesNotMutateEitherProfile() {
        val f = Fixture(); deliver(f.request())
        val pending = adapter.pending.toList()
        f.f.call = true
        f.coordinator.refreshPeerCallState()
        deliver(f.cancel())
        for (item in pending) {
            val profile = Profile()
            item.listener.onServiceConnected(item.profile, profile)
            profile.assertUntouched()
        }
    }

    @Test fun hostCallCheckAlsoRejectsTheCallbackBeforeAppCancelIsDelivered() {
        val f = Fixture(); deliver(f.request())
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        for (item in adapter.pending.toList()) {
            val profile = Profile(100)
            item.listener.onServiceConnected(item.profile, profile)
            profile.assertUntouched()
        }
    }

    @Test fun incomingRingingRejectsQueuedProfileEffectsBeforeAppCancellation() {
        val f = Fixture(); deliver(f.request())
        assertEquals(2, adapter.pending.size)
        audio.mode = AudioManager.MODE_RINGTONE
        for (item in adapter.pending.toList()) {
            val profile = Profile(100)
            item.listener.onServiceConnected(item.profile, profile)
            profile.assertUntouched()
        }
    }

    @Test fun rejectedIncomingCallStillInvalidatesTheOldReturnIntent() {
        val f = Fixture()
        val delayed = f.request()
        audio.mode = AudioManager.MODE_RINGTONE
        audio.mode = AudioManager.MODE_NORMAL
        shadowOf(Looper.getMainLooper()).idle()
        deliver(delayed)
        assertTrue("the queued ringing edge must retire a pre-call request", adapter.pending.isEmpty())
    }

    @Test fun aShortHostCallBeforeConnectArrivesStillInvalidatesThatOldIntent() {
        val f = Fixture()
        val delayed = f.request()
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        shadowOf(Looper.getMainLooper()).idle()
        audio.mode = AudioManager.MODE_NORMAL
        shadowOf(Looper.getMainLooper()).idle()
        deliver(delayed)
        assertTrue(adapter.pending.isEmpty())
    }

    @Test fun hostEnhancementRevocationRejectsQueuedWritesWithoutAnAppCancellationReceipt() {
        val f = Fixture(); deliver(f.request())
        SystemEnhancementGateFixture.setPaused(true)
        for (item in adapter.pending.toList()) {
            val profile = Profile()
            item.listener.onServiceConnected(item.profile, profile)
            profile.assertUntouched()
        }
    }

    @Test fun remoteOwnershipAndNewOccupancyRevokeTheQueuedProfileAndSelection() {
        for (boundary in listOf("ownership", "occupancy", "remote-call")) {
            val f = Fixture()
            val owner = ActiveOwner()
            setField(WearAudioRouting, "manager", owner)
            deliver(f.request())
            val pending = adapter.pending.toList(); adapter.pending.clear()
            when (boundary) {
                "ownership" -> f.coordinator.onOwnershipChangeReceived(false)
                "occupancy" -> f.remote("11:22:33:44:55:77")
                else -> f.remote(peer, AudioSourceType.CALL)
            }
            deliver(f.cancel())
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(boundary, 0, owner.selections)
            for (item in pending) {
                val profile = Profile()
                item.listener.onServiceConnected(item.profile, profile)
                profile.assertUntouched()
            }
            f.coordinator.resetPeerAudio()
            app.broadcasts.clear()
        }
    }

    @Test fun cancellationArrivingBeforeConnectCannotBeResurrectedByTheDelayedBroadcast() {
        val f = Fixture()
        val delayed = f.request()
        f.coordinator.onPlaybackPaused()
        deliver(f.cancel())
        deliver(delayed)
        assertTrue(adapter.pending.isEmpty())
    }

    @Test fun aNewGenerationAndItsCancellationBeatEveryOldConnectOrdering() {
        val f = Fixture()
        val old = f.request()
        f.coordinator.onPlaybackPaused()
        val oldCancel = f.cancel()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
        val fresh = f.request()
        deliver(fresh)
        deliver(oldCancel)
        deliver(old)
        val a2dp = adapter.pending.single { it.profile == BluetoothProfile.A2DP }
        val current = Profile(100)
        a2dp.listener.onServiceConnected(a2dp.profile, current)
        assertEquals(1, current.connects)
        f.coordinator.onPlaybackPaused()
        deliver(f.cancel())
        deliver(fresh)
        val hfp = adapter.pending.single { it.profile == BluetoothProfile.HEADSET }
        val revoked = Profile()
        hfp.listener.onServiceConnected(hfp.profile, revoked)
        revoked.assertUntouched()
    }

    @Test fun disconnectTargetSessionAccessPauseAndTimeoutInvalidateDelayedProfileWork() {
        for (boundary in listOf("disconnect", "target", "session", "access", "pause", "timeout")) {
            val f = Fixture(); deliver(f.request())
            val pending = adapter.pending.toList(); adapter.pending.clear()
            when (boundary) {
                "disconnect" -> { f.f.state.connected = false; f.coordinator.resetEarSessionWear() }
                "target" -> { f.f.deviceAddress = "AA:BB:CC:DD:EE:11"; f.coordinator.selectTarget(f.f.deviceAddress!!) }
                "session" -> { f.f.state.controlSessionId++; f.coordinator.resetEarSessionWear() }
                "access" -> { f.f.enhancementAccess = false; f.coordinator.refreshRuntimeCapabilities() }
                "pause" -> { f.f.enhancementPaused = true; f.coordinator.refreshRuntimeCapabilities() }
                "timeout" -> shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(20))
            }
            if (boundary != "timeout") deliver(f.cancel())
            for (item in pending) {
                val profile = Profile()
                item.listener.onServiceConnected(item.profile, profile)
                profile.assertUntouched()
            }
            f.coordinator.resetPeerAudio()
            if (boundary == "timeout") {
                DeviceSupportChannel.publish(app, address, "A3049", 17, true)
                SupportLeaseFixture.grant(address, 17, publisher = support.publisher)
            }
            app.broadcasts.clear()
        }
    }

    @Test fun legacyOrdinaryProfileBroadcastDoesNotRequireAReturnRequest() {
        val legacy = support.attachTo(Intent(BluetoothA2dpBridge.ACTION)
            .putExtra("address", address).putExtra("policy", 100)
            .putExtra("connect", true).putExtra("disconnect", false))
        deliver(legacy)
        val pending = adapter.pending.single()
        val profile = Profile(100)
        pending.listener.onServiceConnected(pending.profile, profile)
        assertEquals(1, profile.connects)
    }

    private fun commands(operation: String) = app.broadcasts.filter {
        it.action == AudioReturnRouteChannel.ACTION && it.`package` == host.packageName &&
            it.getStringExtra("command") == operation
    }
    private fun deliver(intent: Intent) = receiver.onReceive(host, Intent(intent))
    private fun wearPolicy() = field(WearAudioRouting, "policy") as WearRoutePolicy
    private fun resetIntentBoundaries() {
        // Optional only so this same replay can be run RED against the pre-fix implementation.
        AudioReturnRouteGate.javaClass.declaredFields.firstOrNull { it.name == "lastUserSelectionAt" }?.let {
            (it.apply { isAccessible = true }.get(AudioReturnRouteGate) as java.util.concurrent.atomic.AtomicLong).set(-1L)
        }
        AudioReturnRouteGate.javaClass.declaredFields.firstOrNull { it.name == "lastDisconnectAt" }?.let {
            (it.apply { isAccessible = true }.get(AudioReturnRouteGate) as MutableMap<*, *>).clear()
        }
    }
    @Suppress("UNCHECKED_CAST")
    private fun supportListeners() = field(DeviceSupport, "listeners") as MutableCollection<Any>
    private fun field(owner: Any, name: String): Any? = owner.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.get(owner)
    private fun setField(owner: Any, name: String, value: Any?) = owner.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.set(owner, value)
    private fun invoke(owner: Any, name: String, vararg args: Any): Any? = owner.javaClass.declaredMethods
        .single { it.name == name && it.parameterCount == args.size }.apply { isAccessible = true }.invoke(owner, *args)
}
