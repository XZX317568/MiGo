package me.hyperpods.bridge.service

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.backend.AirPodsBackend
import me.hyperpods.bridge.backend.ProtocolAirPodsBackend
import me.hyperpods.bridge.protocol.ProtocolSession
import me.hyperpods.bridge.protocol.SessionState
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Implementation
import org.robolectric.shadows.ShadowBluetoothAdapter
import org.robolectric.shadow.api.Shadow
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class ManualConnectionServiceReplayTest {
    @Implements(BluetoothAdapter::class)
    class DelayedBondedRead : ShadowBluetoothAdapter() {
        var beforeRead: (() -> Unit)? = null
        @Implementation override fun getBondedDevices(): Set<BluetoothDevice>? {
            beforeRead?.also { beforeRead = null; it() }
            return super.getBondedDevices()
        }
    }

    @Test @Config(shadows = [DelayedBondedRead::class])
    fun anOlderDelayedSelectionCannotReplaceTheNewerAcceptedTarget() {
        SelectionFixture().use { fixture ->
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            Shadow.extract<DelayedBondedRead>(fixture.adapter).beforeRead = {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            val oldResult = AtomicReference<Int>()
            val failure = AtomicReference<Throwable>()
            val oldRequest = Thread {
                try { oldResult.set(fixture.binder.requestConnectDevice(fixture.oldAddress)) }
                catch (error: Throwable) { failure.set(error) }
            }
            try {
                oldRequest.start()
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                assertEquals(AirPodsResult.OK, fixture.binder.requestConnectDevice(fixture.newAddress))
                val acceptedSession = fixture.backend.uiSnapshot().sessionId
                assertEquals(fixture.newAddress, fixture.backend.uiSnapshot().deviceAddress)
                release.countDown()
                oldRequest.join(5_000)
                assertFalse("The old platform query must finish", oldRequest.isAlive)
                failure.get()?.let { throw AssertionError("request failed", it) }

                assertEquals("An old query cannot reselect the previous headset",
                    fixture.newAddress, fixture.backend.uiSnapshot().deviceAddress)
                assertEquals("The newer identity must not be retired again",
                    acceptedSession, fixture.backend.uiSnapshot().sessionId)
                assertEquals("Retirement is not Bluetooth disabled, busy, or success", -11, oldResult.get())
            } finally {
                release.countDown()
                oldRequest.join(5_000)
            }
        }
    }

    @Test @Config(shadows = [DelayedBondedRead::class])
    fun aSelectionAlreadyCommittingFinishesBeforeTheNewerBackendSelectionStarts() {
        SelectionFixture().use { fixture ->
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            fixture.beforeSelection = { address ->
                if (address == fixture.oldAddress) {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
            }
            val oldResult = AtomicReference<Int>()
            val newResult = AtomicReference<Int>()
            val failure = AtomicReference<Throwable>()
            val oldRequest = Thread {
                try { oldResult.set(fixture.binder.requestConnectDevice(fixture.oldAddress)) }
                catch (error: Throwable) { failure.set(error) }
            }
            val newRequest = Thread {
                try { newResult.set(fixture.binder.requestConnectDevice(fixture.newAddress)) }
                catch (error: Throwable) { failure.set(error) }
            }
            try {
                oldRequest.start()
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                newRequest.start()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                fun waitingAtSelectionCommit(): Boolean = newRequest.state == Thread.State.BLOCKED &&
                    newRequest.stackTrace.firstOrNull()?.let {
                        it.fileName == "AirPodsControlService.kt" && it.methodName.endsWith("requestConnectDevice")
                    } == true
                // Candidate B waits at the commit monitor; baseline B instead commits while
                // A is still in its backend. Observe either outcome before allowing A through.
                while (newResult.get() == null && !waitingAtSelectionCommit() &&
                    failure.get() == null && System.nanoTime() < deadline) Thread.sleep(5)
                assertTrue("The second Binder call must reach the commit boundary",
                    newResult.get() != null || waitingAtSelectionCommit())
                release.countDown()
                oldRequest.join(5_000)
                newRequest.join(5_000)
                assertFalse(oldRequest.isAlive)
                assertFalse(newRequest.isAlive)
                failure.get()?.let { throw AssertionError("request failed", it) }
                assertEquals(AirPodsResult.OK, oldResult.get())
                assertEquals(AirPodsResult.OK, newResult.get())
                assertEquals("The newer selection is the final target",
                    fixture.newAddress, fixture.backend.uiSnapshot().deviceAddress)
            } finally {
                release.countDown()
                oldRequest.join(5_000)
                newRequest.join(5_000)
            }
        }
    }

    @Test @Config(shadows = [DelayedBondedRead::class])
    fun aRejectedLaterSelectionKeepsTheCurrentTargetAndEarlierValidRequest() {
        listOf("permission", "invalid address", "no longer paired", "unsupported backend").forEach { rejection ->
            SelectionFixture().use { fixture ->
                assertEquals(AirPodsResult.OK, fixture.binder.requestConnectDevice(fixture.newAddress))
                val currentSession = fixture.backend.uiSnapshot().sessionId
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                Shadow.extract<DelayedBondedRead>(fixture.adapter).beforeRead = {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
                val oldResult = AtomicReference<Int>()
                val failure = AtomicReference<Throwable>()
                val oldRequest = Thread {
                    try { oldResult.set(fixture.binder.requestConnectDevice(fixture.oldAddress)) }
                    catch (error: Throwable) { failure.set(error) }
                }
                try {
                    oldRequest.start()
                    assertTrue(entered.await(5, TimeUnit.SECONDS))
                    when (rejection) {
                        "permission" -> {
                            shadowOf(fixture.app).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)
                            try { assertEquals(AirPodsResult.ERR_PERMISSION,
                                fixture.binder.requestConnectDevice(fixture.newAddress)) }
                            finally { shadowOf(fixture.app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT) }
                        }
                        "invalid address" -> assertEquals(AirPodsResult.ERR_INVALID_ARG,
                            fixture.binder.requestConnectDevice("not a Bluetooth address"))
                        "no longer paired" -> assertEquals(AirPodsResult.ERR_NOT_CONNECTED,
                            fixture.binder.requestConnectDevice("AA:BB:CC:DD:EE:03"))
                        else -> {
                            fixture.selectionResult = { address ->
                                AirPodsResult.ERR_UNSUPPORTED.takeIf { address == fixture.newAddress }
                            }
                            assertEquals(AirPodsResult.ERR_UNSUPPORTED,
                                fixture.binder.requestConnectDevice(fixture.newAddress))
                        }
                    }
                    assertEquals("$rejection cannot replace the current target",
                        fixture.newAddress, fixture.backend.uiSnapshot().deviceAddress)
                    assertEquals("$rejection cannot retire the current control session",
                        currentSession, fixture.backend.uiSnapshot().sessionId)
                    release.countDown()
                    oldRequest.join(5_000)
                    assertFalse(oldRequest.isAlive)
                    failure.get()?.let { throw AssertionError(rejection, it) }
                    assertEquals("$rejection cannot steal a pending valid selection",
                        AirPodsResult.OK, oldResult.get())
                    assertEquals(fixture.oldAddress, fixture.backend.uiSnapshot().deviceAddress)
                } finally {
                    release.countDown()
                    oldRequest.join(5_000)
                }
            }
        }
    }

    private class SelectionFixture : AutoCloseable {
        val service = Robolectric.buildService(AirPodsControlService::class.java).get()
        val app = RuntimeEnvironment.getApplication()
        val adapter = service.getSystemService(BluetoothManager::class.java).adapter
        val oldAddress = "AA:BB:CC:DD:EE:01"
        val newAddress = "AA:BB:CC:DD:EE:02"
        val backend = ProtocolAirPodsBackend(app)
        var beforeSelection: (String) -> Unit = {}
        var selectionResult: (String) -> Int? = { null }
        val session = ProtocolAirPodsBackend::class.java.getDeclaredField("session").let {
            it.isAccessible = true; it.get(backend) as ProtocolSession
        }
        val state = ProtocolSession::class.java.getDeclaredField("state").let {
            it.isAccessible = true; it.get(session) as SessionState
        }
        private val forwarding = Proxy.newProxyInstance(AirPodsBackend::class.java.classLoader,
            arrayOf(AirPodsBackend::class.java)) handler@{ _, method, args ->
                if (method.name == "requestConnectDevice") {
                    val address = args!![0] as String
                    beforeSelection(address)
                    selectionResult(address)?.let { return@handler it }
                }
                method.invoke(backend, *(args ?: emptyArray()))
            } as AirPodsBackend
        private val gate = BackendLifecycleGate({ forwarding }, {}, { it.onStop() })
        val binder = service.javaClass.getDeclaredField("binder").let {
            it.isAccessible = true; it.get(service) as IAirPodsControl
        }

        init {
            shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
            shadowOf(adapter).setEnabled(true)
            shadowOf(adapter).setBondedDevices(setOf(adapter.getRemoteDevice(oldAddress), adapter.getRemoteDevice(newAddress)))
            // Represent an existing worker without launching real radio I/O. Both Binder requests,
            // protocol target mutations, session retirement and published snapshots remain real.
            state.running.set(true)
            service.javaClass.getDeclaredField("backendHolder").apply { isAccessible = true; set(service, gate) }
        }

        override fun close() = gate.close()
    }

    @Test fun pairedConnectionAndSelectionRequireNeitherScanningNorActiveEnhancements() {
        val service = Robolectric.buildService(AirPodsControlService::class.java).get()
        val app = RuntimeEnvironment.getApplication()
        val adapter = service.getSystemService(BluetoothManager::class.java).adapter
        val address = "AA:BB:CC:DD:EE:01"
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_SCAN)
        shadowOf(adapter).setEnabled(true)
        shadowOf(adapter).setBondedDevices(setOf(adapter.getRemoteDevice(address)))
        val requests = mutableListOf<String>()
        val backend = Proxy.newProxyInstance(AirPodsBackend::class.java.classLoader,
            arrayOf(AirPodsBackend::class.java)) { _, method, args ->
            when (method.name) {
                "requestConnect" -> { requests += "automatic"; AirPodsResult.ERR_BUSY }
                "requestConnectDevice" -> { requests += args!![0] as String; AirPodsResult.ERR_BUSY }
                else -> throw AssertionError("unexpected backend call: ${method.name}")
            }
        } as AirPodsBackend
        val gate = BackendLifecycleGate({ backend }, {}, {})
        service.javaClass.getDeclaredField("backendHolder").apply { isAccessible = true; set(service, gate) }
        val binder = service.javaClass.getDeclaredField("binder").let {
            it.isAccessible = true; it.get(service) as IAirPodsControl
        }
        val access = app.getSharedPreferences("entitlement", 0)
        val exposed = app.getSharedPreferences("hyperpods_session", 0)
        try {
            access.edit().clear().commit()
            exposed.edit().putBoolean(me.hyperpods.bridge.ModuleContract.ENHANCEMENTS_PAUSED_KEY, false).commit()
            assertEquals(AirPodsResult.ERR_BUSY, binder.requestConnect())
            assertEquals(AirPodsResult.ERR_BUSY, binder.requestConnectDevice(address))
            access.edit().putLong("honor_pledged_at", 1L).commit()
            exposed.edit().putBoolean(me.hyperpods.bridge.ModuleContract.ENHANCEMENTS_PAUSED_KEY, true).commit()
            assertEquals(AirPodsResult.ERR_BUSY, binder.requestConnect())
            assertEquals(AirPodsResult.ERR_BUSY, binder.requestConnectDevice(address))
            assertEquals(listOf("automatic", address, "automatic", address), requests)
        } finally {
            access.edit().clear().commit()
            exposed.edit().clear().commit()
            gate.close()
        }
    }

    @Test fun binderValidatesSelectionBeforeForwardingExactAddressForModelVerification() {
        val service = Robolectric.buildService(AirPodsControlService::class.java).get()
        val app = RuntimeEnvironment.getApplication()
        val adapter = service.getSystemService(BluetoothManager::class.java).adapter
        val address = "AA:BB:CC:DD:EE:01"
        val other = "AA:BB:CC:DD:EE:02"
        shadowOf(adapter).setEnabled(true)
        shadowOf(adapter).setBondedDevices(setOf(adapter.getRemoteDevice(address)))
        var starts = 0
        val requests = mutableListOf<String>()
        val backend = Proxy.newProxyInstance(AirPodsBackend::class.java.classLoader,
            arrayOf(AirPodsBackend::class.java)) { _, method, args ->
            when (method.name) {
                "requestConnectDevice" -> { requests += args!![0] as String; AirPodsResult.ERR_BUSY }
                else -> throw AssertionError("unexpected backend call: ${method.name}")
            }
        } as AirPodsBackend
        val gate = BackendLifecycleGate({ backend }, { starts++ }, {})
        service.javaClass.getDeclaredField("backendHolder").apply { isAccessible = true; set(service, gate) }
        val binder = service.javaClass.getDeclaredField("binder").let {
            it.isAccessible = true; it.get(service) as IAirPodsControl
        }
        shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        assertEquals(AirPodsResult.ERR_PERMISSION, binder.requestConnectDevice(address))
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        assertEquals(AirPodsResult.ERR_INVALID_ARG, binder.requestConnectDevice("AirPods"))
        assertEquals(AirPodsResult.ERR_NOT_CONNECTED, binder.requestConnectDevice(other))
        shadowOf(adapter).setEnabled(false)
        assertEquals(AirPodsResult.ERR_NOT_READY, binder.requestConnectDevice(address))
        assertEquals(0, starts)
        shadowOf(adapter).setEnabled(true)
        assertEquals(AirPodsResult.ERR_BUSY, binder.requestConnectDevice(" aa:bb:cc:dd:ee:01 "))
        assertEquals(listOf(address), requests)
        assertEquals(1, starts)
        gate.close()
    }
}
