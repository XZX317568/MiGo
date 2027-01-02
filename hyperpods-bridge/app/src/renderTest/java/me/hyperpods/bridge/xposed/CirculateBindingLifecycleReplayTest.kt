package me.hyperpods.bridge.xposed

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import me.hyperpods.bridge.IAirPodsCallback
import me.hyperpods.bridge.IAirPodsControl
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/** The framework reports a permanently dead binding when the bound package is replaced. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class CirculateBindingLifecycleReplayTest {
    private val component = ComponentName("me.hyperpods.bridge", "me.hyperpods.bridge.service.AirPodsControlService")
    private class Host(base: Context) : ContextWrapper(base) {
        val binds = mutableListOf<ServiceConnection>()
        val unbinds = mutableListOf<ServiceConnection>()
        /**
         * Runs while `bindService` is still on the stack, i.e. before it returns to production.
         * The system can deliver `onBindingDied` / `onNullBinding` in exactly that window.
         */
        var beforeReturn: ((ServiceConnection) -> Unit)? = null
        // Production binds with the application context so a Service-hosted card cannot hold an
        // Activity. This recording wrapper *is* the application context, so that stays observable.
        override fun getApplicationContext(): Context = this
        override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int): Boolean {
            binds += connection
            beforeReturn?.invoke(connection)
            return true
        }
        override fun unbindService(connection: ServiceConnection) { unbinds += connection }
    }
    private class Control : IAirPodsControl.Default() {
        private val binder = Binder().apply { attachInterface(this@Control, "me.hyperpods.bridge.IAirPodsControl") }
        var registrations = 0
        /** Runs inside `registerCallback`, so it can interleave a retirement with a live call. */
        var onRegister: (() -> Unit)? = null
        override fun asBinder(): IBinder = binder
        override fun registerCallback(callback: IAirPodsCallback?) {
            registrations++
            onRegister?.let { onRegister = null; it() }
        }
    }
    private fun ensure(host: Context) = ReflectionHelpers.callInstanceMethod<Unit>(
        CirculateInjector, "ensureControl", ClassParameter.from(Context::class.java, host))
    private fun control(): IAirPodsControl? = ReflectionHelpers.getField(CirculateInjector, "control")
    private var originalDispatch: ((Runnable) -> Boolean)? = null
    private fun drain() = shadowOf(Looper.getMainLooper()).idle()

    @Before fun reset() {
        if (originalDispatch == null) originalDispatch = ReflectionHelpers.getField(CirculateInjector, "binderDispatch")
        ReflectionHelpers.setField(CirculateInjector, "binderDispatch", { task: Runnable ->
            Handler(Looper.getMainLooper()).post {
                Thread(task, "replay-hub-registration").apply { start(); join(5_000); check(!isAlive) }
            }; true
        })
        ReflectionHelpers.getField<Handler>(CirculateInjector, "handler").removeCallbacksAndMessages(null)
        ReflectionHelpers.setField(CirculateInjector, "control", null)
        ReflectionHelpers.getField<AtomicBoolean>(CirculateInjector, "binding").set(false)
        ReflectionHelpers.setField(CirculateInjector, "pushRegistered", false)
        ReflectionHelpers.setField(CirculateInjector, "callbackRegisteredOn", null)
        // The per-registration holder is new state; a leftover one would mask a missing rebind.
        ReflectionHelpers.setField(CirculateInjector, "activeBinding", null)
    }
    @After fun cleanup() { reset(); ReflectionHelpers.setField(CirculateInjector, "binderDispatch", originalDispatch) }

    @Test fun ordinaryConnectionStillRegistersPushAndAvoidsDuplicateBinding() {
        val host = Host(RuntimeEnvironment.getApplication())
        val api = Control()
        ensure(host)
        host.binds.single().onServiceConnected(component, api.asBinder())
        drain()
        ensure(host)
        assertSame(api, control())
        assertEquals(1, api.registrations)
        assertEquals(1, host.binds.size)
    }

    @Test fun packageReplacementRetiresTheDeadBindingAndNextUseConnectsAgain() {
        val host = Host(RuntimeEnvironment.getApplication())
        val old = Control()
        ensure(host)
        val connection = host.binds.single()
        connection.onServiceConnected(component, old.asBinder())
        drain()
        assertSame(old, control())
        // Unlike onServiceDisconnected, this callback will never reconnect by itself.
        connection.onBindingDied(component)
        assertNull("a permanently dead binding must not remain the hub control", control())
        assertFalse(ReflectionHelpers.getField(CirculateInjector, "pushRegistered"))
        assertEquals(listOf(connection), host.unbinds)
        ensure(host)
        assertEquals("next use must create a fresh service binding", 2, host.binds.size)
        val current = Control()
        host.binds.last().onServiceConnected(component, current.asBinder())
        drain()
        assertSame(current, control())
        assertEquals(1, current.registrations)
        // A delayed callback belonging to the retired registration cannot replace the new control.
        connection.onServiceConnected(component, old.asBinder())
        drain()
        assertSame(current, control())
        // Nor can its late death tear the new registration down.
        connection.onBindingDied(component)
        connection.onServiceDisconnected(component)
        assertSame(current, control())
        assertEquals(1, host.unbinds.size)
    }

    @Test fun ordinaryDisconnectKeepsTheRegistrationAndTheSystemReconnectsOnIt() {
        val host = Host(RuntimeEnvironment.getApplication())
        val api = Control()
        ensure(host)
        val connection = host.binds.single()
        connection.onServiceConnected(component, api.asBinder())
        drain()
        connection.onServiceDisconnected(component)
        assertNull(control())
        assertFalse(ReflectionHelpers.getField(CirculateInjector, "pushRegistered"))
        assertNull(ReflectionHelpers.getField<IAirPodsControl>(CirculateInjector, "callbackRegisteredOn"))
        // A service-crash disconnect is repaired by the system, so it must not be proactively unbound.
        assertTrue(host.unbinds.isEmpty())
        assertEquals("a disconnect alone never rebinds", 1, host.binds.size)
        // The 4s watchdog of the *first* request must not tear down a registration the system is
        // still holding: the connection had already delivered a callback, so it is not "stalled".
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(4_500))
        assertTrue(host.unbinds.isEmpty())
        ensure(host)
        assertEquals("a still-valid registration is reused instead of bound again", 1, host.binds.size)
        // The system reconnects through the very same ServiceConnection.
        val recovered = Control()
        connection.onServiceConnected(component, recovered.asBinder())
        drain()
        assertSame(recovered, control())
        assertEquals(1, recovered.registrations)
        assertTrue(ReflectionHelpers.getField(CirculateInjector, "pushRegistered"))
    }

    @Test fun bindingRetiredBeforeBindServiceReturnsIsUnboundExactlyOnceAndCanBeRebuilt() {
        val host = Host(RuntimeEnvironment.getApplication())
        // The framework can retire the binding while bindService is still on the stack, i.e. before
        // production learns that a registration now exists in the system.
        host.beforeReturn = { connection -> connection.onBindingDied(component) }
        ensure(host)
        assertEquals(1, host.binds.size)
        assertEquals("the return path claims the cleanup exactly once", listOf(host.binds.single()), host.unbinds)
        assertNull(control())
        assertFalse(ReflectionHelpers.getField<AtomicBoolean>(CirculateInjector, "binding").get())
        assertNull(ReflectionHelpers.getField<Any>(CirculateInjector, "activeBinding"))
        host.beforeReturn = null
        ensure(host)
        assertEquals("no leftover registration may block a fresh bind", 2, host.binds.size)
        val api = Control()
        host.binds.last().onServiceConnected(component, api.asBinder())
        drain()
        assertSame(api, control())
        assertEquals(1, api.registrations)
        assertEquals("the interleaved retirement never unbinds twice", 1, host.unbinds.size)
    }

    @Test fun pushRegistrationResultCannotOverwriteAChannelEstablishedWhileItRan() {
        val host = Host(RuntimeEnvironment.getApplication())
        val old = Control()
        val fresh = Control()
        ensure(host)
        val connection = host.binds.single()
        // registerCallback is a Binder call: the host can lose and rebuild the registration while
        // it is still on the stack. The stale result must not land on the new channel.
        old.onRegister = {
            Handler(Looper.getMainLooper()).post {
                connection.onBindingDied(component)
                ensure(host)
                host.binds.last().onServiceConnected(component, fresh.asBinder())
                drain()
            }
        }
        connection.onServiceConnected(component, old.asBinder())
        drain()
        assertSame(fresh, control())
        assertSame(fresh, ReflectionHelpers.getField<IAirPodsControl>(CirculateInjector, "callbackRegisteredOn"))
        assertTrue(ReflectionHelpers.getField(CirculateInjector, "pushRegistered"))
        assertEquals(1, fresh.registrations)
        assertEquals(1, old.registrations)
    }

    @Test fun emptyBinderRetiresTheRegistrationSoTheNextUseCanBindARealOne() {
        val host = Host(RuntimeEnvironment.getApplication())
        ensure(host)
        val connection = host.binds.single()
        connection.onServiceConnected(component, null)
        drain()
        assertNull(control())
        assertFalse(ReflectionHelpers.getField<AtomicBoolean>(CirculateInjector, "binding").get())
        assertEquals(listOf(connection), host.unbinds)
        ensure(host)
        assertEquals(2, host.binds.size)
        val api = Control()
        host.binds.last().onServiceConnected(component, api.asBinder())
        drain()
        assertSame(api, control())
        assertEquals(1, api.registrations)
    }

    @Test fun bindingThatNeverConnectsIsRetiredByTheTimeoutAndCanBindAgain() {
        val host = Host(RuntimeEnvironment.getApplication())
        ensure(host)
        val stalled = host.binds.single()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(4_500))
        assertNull(control())
        assertFalse(ReflectionHelpers.getField<AtomicBoolean>(CirculateInjector, "binding").get())
        assertEquals(listOf(stalled), host.unbinds)
        ensure(host)
        assertEquals(2, host.binds.size)
        val api = Control()
        host.binds.last().onServiceConnected(component, api.asBinder())
        drain()
        assertSame(api, control())
        // The stalled registration's late callback cannot install itself over the fresh one.
        val late = Control()
        stalled.onServiceConnected(component, late.asBinder())
        drain()
        assertSame(api, control())
        assertEquals(0, late.registrations)
        assertEquals(1, api.registrations)
    }
}
