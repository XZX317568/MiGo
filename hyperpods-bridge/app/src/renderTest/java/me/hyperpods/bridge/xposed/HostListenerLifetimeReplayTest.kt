package me.hyperpods.bridge.xposed

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.protocol.DeviceSupportChannel
import me.hyperpods.bridge.service.PeerIslandPublisher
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

/** Real host installation entry points, with only receiver registration failure injected. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class HostListenerLifetimeReplayTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val gateWorker: ExecutorService get() =
        field(SystemEnhancementGate, "worker") as ExecutorService

    private class HostContext(base: Context, private val failingAction: String) : ContextWrapper(base) {
        var failures = 3
        val attempts = mutableMapOf<String, Int>()
        val registrations = mutableListOf<String>()
        override fun getApplicationContext(): Context = this
        override fun getPackageName() = PeerIslandPublisher.NOTIFICATION_HOST
        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter,
            permission: String?, scheduler: Handler?, flags: Int): Intent? {
            val action = filter.getAction(0)
            attempts[action] = (attempts[action] ?: 0) + 1
            if (action == failingAction && failures-- > 0)
                throw SecurityException("temporary receiver registration failure")
            registrations += action
            return null
        }
        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter,
            permission: String?, scheduler: Handler?): Intent? =
            registerReceiver(receiver, filter, permission, scheduler, 0)
    }

    class HostObject(@JvmField val mContext: Context)

    @Before fun setUp() {
        settle()
        for ((name, value) in mapOf("app" to null, "lastRead" to -1L, "reading" to false,
            "readAgain" to false, "receiverRegistered" to false, "observerRegistered" to false)) {
            setField(SystemEnhancementGate, name, value)
        }
        listeners(SystemEnhancementGate).clear()
        SystemEnhancementGateFixture.enable(app)
        settle()
        SupportLeaseFixture.resetHost()
        setField(DeviceSupport, "installed", false)
        setField(DeviceSupport, "lastActive", null)
        setField(DeviceSupport, "lastIdentities", emptyMap<String, String>())
        listeners(DeviceSupport).clear()
        (field(DeviceSupport, "main\$delegate") as Lazy<*>).value.let { handler ->
            (handler as Handler).removeCallbacks(field(DeviceSupport, "expiry") as Runnable)
        }
        resetIsland()
        PeerIslandSettingFixture.install(app)
    }

    @After fun tearDown() {
        settle()
        listeners(DeviceSupport).clear()
        listeners(SystemEnhancementGate).clear()
        setField(DeviceSupport, "installed", false)
        resetIsland()
    }

    private fun setPausedAndNotify(paused: Boolean) {
        SystemEnhancementGateFixture.setPaused(paused)
        SystemEnhancementGate::class.java.getDeclaredMethod("changed").apply { isAccessible = true }
            .invoke(SystemEnhancementGate)
    }

    @Test fun supportRegistrationRetriesDoNotMultiplyGateNotifications() {
        val host = HostContext(app, DeviceSupportChannel.ACTION)
        val pauseBefore = listeners(SystemEnhancementGate).size
        repeat(3) {
            assertRegistrationFailure { DeviceSupport.install(host) }
            settle()
        }
        DeviceSupport.install(host)
        settle()
        repeat(20) { DeviceSupport.install(host) }
        assertEquals(4, host.attempts[DeviceSupportChannel.ACTION])
        assertEquals(1, host.registrations.count { it == DeviceSupportChannel.ACTION })

        var changes = 0
        val remove = DeviceSupport.onChanged { changes++ }
        setPausedAndNotify(true)
        assertEquals("one effective access edge must notify the host once", 1, changes)
        assertEquals(pauseBefore + 1, listeners(SystemEnhancementGate).size)
        setPausedAndNotify(false)
        assertEquals(2, changes)
        remove()
    }

    @Test fun islandAttachmentRetriesRetainOnePairOfObserversAndStillRecover() {
        val host = HostContext(app, PeerIslandPublisher.ACTION)
        DeviceSupport.install(host)
        settle()
        val pauseBefore = listeners(SystemEnhancementGate).size
        val supportBefore = listeners(DeviceSupport).size
        repeat(3) { assertRegistrationFailure { attach(host) } }
        attach(host)
        repeat(20) { attach(host) }
        assertEquals(4, host.attempts[PeerIslandPublisher.ACTION])
        assertEquals(1, host.registrations.count { it == PeerIslandPublisher.ACTION })
        assertEquals("failed constructors must not retain support observers",
            supportBefore + 1, listeners(DeviceSupport).size)
        assertTrue(listeners(SystemEnhancementGate).size <= pauseBefore + 1)

        val lease = SupportLeaseFixture.grant("AA:BB:CC:DD:EE:FF", 41)
        setField(NativePeerIsland, "currentKey", "${lease.address}/${lease.session}/1")
        setField(NativePeerIsland, "support", lease)
        setPausedAndNotify(true)
        assertEquals("", field(NativePeerIsland, "currentKey"))
        assertNull(field(NativePeerIsland, "support"))
    }

    private fun attach(context: Context) {
        NativePeerIsland::class.java.getDeclaredMethod("attach", Any::class.java).apply {
            isAccessible = true
        }.invoke(NativePeerIsland, HostObject(context))
    }

    private fun assertRegistrationFailure(action: () -> Unit) {
        val failure = runCatching(action).exceptionOrNull()
        val cause = if (failure is InvocationTargetException) failure.targetException else failure
        assertTrue("expected injected receiver registration failure, got $cause", cause is SecurityException)
    }

    private fun settle() {
        repeat(3) {
            gateWorker.submit {}.get(5, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun resetIsland() {
        PeerIslandSettingFixture.resetHost()
        setField(NativePeerIsland, "registered", false)
        setField(NativePeerIsland, "currentKey", "")
        setField(NativePeerIsland, "support", null)
        setField(NativePeerIsland, "lastMessage", 0L)
    }

    @Suppress("UNCHECKED_CAST")
    private fun listeners(owner: Any) = field(owner, "listeners") as MutableCollection<() -> Unit>
    private fun field(owner: Any, name: String) =
        owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner)
    private fun setField(owner: Any, name: String, value: Any?) =
        owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(owner, value)
}
