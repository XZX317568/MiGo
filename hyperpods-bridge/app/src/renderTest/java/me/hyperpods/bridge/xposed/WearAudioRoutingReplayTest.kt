package me.hyperpods.bridge.xposed

import android.app.Application
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import com.android.bluetooth.btservice.ActiveDeviceManager
import de.robv.android.xposed.XposedBridge
import java.time.Duration
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.ModuleContract
import me.hyperpods.bridge.SystemHostFixture
import me.hyperpods.bridge.protocol.DeviceSupportChannel
import me.hyperpods.bridge.protocol.EarWearPolicy
import me.hyperpods.bridge.protocol.WearRouteState
import me.hyperpods.bridge.backend.FindRouteLease
import me.hyperpods.bridge.backend.FindRouteLease.Action
import me.hyperpods.bridge.backend.FindRouteLeaseCodec
import me.hyperpods.bridge.backend.FindRouteOwner
import java.util.UUID
import me.hyperpods.bridge.protocol.routing.WearRoutePolicy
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
import org.robolectric.annotation.LooperMode

/** Real install/listener/receiver/queued selectors; only the ROM manager and delivery edge are fixtures. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    shadows = [CommunicationModeFixture::class])
@LooperMode(LooperMode.Mode.PAUSED)
class WearAudioRoutingReplayTest {
    private data class Registration(val receiver: BroadcastReceiver, val filter: IntentFilter,
        val permission: String?, val flags: Int)

    private class HostContext(base: Context) : ContextWrapper(base) {
        val registrations = mutableListOf<Registration>()
        override fun getPackageName() = "com.android.bluetooth"
        override fun getApplicationContext(): Context = this
        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter,
            permission: String?, scheduler: Handler?, flags: Int): Intent? {
            registrations += Registration(requireNotNull(receiver), filter, permission, flags)
            return null
        }
        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter,
            permission: String?, scheduler: Handler?): Intent? =
            registerReceiver(receiver, filter, permission, scheduler, 0)
        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter): Intent? =
            registerReceiver(receiver, filter, null, null, 0)
        override fun bindService(service: Intent, connection: ServiceConnection, flags: Int) = true
        override fun unbindService(connection: ServiceConnection) = Unit
        override fun sendBroadcast(intent: Intent) = Unit
        fun deliver(intent: Intent) {
            val recipients = registrations.filter { it.filter.hasAction(intent.action) }
            check(recipients.isNotEmpty()) { "production receiver not installed for ${intent.action}" }
            recipients.forEach { it.receiver.onReceive(this, Intent(intent)) }
        }
    }

    private class SenderContext(base: Context) : ContextWrapper(base) {
        val broadcasts = mutableListOf<Intent>()
        override fun getApplicationContext(): Context = this
        override fun sendBroadcast(intent: Intent) { broadcasts += Intent(intent) }
    }

    private val target = "AA:BB:CC:DD:EE:FF"
    private val other = "AA:BB:CC:DD:EE:11"
    private lateinit var host: HostContext
    private lateinit var sender: SenderContext
    private lateinit var manager: ActiveDeviceManager
    private lateinit var audio: AudioManager
    private var session = 17L

    @Before fun setup() {
        CommunicationModeFixture.unavailable = false
        val base = RuntimeEnvironment.getApplication()
        // The real publisher resolves installed system hosts before sending any support state.
        SystemHostFixture.install(base, "com.android.bluetooth")
        settleGate()
        for ((name, value) in mapOf("app" to null, "lastRead" to -1L, "reading" to false,
            "readAgain" to false, "receiverRegistered" to false, "observerRegistered" to false)) {
            setField(SystemEnhancementGate, name, value)
        }
        listeners(SystemEnhancementGate).clear()
        SystemEnhancementGateFixture.enable(base)
        settleGate()
        SupportLeaseFixture.resetHost()
        SupportLeaseFixture.resetPublisher(base)
        setField(DeviceSupport, "installed", false)
        setField(DeviceSupport, "lastActive", null)
        setField(DeviceSupport, "lastIdentities", emptyMap<String, String>())
        listeners(DeviceSupport).clear()
        supportHandler().removeCallbacks(field(DeviceSupport, "expiry") as Runnable)
        resetWearHost()
        XposedBridge.hooks.clear()
        host = HostContext(base)
        sender = SenderContext(base)
        audio = base.getSystemService(AudioManager::class.java)
        audio.mode = AudioManager.MODE_NORMAL

        WearAudioRouting.install(host)
        for (action in listOf(DeviceSupportChannel.ACTION, WearRouteState.ACTION)) {
            val registration = host.registrations.single { it.filter.hasAction(action) }
            assertEquals(action, ModuleContract.A2DP_CONTROL_PERMISSION, registration.permission)
            assertEquals(action, Context.RECEIVER_EXPORTED, registration.flags)
        }
        manager = XposedBridge.constructHooked(ActiveDeviceManager::class.java.getDeclaredConstructor())
            as ActiveDeviceManager
        assertSame("the real constructor hook supplies the host manager",
            manager, field(WearAudioRouting, "manager"))
        manager.mA2dpConnectedDevices += device(target)
        manager.mA2dpConnectedDevices += device(other)
        support(active = true)
        assertNotNull(DeviceSupport.enhancedLease(target))
    }

    @After fun cleanup() {
        if (::manager.isInitialized) manager.mHandler.removeCallbacksAndMessages(null)
        supportHandler().removeCallbacks(field(DeviceSupport, "expiry") as Runnable)
        listeners(DeviceSupport).clear()
        listeners(SystemEnhancementGate).clear()
        setField(DeviceSupport, "installed", false)
        setField(DeviceSupport, "lastActive", null)
        setField(DeviceSupport, "lastIdentities", emptyMap<String, String>())
        SupportLeaseFixture.resetHost()
        resetWearHost()
        XposedBridge.hooks.clear()
        CommunicationModeFixture.unavailable = false
    }

    @Test fun releasedPhoneOutputReturnsOnceAfterSamePhysicalConnectionGetsANewControlSession() {
        releaseToPhone()
        replaceControl()
        assertNull(manager.mA2dpActiveDevice)
        assertTrue(manager.a2dpSelections.isEmpty())

        wear(worn = true)
        idle()
        assertEquals(listOf(target), manager.a2dpSelections)
        assertEquals(target, manager.mA2dpActiveDevice?.address)
        repeat(3) { wear(worn = true); idle() }
        assertEquals("fresh repeats must not reselect an already restored output",
            listOf(target), manager.a2dpSelections)
        assertNoPlaybackKeys()
    }

    @Test fun oldQueuedSelectionAndOldWearCannotCrossTheControlBoundary() {
        releaseToPhone()
        val oldWear = wear(worn = true) // Selection is queued, not yet executed.
        replaceControl()
        idle()
        assertTrue("the old host callback is invalid even though A2DP is still connected",
            manager.a2dpSelections.isEmpty())
        host.deliver(oldWear)
        idle()
        assertTrue("a previous session's wear cannot authorize the new lease",
            manager.a2dpSelections.isEmpty())

        wear(worn = false) // Unknown, not confirmed removal.
        idle()
        assertTrue(manager.a2dpSelections.isEmpty())
        wear(worn = true, peer = true)
        idle()
        assertTrue("fresh stable wear must respect remote occupancy", manager.a2dpSelections.isEmpty())
        wear(worn = true, peer = false)
        idle()
        assertEquals(listOf(target), manager.a2dpSelections)
        assertNoPlaybackKeys()
    }

    @Test fun phonePickerChoiceSurvivesControlReplacementAndAnotherWearCycle() {
        pickerChoiceSurvives(null)
    }

    @Test fun anotherHeadsetPickerChoiceSurvivesControlReplacementAndAnotherWearCycle() {
        pickerChoiceSurvives(other)
    }

    private fun pickerChoiceSurvives(choice: String?) {
        releaseToPhone()
        val picker = ActiveDeviceManager::class.java.getDeclaredMethod("setActiveDevice", BluetoothDevice::class.java)
        assertEquals(true, XposedBridge.invokeHooked(picker, manager, choice?.let(::device)))
        assertEquals(listOf(choice), manager.pickerSelections)
        replaceControl()
        wear(worn = false, bothOut = true)
        idleFor(EarWearPolicy.OUTPUT_RELEASE_DELAY_MS)
        wear(worn = true)
        idle()
        assertEquals("the current physical connection retains the user's output choice",
            choice, manager.mA2dpActiveDevice?.address)
        assertTrue(manager.a2dpSelections.isEmpty())
        assertEquals(listOf(choice), manager.pickerSelections)
        assertNoPlaybackKeys()
    }

    @Test fun aclDisconnectionEndsTheOldRestorationIntent() {
        physicalDisconnect(BluetoothDevice.ACTION_ACL_DISCONNECTED)
    }

    @Test fun a2dpDisconnectionEndsTheOldRestorationIntentEvenWhenAclRemains() {
        physicalDisconnect(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
    }

    @Test fun aMissingPhysicalTargetDropsIntentEvenWithoutADisconnectionBroadcast() {
        releaseToPhone()
        manager.mA2dpConnectedDevices.removeAll { it.address == target }
        support(active = false)
        manager.mA2dpConnectedDevices += device(target)
        session++
        support(active = true)
        wear(worn = true)
        idle()
        assertTrue("a remembered identity cannot substitute for the live A2DP list",
            manager.a2dpSelections.isEmpty())
        assertNull(manager.mA2dpActiveDevice)
    }

    private fun physicalDisconnect(action: String) {
        releaseToPhone()
        manager.mA2dpConnectedDevices.removeAll { it.address == target }
        host.deliver(Intent(action).putExtra(BluetoothDevice.EXTRA_DEVICE, device(target))
            .putExtra(BluetoothProfile.EXTRA_PREVIOUS_STATE, BluetoothProfile.STATE_CONNECTED)
            .putExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED))
        support(active = false)
        manager.mA2dpConnectedDevices += device(target)
        session++
        support(active = true)
        wear(worn = true)
        idle()
        assertNull(manager.mA2dpActiveDevice)
        assertTrue("a later physical connection cannot inherit the old release debt",
            manager.a2dpSelections.isEmpty())
        assertNoPlaybackKeys()
    }

    @Test fun replacingTheTargetDoesNotTransferOrResurrectTheOldRestorationIntent() {
        releaseToPhone()
        session++
        support(active = true, address = other)
        wear(worn = true, address = other)
        idle()
        assertTrue("the new target was never deferred", manager.a2dpSelections.isEmpty())
        session++
        support(active = true)
        wear(worn = true)
        idle()
        assertTrue("switching back must not revive the retired target's intent",
            manager.a2dpSelections.isEmpty())
        assertNull(manager.mA2dpActiveDevice)
    }

    @Test fun invalidatingTheIdentityDropsIntentBeforeItCanBeVerifiedAgain() {
        releaseToPhone()
        val before = sender.broadcasts.size
        DeviceSupportChannel.invalidate(sender, target)
        deliverSupportMessages(before)
        assertFalse(DeviceSupport.isSupported(target))
        session++
        support(active = true)
        wear(worn = true)
        idle()
        assertTrue("verification of a new identity does not restore the retired identity's intent",
            manager.a2dpSelections.isEmpty())
        assertNull(manager.mA2dpActiveDevice)
    }

    @Test fun enhancementPauseCancelsQueuedRestorationAndResumeDoesNotReviveIt() {
        releaseToPhone()
        wear(worn = true)
        pauseEnhancements(true)
        idle()
        assertTrue(manager.a2dpSelections.isEmpty())
        pauseEnhancements(false)
        support(active = true)
        wear(worn = true)
        idle()
        assertTrue("resuming enhancement does not recreate cancelled output intent",
            manager.a2dpSelections.isEmpty())
        assertNoPlaybackKeys()
    }

    @Test fun clearingSupportCancelsQueuedRestorationAndReactivationDoesNotReviveIt() {
        releaseToPhone()
        SystemEnhancementGateFixture.setPaused(true)
        SystemEnhancementGate::class.java.getDeclaredMethod("changed").apply { isAccessible = true }
            .invoke(SystemEnhancementGate)
        wear(worn = true)
        idle()
        assertTrue(manager.a2dpSelections.isEmpty())
        SystemEnhancementGateFixture.setPaused(false)
        SystemEnhancementGate::class.java.getDeclaredMethod("changed").apply { isAccessible = true }
            .invoke(SystemEnhancementGate)
        support(active = true)
        wear(worn = true)
        idle()
        assertTrue("a new pledge does not resurrect an old automatic selection",
            manager.a2dpSelections.isEmpty())
        assertNoPlaybackKeys()
    }

    @Test fun aFirstStableWearWithoutDeferredSelectionDoesNotChooseAnOutput() {
        manager.mA2dpActiveDevice = device(other)
        wear(worn = true)
        idle()
        replaceControl()
        wear(worn = true)
        idle()
        assertEquals(other, manager.mA2dpActiveDevice?.address)
        assertTrue(manager.a2dpSelections.isEmpty())
        assertNoPlaybackKeys()
    }

    @Test fun aCallStartingBeforeTheQueuedRestorationPreventsItsExecution() {
        releaseToPhone()
        replaceControl()
        wear(worn = true)
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        idle()
        assertTrue("automatic wear restoration may not select an output during a call",
            manager.a2dpSelections.isEmpty())
        assertNull(manager.mA2dpActiveDevice)
        audio.mode = AudioManager.MODE_NORMAL
        wear(worn = true) // A new observation can decide again after the call.
        idle()
        assertEquals("the call assertion must not pass merely because all intent was lost",
            listOf(target), manager.a2dpSelections)
        assertNoPlaybackKeys()
    }

    @Test fun anAutomaticSelectionDeferredByTheRealHookCanRecoverAfterControlReplacement() {
        wear(worn = false)
        val automatic = ActiveDeviceManager::class.java.getDeclaredMethod("setA2dpActiveDevice",
            BluetoothDevice::class.java, Boolean::class.javaPrimitiveType)
        assertEquals(false, XposedBridge.invokeHooked(automatic, manager, device(target), false))
        assertTrue("the production before-hook must prevent the ROM mutation",
            manager.a2dpSelections.isEmpty())
        replaceControl()
        wear(worn = true)
        idle()
        assertEquals(listOf(target), manager.a2dpSelections)
        assertNoPlaybackKeys()
    }

    private fun find(request: FindRouteLease) {
        val lease = (FindRouteLeaseCodec.decode(FindRouteLeaseCodec.encode(request)) as
            FindRouteLeaseCodec.Decoded.Lease).value
        assertEquals(request, lease)
        val before = sender.broadcasts.size
        assertTrue(WearRouteState.publishFindRoute(sender, lease))
        host.deliver(sender.broadcasts.drop(before).single { it.`package` == host.packageName })
    }

    @Test fun peerCallCancelsQueuedFindAndRejectsLateAcquisitionButMediaDoesNot() {
        releaseToPhone()
        val lease = FindRouteLease(target, session, UUID.randomUUID(), Action.ACQUIRE)
        wear(worn = false, peer = true, bothOut = true)
        find(lease)
        wear(worn = false, peer = true, bothOut = true, call = true)
        find(lease.copy(action = Action.RENEW))
        find(lease.copy(id = UUID.randomUUID()))
        idle()
        assertTrue(manager.a2dpSelections.isEmpty())
        find(lease.copy(action = Action.RELEASE))
        wear(worn = false, peer = true, bothOut = true)
        find(lease.copy(id = UUID.randomUUID()))
        idle()
        assertEquals(listOf(target), manager.a2dpSelections)
        assertNoPlaybackKeys()
    }

    @Test fun findThenStopRestoresOnNextWearExactlyOnce() {
        releaseToPhone()
        val lease = FindRouteLease(target, session, UUID.randomUUID(), Action.ACQUIRE)
        find(lease)
        idle()
        assertEquals(target, manager.mA2dpActiveDevice?.address)
        find(lease.copy(action = Action.RELEASE))
        idleFor(EarWearPolicy.OUTPUT_RELEASE_DELAY_MS)
        assertNull(manager.mA2dpActiveDevice)
        repeat(3) { wear(worn = true); idle() }
        assertEquals(listOf(target, null, target), manager.a2dpSelections)
        assertNoPlaybackKeys()
    }

    @Test fun staleFindCannotReleaseOrRenewNewRouteInSameSession() {
        releaseToPhone()
        val first = FindRouteLease(target, session, UUID.randomUUID(), Action.ACQUIRE)
        val next = first.copy(id = UUID.randomUUID())
        val owner = FindRouteOwner()
        for (lease in listOf(first, next)) {
            assertTrue(owner.apply(lease) { find(lease); true })
            idle()
        }
        for (action in listOf(Action.RENEW, Action.RELEASE)) {
            val stale = first.copy(action = action)
            assertFalse(owner.apply(stale) { error("stale request reached broadcast") })
            find(stale) // Replay a delayed broadcast directly at the Bluetooth host too.
        }
        idleFor(EarWearPolicy.OUTPUT_RELEASE_DELAY_MS)
        assertEquals(target, manager.mA2dpActiveDevice?.address)
        val release = next.copy(action = Action.RELEASE)
        assertTrue(owner.apply(release) { find(release); true })
        idleFor(EarWearPolicy.OUTPUT_RELEASE_DELAY_MS)
        assertNull(manager.mA2dpActiveDevice)
        replaceControl()
        assertFalse(WearRouteState.publishFindRoute(sender, release))
        assertNoPlaybackKeys()
    }

    private fun releaseToPhone() {
        manager.mA2dpActiveDevice = device(target)
        wear(worn = true)
        idle()
        assertTrue("the first stable report is not a selection request", manager.a2dpSelections.isEmpty())
        wear(worn = false, bothOut = true)
        idleFor(EarWearPolicy.OUTPUT_RELEASE_DELAY_MS)
        assertEquals("the production release called the ROM selector", listOf<String?>(null),
            manager.a2dpSelections)
        assertNull(manager.mA2dpActiveDevice)
        assertTrue(manager.mA2dpConnectedDevices.any { it.address == target })
        manager.a2dpSelections.clear()
    }

    private fun replaceControl() {
        support(active = false)
        assertNull(DeviceSupport.lease(target))
        session++
        support(active = true)
        assertEquals(session, DeviceSupport.lease(target)?.session)
    }

    private fun support(active: Boolean, address: String = target) {
        val before = sender.broadcasts.size
        DeviceSupportChannel.publish(sender, address, "A3049", session, active)
        deliverSupportMessages(before)
    }

    private fun deliverSupportMessages(before: Int) {
        val messages = sender.broadcasts.drop(before).filter {
            it.action == DeviceSupportChannel.ACTION && it.`package` == host.packageName
        }
        assertTrue("real support sender must emit a host message", messages.isNotEmpty())
        messages.forEach(host::deliver)
    }

    private fun wear(worn: Boolean, peer: Boolean = false, bothOut: Boolean = false,
        address: String = target, call: Boolean = false): Intent {
        val before = sender.broadcasts.size
        WearRouteState.publish(sender, address, true, worn, peer, bothOut = bothOut, headsetCall = call)
        val intent = sender.broadcasts.drop(before).single {
            it.action == WearRouteState.ACTION && it.`package` == host.packageName
        }
        host.deliver(intent)
        return Intent(intent)
    }

    private fun pauseEnhancements(paused: Boolean) {
        SystemEnhancementGateFixture.setPaused(paused)
        // The fixture supplies the authenticated value; dispatch the production gate's listeners.
        invoke(SystemEnhancementGate, "changed")
    }

    private fun device(address: String): BluetoothDevice =
        BluetoothAdapter.getDefaultAdapter().getRemoteDevice(address)
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun idleFor(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun assertNoPlaybackKeys() {
        assertTrue("route restoration alone must not start or pause a player",
            shadowOf(audio).dispatchedMediaKeyEvents.isEmpty())
    }

    private fun settleGate() {
        repeat(3) {
            (field(SystemEnhancementGate, "worker") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
            idle()
        }
    }

    private fun resetWearHost() {
        (field(WearAudioRouting, "main\$delegate") as Lazy<*>).value.let {
            (it as Handler).removeCallbacksAndMessages(null)
        }
        setField(WearAudioRouting, "installed", false)
        setField(WearAudioRouting, "manager", null)
        setField(WearAudioRouting, "app", java.lang.ref.WeakReference<Context>(null))
        setField(WearAudioRouting, "bound", false)
        setField(WearAudioRouting, "connection", null)
        // Reset the existing policy object between independent tests; test actions never replace it.
        (field(WearAudioRouting, "policy") as WearRoutePolicy).update("", false, false, false)
    }

    private fun supportHandler() = (field(DeviceSupport, "main\$delegate") as Lazy<*>).value as Handler
    @Suppress("UNCHECKED_CAST")
    private fun listeners(owner: Any) = field(owner, "listeners") as MutableCollection<Any>
    private fun field(owner: Any, name: String): Any? = owner.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.get(owner)
    private fun setField(owner: Any, name: String, value: Any?) = owner.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.set(owner, value)
    private fun invoke(owner: Any, name: String) = owner.javaClass.getDeclaredMethod(name)
        .apply { isAccessible = true }.invoke(owner)
}
