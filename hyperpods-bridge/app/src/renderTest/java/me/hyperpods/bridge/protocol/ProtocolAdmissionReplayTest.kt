package me.hyperpods.bridge.protocol

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.Intent
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.R
import me.hyperpods.bridge.protocol.bluetooth.AACPManager
import me.hyperpods.bridge.protocol.bluetooth.BluetoothConnectionManager
import me.hyperpods.bridge.service.EnhancementAccess
import me.hyperpods.bridge.service.SystemEnhancementPreferences
import org.junit.Assert.*
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Implementation
import org.robolectric.shadows.ShadowBluetoothSocket
import org.robolectric.shadows.ShadowBluetoothDevice
import org.robolectric.shadow.api.Shadow
import java.io.ByteArrayInputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.InputStream
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.robolectric.shadows.ShadowSystemClock

/** The production owner and its callbacks, with only socket I/O and worker scheduling recorded. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = ProtocolAdmissionReplayTest.SupportFailureApplication::class)
@LooperMode(LooperMode.Mode.PAUSED)
class ProtocolAdmissionReplayTest {
    private val fixtures = mutableListOf<Fixture>()

    @Implements(BluetoothSocket::class)
    class ReturningSocket : ShadowBluetoothSocket() {
        var beforeConnected: (() -> Boolean)? = null
        @Implementation override fun isConnected(): Boolean {
            val callback = beforeConnected ?: return super.isConnected()
            beforeConnected = null
            return callback()
        }
    }

    @Implements(BluetoothDevice::class)
    class ReturningDevice : ShadowBluetoothDevice() {
        var beforeConnected: (() -> Boolean)? = null
        var beforeBondState: (() -> Int)? = null
        @Implementation override fun isConnected(): Boolean {
            val callback = beforeConnected ?: return super.isConnected()
            beforeConnected = null
            return callback()
        }
        @Implementation override fun getBondState(): Int {
            val callback = beforeBondState ?: return super.getBondState()
            beforeBondState = null
            return callback()
        }
    }

    @Implements(BluetoothAdapter::class)
    class DiscoveryAdapter : org.robolectric.shadows.ShadowBluetoothAdapter() {
        var failEnabled = false
        var failBonds = false
        var observed: (() -> Unit)? = null
        @Implementation override fun isEnabled(): Boolean {
            if (failEnabled) { observed?.invoke(); throw IllegalStateException("Bluetooth state unreadable") }
            return super.isEnabled()
        }
        @Implementation override fun getBondedDevices(): Set<BluetoothDevice>? {
            observed?.invoke()
            if (failBonds) throw IllegalStateException("paired devices unreadable")
            return super.getBondedDevices()
        }
    }

    open class SupportFailureApplication : Application() {
        var rejectSupport = false
        var beforeFailure: (() -> Unit)? = null
        @Volatile var afterRejectedSetRead: (() -> Unit)? = null
        override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
            val actual = super.getSharedPreferences(name, mode)
            if (name != "hyperpods_session") return actual
            return object : android.content.SharedPreferences by actual {
                override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? {
                    val result = actual.getStringSet(key, defValues)
                    if (key == "unsupported_device_addresses_v2") afterRejectedSetRead?.invoke()
                    return result
                }
            }
        }
        override fun sendBroadcast(intent: Intent) {
            if (rejectSupport && intent.action == DeviceSupportChannel.ACTION) {
                val action = beforeFailure
                beforeFailure = null
                action?.invoke()
                throw SecurityException("support publication unavailable")
            }
            super.sendBroadcast(intent)
        }
    }

    @After fun cleanup() {
        fixtures.forEach { it.close() }
        BluetoothConnectionManager.aacpSocket = null
    }

    private inner class Fixture(addressOverride: String? = null) {
        val context: Context = RuntimeEnvironment.getApplication().also {
            me.hyperpods.bridge.SystemHostFixture.install(it, "com.android.bluetooth")
        }
        val session = ProtocolSession(context)
        val state = field(session, "state") as SessionState
        val address = addressOverride ?: "AA:BB:CC:DD:EE:%02X".format(++fixtureNumber)
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(address)
        val sink = PipedInputStream(65_536)
        val output = PipedOutputStream(sink)
        val socket = Shadow.newInstanceOf(BluetoothSocket::class.java).also {
            Shadows.shadowOf(it).setOutputStream(output)
            it.connect()
        }
        val jobs = ConcurrentHashMap<String, () -> Unit>()
        val writes = mutableListOf<String>()
        val delays = mutableListOf<Long>()
        var rejectNotifications = false
        var physicalAdmissionWrites = false
        var createFailure: Exception? = null
        var connectFailure: java.io.IOException? = null
        var nextSocket: BluetoothSocket? = null
        var beforeConnect: (() -> Unit)? = null
        var afterConnect: (() -> Unit)? = null
        var readerInput: InputStream = ByteArrayInputStream(byteArrayOf())
        var onLaunch: (String) -> Unit = {}
        var onSleep: (Long) -> Unit = {}
        @Suppress("UNCHECKED_CAST")
        val host = field(call(session, "createTransport")!!, "host") as SessionTransportHost<BluetoothSocket>
        val transport = AacpSessionTransport(state.pendingControls,
            object : SessionSocketIo<BluetoothSocket> {
                override fun create(adapter: BluetoothAdapter, device: BluetoothDevice): BluetoothSocket {
                    createFailure?.let { throw it }
                    return nextSocket ?: error("radio not used")
                }
                override fun connect(socket: BluetoothSocket) {
                    beforeConnect?.invoke()
                    connectFailure?.let { throw it }
                    socket.connect()
                    afterConnect?.invoke()
                }
                override fun input(socket: BluetoothSocket) = readerInput
                override fun close(socket: BluetoothSocket) { socket.close() }
                override fun publish(socket: BluetoothSocket?) { BluetoothConnectionManager.aacpSocket = socket }
            }, object : SessionHandshakeWire {
                override fun bind(socket: Any, isCurrent: () -> Boolean): SessionHandshakeWire =
                    if (physicalAdmissionWrites) AacpHandshakeWire(field(session, "aacp") as AACPManager)
                        .bind(socket, isCurrent) else this
                private fun write(name: String): Boolean { writes += name; return true }
                override fun handshake() = write("handshake")
                override fun featureFlags() = write("flags")
                override fun notifications(): Boolean { write("notifications"); return !rejectNotifications }
                override fun proximity(bothKeys: Boolean) = write(if (bothKeys) "keys-both" else "keys-irk")
                override fun unknownPacket() { write("unknown") }
                override fun claim() = write("owns")
                override fun disconnected() {}
            }, host, launch = { name, action ->
                jobs[name] = action; onLaunch(name); Thread({}, name)
            }, sleep = { delays += it; onSleep(it) })

        init {
            fixtures += this
            ProtocolSession::class.java.getDeclaredField("transport\$delegate").apply { isAccessible = true }
                .set(session, lazyOf(transport))
            state.running.set(true); state.connected = true; state.advanceControlSession()
            state.airPodsDevice = device; state.selectedAddress = address; state.multiDeviceEnabled = true
            state.systemLinkObservation = true
            transport.admit(socket)
        }

        fun close() {
            val app = context as SupportFailureApplication
            app.rejectSupport = false
            app.beforeFailure = null
            app.afterRejectedSetRead = null
            session.stop()
            output.close(); sink.close()
        }

        fun information(model: String, name: String = "AirPods", source: BluetoothSocket = socket) =
            packet(informationPacket(name, model, listOf("Apple", "", "8A123", "", "", "", "", "", "")), source)
        fun informationPacket(name: String, model: String = "A3049",
                              metadata: List<String> = listOf("Apple", "serial", "8A123")): ByteArray =
            byteArrayOf(4, 0, 4, 0, 0x1d, 0, 1, 0) +
                (listOf("descriptor", name, model) + metadata)
                    .joinToString("\u0000", postfix = "\u0000").encodeToByteArray()
        fun packet(bytes: ByteArray, source: BluetoothSocket = socket, id: Long = state.controlSessionId) =
            host.onPacket(source, id, bytes)
        fun strength(value: Int) = packet(byteArrayOf(4, 0, 4, 0, 9, 0, 0x2e, value.toByte(), 0, 0, 0))
        fun mode(value: Int) = packet(byteArrayOf(4, 0, 4, 0, 9, 0, 0x0d, (value + 1).toByte(), 0, 0, 0))
        fun recordControlPackets(rejectPacket: Int = 0): MutableList<ByteArray> {
            val packets = mutableListOf<ByteArray>()
            val expectedSession = state.controlSessionId
            Shadows.shadowOf(socket).setOutputStream(object : PipedOutputStream() {
                override fun write(value: Int) = error("bulk write expected")
                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                    assertFalse("physical writes must not hold the session monitor", Thread.holdsLock(state.pendingControls))
                    assertEquals(expectedSession, state.controlSessionId)
                    packets += bytes.copyOfRange(offset, offset + length)
                    if (packets.size == rejectPacket) throw java.io.IOException("recorded write refusal")
                }
            })
            return packets
        }
        fun handshake() { transport.startHandshake(socket, state.controlSessionId); jobs.getValue("HyperPods-handshake")() }
        fun deadline() { call(session, "startIdentityDeadline", socket, state.controlSessionId) }
        fun runDeadline() = jobs.getValue("HyperPods-model-deadline")()
        fun snapshot() = session.uiSnapshot()
        fun battery() = packet(byteArrayOf(4, 0, 4, 0, 4, 0, 3,
            4, 0, 50, 2, 0, 2, 0, 75, 2, 0, 8, 0, 20, 2, 0))
        fun retireProbe() = call(session, "retireFinishedBatteryProbe", android.os.SystemClock.elapsedRealtime()) as Boolean
        fun completeProbe() {
            state.settings.earDetection = false
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(1))
            assertTrue(state.connectionPolicy.requestProbe(android.os.SystemClock.elapsedRealtime()))
            battery()
            assertTrue(retireProbe())
        }
        fun reservation() = field(session, "connectionReservation") as DeviceSupportChannel.ConnectionReservationToken?
        fun preparePhysicalConnect(verified: Boolean = true): BluetoothSocket {
            call(session, "closeSocket")
            Shadows.shadowOf(context as Application).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
            Shadows.shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
            Shadows.shadowOf(device).setBondState(BluetoothDevice.BOND_BONDED)
            state.localMac = "00:11:22:33:44:55"
            if (verified) context.getSharedPreferences(DeviceSupportChannel.PREFS, 0)
                .edit().putString(address, "A3049").commit()
            return Shadow.newInstanceOf(BluetoothSocket::class.java).also {
                Shadows.shadowOf(it).setOutputStream(output)
                nextSocket = it
            }
        }
        fun connectPrepared() {
            val attempt = ConnectionAttempt(state.controlSessionId, address)
            val failure = AtomicReference<Throwable?>()
            val worker = Thread({
                try { call(session, "connectDevice", device, attempt) }
                catch (error: Throwable) { failure.set(error) }
            }, "recorded-reservation-connect").apply { isDaemon = true }
            worker.start()
            worker.join(5_000)
            assertFalse("the actual connection worker completes", worker.isAlive)
            failure.get()?.let { throw AssertionError("recorded reservation connection failed", it) }
        }
        fun reconnectAndConfirm(): BluetoothSocket {
            call(session, "closeSocket")
            Shadows.shadowOf(context as Application).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
            Shadows.shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
            Shadows.shadowOf(device).setBondState(BluetoothDevice.BOND_BONDED)
            state.localMac = "00:11:22:33:44:55"
            val replacement = Shadow.newInstanceOf(BluetoothSocket::class.java).also {
                Shadows.shadowOf(it).setOutputStream(output)
            }
            nextSocket = replacement
            call(session, "connectDevice", device, ConnectionAttempt(state.controlSessionId, address))
            assertSame("The real connection owner admits the replacement", replacement, transport.socket)
            information("A3049", "Reconnected AirPods", source = replacement)
            jobs.getValue("HyperPods-handshake")()
            assertTrue(session.confirmedControlReady)
            return replacement
        }
    }

    @Test fun verifiedReconnectReservesBeforeSocketIoWithoutAdmittingControlsOrPresentation() {
        val f = Fixture()
        val replacement = f.preparePhysicalConnect()
        var physicalConnects = 0
        f.beforeConnect = {
            physicalConnects++
            assertNotNull("reservation precedes the actual BluetoothSocket.connect", f.reservation())
            assertNull("temporary ownership never becomes a support lease", DeviceSupportChannel.token(f.address))
            assertFalse(f.session.confirmedControlReady)
            assertFalse(f.snapshot().connected)
            assertTrue(f.writes.isEmpty())
            assertEquals(AirPodsResult.ERR_NOT_CONNECTED, f.session.setNoiseMode(NoiseMode.ADAPTIVE))
        }

        f.connectPrepared()

        assertEquals(1, physicalConnects)
        assertSame(replacement, f.transport.socket)
        assertNotNull("physical admission keeps the bounded reservation until identity", f.reservation())
        assertNull(DeviceSupportChannel.token(f.address))
        assertFalse(f.snapshot().connected)
        f.jobs.getValue("HyperPods-handshake")()
        assertNotNull("handshake alone cannot consume identity protection", f.reservation())
        assertNull(DeviceSupportChannel.token(f.address))
        assertFalse(f.writes.contains("owns"))
        assertFalse(f.writes.contains("keys-both"))
        assertFalse(f.session.confirmedControlReady)

        f.information("A3049", source = replacement)

        assertTrue(f.session.confirmedControlReady)
        assertNull("real identity and handshake transfer temporary ownership into support", f.reservation())
        assertNotNull(DeviceSupportChannel.token(f.address))
    }

    @Test fun failedPhysicalConnectReleasesTheExactReservationWithoutStartingIdentityWorkers() {
        val f = Fixture()
        val replacement = f.preparePhysicalConnect()
        var reserved: DeviceSupportChannel.ConnectionReservationToken? = null
        f.beforeConnect = { reserved = f.reservation(); assertNotNull(reserved) }
        f.connectFailure = java.io.IOException("recorded physical connect failure")

        f.connectPrepared()

        assertNotNull(reserved)
        assertNull(f.reservation())
        assertFalse(DeviceSupportChannel.releaseConnection(f.context, reserved!!))
        assertNull(f.transport.socket)
        assertFalse(replacement.isConnected)
        assertFalse(f.jobs.containsKey("HyperPods-handshake"))
        assertFalse(f.jobs.containsKey("HyperPods-model-deadline"))
        assertFalse(f.session.confirmedControlReady)
    }

    @Test @Config(shadows = [ReturningDevice::class])
    fun missingReservationAuthorityRetainsTheOrdinaryPhysicalConnectionPath() {
        for (qualification in listOf("new_pair", "not_bonded", "bond_unreadable", "paused")) {
            val f = Fixture()
            val replacement = f.preparePhysicalConnect(verified = qualification != "new_pair")
            if (qualification == "not_bonded")
                Shadows.shadowOf(f.device).setBondState(BluetoothDevice.BOND_NONE)
            if (qualification == "bond_unreadable")
                Shadow.extract<ReturningDevice>(f.device).beforeBondState = {
                    throw SecurityException("fresh pairing state unavailable")
                }
            if (qualification == "paused") SystemEnhancementPreferences.setPaused(f.context, true)
            var physicalConnects = 0
            f.beforeConnect = {
                physicalConnects++
                assertNull("$qualification has no temporary vendor exclusion", f.reservation())
            }
            try {
                f.connectPrepared()
                assertEquals("$qualification still uses the established socket path", 1, physicalConnects)
                assertSame(replacement, f.transport.socket)
                assertNull(f.reservation())
                assertNull(DeviceSupportChannel.token(f.address))
                assertFalse(f.session.confirmedControlReady)
            } finally {
                call(f.session, "closeSocket")
                if (qualification == "paused") SystemEnhancementPreferences.setPaused(f.context, false)
            }
        }
    }

    @Test fun unavailableReservationBroadcastDoesNotLeakTheSocketOrBecomeAConnectionPrerequisite() {
        val f = Fixture()
        val replacement = f.preparePhysicalConnect()
        val app = f.context as SupportFailureApplication
        var reserved: DeviceSupportChannel.ConnectionReservationToken? = null
        f.beforeConnect = { reserved = f.reservation(); assertNotNull(reserved) }
        f.connectFailure = java.io.IOException("ordinary connect still owns failure cleanup")
        app.rejectSupport = true
        try {
            f.connectPrepared()
            assertNotNull("failed optional broadcasts do not skip the actual physical attempt", reserved)
            assertNull(f.reservation())
            assertFalse(DeviceSupportChannel.releaseConnection(f.context, reserved!!))
            assertNull(f.transport.socket)
            assertFalse(replacement.isConnected)
            assertFalse(f.session.confirmedControlReady)
        } finally { app.rejectSupport = false }
    }

    @Test @Config(shadows = [ReturningDevice::class])
    fun cancellationWhileFreshBondReadReturnsCannotAcquireAStaleReservation() {
        val f = Fixture()
        val replacement = f.preparePhysicalConnect()
        var physicalConnects = 0
        f.beforeConnect = { physicalConnects++ }
        Shadow.extract<ReturningDevice>(f.device).beforeBondState = {
            f.session.stop()
            BluetoothDevice.BOND_BONDED
        }

        f.connectPrepared()

        assertEquals("the attempt is rechecked after the blocking bond read", 0, physicalConnects)
        assertNull(f.reservation())
        assertNull(f.transport.socket)
        assertFalse(replacement.isConnected)
        assertFalse(f.session.confirmedControlReady)
    }

    @Test fun selectingAnotherTargetDuringPhysicalConnectReleasesTheOldReservation() {
        val f = Fixture()
        val replacement = f.preparePhysicalConnect()
        val other = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("11:22:33:44:55:77")
        Shadows.shadowOf(other).setBondState(BluetoothDevice.BOND_BONDED)
        Shadows.shadowOf(BluetoothAdapter.getDefaultAdapter()).setBondedDevices(setOf(f.device, other))
        var reserved: DeviceSupportChannel.ConnectionReservationToken? = null
        f.beforeConnect = { reserved = f.reservation(); assertNotNull(reserved) }
        f.afterConnect = {
            assertEquals(AirPodsResult.OK, f.session.requestConnectDevice(other.address))
        }

        f.connectPrepared()

        assertEquals(other.address, f.state.selectedAddress)
        assertNotNull(reserved)
        assertNull(f.reservation())
        assertFalse(DeviceSupportChannel.releaseConnection(f.context, reserved!!))
        assertNull(f.transport.socket)
        assertFalse(replacement.isConnected)
        assertFalse(f.jobs.containsKey("HyperPods-handshake"))
        assertFalse(f.session.confirmedControlReady)
    }

    /** Exercise the actual opening owner and system callback; a policy-only probe has no target. */
    private fun Fixture.openFromStandby(elapsed: Long): Long {
        Shadows.shadowOf(BluetoothAdapter.getDefaultAdapter()).setBondedDevices(setOf(device))
        Shadows.shadowOf(device).setConnected(true)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(20))
        val at = android.os.SystemClock.elapsedRealtime()
        val policy = state.connectionPolicy
        assertTrue(policy.requestProbe(at - 2000L))
        policy.noteBatteryReceived(at - 1500L)
        policy.observeSystemLink(false, at - 1000L)
        session.onOpeningProbe(address, at, false)
        assertFalse(policy.isOpeningProbe())
        ShadowSystemClock.advanceBy(Duration.ofMillis(elapsed))
        val acl = Intent(BluetoothDevice.ACTION_ACL_CONNECTED).putExtra(BluetoothDevice.EXTRA_DEVICE, device)
        assertEquals(true, call(session, "observeBluetoothConnectionHint", acl))
        val now = android.os.SystemClock.elapsedRealtime()
        policy.observeSystemLink(true, now)
        assertFalse("ordinary probe still cooling down", policy.requestProbe(now))
        synchronized(state.pendingControls) { call(session, "checkOpeningProbe", device, true) }
        assertTrue(policy.isOpeningProbe())
        assertEquals(15_000L - elapsed, policy.probeConnectBudgetMs(now))
        return at
    }

    @Test fun nextOpeningDuringStandbyKeepsAudioAndControlUnclaimedAndCloseCancelsIt() {
        val f = Fixture()
        f.preparePhysicalConnect()
        val opening = f.openFromStandby(500L)
        val now = android.os.SystemClock.elapsedRealtime()
        assertTrue(f.state.connectionPolicy.canOpen(true, false, now))
        assertFalse(f.session.confirmedControlReady)
        assertNull(f.state.pendingAudioTakeover)
        assertTrue(f.state.pendingControls.isEmpty() && f.writes.isEmpty())
        f.session.onOpeningProbe(f.address, opening, true)
        assertEquals(0L, f.state.connectionPolicy.probeConnectBudgetMs(now))
        assertNull(f.reservation())
        assertFalse(f.state.connectionPolicy.canOpen(true, false, now))
    }

    @Test fun physicalConnectionReturningAfterProbeDeadlineReleasesItsReservation() {
        val f = Fixture()
        val replacement = f.preparePhysicalConnect()
        f.openFromStandby(14_500L) // exactly 500 ms left, as in the original boundary test
        var reserved: DeviceSupportChannel.ConnectionReservationToken? = null
        f.beforeConnect = { reserved = f.reservation(); assertNotNull(reserved) }
        f.afterConnect = { ShadowSystemClock.advanceBy(Duration.ofMillis(501L)) }

        f.connectPrepared()

        assertNotNull(reserved)
        assertNull(f.reservation())
        assertFalse(DeviceSupportChannel.releaseConnection(f.context, reserved!!))
        assertNull(f.transport.socket)
        assertFalse(replacement.isConnected)
        assertFalse(f.jobs.containsKey("HyperPods-handshake"))
    }

    @Test fun allUnconfirmedSessionRetirementPathsReleaseTemporaryNativeChannelProtection() {
        for (boundary in listOf("disconnect", "stop", "identity_timeout", "reader_eof", "unsupported_identity")) {
            val f = Fixture()
            val replacement = f.preparePhysicalConnect()
            f.connectPrepared()
            val reserved = f.reservation()
            assertNotNull("$boundary starts with a real admitted socket reservation", reserved)
            when (boundary) {
                "disconnect" -> call(f.session, "closeSocket")
                "stop" -> f.session.stop()
                "identity_timeout" -> f.runDeadline()
                "reader_eof" -> f.jobs.getValue("HyperPods-aacp-read")()
                "unsupported_identity" -> f.information("A2096", source = replacement)
            }
            assertNull("$boundary releases the current token", f.reservation())
            assertFalse("$boundary retired the publisher token", DeviceSupportChannel.releaseConnection(f.context, reserved!!))
            assertNull("$boundary closes the admitted socket", f.transport.socket)
            assertFalse("$boundary closes physical I/O", replacement.isConnected)
            assertNull(DeviceSupportChannel.token(f.address))
            assertFalse(f.session.confirmedControlReady)
        }
    }

    @Test @Config(qualifiers = "en-rUS")
    fun englishIdentityAndTransportStatesReachThePublishedSnapshot() = localizedConnectionStates(english = true)

    @Test @Config(qualifiers = "zh-rCN")
    fun chineseIdentityAndTransportStatesReachThePublishedSnapshot() = localizedConnectionStates(english = false)

    private fun localizedConnectionStates(english: Boolean) {
        fun copy(zh: String, en: String) = if (english) en else zh
        val selected = Fixture()
        assertEquals(copy("控制服务待命", "Control service on standby"),
            selected.snapshot().textValues["status"])
        val adapter = BluetoothAdapter.getDefaultAdapter()
        Shadows.shadowOf(adapter).setEnabled(true)
        Shadows.shadowOf(adapter).setBondedDevices(setOf(selected.device))
        Shadows.shadowOf(selected.context as Application)
            .grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
        assertEquals(AirPodsResult.OK, selected.session.requestConnectDevice(selected.address))
        assertEquals(copy("正在确认所选 AirPods 型号…", "Checking the selected AirPods model…"),
            selected.snapshot().textValues["status"])
        assertFalse(selected.snapshot().connected)

        val unsupported = Fixture()
        unsupported.information("A2096")
        assertEquals(copy("不支持此型号：A2096（仅支持非 Max AirPods）",
            "Unsupported model: A2096 (only AirPods other than AirPods Max are supported)"),
            unsupported.snapshot().textValues["status"])
        assertEquals(AirPodsResult.ERR_UNSUPPORTED, unsupported.snapshot().intValues["identity_result"])
        assertFalse(unsupported.snapshot().connected)

        val missing = Fixture()
        missing.deadline(); missing.runDeadline()
        assertEquals(copy("未能确认型号，等待控制通道重试",
            "Could not confirm the model; waiting to retry the control connection"),
            missing.snapshot().textValues["status"])
        assertEquals(AirPodsResult.ERR_NOT_READY, missing.snapshot().intValues["identity_result"])

        val ready = Fixture()
        ready.information("A3049"); ready.handshake()
        assertEquals(copy("已连接，控制就绪", "Connected · Controls ready"),
            ready.snapshot().textValues["status"])
        assertTrue(ready.snapshot().connected)
        ready.transport.startReader(ready.socket, ready.state.controlSessionId)
        ready.jobs.getValue("HyperPods-aacp-read")()
        assertEquals(copy("控制通道已断开", "Control connection disconnected"),
            ready.snapshot().textValues["status"])
        assertFalse(ready.snapshot().connected)

        val failed = Fixture()
        failed.rejectNotifications = true
        failed.handshake()
        assertEquals(copy("控制握手失败，请重新连接", "Control setup failed; reconnect to try again"),
            failed.snapshot().textValues["status"])
        assertFalse(failed.snapshot().connected)
        val probe = Fixture()
        probe.information("A3049"); probe.handshake(); probe.completeProbe()
        assertEquals(copy("已连接 · 电量已同步", "Connected · Battery updated"),
            probe.snapshot().textValues["status"])
        val recovering = Fixture()
        crashSupportRenewal(recovering)
        assertEquals(copy("控制通道正在恢复（第 1 次）", "Recovering the control connection (attempt 1)"),
            recovering.snapshot().textValues["status"])
        (recovering.context as SupportFailureApplication).rejectSupport = false
        selected.session.stop()
        assertEquals(copy("控制服务已停止", "Control service stopped"),
            selected.snapshot().textValues["status"])
    }

    // Formatting and discovery replays exercise the connection worker. Answer the unrelated
    // capability query immediately, without granting vendor support or routing capabilities.
    class NonVendorHostApplication : SupportFailureApplication() {
        override fun sendBroadcast(intent: Intent) {
            if (intent.action == RuntimeHostBridge.ACTION && intent.`package` == "com.android.bluetooth" &&
                !intent.hasExtra("command")) {
                val query = checkNotNull(RuntimeHostBridge.readRequest(intent))
                query.reply.send(RuntimeHostBridge.SCHEMA, RuntimeHostParcelFixture.evidence(vendor = false))
                return
            }
            super.sendBroadcast(intent)
        }
    }

    @Test @Config(qualifiers = "en-rUS", application = NonVendorHostApplication::class,
        shadows = [FrameworkResultReceiverTransport::class])
    fun englishConnectFormattingPreservesNamesAndErrorValues() = localizedConnectFormatting(english = true)

    @Test @Config(qualifiers = "zh-rCN", application = NonVendorHostApplication::class,
        shadows = [FrameworkResultReceiverTransport::class])
    fun chineseConnectFormattingPreservesNamesAndErrorValues() = localizedConnectFormatting(english = false)

    private fun localizedConnectFormatting(english: Boolean) {
        fun copy(zh: String, en: String) = if (english) en else zh
        val name = "厨房🎧 100% %1\$s ' \" \\\n完整名称"
        val detail = "channel %2\$d 100% ' \" \\\n厂商返回"
        fun attempt(createFailure: Exception? = null, connectFailure: java.io.IOException? = null): Fixture {
            val f = Fixture()
            call(f.session, "closeSocket")
            f.state.multiDeviceDesired = false
            f.state.localMac = "00:11:22:33:44:55"
            Shadows.shadowOf(f.context as Application)
                .grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
            Shadows.shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
            Shadows.shadowOf(f.device).setName(name)
            f.createFailure = createFailure
            f.connectFailure = connectFailure
            f.nextSocket = Shadow.newInstanceOf(BluetoothSocket::class.java)
            val stages = mutableListOf<String>()
            f.session.onStateChanged = { stages += f.snapshot().textValues["status"].orEmpty() }
            val failure = AtomicReference<Throwable?>()
            val worker = Thread {
                try { call(f.session, "connectDevice", f.device, ConnectionAttempt(f.state.controlSessionId, f.address)) }
                catch (error: Throwable) { failure.set(error) }
            }.apply { isDaemon = true }
            worker.start()
            worker.join(3_000)
            val timedOut = worker.isAlive
            val diagnostic = if (timedOut) {
                val stage = when {
                    createFailure != null -> "create failure"
                    connectFailure == null -> "success"
                    connectFailure.message == null -> "null detail"
                    connectFailure.message.isNullOrBlank() -> "blank detail"
                    else -> "connect failure with detail"
                }
                val stack = worker.stackTrace.joinToString("\n")
                worker.interrupt()
                " ($stage)\n$stack"
            } else ""
            assertFalse("The recorded socket connect must finish$diagnostic", timedOut)
            failure.get()?.let { throw AssertionError("recorded connection failed", it) }
            assertEquals("The host must answer without claiming vendor support", false,
                (field(f.session, "runtimeHost") as RuntimeHostEvidence).vendorIdReady)
            assertTrue("The actual connect path preserves the complete name as a value: $stages",
                stages.contains(copy("正在确认 $name 型号…", "Checking the model of $name…")))
            return f
        }
        val created = attempt()
        assertEquals(copy("控制通道已连接，正在确认型号…", "Control channel connected; checking the model…"),
            created.snapshot().textValues["status"])
        assertFalse("A connected control socket is still awaiting identity", created.snapshot().connected)

        val createFailed = attempt(createFailure = java.io.IOException(detail))
        assertEquals(copy("无法建立控制通道：$detail", "Could not create the control connection: $detail"),
            createFailed.snapshot().textValues["status"])
        assertNull(createFailed.transport.socket)
        val connectFailed = attempt(connectFailure = java.io.IOException(detail))
        assertEquals(copy("控制连接失败：$detail", "Control connection failed: $detail"),
            connectFailed.snapshot().textValues["status"])
        assertNull(connectFailed.transport.socket)
        for (missing in listOf<String?>(null, "  ")) {
            val noDetail = attempt(connectFailure = java.io.IOException(missing))
            assertEquals(copy("控制连接失败", "Control connection failed"), noDetail.snapshot().textValues["status"])
            assertNull(noDetail.transport.socket)
        }
    }

    @Test fun rebondingRejectedOtherAccessoryPreservesReadyAirPods() {
        val previous = Fixture("11:22:33:44:55:66")
        previous.information("Speaker", "Office speaker")
        previous.session.stop()
        val f = Fixture()
        f.information("A3049"); f.handshake(); f.battery()
        assertTrue(previous.address in f.state.rejectedAddresses)
        call(f.session, "observePairingChanges")
        val receiver = field(f.session, "pairingReceiver") as android.content.BroadcastReceiver
        val wake = field(f.session, "connectionWake") as ConnectionWakeSignal
        wake.start(f.state.connectLoopGeneration)
        val beforeWake = wake.checkpoint(f.state.connectLoopGeneration)
        val before = f.snapshot()
        val support = DeviceSupportChannel.token(f.address)
        val writes = f.writes.toList()
        var publications = 0
        f.session.onStateChanged = { publications++ }

        receiver.onReceive(f.context, pairingChange(previous.device,
            BluetoothDevice.BOND_BONDED, BluetoothDevice.BOND_NONE))
        receiver.onReceive(f.context, pairingChange(previous.device,
            BluetoothDevice.BOND_NONE, BluetoothDevice.BOND_BONDING))
        receiver.onReceive(f.context, pairingChange(previous.device,
            BluetoothDevice.BOND_BONDING, BluetoothDevice.BOND_BONDED))

        assertFalse("The other accessory may be identified again after its own re-pairing",
            previous.address in f.state.rejectedAddresses)
        assertFalse(previous.address in f.context.getSharedPreferences("hyperpods_session", 0)
            .getStringSet("unsupported_device_addresses_v2", emptySet()).orEmpty())
        assertEquals("Another accessory must not overwrite this AirPods ready status",
            before.textValues["status"], f.snapshot().textValues["status"])
        assertTrue(f.session.confirmedControlReady)
        assertSame(f.socket, f.transport.socket)
        assertEquals(before.sessionId, f.snapshot().sessionId)
        assertEquals(before.deviceAddress, f.snapshot().deviceAddress)
        assertEquals(before.intValues, f.snapshot().intValues)
        assertEquals(support, DeviceSupportChannel.token(f.address))
        assertEquals(writes, f.writes)
        assertEquals(0, publications)
        assertEquals(beforeWake, wake.checkpoint(f.state.connectLoopGeneration))
    }

    @Test fun rebondingOtherAccessoryCannotClearCurrentIdentityRejection() {
        val previous = Fixture("11:22:33:44:55:66")
        previous.information("Speaker", "Office speaker")
        previous.session.stop()
        val f = Fixture()
        f.information("A3049"); f.handshake()
        f.information("A1523") // A changed live identity remains an explicit current failure.
        val before = f.snapshot()
        val rejection = f.state.rejectionMessage
        assertTrue(rejection.isNotEmpty())
        assertEquals(setOf(previous.address, f.address), f.state.rejectedAddresses)
        call(f.session, "observePairingChanges")
        val receiver = field(f.session, "pairingReceiver") as android.content.BroadcastReceiver
        val writes = f.writes.toList()

        receiver.onReceive(f.context, pairingChange(previous.device,
            BluetoothDevice.BOND_BONDED, BluetoothDevice.BOND_NONE))

        assertEquals("An unrelated bond transition cannot clear this target's explanation",
            rejection, f.state.rejectionMessage)
        assertEquals(before.textValues["status"], f.snapshot().textValues["status"])
        assertEquals(AirPodsResult.ERR_UNSUPPORTED, f.snapshot().intValues["identity_result"])
        assertEquals(setOf(f.address), f.state.rejectedAddresses)
        assertEquals(setOf(f.address), f.context.getSharedPreferences("hyperpods_session", 0)
            .getStringSet("unsupported_device_addresses_v2", emptySet()))
        assertFalse(f.session.confirmedControlReady)
        assertNull(DeviceSupportChannel.token(f.address))
        assertEquals(writes, f.writes)
    }

    @Test fun currentPairingStillClearsItsOwnRejectionWithoutAdmittingTheDevice() {
        val f = Fixture()
        f.information("A2096")
        call(f.session, "observePairingChanges")
        val receiver = field(f.session, "pairingReceiver") as android.content.BroadcastReceiver
        val wake = field(f.session, "connectionWake") as ConnectionWakeSignal
        wake.start(f.state.connectLoopGeneration)
        val beforeWake = wake.checkpoint(f.state.connectLoopGeneration)
        val adapter = BluetoothAdapter.getDefaultAdapter()
        Shadows.shadowOf(adapter).setEnabled(true)
        Shadows.shadowOf(adapter).setBondedDevices(setOf(f.device))
        val writes = f.writes.toList()

        receiver.onReceive(f.context, pairingChange(f.device,
            BluetoothDevice.BOND_BONDED, BluetoothDevice.BOND_NONE))
        receiver.onReceive(f.context, pairingChange(f.device,
            BluetoothDevice.BOND_NONE, BluetoothDevice.BOND_BONDING))
        val beforeCompletion = wake.checkpoint(f.state.connectLoopGeneration)
        receiver.onReceive(f.context, pairingChange(f.device,
            BluetoothDevice.BOND_BONDING, BluetoothDevice.BOND_BONDED))

        assertFalse(f.address in f.state.rejectedAddresses)
        assertEquals("", f.state.rejectionMessage)
        assertEquals(f.context.getString(R.string.connection_pairing_changed),
            f.snapshot().textValues["status"])
        assertNotEquals(beforeWake, wake.checkpoint(f.state.connectLoopGeneration))
        assertNotEquals("A completion still wakes discovery after the new pairing start",
            beforeCompletion, wake.checkpoint(f.state.connectLoopGeneration))
        assertEquals(f.device, call(f.session, "findAirPodsDevice"))
        assertFalse("Re-pairing permits a new identity attempt, never control admission",
            f.session.confirmedControlReady)
        assertNull(DeviceSupportChannel.token(f.address))
        assertEquals(writes, f.writes)
    }

    @Test fun unrelatedConnectionHintsLeaveCurrentAirPodsAndWorkerUntouched() {
        val f = Fixture(); f.information("A3049"); f.handshake()
        call(f.session, "observePairingChanges")
        val receiver = field(f.session, "pairingReceiver") as android.content.BroadcastReceiver
        val other = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("11:22:33:44:55:66")
        Shadows.shadowOf(other).setName("AirPods car stereo") // A discovery hint cannot beat the target.
        val wake = field(f.session, "connectionWake") as ConnectionWakeSignal
        wake.start(f.state.connectLoopGeneration)
        val beforeWake = wake.checkpoint(f.state.connectLoopGeneration)
        val before = f.snapshot()
        val support = DeviceSupportChannel.token(f.address)
        val writes = f.writes.toList()
        var publications = 0
        f.session.onStateChanged = { publications++ }
        for (action in listOf(BluetoothDevice.ACTION_ACL_CONNECTED, BluetoothDevice.ACTION_ACL_DISCONNECTED,
            android.bluetooth.BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED,
            android.bluetooth.BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)) {
            for (value in listOf(android.bluetooth.BluetoothProfile.STATE_CONNECTED,
                android.bluetooth.BluetoothProfile.STATE_DISCONNECTED)) {
                receiver.onReceive(f.context, Intent(action).putExtra(BluetoothDevice.EXTRA_DEVICE, other)
                    .putExtra(android.bluetooth.BluetoothProfile.EXTRA_STATE, value))
            }
        }
        assertTrue(f.session.confirmedControlReady)
        assertSame(f.socket, f.transport.socket)
        assertEquals(before.sessionId, f.snapshot().sessionId)
        assertEquals(before.deviceAddress, f.snapshot().deviceAddress)
        assertEquals(before.textValues, f.snapshot().textValues)
        assertEquals(support, DeviceSupportChannel.token(f.address))
        assertEquals(writes, f.writes)
        assertEquals(0, publications)
        assertEquals(beforeWake, wake.checkpoint(f.state.connectLoopGeneration))
    }

    private fun pairingChange(device: BluetoothDevice, previous: Int, current: Int): Intent {
        // Ordinary broadcast fixtures describe the current platform state. Delayed-event
        // tests advance this live value again before delivering the captured Intent.
        Shadows.shadowOf(device).setBondState(current)
        return Intent(BluetoothDevice.ACTION_BOND_STATE_CHANGED).putExtra(BluetoothDevice.EXTRA_DEVICE, device)
            .putExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, previous)
            .putExtra(BluetoothDevice.EXTRA_BOND_STATE, current)
    }

    @Test fun delayedUnpairCannotCloseAnAlreadyRepairedAndConfirmedSession() {
        val f = Fixture(); f.information("A3049"); f.handshake(); f.battery()
        call(f.session, "observePairingChanges")
        val receiver = field(f.session, "pairingReceiver") as android.content.BroadcastReceiver
        val delayed = pairingChange(f.device, BluetoothDevice.BOND_BONDED, BluetoothDevice.BOND_NONE)
        Shadows.shadowOf(f.device).setBondState(BluetoothDevice.BOND_BONDED)
        val before = f.snapshot()
        val support = DeviceSupportChannel.token(f.address)
        val writes = f.writes.toList()
        var publications = 0
        f.session.onStateChanged = { publications++ }

        // The main thread consumes an earlier unpair after the worker has confirmed the
        // same address again. Repeated delivery must not retire this current session.
        repeat(2) { receiver.onReceive(f.context, delayed) }

        assertTrue("A queued old unpair cannot close the currently paired headset", f.snapshot().connected)
        assertEquals(before.sessionId, f.snapshot().sessionId)
        assertSame(f.socket, f.transport.socket)
        assertEquals(before.intValues, f.snapshot().intValues)
        assertEquals(before.textValues, f.snapshot().textValues)
        assertEquals(support, DeviceSupportChannel.token(f.address))
        assertEquals(writes, f.writes)
        assertEquals(0, publications)
    }

    @Test fun delayedManifestUnpairCannotRevokeNewlyConfirmedSupport() {
        val f = Fixture(); f.information("A3049"); f.handshake()
        val delayed = pairingChange(f.device, BluetoothDevice.BOND_BONDED, BluetoothDevice.BOND_NONE)
        Shadows.shadowOf(f.device).setBondState(BluetoothDevice.BOND_BONDED)
        val support = DeviceSupportChannel.token(f.address)
        assertNotNull(support)
        val preferences = f.context.getSharedPreferences(DeviceSupportChannel.PREFS, 0)

        repeat(2) { AirPodsPairingReceiver().onReceive(f.context, delayed) }

        assertEquals("The manifest receiver must preserve the newer verified lease",
            support, DeviceSupportChannel.token(f.address))
        assertEquals("A3049", preferences.getString(f.address, null))
    }

    @Test fun confirmedCurrentUnpairStillRetiresTheLiveSession() {
        val f = Fixture(); f.information("A3049"); f.handshake(); f.battery()
        call(f.session, "observePairingChanges")
        val receiver = field(f.session, "pairingReceiver") as android.content.BroadcastReceiver
        val before = f.snapshot()
        val writes = f.writes.toList()

        receiver.onReceive(f.context,
            pairingChange(f.device, BluetoothDevice.BOND_BONDED, BluetoothDevice.BOND_NONE))

        assertFalse(f.snapshot().connected)
        assertTrue(f.snapshot().sessionId > before.sessionId)
        assertNull(f.transport.socket)
        assertNull(DeviceSupportChannel.token(f.address))
        assertEquals(-1, f.snapshot().intValues["battery_left"])
        assertEquals(AirPodsResult.ERR_NOT_CONNECTED, f.session.setNoiseMode(NoiseMode.ADAPTIVE))
        assertEquals(writes, f.writes)
    }

    @Test fun confirmedManifestUnpairStillRemovesSupportHistory() {
        val f = Fixture(); f.information("A3049"); f.handshake()
        assertNotNull(DeviceSupportChannel.token(f.address))

        AirPodsPairingReceiver().onReceive(f.context,
            pairingChange(f.device, BluetoothDevice.BOND_BONDED, BluetoothDevice.BOND_NONE))

        assertNull(DeviceSupportChannel.token(f.address))
        assertFalse(f.context.getSharedPreferences(DeviceSupportChannel.PREFS, 0).contains(f.address))
    }

    @Test @Config(shadows = [ReturningDevice::class])
    fun unreadableBondStateStillAllowsProtectedUnpairToRevokeSupport() {
        val f = Fixture(); f.information("A3049"); f.handshake()
        call(f.session, "observePairingChanges")
        val receiver = field(f.session, "pairingReceiver") as android.content.BroadcastReceiver
        val event = pairingChange(f.device, BluetoothDevice.BOND_BONDED, BluetoothDevice.BOND_NONE)
        Shadow.extract<ReturningDevice>(f.device).beforeBondState = {
            throw SecurityException("Bluetooth permission changed during broadcast delivery")
        }

        receiver.onReceive(f.context, event)

        assertFalse(f.snapshot().connected)
        assertNull(f.transport.socket)
        assertNull(DeviceSupportChannel.token(f.address))
    }

    private fun whileBondReadIsBlocked(
        f: Fixture, reportedBondState: Int = BluetoothDevice.BOND_NONE, work: () -> Unit
    ): () -> Unit {
        val done = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        var completed = false
        var lockHeld = false
        val worker = Thread {
            try { work() } catch (error: Throwable) { failure.set(error) }
            finally { done.countDown() }
        }.apply { isDaemon = true }
        Shadow.extract<ReturningDevice>(f.device).beforeBondState = {
            lockHeld = Thread.holdsLock(f.state.pendingControls)
            worker.start()
            completed = done.await(3, TimeUnit.SECONDS)
            // Model a Binder answer captured before the worker's newer session.
            reportedBondState
        }
        return {
            assertFalse("Platform bond reads must not hold the session monitor", lockHeld)
            assertTrue("The actual replacement owner completes during the platform read", completed)
            failure.get()?.let { throw AssertionError("Replacement worker failed", it) }
        }
    }

    @Test fun delayedPairingCompletionCannotClearItsNewIdentityRejection() {
        val f = Fixture()
        call(f.session, "observePairingChanges")
        val receiver = field(f.session, "pairingReceiver") as android.content.BroadcastReceiver
        val completed = pairingChange(f.device,
            BluetoothDevice.BOND_BONDING, BluetoothDevice.BOND_BONDED)
        // The worker receives INFORMATION before the already-queued completion broadcast.
        f.packet(f.informationPacket("AirPods Max", "A2096"))
        val before = f.snapshot()
        val rejection = f.state.rejectionMessage
        val writes = f.writes.toList()
        val adapter = BluetoothAdapter.getDefaultAdapter()
        Shadows.shadowOf(adapter).setEnabled(true)
        Shadows.shadowOf(adapter).setBondedDevices(setOf(f.device))

        receiver.onReceive(f.context, completed)
        val discovered = call(f.session, "findAirPodsDevice")

        assertNull("A late completion must not rediscover a just-rejected target", discovered)
        assertEquals(setOf(f.address), f.state.rejectedAddresses)
        assertEquals(setOf(f.address), f.context.getSharedPreferences("hyperpods_session", 0)
            .getStringSet("unsupported_device_addresses_v2", emptySet()))
        assertEquals(rejection, f.state.rejectionMessage)
        assertEquals(before.textValues["status"], f.snapshot().textValues["status"])
        assertEquals(AirPodsResult.ERR_UNSUPPORTED, f.snapshot().intValues["identity_result"])
        assertFalse(f.session.confirmedControlReady)
        assertEquals(writes, f.writes)
    }

    @Test fun delayedManifestPairingCompletionCannotClearItsNewIdentityRejection() {
        val f = Fixture()
        val completed = pairingChange(f.device,
            BluetoothDevice.BOND_BONDING, BluetoothDevice.BOND_BONDED)
        f.packet(f.informationPacket("AirPods Max", "A2096"))
        val before = f.snapshot()
        val rejection = f.state.rejectionMessage
        val writes = f.writes.toList()
        val adapter = BluetoothAdapter.getDefaultAdapter()
        Shadows.shadowOf(adapter).setEnabled(true)
        Shadows.shadowOf(adapter).setBondedDevices(setOf(f.device))

        AirPodsPairingReceiver().onReceive(f.context, completed)
        val discovered = call(f.session, "findAirPodsDevice")

        assertNull("Manifest completion must retain the new rejection through discovery", discovered)
        assertEquals(setOf(f.address), f.state.rejectedAddresses)
        assertEquals(setOf(f.address), f.context.getSharedPreferences("hyperpods_session", 0)
            .getStringSet("unsupported_device_addresses_v2", emptySet()))
        assertEquals(rejection, f.state.rejectionMessage)
        assertEquals(before.textValues["status"], f.snapshot().textValues["status"])
        assertEquals(AirPodsResult.ERR_UNSUPPORTED, f.snapshot().intValues["identity_result"])
        assertFalse(f.session.confirmedControlReady)
        assertEquals(writes, f.writes)
    }

    @Test @Config(shadows = [ReturningDevice::class])
    fun manifestPairingStartReadCannotClearANewerIdentityRejection() {
        val f = Fixture(); f.information("A3049"); f.handshake()
        val started = pairingChange(f.device,
            BluetoothDevice.BOND_NONE, BluetoothDevice.BOND_BONDING)
        val checked = whileBondReadIsBlocked(f, BluetoothDevice.BOND_BONDING) {
            val replacement = f.reconnectAndConfirm()
            f.packet(f.informationPacket("AirPods Max", "A2096"), replacement)
            assertTrue(f.address in f.state.rejectedAddresses)
        }

        AirPodsPairingReceiver().onReceive(f.context, started)
        checked()
        Shadows.shadowOf(BluetoothAdapter.getDefaultAdapter()).setBondedDevices(setOf(f.device))

        assertNull("A new rejection during the bond read remains excluded from discovery",
            call(f.session, "findAirPodsDevice"))
        assertEquals(setOf(f.address), f.state.rejectedAddresses)
        assertEquals(setOf(f.address), f.context.getSharedPreferences("hyperpods_session", 0)
            .getStringSet("unsupported_device_addresses_v2", emptySet()))
        assertEquals(AirPodsResult.ERR_UNSUPPORTED, f.snapshot().intValues["identity_result"])
        assertFalse(f.session.confirmedControlReady)
        assertNull(DeviceSupportChannel.token(f.address))
    }

    @Test @Config(shadows = [ReturningDevice::class])
    fun manifestPairingStartReadCannotClearARepeatedIdentityRejection() {
        val f = Fixture()
        f.packet(f.informationPacket("AirPods Max", "A2096"))
        val started = pairingChange(f.device,
            BluetoothDevice.BOND_NONE, BluetoothDevice.BOND_BONDING)
        val adapter = BluetoothAdapter.getDefaultAdapter()
        Shadows.shadowOf(adapter).setEnabled(true)
        Shadows.shadowOf(adapter).setBondedDevices(setOf(f.device))
        Shadows.shadowOf(f.context as Application).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
        val checked = whileBondReadIsBlocked(f, BluetoothDevice.BOND_BONDING) {
            // The user's newer explicit retry legitimately clears the old denial first.
            assertEquals(AirPodsResult.OK, f.session.requestConnectDevice(f.address))
            val replacement = f.reconnectAndConfirm()
            f.packet(f.informationPacket("AirPods Max", "A2096"), replacement)
            assertEquals(setOf(f.address), f.context.getSharedPreferences("hyperpods_session", 0)
                .getStringSet("unsupported_device_addresses_v2", emptySet()))
        }

        AirPodsPairingReceiver().onReceive(f.context, started)
        checked()

        assertNull("Equal address sets before and after the read can still contain a newer denial",
            call(f.session, "findAirPodsDevice"))
        assertEquals(setOf(f.address), f.state.rejectedAddresses)
        assertEquals(AirPodsResult.ERR_UNSUPPORTED, f.snapshot().intValues["identity_result"])
        assertFalse(f.session.confirmedControlReady)
    }

    @Test @Config(shadows = [ReturningDevice::class])
    fun unreadablePairingStartCannotClearACompletedPairsIdentityRejection() {
        for (manifest in listOf(false, true)) {
            val f = Fixture()
            call(f.session, "observePairingChanges")
            val receiver = if (manifest) AirPodsPairingReceiver()
                else field(f.session, "pairingReceiver") as android.content.BroadcastReceiver
            val started = pairingChange(f.device,
                BluetoothDevice.BOND_NONE, BluetoothDevice.BOND_BONDING)
            Shadows.shadowOf(f.device).setBondState(BluetoothDevice.BOND_BONDED)
            f.packet(f.informationPacket("AirPods Max", "A2096"))
            Shadow.extract<ReturningDevice>(f.device).beforeBondState = {
                throw SecurityException("current bond state unavailable")
            }
            val before = f.snapshot()
            Shadows.shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
            Shadows.shadowOf(BluetoothAdapter.getDefaultAdapter()).setBondedDevices(setOf(f.device))

            receiver.onReceive(f.context, started)

            assertNull("An unreadable bond state cannot establish a new pairing start (manifest=$manifest)",
                call(f.session, "findAirPodsDevice"))
            assertEquals(before.textValues["status"], f.snapshot().textValues["status"])
            assertEquals(AirPodsResult.ERR_UNSUPPORTED, f.snapshot().intValues["identity_result"])
            assertFalse(f.session.confirmedControlReady)
        }
    }

    @Test @Config(shadows = [ReturningDevice::class])
    fun bondReadCannotRetireTheSessionAdmittedWhileItWasBlocked() {
        val f = Fixture(); f.information("A3049"); f.handshake()
        call(f.session, "observePairingChanges")
        val receiver = field(f.session, "pairingReceiver") as android.content.BroadcastReceiver
        val event = pairingChange(f.device, BluetoothDevice.BOND_BONDED, BluetoothDevice.BOND_NONE)
        var replacement: BluetoothSocket? = null
        var expectedSession = -1L
        var expectedSupport: DeviceSupportChannel.Token? = null
        val checked = whileBondReadIsBlocked(f) {
            replacement = f.reconnectAndConfirm()
            expectedSession = f.snapshot().sessionId
            expectedSupport = DeviceSupportChannel.token(f.address)
        }

        receiver.onReceive(f.context, event)
        checked()

        assertTrue("An old Binder answer cannot retire the newer admitted session", f.snapshot().connected)
        assertEquals(expectedSession, f.snapshot().sessionId)
        assertSame(replacement, f.transport.socket)
        assertEquals(expectedSupport, DeviceSupportChannel.token(f.address))
    }

    @Test @Config(shadows = [ReturningDevice::class])
    fun manifestBondReadCannotInvalidateANewerSupportSession() {
        checkManifestBondReadReplacement(expireLease = false)
    }

    @Test @Config(shadows = [ReturningDevice::class])
    fun expiredSupportStillDistinguishesANewerSessionDuringBondRead() {
        checkManifestBondReadReplacement(expireLease = true)
    }

    private fun checkManifestBondReadReplacement(expireLease: Boolean) {
        val f = Fixture(); f.information("A3049"); f.handshake()
        if (expireLease) {
            ShadowSystemClock.advanceBy(Duration.ofMillis(30_001))
            assertNull(DeviceSupportChannel.token(f.address))
        }
        val event = pairingChange(f.device, BluetoothDevice.BOND_BONDED, BluetoothDevice.BOND_NONE)
        var expectedSession = -1L
        val checked = whileBondReadIsBlocked(f) {
            f.reconnectAndConfirm()
            expectedSession = f.snapshot().sessionId
            if (expireLease) {
                ShadowSystemClock.advanceBy(Duration.ofMillis(30_001))
                assertNull(DeviceSupportChannel.token(f.address))
            }
        }

        AirPodsPairingReceiver().onReceive(f.context, event)
        checked()

        assertEquals("The newer session's support history must survive the stale read", "A3049",
            f.context.getSharedPreferences(DeviceSupportChannel.PREFS, 0).getString(f.address, null))
        // A lease can expire naturally; refresh of that same new session must remain legal.
        f.information("A3049", source = requireNotNull(f.transport.socket))
        assertEquals(expectedSession, DeviceSupportChannel.token(f.address)?.session)
    }

    @Test @Config(shadows = [ReturningDevice::class])
    fun sameSessionLeaseExpiryDoesNotBlockCurrentUnpair() {
        val f = Fixture(); f.information("A3049"); f.handshake()
        val event = pairingChange(f.device, BluetoothDevice.BOND_BONDED, BluetoothDevice.BOND_NONE)
        Shadow.extract<ReturningDevice>(f.device).beforeBondState = {
            ShadowSystemClock.advanceBy(Duration.ofMillis(30_001))
            BluetoothDevice.BOND_NONE
        }

        AirPodsPairingReceiver().onReceive(f.context, event)

        assertFalse(f.context.getSharedPreferences(DeviceSupportChannel.PREFS, 0).contains(f.address))
        f.information("A3049")
        assertNull("The invalidated same session cannot republish itself", DeviceSupportChannel.token(f.address))
    }

    @Test fun manifestRePairingCannotLoseAConcurrentCurrentIdentityRejection() {
        val previous = Fixture("11:22:33:44:55:66")
        previous.information("Speaker", "Office speaker")
        previous.session.stop()
        val f = Fixture(); f.information("A3049"); f.handshake()
        val app = f.context as SupportFailureApplication
        val readStarted = CountDownLatch(1)
        val allowReadReturn = CountDownLatch(1)
        val rejectEntered = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val rePair = Thread({
            try {
                AirPodsPairingReceiver().onReceive(app, pairingChange(previous.device,
                    BluetoothDevice.BOND_NONE, BluetoothDevice.BOND_BONDING))
            } catch (error: Throwable) { failure.set(error) }
        }, "recorded-other-repair").apply { isDaemon = true }
        val reject = Thread({
            rejectEntered.countDown()
            try { f.information("A1523") }
            catch (error: Throwable) { failure.set(error) }
        }, "recorded-current-rejection").apply { isDaemon = true }
        app.afterRejectedSetRead = {
            if (Thread.currentThread() === rePair) {
                readStarted.countDown()
                check(allowReadReturn.await(5, TimeUnit.SECONDS))
            }
        }
        try {
            rePair.start()
            assertTrue("The other pairing owns a real preference-set read",
                readStarted.await(3, TimeUnit.SECONDS))
            reject.start()
            assertTrue(rejectEntered.await(3, TimeUnit.SECONDS))
            // The old writer completes while the stale read is held. An atomic store instead
            // waits on that transaction. Observe either outcome without relying on a sleep.
            // Android's compile classpath lacks java.lang.management. Use its public JVM
            // interfaces reflectively; the actual lock-owner observation remains unchanged.
            val threads = Class.forName("java.lang.management.ManagementFactory")
                .getMethod("getThreadMXBean").invoke(null)
            val threadInfo = Class.forName("java.lang.management.ThreadMXBean")
                .getMethod("getThreadInfo", java.lang.Long.TYPE)
            val lockOwner = Class.forName("java.lang.management.ThreadInfo").getMethod("getLockOwnerId")
            fun rejectionLockOwner(): Long? = threadInfo.invoke(threads, reject.id)?.let {
                lockOwner.invoke(it) as Long
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (reject.isAlive &&
                rejectionLockOwner() != rePair.id &&
                System.nanoTime() < deadline) Thread.yield()
            assertTrue("The current rejection completed or waits on the pairing transaction",
                !reject.isAlive || rejectionLockOwner() == rePair.id)
        } finally {
            allowReadReturn.countDown()
            rePair.join(3_000); reject.join(3_000)
            app.afterRejectedSetRead = null
        }
        assertFalse(rePair.isAlive); assertFalse(reject.isAlive)
        failure.get()?.let { throw AssertionError("recorded pairing/rejection failed", it) }
        assertEquals("Removing another address must retain the concurrently rejected current address",
            setOf(f.address), app.getSharedPreferences("hyperpods_session", 0)
                .getStringSet("unsupported_device_addresses_v2", emptySet()))
        val adapter = BluetoothAdapter.getDefaultAdapter()
        Shadows.shadowOf(adapter).setEnabled(true)
        Shadows.shadowOf(adapter).setBondedDevices(setOf(f.device, previous.device))
        assertNull("The next discovery must still respect this current identity rejection",
            call(f.session, "findAirPodsDevice"))
        assertEquals(setOf(f.address), f.state.rejectedAddresses)
        assertEquals(AirPodsResult.ERR_UNSUPPORTED, f.snapshot().intValues["identity_result"])
        assertFalse(f.session.confirmedControlReady)
    }

    @Test fun manualSelectionAfterStopDoesNotRestoreAnotherDevicesClearedRejection() {
        val previous = Fixture("11:22:33:44:55:66")
        previous.information("Speaker", "Office speaker")
        previous.session.stop()
        val f = Fixture()
        f.information("A2096")
        f.session.stop() // The active receiver is absent; the manifest handles the other bond.
        val prefs = f.context.getSharedPreferences("hyperpods_session", 0)
        assertEquals(setOf(previous.address, f.address), f.state.rejectedAddresses)
        AirPodsPairingReceiver().onReceive(f.context, pairingChange(previous.device,
            BluetoothDevice.BOND_BONDED, BluetoothDevice.BOND_NONE))
        AirPodsPairingReceiver().onReceive(f.context, pairingChange(previous.device,
            BluetoothDevice.BOND_NONE, BluetoothDevice.BOND_BONDING))
        AirPodsPairingReceiver().onReceive(f.context, pairingChange(previous.device,
            BluetoothDevice.BOND_BONDING, BluetoothDevice.BOND_BONDED))
        assertEquals(setOf(f.address), prefs.getStringSet("unsupported_device_addresses_v2", emptySet()))
        val adapter = BluetoothAdapter.getDefaultAdapter()
        Shadows.shadowOf(adapter).setEnabled(true)
        Shadows.shadowOf(adapter).setBondedDevices(setOf(f.device, previous.device))
        Shadows.shadowOf(f.context as Application).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
        val writes = f.writes.toList()

        assertEquals(AirPodsResult.OK, f.session.requestConnectDevice(f.address))

        assertEquals("Retrying the current target must not resurrect another device's cleared history",
            emptySet<String>(), prefs.getStringSet("unsupported_device_addresses_v2", emptySet()))
        assertEquals(f.device, call(f.session, "findAirPodsDevice"))
        assertTrue(f.state.rejectedAddresses.isEmpty())
        assertFalse(f.session.confirmedControlReady)
        assertEquals(writes, f.writes)
    }

    @Test fun adapterTurningOffRevokesAdmissionBeforeTheSocketReaderFinishes() {
        val f = Fixture(); f.information("A3049"); f.handshake(); f.battery()
        call(f.session, "observePairingChanges")
        val previous = f.snapshot()
        assertTrue(previous.connected)
        assertTrue(f.socket.isConnected)
        assertNotNull(DeviceSupportChannel.token(f.address))
        val receiver = field(f.session, "pairingReceiver") as android.content.BroadcastReceiver
        Shadows.shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(false)
        receiver.onReceive(f.context, Intent(BluetoothAdapter.ACTION_STATE_CHANGED)
            .putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_TURNING_OFF))

        val stopped = f.snapshot()
        assertFalse("adapter shutdown immediately revokes control truth", stopped.connected)
        assertEquals("the adapter cannot retain a system audio link while turning off", 2, stopped.linkState)
        assertTrue(stopped.sessionId > previous.sessionId)
        assertNull(DeviceSupportChannel.token(f.address))
        assertFalse(f.socket.isConnected)
        assertEquals(-1, stopped.intValues["battery_left"])
        assertEquals(f.context.getString(me.hyperpods.bridge.R.string.connect_bluetooth_off),
            stopped.textValues["status"])
        assertEquals(AirPodsResult.ERR_NOT_CONNECTED, f.session.setNoiseMode(NoiseMode.ADAPTIVE))
        f.packet(f.informationPacket("old reader"), f.socket, previous.sessionId)
        f.host.onFailure(f.socket, previous.sessionId, LinkDropReason.CONTROL_EOF, "late EOF")
        assertEquals(stopped.sessionId, f.snapshot().sessionId)
        assertEquals(stopped.textValues["status"], f.snapshot().textValues["status"])
        assertFalse(f.snapshot().connected)
    }

    @Test fun adapterOffRetiresAnUnadmittedAttemptWithoutStartingAnExtraWorker() {
        val f = Fixture()
        call(f.session, "closeSocket")
        f.state.connectInProgress = true
        f.state.systemLinkObservation = true
        f.state.multiDeviceDesired = false
        f.state.localMac = "00:11:22:33:44:55"
        Shadows.shadowOf(f.context as Application).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
        Shadows.shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
        val previous = f.state.controlSessionId
        val attempt = ConnectionAttempt(previous, f.address)
        val replacement = Shadow.newInstanceOf(BluetoothSocket::class.java)
        f.nextSocket = replacement
        call(f.session, "observePairingChanges")
        val receiver = field(f.session, "pairingReceiver") as android.content.BroadcastReceiver
        val jobs = f.jobs.keys.toSet()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        f.afterConnect = {
            assertTrue("the physical connect has completed before admission resumes", replacement.isConnected)
            entered.countDown()
            assertTrue("the recorded connect is released", release.await(3, TimeUnit.SECONDS))
        }
        val failure = AtomicReference<Throwable?>()
        val worker = Thread {
            try { call(f.session, "connectDevice", f.device, attempt) }
            catch (error: Throwable) { failure.set(error) }
        }.apply { isDaemon = true }
        worker.start()
        try {
            assertTrue("the actual connect path reaches socket I/O", entered.await(3, TimeUnit.SECONDS))
            Shadows.shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(false)
            receiver.onReceive(f.context, Intent(BluetoothAdapter.ACTION_STATE_CHANGED)
                .putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_OFF))
        } finally {
            release.countDown()
            worker.join(3_000)
        }
        assertFalse("the recorded connect worker finishes", worker.isAlive)
        failure.get()?.let { throw AssertionError("recorded connection failed", it) }

        assertNull("old connect completion cannot admit a late socket", f.transport.socket)
        assertFalse("the late physical socket is discarded", replacement.isConnected)
        assertTrue(f.snapshot().sessionId > previous)
        assertEquals(2, f.snapshot().linkState)
        assertEquals(jobs, f.jobs.keys.toSet())
        assertTrue("the existing connection lifecycle remains available to wake on ON", f.state.running.get())
        Shadows.shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
        receiver.onReceive(f.context, Intent(BluetoothAdapter.ACTION_STATE_CHANGED)
            .putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_ON))
        assertFalse("ON only wakes observation; it is not a confirmed headset", f.snapshot().connected)
        assertEquals(jobs, f.jobs.keys.toSet())
    }

    @Test fun delayedAdapterShutdownDoesNotCloseAConfirmedSessionWhenRadioIsAlreadyOn() {
        val f = Fixture(); f.information("A3049"); f.handshake(); f.battery()
        Shadows.shadowOf(f.context as Application).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
        Shadows.shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
        call(f.session, "observePairingChanges")
        val previous = f.snapshot()
        val receiver = field(f.session, "pairingReceiver") as android.content.BroadcastReceiver

        // The connection worker has already observed ON and confirmed the current
        // socket before the main thread consumes a queued shutdown broadcast.
        receiver.onReceive(f.context, Intent(BluetoothAdapter.ACTION_STATE_CHANGED)
            .putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_OFF))

        assertTrue("an old OFF event cannot close the current ON session", f.snapshot().connected)
        assertEquals(previous.sessionId, f.snapshot().sessionId)
        assertTrue(f.socket.isConnected)
        assertEquals(previous.intValues["battery_left"], f.snapshot().intValues["battery_left"])
        assertNotNull(DeviceSupportChannel.token(f.address))
    }

    @Test fun p5ModeWriteRefreshesOnceAndOnlyARealReportConfirms() {
        val f = Fixture(); f.information("A3049"); f.handshake()
        f.mode(NoiseMode.NOISE_CANCELLATION)
        val packets = f.recordControlPackets()
        assertEquals(AirPodsResult.OK, f.session.setNoiseModeForSession(
            NoiseMode.ADAPTIVE, f.state.controlSessionId, f.address))
        assertEquals("one mode write and one read request", 2, packets.size)
        assertArrayEquals(byteArrayOf(4, 0, 4, 0, 9, 0, 0x0d, 4, 0, 0, 0), packets[0])
        assertArrayEquals(byteArrayOf(4, 0, 4, 0, 0x0f, 0, -1, -1, -1, -1), packets[1])
        val pending = f.state.modeState.pending!!
        assertEquals(NoiseMode.NOISE_CANCELLATION, f.session.uiNoiseMode)
        assertEquals(NoiseMode.NOISE_CANCELLATION, f.session.confirmedNoiseMode)
        ShadowSystemClock.advanceBy(Duration.ofMillis(1_000))
        f.mode(NoiseMode.TRANSPARENCY)
        assertEquals(pending.deadline, f.state.modeState.pending!!.deadline)
        f.mode(NoiseMode.ADAPTIVE)
        assertNull(f.state.modeState.pending)
        assertEquals(NoiseMode.ADAPTIVE, f.session.confirmedNoiseMode)
        assertEquals("reports never write another packet", 2, packets.size)
    }

    @Test fun p5RefreshFailureKeepsAcceptedWritePendingUntilItsOriginalDeadline() {
        val f = Fixture(); f.information("A3049"); f.handshake()
        f.mode(NoiseMode.NOISE_CANCELLATION)
        val packets = f.recordControlPackets(rejectPacket = 2)
        assertEquals(AirPodsResult.OK, f.session.setNoiseMode(NoiseMode.ADAPTIVE))
        assertEquals(2, packets.size)
        val pending = f.state.modeState.pending!!
        assertEquals(pending.requestedAt + 4_000, pending.deadline)
        ShadowSystemClock.advanceBy(Duration.ofMillis(4_001))
        f.session.settleUiNoiseMode()
        assertNull(f.state.modeState.pending)
        assertEquals(NoiseMode.NOISE_CANCELLATION, f.session.confirmedNoiseMode)
        assertEquals("timeout does not retry writes or reads", 2, packets.size)
        assertTrue(f.session.confirmedControlReady)
    }

    @Test fun p5RejectedModeWriteDoesNotRefreshOrRemainPending() {
        val f = Fixture(); f.information("A3049"); f.handshake()
        val packets = f.recordControlPackets(rejectPacket = 1)
        assertEquals(AirPodsResult.ERR_PROTOCOL, f.session.setNoiseMode(NoiseMode.ADAPTIVE))
        assertEquals(1, packets.size)
        assertNull(f.state.modeState.pending)
        assertEquals(-1, f.session.confirmedNoiseMode)
    }

    @Test fun p5RefusedRequestsCannotWriteOrRefresh() {
        val f = Fixture(); f.information("A3049"); f.handshake()
        val packets = f.recordControlPackets()
        assertEquals(AirPodsResult.ERR_INVALID_ARG, f.session.setNoiseMode(99))
        assertEquals(AirPodsResult.ERR_NOT_READY, f.session.setNoiseMode(NoiseMode.OFF))
        assertEquals(AirPodsResult.ERR_NOT_READY, f.session.setNoiseModeForSession(
            NoiseMode.ADAPTIVE, f.state.controlSessionId - 1, f.address))
        assertEquals(AirPodsResult.ERR_NOT_READY, f.session.setNoiseModeForSession(
            NoiseMode.ADAPTIVE, f.state.controlSessionId, "AA:BB:CC:DD:EE:FF"))
        assertEquals(AirPodsResult.ERR_NOT_READY, f.session.setNoiseModeForSession(
            NoiseMode.ADAPTIVE, f.state.controlSessionId, ""))
        f.state.controlReady = false
        assertEquals(AirPodsResult.ERR_NOT_READY, f.session.setNoiseMode(NoiseMode.ADAPTIVE))
        assertEquals(AirPodsResult.ERR_NOT_READY, f.session.setNoiseModeForSession(
            NoiseMode.ADAPTIVE, f.state.controlSessionId, f.address))
        f.state.connected = false
        assertEquals(AirPodsResult.ERR_NOT_CONNECTED, f.session.setNoiseMode(NoiseMode.ADAPTIVE))
        assertEquals(AirPodsResult.ERR_NOT_CONNECTED, f.session.setNoiseModeForSession(
            NoiseMode.ADAPTIVE, f.state.controlSessionId, f.address))
        assertTrue(packets.isEmpty())
        assertNull(f.state.modeState.pending)
    }

    @Test fun p5OutOfEarReportUpdatesDigestWithoutAdoptingStoredIntent() {
        val f = Fixture(); f.information("A3049"); f.handshake()
        f.state.earStateInitialized = true
        val packets = f.recordControlPackets()
        f.mode(NoiseMode.NOISE_CANCELLATION)
        assertEquals(-1, f.state.noiseMode)
        assertEquals(NoiseMode.NOISE_CANCELLATION, f.session.uiNoiseMode)
        assertTrue(f.session.digestLine("observed").contains(" mode=1 "))
        assertTrue(packets.isEmpty())
        call(f.session, "closeSocket")
        assertTrue(f.session.digestLine("disconnected").contains(" mode=-1 "))
    }

    @Test fun p5SoftwareCycleStartsFromObservedModeAndPreservesConversationDisplay() {
        val f = Fixture(); f.information("A3049"); f.handshake()
        f.state.earStateInitialized = true
        f.state.settings.longPressNoiseModes = 0x0e
        f.mode(NoiseMode.NOISE_CANCELLATION)
        assertEquals(-1, f.state.noiseMode)
        val packets = f.recordControlPackets()
        call(f.session, "cycleListeningModeFromMask")
        assertEquals(3.toByte(), packets.first()[7])
        assertEquals(NoiseMode.TRANSPARENCY, f.state.modeState.pending!!.mode)
        f.mode(NoiseMode.TRANSPARENCY)
        f.session.setNoiseMode(NoiseMode.NOISE_CANCELLATION)
        f.mode(NoiseMode.NOISE_CANCELLATION)
        f.state.modeState.onConversationDetection(true)
        f.mode(NoiseMode.TRANSPARENCY)
        assertEquals(NoiseMode.NOISE_CANCELLATION, f.session.uiNoiseMode)
        assertTrue(f.session.digestLine("conversation").contains(" mode=1 "))
        val before = packets.size
        call(f.session, "cycleListeningModeFromMask")
        assertEquals(3.toByte(), packets[before][7])
        assertEquals(before + 2, packets.size)
    }

    @Test fun p5RetiredSessionCannotConfirmAnAcceptedMode() {
        val f = Fixture(); f.information("A3049"); f.handshake()
        val packets = f.recordControlPackets()
        assertEquals(AirPodsResult.OK, f.session.setNoiseMode(NoiseMode.ADAPTIVE))
        val old = f.state.controlSessionId
        call(f.session, "closeSocket")
        f.packet(byteArrayOf(4, 0, 4, 0, 9, 0, 0x0d, 4, 0, 0, 0), id = old)
        assertEquals(-1, f.session.confirmedNoiseMode)
        assertNull(f.state.modeState.pending)
        assertEquals(2, packets.size)
    }

    @Test fun offPermissionRejectsRetiredIdentityAndNeverQueuesAcrossHandshake() {
        val f = Fixture(); f.information("A3049"); f.handshake()
        assertEquals(AirPodsResult.OK, f.session.setBoolFeature("allow_off", false))
        val old = f.state.controlSessionId
        synchronized(f.state.pendingControls) { f.state.advanceControlSession() }
        val before = f.sink.available()
        assertEquals(AirPodsResult.ERR_NOT_READY, f.session.ensureOffModeForSession(old, f.address))
        assertEquals(AirPodsResult.ERR_NOT_READY, f.session.ensureOffModeForSession(f.state.controlSessionId, "AA:BB:CC:DD:EE:FF"))
        assertEquals(before, f.sink.available())
        f.state.controlReady = false
        assertEquals(AirPodsResult.ERR_NOT_READY,
            f.session.ensureOffModeForSession(f.state.controlSessionId, f.address))
        assertTrue(f.state.pendingControls.isEmpty())
        f.state.controlReady = true
        // A remembered restriction belongs to the retired session. Require a fresh decision.
        assertEquals(AirPodsResult.ERR_NOT_READY, f.session.ensureOffModeForSession(f.state.controlSessionId, f.address))
        assertEquals(before, f.sink.available())
        assertEquals(AirPodsResult.OK, f.session.setBoolFeature("allow_off", false))
        assertEquals(AirPodsResult.OK, f.session.ensureOffModeForSession(f.state.controlSessionId, f.address))
        assertTrue(f.session.boolFeature("allow_off"))
        assertTrue(f.sink.available() > before)
        val sent = f.sink.available()
        assertEquals(AirPodsResult.OK, f.session.ensureOffModeForSession(f.state.controlSessionId, f.address))
        assertEquals("already allowed must not write again", sent, f.sink.available())
    }

    @Test fun unknownOffPermissionDoesNotAuthorizeOrWriteAnOffRequest() {
        val f = Fixture(); f.information("A3049"); f.handshake()
        val packets = f.recordControlPackets()
        val session = f.state.controlSessionId

        assertEquals(AirPodsResult.ERR_NOT_READY, f.session.ensureOffModeForSession(session, f.address))
        assertEquals(AirPodsResult.ERR_NOT_READY, f.session.setNoiseModeForSession(NoiseMode.OFF, session, f.address))
        assertTrue("unknown permission must not write allow_off or mode: ${packets.toList()}", packets.isEmpty())
    }

    @Test fun offPermissionKeepsIdentityValidationButRunsPhysicalWriteOutsideTheSessionMonitor() {
        val f = Fixture(); f.information("A3049"); f.handshake()
        assertEquals(AirPodsResult.OK, f.session.setBoolFeature("allow_off", false))
        val expected = f.state.controlSessionId
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val result = AtomicReference<Int>()
        val failure = AtomicReference<Throwable?>()
        Shadows.shadowOf(f.socket).setOutputStream(object : PipedOutputStream() {
            override fun write(value: Int) = error("bulk write expected")
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                assertFalse("bounded physical wire I/O must run off the session monitor", Thread.holdsLock(f.state.pendingControls))
                assertEquals(expected, f.state.controlSessionId)
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS))
            }
        })
        val writer = Thread {
            try { result.set(f.session.ensureOffModeForSession(expected, f.address)) }
            catch (e: Throwable) { failure.set(e) }
        }
        try {
            writer.start()
            assertTrue(entered.await(3, TimeUnit.SECONDS))
        } finally { release.countDown(); writer.join(3_000) }
        assertFalse(writer.isAlive)
        failure.get()?.let { throw AssertionError(it) }
        assertEquals(AirPodsResult.OK, result.get())
        assertTrue(f.session.boolFeature("allow_off"))
    }

    private fun crashSupportRenewal(f: Fixture): Long {
        f.information("A3049"); f.handshake()
        val oldSession = f.state.controlSessionId
        f.state.running.set(false)
        f.session.start()
        ShadowSystemClock.advanceBy(Duration.ofMillis(10_001))
        (f.context as SupportFailureApplication).rejectSupport = true
        f.jobs.getValue("HyperPods-connect")()
        return oldSession
    }

    @Test fun unexpectedLoopExitRetiresReaderSocketEvenWhenWithdrawalAlsoThrows() {
        val f = Fixture()
        val oldSession = crashSupportRenewal(f)
        assertFalse(f.state.running.get())
        assertFalse(f.state.connected)
        assertFalse(f.session.confirmedControlReady)
        assertFalse(f.socket.isConnected)
        assertNull(f.transport.socket)
        assertNull(BluetoothConnectionManager.aacpSocket)
        assertNull(DeviceSupportChannel.token(f.address))
        assertTrue(f.state.controlSessionId > oldSession)
        assertTrue(f.state.systemLinkObservation == true)
        assertEquals(f.address, f.state.selectedAddress)
        assertEquals(1, f.state.watchdogRestarts)
        val retired = f.state.controlSessionId
        f.host.onReady(f.socket, oldSession)
        f.host.onFailure(f.socket, oldSession, LinkDropReason.CONTROL_EOF, "old EOF")
        assertEquals(retired, f.state.controlSessionId)
        assertFalse(f.session.confirmedControlReady)
    }

    @Test fun watchdogRestartsWithANewReaderAndAcceptsNewReadbacks() {
        val f = Fixture(); crashSupportRenewal(f)
        assertNull("the restart must never reuse a readerless socket", f.transport.socket)
        (f.context as SupportFailureApplication).rejectSupport = false
        val adapter = BluetoothAdapter.getDefaultAdapter()
        Shadows.shadowOf(adapter).setEnabled(true)
        Shadows.shadowOf(adapter).setBondedDevices(linkedSetOf(f.device))
        Shadows.shadowOf(f.device).setConnected(true)
        Shadows.shadowOf(f.context as Application).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
        f.state.multiDeviceEnabled = false
        f.state.localMac = "00:11:22:33:44:55"
        val replacement = Shadow.newInstanceOf(BluetoothSocket::class.java).also {
            Shadows.shadowOf(it).setOutputStream(f.output)
        }
        f.nextSocket = replacement
        val launched = CountDownLatch(1)
        // The fixture still holds the crashed loop's connect and handshake jobs.
        val restartedJobs = java.util.concurrent.CopyOnWriteArrayList<String>()
        f.onLaunch = { name ->
            restartedJobs.add(name)
            if (name == "HyperPods-handshake") launched.countDown()
        }
        val logStart = org.robolectric.shadows.ShadowLog.getLogs().size
        f.jobs.getValue("HyperPods-watchdog")()
        assertEquals(ConnectionWatchdogPolicy.RESTART_DELAY_MS, f.delays.last())
        val failure = AtomicReference<Throwable?>()
        val loop = Thread {
            try { f.jobs.getValue("HyperPods-connect")() }
            catch (error: Throwable) { failure.set(error) }
        }.apply { isDaemon = true }
        try {
            loop.start()
            if (!launched.await(3, TimeUnit.SECONDS)) {
                // Capture before stop/interrupt. The production loop also catches and logs errors.
                val stack = loop.stackTrace
                val status = "alive=${loop.isAlive}, state=${loop.state}, jobs=$restartedJobs, " +
                    "running=${f.state.running.get()}, replacement=${f.transport.socket === replacement}"
                val trace = f.session.connectionTrace().joinToString("\n")
                val errors = org.robolectric.shadows.ShadowLog.getLogs().drop(logStart)
                    .filter { it.type >= android.util.Log.ERROR }
                    .joinToString("\n") { "${it.tag}: ${it.msg} ${it.throwable ?: ""}" }
                throw AssertionError("new reader/handshake were not started ($status)\n" +
                    "${stack.joinToString("\n")}\n$trace\n$errors", failure.get())
            }
            assertSame(replacement, f.transport.socket)
            f.information("A3049", source = replacement); f.jobs.getValue("HyperPods-handshake")()
            assertTrue(f.session.confirmedControlReady)
            var received = -1
            val packet = byteArrayOf(4, 0, 4, 0, 9, 0, 0x2e, 64, 0, 0, 0)
            f.readerInput = object : InputStream() {
                var sent = false
                override fun read(): Int = error("bulk reader expected")
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    if (!sent) { sent = true; packet.copyInto(bytes, offset); return packet.size }
                    received = f.snapshot().intValues.getValue("strength_value")
                    f.session.stop()
                    return -1
                }
            }
            f.jobs.getValue("HyperPods-aacp-read")()
            assertEquals(64, received)
        } finally {
            f.session.stop()
            loop.interrupt(); loop.join(2_000)
        }
        assertFalse("connect worker leaked", loop.isAlive)
        failure.get()?.let { throw AssertionError("recovery failed", it) }
    }

    @Test fun oldLoopFinalizerCannotCloseASessionStartedWhileTheOldCallUnwinds() {
        val f = Fixture()
        f.information("A3049"); f.handshake()
        f.state.running.set(false); f.session.start()
        val oldLoop = f.jobs.getValue("HyperPods-connect")
        val app = f.context as SupportFailureApplication
        app.rejectSupport = true
        val replacement = Shadow.newInstanceOf(BluetoothSocket::class.java).also { it.connect() }
        app.beforeFailure = {
            // Reentrant platform callback models stop/start while the original call is in flight.
            app.rejectSupport = false
            f.session.stop(); f.session.start()
            f.transport.admit(replacement); f.state.connected = true
        }
        ShadowSystemClock.advanceBy(Duration.ofMillis(10_001))
        oldLoop()
        assertTrue(f.state.running.get())
        assertTrue(f.state.connected)
        assertSame(replacement, f.transport.socket)
        assertTrue(replacement.isConnected)
        assertEquals(0, f.state.watchdogRestarts)
        assertFalse(f.jobs.containsKey("HyperPods-watchdog"))
    }

    @Test fun stoppingAfterCrashRevokesTheQueuedWatchdog() {
        val f = Fixture(); crashSupportRenewal(f)
        val watchdog = f.jobs.getValue("HyperPods-watchdog")
        val loop = f.jobs.getValue("HyperPods-connect")
        (f.context as SupportFailureApplication).rejectSupport = false
        f.session.stop(); watchdog()
        assertFalse(f.state.running.get())
        assertSame(loop, f.jobs.getValue("HyperPods-connect"))
        assertNull(f.transport.socket)
    }

    @Test @Config(shadows = [ReturningSocket::class])
    fun aLateSocketStateReadCannotRetireTheRestartedLoopConnection() {
        val f = Fixture()
        f.state.running.set(false); f.session.start()
        val oldLoop = f.jobs.getValue("HyperPods-connect")
        val replacement = Shadow.newInstanceOf(BluetoothSocket::class.java).also { it.connect() }
        val oldShadow = Shadow.extract<ReturningSocket>(f.socket)
        oldShadow.beforeConnected = {
            f.session.stop(); f.session.start()
            f.transport.admit(replacement); f.state.connected = true
            false
        }
        val finished = CountDownLatch(1)
        val loop = Thread {
            try { oldLoop() } finally { finished.countDown() }
        }.apply { isDaemon = true }
        try {
            loop.start()
            assertTrue("The superseded loop must retire at the returning platform read",
                finished.await(3, TimeUnit.SECONDS))
            assertTrue(f.state.running.get())
            assertTrue(f.state.connected)
            assertSame(replacement, f.transport.socket)
            assertTrue(replacement.isConnected)
            assertEquals(0, f.state.watchdogRestarts)
        } finally {
            f.session.stop()
            loop.interrupt(); loop.join(2_000)
        }
        assertFalse(loop.isAlive)
    }

    @Test @Config(shadows = [ReturningDevice::class])
    fun aLateAclReadCannotCountAgainstTheRestartedConnection() {
        val f = Fixture()
        f.state.running.set(false); f.session.start()
        val replacement = Shadow.newInstanceOf(BluetoothSocket::class.java).also { it.connect() }
        Shadow.extract<ReturningDevice>(f.device).beforeConnected = {
            f.session.stop(); f.session.start()
            f.transport.admit(replacement); f.state.connected = true
            false
        }
        assertEquals(false, call(f.session, "aclLooksGone"))
        assertEquals("Old ACL observations must not seed a new session's failure streak",
            0, f.state.aclMissStreak)
        assertSame(replacement, f.transport.socket)
        f.state.aclMissStreak = 1
        f.session.stop()
        assertEquals("Session retirement must discard its own accumulated misses", 0, f.state.aclMissStreak)
    }

    @Test fun informationFirstKeepsSettingsRenameAndReadbacksDormantUntilHandshake() {
        val f = Fixture(); f.strength(41)
        f.information("A3049")
        assertFalse(f.session.confirmedControlReady); assertFalse(f.snapshot().connected)
        assertEquals(f.address, f.snapshot().deviceAddress); assertEquals("", f.session.connectedDeviceAddress)
        assertEquals("", f.snapshot().textValues["model_number"])
        assertEquals(-1, f.snapshot().intValues["strength_value"])
        assertNull(f.snapshot().intValues["identity_result"])
        assertEquals(AirPodsResult.ERR_NOT_READY, f.session.setDeviceName("Renamed"))
        assertEquals(AirPodsResult.ERR_NOT_READY, f.session.setMicMode(1))
        assertNull(DeviceSupportChannel.token(f.address)); assertTrue(f.writes.isEmpty())
        var queued = 0
        assertEquals(AirPodsResult.OK, f.session.submitControl("recorded") { queued++; AirPodsResult.OK })
        f.handshake()
        assertTrue(f.session.confirmedControlReady); assertTrue(f.snapshot().connected)
        assertEquals(f.address, f.session.connectedDeviceAddress)
        assertEquals(AirPodsResult.OK, f.snapshot().intValues["identity_result"])
        assertEquals(41, f.snapshot().intValues["strength_value"])
        assertEquals("1", f.snapshot().textValues["strength_sequence"])
        assertEquals(1, queued); assertTrue(f.state.earlyReadbacks.isEmpty())
        assertFalse(f.writes.contains("owns")); assertNotNull(DeviceSupportChannel.token(f.address))
    }

    @Test fun handshakeFirstWaitsForSupportedInformationThenConsumesOnlyCurrentReadbacks() {
        val f = Fixture(); f.handshake()
        assertEquals(6, f.writes.size); assertFalse(f.snapshot().connected)
        f.strength(63); assertEquals(-1, f.snapshot().intValues["strength_value"])
        f.information("A3049")
        assertTrue(f.snapshot().connected); assertEquals(63, f.snapshot().intValues["strength_value"])
        assertEquals(listOf("unknown", "keys-both", "notifications"), f.writes.drop(6))
    }

    @Test fun informationParserKeepsConsecutiveEmptyIdentityAndMetadataSlots() {
        val f = Fixture()
        val manager = field(f.session, "aacp") as AACPManager
        val parsed = manager.parseInformationPacket(f.informationPacket("", metadata =
            listOf("Apple", "", "", "9A456", "", "", "left", "", "")))

        assertEquals("", parsed.name)
        assertEquals("A3049", parsed.modelNumber)
        assertEquals("Apple", parsed.manufacturer)
        assertEquals("", parsed.serialNumber)
        assertEquals("", parsed.version1)
        assertEquals("9A456", parsed.version2)
        assertEquals("", parsed.hardwareRevision)
        assertEquals("", parsed.updaterIdentifier)
        assertEquals("left", parsed.leftSerialNumber)
        assertEquals("", parsed.rightSerialNumber)
        assertEquals("", parsed.version3)
        val empty = manager.parseInformationPacket(byteArrayOf(4, 0, 4, 0, 0x1d, 0, 0))
        assertEquals("", empty.name)
        assertEquals("", empty.modelNumber)
        assertEquals("", empty.manufacturer)
    }

    @Test fun blankInformationModelRetainsItsSlotAndFailsAsRetryableIdentity() {
        val f = Fixture()
        val packet = f.informationPacket("AirPods", model = "", metadata = listOf("Apple", "serial", "8A123"))
        val parsed = (field(f.session, "aacp") as AACPManager).parseInformationPacket(packet)
        assertEquals("AirPods", parsed.name)
        assertEquals("", parsed.modelNumber)
        assertEquals("Apple", parsed.manufacturer)
        assertEquals("serial", parsed.serialNumber)
        assertEquals("8A123", parsed.version1)

        f.packet(packet)

        assertFalse("missing model is not evidence of unsupported hardware", f.address in f.state.rejectedAddresses)
        assertEquals(AirPodsResult.ERR_NOT_READY, f.snapshot().intValues["identity_result"])
        assertFalse(f.session.confirmedControlReady)
        assertFalse(f.socket.isConnected)
        assertNull(f.transport.socket)
        assertNull(DeviceSupportChannel.token(f.address))
    }

    @Test fun completeInformationKeepsExistingSupportedIdentityAndMetadataLayout() {
        val f = Fixture()
        val packet = f.informationPacket("Current AirPods", metadata = listOf(
            "Apple", "serial", "8A123", "8A122", "hardware", "updater", "left", "right", "8A124"))
        val parsed = (field(f.session, "aacp") as AACPManager).parseInformationPacket(packet)
        assertEquals("Current AirPods", parsed.name)
        assertEquals("A3049", parsed.modelNumber)
        assertEquals("Apple", parsed.manufacturer)
        assertEquals("serial", parsed.serialNumber)
        assertEquals("8A123", parsed.version1)
        assertEquals("8A122", parsed.version2)
        assertEquals("hardware", parsed.hardwareRevision)
        assertEquals("updater", parsed.updaterIdentifier)
        assertEquals("left", parsed.leftSerialNumber)
        assertEquals("right", parsed.rightSerialNumber)
        assertEquals("8A124", parsed.version3)

        f.packet(packet); f.handshake()

        assertTrue(f.session.confirmedControlReady)
        assertEquals("A3049", f.snapshot().textValues["model_number"])
        assertEquals("Current AirPods", f.snapshot().textValues["device_name"])
        assertEquals("serial", f.snapshot().textValues["serial"])
    }

    @Test fun identityTimeoutAndBlankReportRemainRetryableWithinTheExistingBudget() {
        for (blankReport in listOf(false, true)) {
            val f = Fixture()
            val now = android.os.SystemClock.elapsedRealtime()
            f.state.connectionPolicy.observeSystemLink(true, now)
            f.deadline()
            if (blankReport) f.information("") else f.runDeadline()
            assertFalse("a missing identity is not a permanent hardware rejection", f.address in f.state.rejectedAddresses)
            assertEquals(AirPodsResult.ERR_NOT_READY, f.snapshot().intValues["identity_result"])
            assertEquals(1, f.state.connectionPolicy.recoveryAttempts())
            assertTrue(f.state.connectionPolicy.canOpen(true, false, now))
            assertTrue(f.state.systemLinkObservation == true)
            assertFalse(f.session.confirmedControlReady)
            assertFalse(f.socket.isConnected)
            assertNull(DeviceSupportChannel.token(f.address))
            repeat(4) {
                val replacement = Shadow.newInstanceOf(BluetoothSocket::class.java).also { it.connect() }
                f.transport.admit(replacement); f.state.connected = true
                call(f.session, "startIdentityDeadline", replacement, f.state.controlSessionId)
                f.runDeadline()
            }
            assertEquals(5, f.state.connectionPolicy.recoveryAttempts())
            assertFalse("idle failures must stop at the existing budget", f.state.connectionPolicy.canOpen(true, false, now))
            f.state.connectionPolicy.cancel(LinkDropReason.USER_DISCONNECTED)
            f.state.connectionPolicy.observeSystemLink(false, now)
            f.state.connectionPolicy.observeSystemLink(true, now + 1)
            assertFalse("system reconnect must not override user cancellation", f.state.connectionPolicy.canOpen(true, false, now + 1))
        }
    }

    @Test fun legacyMixedRejectionAllowsFreshVerificationWithoutLosingSettings() {
        val context = RuntimeEnvironment.getApplication()
        val address = "11:22:33:44:55:77"
        val prefs = context.getSharedPreferences("hyperpods_session", 0)
        prefs.edit().putStringSet("unsupported_device_addresses", setOf(address))
            .putString("device_mac", address).putString("verified_device_model", "A3049").commit()
        val profile = context.getSharedPreferences("hyperpods_session_device_$address", 0)
        profile.edit().putInt("tone_volume", 62).commit()
        val f = Fixture(address)
        val adapter = BluetoothAdapter.getDefaultAdapter()
        Shadows.shadowOf(adapter).setEnabled(true)
        Shadows.shadowOf(adapter).setBondedDevices(linkedSetOf(f.device))
        assertEquals("legacy timeouts must not exclude a paired target", f.device, call(f.session, "findAirPodsDevice"))
        assertFalse(f.session.confirmedControlReady)
        f.handshake()
        assertFalse("a cached model cannot admit this socket", f.session.confirmedControlReady)
        f.information("A3049")
        assertTrue(f.session.confirmedControlReady)
        assertEquals(62, profile.getInt("tone_volume", -1))
        assertEquals(setOf(address), prefs.getStringSet("unsupported_device_addresses", emptySet()))
        f.close()
        val unsupported = Fixture(address)
        unsupported.information("A2096")
        assertFalse(unsupported.session.confirmedControlReady)
        assertTrue(address in prefs.getStringSet("unsupported_device_addresses_v2", emptySet()).orEmpty())
        assertNull(call(unsupported.session, "findAirPodsDevice"))
        val next = Fixture(address)
        assertNull("confirmed unsupported identity must survive restart", call(next.session, "findAirPodsDevice"))
        assertEquals(62, profile.getInt("tone_volume", -1))
    }

    @Test fun identityTimeoutRecoversOnANewSocketWithoutReselectingTheDevice() {
        val f = Fixture(); f.deadline(); f.runDeadline()
        val adapter = BluetoothAdapter.getDefaultAdapter()
        Shadows.shadowOf(adapter).setEnabled(true)
        Shadows.shadowOf(adapter).setBondedDevices(linkedSetOf(f.device))
        Shadows.shadowOf(f.device).setConnected(true)
        Shadows.shadowOf(f.context as Application).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
        f.state.localMac = "00:11:22:33:44:55"
        val replacement = Shadow.newInstanceOf(BluetoothSocket::class.java).also {
            Shadows.shadowOf(it).setOutputStream(f.output)
        }
        f.nextSocket = replacement
        val launched = CountDownLatch(1)
        f.onLaunch = { if (it == "HyperPods-handshake") launched.countDown() }
        f.state.running.set(false); f.session.start()
        val failure = AtomicReference<Throwable?>()
        val loop = Thread {
            try { f.jobs.getValue("HyperPods-connect")() }
            catch (error: Throwable) { failure.set(error) }
        }.apply { isDaemon = true }
        try {
            loop.start()
            assertTrue("ordinary recovery must discover the same paired device", launched.await(3, TimeUnit.SECONDS))
            assertSame(replacement, f.transport.socket)
            assertFalse(f.session.confirmedControlReady)
            assertNull("the new socket must not inherit the previous identity failure",
                f.snapshot().intValues["identity_result"])
            f.information("A3049", source = replacement); f.jobs.getValue("HyperPods-handshake")()
            assertTrue(f.session.confirmedControlReady)
            assertEquals(0, f.state.connectionPolicy.recoveryAttempts())
            assertFalse(f.writes.contains("owns"))
        } finally {
            f.session.stop(); loop.interrupt(); loop.join(2_000)
        }
        assertFalse(loop.isAlive)
        failure.get()?.let { throw AssertionError("recovery failed", it) }
    }

    @Test fun historicallyLateLiveIdentityCanAdmitBeforeTheBoundedDeadline() {
        val f = Fixture(); f.deadline(); f.handshake()
        var pendingControl = 0
        f.session.submitControl("late-model") { pendingControl++; AirPodsResult.OK }
        assertFalse(f.session.confirmedControlReady)
        f.onSleep = { duration ->
            // Historical real socket: first INFORMATION arrived 15.545 s after connect.
            if (duration >= 15_545L) f.information("A3049")
        }
        f.runDeadline()
        assertTrue("a live supported report at 15.545 s must still reach admission", f.session.confirmedControlReady)
        assertEquals(1, pendingControl)
        assertFalse(f.state.rejectedAddresses.contains(f.address))
    }

    @Test fun rejectedAndMissingIdentityRetainTargetAndTerminalResultWithoutBreakingSystemLink() {
        for ((model, result) in listOf("A2096" to AirPodsResult.ERR_UNSUPPORTED,
            "A2968" to AirPodsResult.ERR_UNSUPPORTED)) {
            val f = Fixture(); val originalSession = f.state.controlSessionId
            f.strength(77); f.information(model)
            val snapshot = f.snapshot()
            assertFalse(snapshot.connected); assertEquals(f.address, snapshot.deviceAddress)
            assertTrue(snapshot.sessionId > originalSession); assertEquals(result, snapshot.intValues["identity_result"])
            assertTrue(f.state.systemLinkObservation == true); assertTrue(f.state.rejectedAddresses.contains(f.address))
            assertTrue(f.state.earlyReadbacks.isEmpty()); assertTrue(f.writes.isEmpty())
            assertEquals(-1, snapshot.intValues["strength_value"]); assertEquals("0", snapshot.textValues["battery_sequence"])
        }
        val timeout = Fixture(); timeout.deadline(); timeout.runDeadline()
        assertEquals(listOf(20_000L), timeout.delays)
        assertEquals(AirPodsResult.ERR_NOT_READY, timeout.snapshot().intValues["identity_result"])
        assertEquals(timeout.address, timeout.snapshot().deviceAddress)
        assertTrue(timeout.state.systemLinkObservation == true)
    }

    @Test fun realReaderInformationAdmissionAllowsConcurrentCloseWhilePhysicalOutputIsBlocked() {
        val f = Fixture()
        f.handshake() // The genuine owner is awaiting live INFORMATION, not yet admitted.
        assertFalse(f.session.confirmedControlReady)
        val oldSession = f.state.controlSessionId
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writeExited = CountDownLatch(1)
        val closeCompleted = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        Shadows.shadowOf(f.socket).setOutputStream(object : PipedOutputStream() {
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                entered.countDown()
                try {
                    // Neither socket close nor interrupt is allowed to pretend this physical
                    // producer returned. The test explicitly releases it after replacement.
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (release.count != 0L && System.nanoTime() < deadline) {
                        try { release.await(100, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { }
                    }
                    check(release.count == 0L) { "test did not release physical output" }
                } catch (error: Throwable) {
                    // PacketWriter converts producer failure to false; preserve it for this thread.
                    failure.compareAndSet(null, error)
                    throw error
                } finally { writeExited.countDown() }
            }
            override fun flush() {}
        })
        f.physicalAdmissionWrites = true
        val payload = f.informationPacket("Reader AirPods").let { it.copyOfRange(8, it.size) }
        assertTrue(payload.size in 1..255)
        // Use the actual decoder's length-delimited INFORMATION framing, not host.onPacket.
        val information = byteArrayOf(4, 0, 4, 0, 0x1d, 0, 1, payload.size.toByte(), 0) + payload
        f.readerInput = ByteArrayInputStream(information)
        f.transport.startReader(f.socket, oldSession)
        val reader = Thread({
            try { f.jobs.getValue("HyperPods-aacp-read")() } catch (error: Throwable) { failure.set(error) }
        }, "real-reader-information").apply { isDaemon = true }
        val closer = Thread({
            try { call(f.session, "closeSocket") } catch (error: Throwable) { failure.set(error) }
            finally { closeCompleted.countDown() }
        }, "concurrent-owner-close").apply { isDaemon = true }
        var replacement: BluetoothSocket? = null
        try {
            reader.start()
            assertTrue("live reader INFORMATION must reach the real physical admission write", entered.await(1, TimeUnit.SECONDS))
            // Read the volatile state directly: the owner getter itself takes pendingControls,
            // which would hide the old outer-monitor deadlock until the writer timed out.
            assertFalse("a started physical write is not control readiness", f.state.controlReady)
            closer.start()
            assertTrue("close must not wait for the reader's outer owner monitor", closeCompleted.await(1, TimeUnit.SECONDS))
            failure.get()?.let { throw AssertionError("concurrent close failed", it) }
            assertEquals("physical output is still blocked after close", 1L, writeExited.count)
            assertFalse(f.socket.isConnected)
            assertNull(f.transport.socket)
            assertTrue(f.state.controlSessionId > oldSession)
            val replacementSession = f.state.controlSessionId
            replacement = Shadow.newInstanceOf(BluetoothSocket::class.java).also {
                Shadows.shadowOf(it).setOutputStream(f.output)
                it.connect()
            }
            f.state.connected = true
            f.transport.admit(replacement)
            assertTrue("reader must still be waiting on the physical admission, not its timeout", reader.isAlive)
            release.countDown()
            assertTrue("the real physical producer must return before inspecting the result", writeExited.await(1, TimeUnit.SECONDS))
            reader.join(1_000)
            assertFalse("retired reader must unwind after its real physical producer returns", reader.isAlive)
            failure.get()?.let { throw AssertionError("reader admission failed", it) }
            assertEquals(replacementSession, f.state.controlSessionId)
            assertSame("late reader failure cannot retire the replacement socket", replacement, f.transport.socket)
            assertTrue(replacement.isConnected)
            assertFalse("old INFORMATION/write completion cannot admit the new generation", f.session.confirmedControlReady)
            assertNull(DeviceSupportChannel.token(f.address))
        } finally {
            release.countDown()
            reader.join(2_000)
            if (closer.state != Thread.State.NEW) closer.join(2_000)
            replacement?.close()
        }
    }

    @Test fun retiredSocketCallbacksCannotAdmitOrReplayIntoAReplacement() {
        val f = Fixture(); f.deadline(); f.strength(99)
        var queued = 0
        f.session.submitControl("old") { queued++; AirPodsResult.OK }
        val oldId = f.state.controlSessionId
        call(f.session, "closeSocket")
        val replacementAddress = "11:22:33:44:55:66"
        val replacement = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(replacementAddress)
        val nextSocket = Shadow.newInstanceOf(BluetoothSocket::class.java).also { it.connect() }
        f.state.airPodsDevice = replacement; f.state.selectedAddress = replacementAddress; f.state.connected = true
        f.transport.admit(nextSocket)
        f.host.onReady(f.socket, oldId)
        f.packet(byteArrayOf(4, 0, 4, 0, 9, 0, 0x2e, 77, 0, 0, 0), id = oldId)
        f.runDeadline()
        assertEquals(0, queued); assertTrue(f.state.earlyReadbacks.isEmpty())
        assertTrue(f.writes.isEmpty()); assertFalse(f.state.identityHandshakeComplete)
        assertEquals(replacementAddress, f.snapshot().deviceAddress); assertNull(f.snapshot().intValues["identity_result"])
        assertTrue(nextSocket.isConnected)
    }

    @Test fun lateAdmissionWriteFailureClosesCurrentModuleSocket() {
        val f = Fixture(); f.handshake(); f.rejectNotifications = true
        f.information("A3049")
        assertFalse(f.state.connected); assertFalse(f.session.confirmedControlReady)
        assertFalse(f.socket.isConnected); assertTrue(f.state.systemLinkObservation == true)
        assertNull(DeviceSupportChannel.token(f.address))
        assertEquals(f.context.getString(R.string.connection_handshake_failed), f.snapshot().textValues["status"])
    }

    @Test fun earlyPeerSourceSuppressesOwnershipBeforeTheAdmissionWrites() {
        // Identical single-device/routing inputs let the peer report itself decide ownership.
        // Missing enhancement access/permission or a true desired preference must not make
        // this pass vacuously: this branch intentionally exercises an activated integration.
        for (sourceType in listOf(0, 1, 2)) {
            val f = Fixture()
            assertTrue(EnhancementAccess.active(f.context))
            f.state.multiDeviceDesired = false
            f.state.multiDeviceEnabled = false
            f.state.localMac = "00:11:22:33:44:55"
            Shadows.shadowOf(f.context as Application).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
            ProtocolSession::class.java.getDeclaredField("runtimeHost").apply { isAccessible = true }
                .set(f.session, RuntimeHostEvidence(preciseRoutingReady = true, localAddress = f.state.localMac))
            if (sourceType != 0) {
                f.packet(byteArrayOf(4, 0, 4, 0, 0x0e, 0, 6, 5, 4, 3, 2, 1, sourceType.toByte()))
            }
            f.handshake(); assertFalse(f.writes.contains("owns"))
            assertEquals("settings stay dormant before model confirmation", 0, f.sink.available())
            f.information("A3049")
            assertTrue("source=$sourceType status=${f.snapshot().textValues["status"]}", f.snapshot().connected)
            assertTrue(f.session.confirmedControlReady)
            assertEquals("peer source must be the ownership guard", if (sourceType == 0) 1 else 0,
                f.writes.count { it == "owns" })
            val bytes = ByteArray(f.sink.available())
            assertEquals(bytes.size, f.sink.read(bytes))
            assertArrayEquals("admission restores only this host's stem subscription",
                byteArrayOf(4, 0, 4, 0, 9, 0, 0x39, 7, 0, 0, 0), bytes)
            val expected = if (sourceType == 0) listOf("unknown", "keys-both", "owns", "notifications")
                else listOf("unknown", "keys-both", "notifications")
            assertEquals(expected, f.writes.drop(6))
        }
    }

    @Test fun inactiveEnhancementKeepsBasicControlReadyWithoutClaimingAudio() {
        val f = Fixture()
        assertTrue(SystemEnhancementPreferences.setPaused(f.context, true))
        assertFalse(EnhancementAccess.active(f.context))
        f.state.multiDeviceDesired = false
        f.state.multiDeviceEnabled = false
        f.state.localMac = "00:11:22:33:44:55"
        Shadows.shadowOf(f.context as Application).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
        ProtocolSession::class.java.getDeclaredField("runtimeHost").apply { isAccessible = true }
            .set(f.session, RuntimeHostEvidence(preciseRoutingReady = true, localAddress = f.state.localMac))
        f.handshake()
        f.information("A3049")
        assertTrue(f.snapshot().connected)
        assertTrue(f.session.confirmedControlReady)
        assertFalse(f.writes.contains("owns"))
        assertTrue(f.state.systemLinkObservation == true)
        val rejected = AirPodsResult.ERR_NOT_READY
        assertEquals(rejected, f.session.takeOverAudio())
        assertEquals(rejected, f.session.returnAudio(f.address, f.state.controlSessionId,
            f.state.peerAudio.generation))
        assertEquals(rejected, f.session.setMultiDeviceEnabled(true))
        assertEquals(AirPodsResult.OK, f.session.setMultiDeviceEnabled(false))
        assertTrue("disabling leaves ordinary audio connected", f.state.systemLinkObservation == true)
    }

    @Test fun recreatedOwnerCanAuthorizeTheSameAddressWithoutReusingTheOldToken() {
        val first = Fixture(); first.information("A3049"); first.handshake()
        val oldToken = DeviceSupportChannel.token(first.address)!!
        first.close()
        val retiredSession = first.state.controlSessionId
        val replacement = Fixture(first.address)
        replacement.information("A3049"); replacement.handshake()
        assertTrue(replacement.session.confirmedControlReady)
        assertTrue(replacement.state.controlSessionId > retiredSession)
        val newToken = DeviceSupportChannel.token(first.address)!!
        assertEquals(replacement.state.controlSessionId, newToken.session)
        assertNotEquals(oldToken, newToken)
        DeviceSupportChannel.publish(first.context, first.address, "A3049", oldToken.session, true)
        assertEquals("a retired owner's late renewal cannot replace the new lease", newToken,
            DeviceSupportChannel.token(first.address))
    }

    @Test fun discoveryOnlyUsesSavedAddressOrAirPodsNameAndKeepsDenial() {
        val f = Fixture(); val adapter = BluetoothAdapter.getDefaultAdapter()
        val shadow = Shadows.shadowOf(adapter); shadow.setEnabled(true)
        val prefs = f.context.getSharedPreferences("hyperpods_session", 0)
        val renamed = adapter.getRemoteDevice("11:22:33:44:55:66")
        Shadows.shadowOf(renamed).setName("My headphones")
        shadow.setBondedDevices(linkedSetOf(renamed))
        f.state.selectedAddress = ""
        prefs.edit().clear().putString("device_name", "My headphones").commit()
        assertNull(call(f.session, "findAirPodsDevice"))
        Shadows.shadowOf(renamed).setName("Beats Studio")
        assertNull(call(f.session, "findAirPodsDevice"))
        prefs.edit().putString("device_mac", renamed.address).commit()
        assertEquals(renamed, call(f.session, "findAirPodsDevice"))
        prefs.edit().remove("device_mac").putStringSet("unsupported_device_addresses_v2", setOf(renamed.address)).commit()
        Shadows.shadowOf(renamed).setName("AirPods")
        shadow.setBondedDevices(emptySet())
        assertNull(call(f.session, "findAirPodsDevice"))
        shadow.setBondedDevices(linkedSetOf(renamed, f.device))
        Shadows.shadowOf(f.device).setName("AirPods")
        assertEquals(f.device, call(f.session, "findAirPodsDevice"))
        assertEquals(setOf(renamed.address), prefs.getStringSet("unsupported_device_addresses_v2", emptySet()))
        f.state.selectedAddress = renamed.address
        assertNull(call(f.session, "findAirPodsDevice"))
    }

    @Test fun explicitPairedSelectionAlwaysStartsNewVerificationEvenAtSameAddress() {
        val f = Fixture(); val adapter = BluetoothAdapter.getDefaultAdapter()
        Shadows.shadowOf(f.context as Application).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
        Shadows.shadowOf(adapter).setEnabled(true)
        Shadows.shadowOf(adapter).setBondedDevices(linkedSetOf(f.device))
        f.information("A3049"); f.handshake()
        val oldSession = f.snapshot().sessionId
        assertEquals(AirPodsResult.ERR_INVALID_ARG, f.session.requestConnectDevice("invalid"))
        assertEquals(AirPodsResult.ERR_INVALID_ARG, f.session.requestConnectDevice("11:22:33:44:55:66"))
        assertEquals(oldSession, f.snapshot().sessionId)
        assertEquals(AirPodsResult.OK, f.session.requestConnectDevice(f.address))
        assertTrue(f.snapshot().sessionId > oldSession); assertFalse(f.snapshot().connected)
        assertNull(f.snapshot().intValues["identity_result"]); assertEquals(f.address, f.snapshot().deviceAddress)
        assertNull(DeviceSupportChannel.token(f.address)); assertFalse(f.socket.isConnected)
        f.state.running.set(false)
    }

    @Test fun targetBoundSystemProbeCannotUseAnOldSelectionOrUnboundModelCache() {
        val f = Fixture(); f.state.connected = false
        val known = f.context.getSharedPreferences(DeviceSupportChannel.PREFS, 0)
        f.context.getSharedPreferences("hyperpods_session", 0).edit().putString("model_number", "A3049").commit()
        assertFalse(f.session.requestBatteryProbe(f.address))
        known.edit().putString(f.address, "A3049").commit()
        synchronized(f.state.pendingControls) { f.state.selectedAddress = "11:22:33:44:55:66" }
        assertFalse(f.session.requestBatteryProbe(f.address)); assertFalse(f.state.immediateAttempt)
        f.state.selectedAddress = f.address
        f.state.rejectedAddresses += f.address
        assertFalse(f.session.requestBatteryProbe(f.address)); f.state.rejectedAddresses.clear()
        assertTrue(f.session.requestBatteryProbe(f.address)); assertTrue(f.state.immediateAttempt)
        assertFalse(f.session.confirmedControlReady); assertNull(DeviceSupportChannel.token(f.address))
    }

    @Test fun closingModuleSessionCancelsCaseFindAndDropsItsPostedStatus() {
        val f = Fixture(); f.information("A3049"); f.handshake()
        f.state.isCaseConnected = true
        Shadows.shadowOf(f.context as Application).denyPermissions(android.Manifest.permission.BLUETOOTH_SCAN)
        assertEquals(AirPodsResult.ERR_NOT_READY, f.session.playCaseFindSound())
        val find = field(f.session, "findMyCaseSound")!!
        (field(find, "busy") as java.util.concurrent.atomic.AtomicBoolean).set(true)
        call(f.session, "closeSocket")
        assertFalse((field(find, "busy") as java.util.concurrent.atomic.AtomicBoolean).get())
        assertFalse(f.session.confirmedControlReady)
        f.state.statusMessage = "replacement status"
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals("replacement status", f.snapshot().textValues["status"])
    }

    @Test fun renameSubmittedDuringHandshakeNeverReachesTheAdmittedHeadset() {
        val f = Fixture()
        val backend = me.hyperpods.bridge.backend.ProtocolAirPodsBackend(f.context)
        backend.javaClass.getDeclaredField("session").apply { isAccessible = true }.set(backend, f.session)
        val packets = f.recordControlPackets()
        val result = backend.setDeviceName("A draft")
        f.information("A3049", "Device B"); f.handshake()
        assertTrue(f.session.confirmedControlReady)
        assertEquals(0, packets.count { it.getOrNull(4) == 0x1a.toByte() })
        assertEquals("Device B", f.session.deviceName)
        assertEquals(AirPodsResult.ERR_NOT_READY, result)
    }

    @Test fun scopedRenameRechecksAddressAndPhysicalSessionAtTheWrite() {
        val f = Fixture()
        val backend = me.hyperpods.bridge.backend.ProtocolAirPodsBackend(f.context)
        backend.javaClass.getDeclaredField("session").apply { isAccessible = true }.set(backend, f.session)
        val edit = me.hyperpods.bridge.backend.ScopedRenameEdit(f.address, f.state.controlSessionId, "书房")
        fun submit(value: me.hyperpods.bridge.backend.ScopedRenameEdit) = backend.setExtendedConfigJson(value.encode())
        assertEquals(AirPodsResult.ERR_NOT_READY, submit(edit))
        assertTrue(f.state.pendingControls.isEmpty())
        f.information("A3049", "Device B"); f.handshake()
        val packets = f.recordControlPackets()
        assertEquals(AirPodsResult.ERR_NOT_READY, submit(edit.copy(address = "11:22:33:44:55:66")))
        assertEquals(AirPodsResult.ERR_NOT_READY, submit(edit.copy(sessionId = edit.sessionId + 1)))
        assertEquals("Device B", f.session.deviceName)
        assertTrue(packets.isEmpty())
        assertEquals(AirPodsResult.OK, submit(edit))
        assertEquals(1, packets.count { it.getOrNull(4) == 0x1a.toByte() })
        assertEquals("书房", f.session.deviceName)
    }

    @Test @Config(shadows = [ReturningDevice::class])
    fun satisfiedWearProbeWaitsUntilUserWake() = exerciseWearProbeWait(received = true)

    @Test @Config(shadows = [ReturningDevice::class])
    fun expiredWearProbeWaitsUntilUserWake() = exerciseWearProbeWait(received = false)

    private fun exerciseWearProbeWait(received: Boolean) {
        val f = Fixture(); f.information("A3049"); f.handshake()
        f.state.settings.earDetection = true
        f.state.systemLinkObservation = true
        ShadowSystemClock.advanceBy(Duration.ofMillis(1))
        val policy = f.state.connectionPolicy
        assertTrue(policy.requestProbe(android.os.SystemClock.elapsedRealtime()))
        if (received) f.battery() else ShadowSystemClock.advanceBy(Duration.ofSeconds(16))
        val wake = field(f.session, "connectionWake") as ConnectionWakeSignal
        val generation = f.state.connectLoopGeneration
        wake.start(generation)
        val first = CountDownLatch(1)
        val second = CountDownLatch(1)
        val shadow = Shadow.extract<ReturningDevice>(f.device)
        shadow.beforeConnected = {
            shadow.beforeConnected = { second.countDown(); true }
            first.countDown(); true
        }
        val loop = Thread { call(f.session, "tryConnectLoop", generation) }.apply { isDaemon = true }
        try {
            loop.start()
            assertTrue("first ACL read", first.await(3, TimeUnit.SECONDS))
            assertFalse("no ACL spin", second.await(200, TimeUnit.MILLISECONDS))
            assertEquals(Thread.State.TIMED_WAITING, loop.state)
            assertTrue(loop.stackTrace.any { it.methodName == "awaitChange" })
            assertEquals(0L, policy.probeConnectBudgetMs(android.os.SystemClock.elapsedRealtime()))
            f.session.requestImmediateAttempt()
            assertTrue("user request wakes the observer", second.await(1, TimeUnit.SECONDS))
            assertSame(f.socket, f.transport.socket)
        } finally {
            f.state.running.set(false); wake.stop(generation); loop.join(1_000)
        }
    }

    @Test fun completedProbeRetainedForWearClosesExactlyOnceAfterObservationEnds() {
        val f = Fixture(); f.information("A3049"); f.handshake()
        f.state.settings.earDetection = true
        f.state.systemLinkObservation = true
        ShadowSystemClock.advanceBy(Duration.ofMillis(1))
        assertTrue(f.state.connectionPolicy.requestProbe(android.os.SystemClock.elapsedRealtime()))
        val original = f.state.controlSessionId
        f.battery()
        repeat(3) { assertFalse("wear observation retains, but must not consume, probe retirement", f.retireProbe()) }
        assertSame(f.socket, f.transport.socket)
        assertEquals(original, f.state.controlSessionId)
        f.state.settings.earDetection = false
        assertTrue(f.retireProbe())
        assertNull(f.transport.socket)
        assertTrue(f.state.controlSessionId > original)
        val retired = f.state.controlSessionId
        assertFalse(f.retireProbe())
        assertEquals("the physical session is retired once", retired, f.state.controlSessionId)
    }

    @Test fun userControlPromotionPreventsARetainedCompletedProbeFromClosingTheSession() {
        val f = Fixture(); f.information("A3049"); f.handshake()
        f.state.settings.earDetection = true
        f.state.systemLinkObservation = true
        ShadowSystemClock.advanceBy(Duration.ofMillis(1))
        assertTrue(f.state.connectionPolicy.requestProbe(android.os.SystemClock.elapsedRealtime()))
        f.battery()
        assertFalse(f.retireProbe())
        val original = f.state.controlSessionId
        assertEquals(AirPodsResult.OK, f.session.setNoiseMode(NoiseMode.ADAPTIVE))
        f.state.settings.earDetection = false
        repeat(2) { assertFalse("a real control promotes the old read-only lane", f.retireProbe()) }
        assertSame(f.socket, f.transport.socket)
        assertEquals(original, f.state.controlSessionId)
        assertTrue(f.session.confirmedControlReady)
    }

    @Test fun failedOrRefusedModeRequestsDoNotPromoteARetainedCompletedProbe() {
        for (refusal in listOf("invalid", "off_not_permitted", "stale_scoped", "wrong_address_scoped",
            "scoped_invalid", "scoped_off_not_permitted", "scoped_write_failure", "write_failure")) {
            val f = Fixture(); f.information("A3049"); f.handshake()
            f.state.settings.earDetection = true
            f.state.systemLinkObservation = true
            ShadowSystemClock.advanceBy(Duration.ofMillis(1))
            assertTrue(f.state.connectionPolicy.requestProbe(android.os.SystemClock.elapsedRealtime()))
            f.battery()
            assertFalse(f.retireProbe())
            val writeFailure = refusal.endsWith("write_failure")
            val packets = f.recordControlPackets(rejectPacket = if (writeFailure) 1 else 0)
            val result = when (refusal) {
                "invalid" -> f.session.setNoiseMode(99)
                "off_not_permitted" -> f.session.setNoiseMode(NoiseMode.OFF)
                "stale_scoped" -> f.session.setNoiseModeForSession(
                    NoiseMode.ADAPTIVE, f.state.controlSessionId - 1, f.address)
                "wrong_address_scoped" -> f.session.setNoiseModeForSession(
                    NoiseMode.ADAPTIVE, f.state.controlSessionId, "11:22:33:44:55:66")
                "scoped_invalid" -> f.session.setNoiseModeForSession(99, f.state.controlSessionId, f.address)
                "scoped_off_not_permitted" -> f.session.setNoiseModeForSession(
                    NoiseMode.OFF, f.state.controlSessionId, f.address)
                "scoped_write_failure" -> f.session.setNoiseModeForSession(
                    NoiseMode.ADAPTIVE, f.state.controlSessionId, f.address)
                else -> f.session.setNoiseMode(NoiseMode.ADAPTIVE)
            }
            val expected = when (refusal) {
                "invalid", "scoped_invalid" -> AirPodsResult.ERR_INVALID_ARG
                "off_not_permitted", "scoped_off_not_permitted" -> AirPodsResult.ERR_NOT_READY
                "stale_scoped", "wrong_address_scoped" -> AirPodsResult.ERR_NOT_READY
                else -> AirPodsResult.ERR_PROTOCOL
            }
            assertEquals(refusal, expected, result)
            assertEquals(refusal, if (writeFailure) 1 else 0, packets.size)
            assertNull(f.state.modeState.pending)
            assertTrue("$refusal must retain the read-only probe retirement token",
                f.state.connectionPolicy.shouldCloseProbeSession(
                    android.os.SystemClock.elapsedRealtime(), preservePending = true))

            f.state.settings.earDetection = false
            assertTrue("$refusal cannot turn a failed control into session ownership", f.retireProbe())
            assertNull(f.transport.socket)
            assertFalse(f.retireProbe())
        }
    }

    @Test fun acceptedScopedModeRequestPromotesARetainedProbeWithoutFabricatingAReadback() {
        val f = Fixture(); f.information("A3049"); f.handshake()
        f.state.settings.earDetection = true
        f.state.systemLinkObservation = true
        ShadowSystemClock.advanceBy(Duration.ofMillis(1))
        assertTrue(f.state.connectionPolicy.requestProbe(android.os.SystemClock.elapsedRealtime()))
        f.battery()
        assertFalse(f.retireProbe())
        val packets = f.recordControlPackets()
        val original = f.state.controlSessionId

        assertEquals(AirPodsResult.OK, f.session.setNoiseModeForSession(
            NoiseMode.ADAPTIVE, original, f.address))

        assertEquals(2, packets.size)
        assertNotNull(f.state.modeState.pending)
        assertEquals("a successful write is still not a device confirmation", -1, f.session.confirmedNoiseMode)
        f.state.settings.earDetection = false
        repeat(2) { assertFalse(f.retireProbe()) }
        assertSame(f.socket, f.transport.socket)
        assertEquals(original, f.state.controlSessionId)
        assertTrue(f.session.confirmedControlReady)
    }

    @Test fun completedProbeRetainsOnlyItsOriginalCaseSessionUntilSameAddressReselection() {
        val f = Fixture(); f.information("A3049"); f.handshake()
        val original = f.snapshot().sessionId
        f.completeProbe()
        assertEquals(original.toString(), f.snapshot().textValues["retired_case_session"])
        assertTrue(f.snapshot().sessionId > original)
        assertEquals(f.address, f.snapshot().deviceAddress)
        assertFalse(f.snapshot().connected); assertNull(f.session.caseBatteryObservation)
        assertEquals("", f.snapshot().textValues["model_number"])
        assertEquals(-1, f.snapshot().intValues["battery_case"])
        assertNull(DeviceSupportChannel.token(f.address))
        Shadows.shadowOf(f.context as Application).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
        val adapter = BluetoothAdapter.getDefaultAdapter()
        Shadows.shadowOf(adapter).setEnabled(true)
        Shadows.shadowOf(adapter).setBondedDevices(linkedSetOf(f.device))
        assertEquals(AirPodsResult.OK, f.session.requestConnectDevice(f.address))
        assertEquals("0", f.snapshot().textValues["retired_case_session"])
        assertEquals(f.address, f.snapshot().deviceAddress)
        f.state.running.set(false)
    }

    @Test fun normalFailureAndExpiredProbeClosuresCannotGrantRetiredCaseEvidence() {
        val normal = Fixture(); normal.information("A3049"); normal.handshake(); normal.battery()
        call(normal.session, "closeSocket")
        assertEquals("0", normal.snapshot().textValues["retired_case_session"])
        val failed = Fixture(); failed.information("A3049"); failed.handshake()
        failed.state.settings.earDetection = false
        assertTrue(failed.state.connectionPolicy.requestProbe(android.os.SystemClock.elapsedRealtime()))
        failed.battery()
        failed.host.onFailure(failed.socket, failed.state.controlSessionId, LinkDropReason.CONTROL_EOF, "closed")
        assertFalse(failed.retireProbe())
        assertEquals("0", failed.snapshot().textValues["retired_case_session"])
        val expired = Fixture(); expired.information("A3049"); expired.handshake()
        expired.state.settings.earDetection = false
        assertTrue(expired.state.connectionPolicy.requestProbe(android.os.SystemClock.elapsedRealtime()))
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(15))
        assertTrue(expired.retireProbe())
        assertEquals("0", expired.snapshot().textValues["retired_case_session"])
    }

    @Test fun ordinaryCloseAndNewStartClearPriorRetiredCaseEvidence() {
        val closed = Fixture(); closed.information("A3049"); closed.handshake(); closed.completeProbe()
        assertNotEquals("0", closed.snapshot().textValues["retired_case_session"])
        call(closed.session, "closeSocket")
        assertEquals("0", closed.snapshot().textValues["retired_case_session"])
        val restarted = Fixture(); restarted.information("A3049"); restarted.handshake(); restarted.completeProbe()
        assertNotEquals("0", restarted.snapshot().textValues["retired_case_session"])
        restarted.session.start()
        assertEquals("0", restarted.snapshot().textValues["retired_case_session"])
        restarted.state.running.set(false)
    }

    private fun importAutomaticReturn(f: Fixture, enabled: Boolean, background: Boolean = false) {
        val action = {
            val result = me.hyperpods.bridge.preferences.LocalPreferenceStore(f.context).apply(
                me.hyperpods.bridge.preferences.LocalPreferenceTransfer("round6",
                    phone = me.hyperpods.bridge.preferences.PhonePreferences(automaticAudioReturn = enabled)), null)
            assertEquals(me.hyperpods.bridge.preferences.PreferenceWrite.SAVED,
                result.sections[me.hyperpods.bridge.preferences.PreferenceSection.PHONE])
            // The production service dispatch has no device address for a phone-only import.
            f.session.refreshImportedLocalPreferences(result.deviceAddress)
        }
        if (background) {
            val failure = AtomicReference<Throwable>()
            val worker = Thread { try { action() } catch (caught: Throwable) { failure.set(caught) } }
            worker.start(); worker.join(5_000)
            assertFalse("preference persistence completes", worker.isAlive)
            failure.get()?.let { throw it }
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        } else action()
    }

    private fun automaticReturnFixture(): Fixture {
        RuntimeEnvironment.getApplication().getSharedPreferences("hyperpods_session", 0)
            .edit().putBoolean("automatic_audio_return", true).commit()
        return Fixture().also { assertTrue(it.state.automaticAudioReturn) }
    }

    @Test fun liveManualOnlyImportUpdatesProtocolAndCancelsQueuedAutomaticReturn() {
        val f = automaticReturnFixture()
        f.session.start()
        f.state.pendingAudioTakeover = AudioTakeoverRequest(false, f.address, f.state.controlSessionId, 60_000)
        val writesBefore = f.writes.toList()
        val jobsBefore = f.jobs.keys.toSet()
        importAutomaticReturn(f, false, background = true)
        assertFalse(f.state.automaticAudioReturn)
        assertEquals(false, f.snapshot().booleanValues["automatic_audio_return"])
        assertNull("the imported policy immediately retires automatic work", f.state.pendingAudioTakeover)
        assertEquals(writesBefore, f.writes)
        assertEquals(jobsBefore, f.jobs.keys.toSet())
        assertEquals(0, f.sink.available())
    }

    @Test fun manualOnlyImportKeepsTheUsersExplicitReturn() {
        val f = automaticReturnFixture()
        f.session.start()
        val explicit = AudioTakeoverRequest(true, f.address, f.state.controlSessionId, 60_000)
        f.state.pendingAudioTakeover = explicit
        importAutomaticReturn(f, false)
        assertFalse(f.state.automaticAudioReturn)
        assertSame(explicit, f.state.pendingAudioTakeover)
    }

    @Test fun importBetweenConstructionAndStartCannotLeaveThePreviousAutomaticPolicyActive() {
        val f = automaticReturnFixture()
        importAutomaticReturn(f, false, background = true)
        assertFalse(f.context.getSharedPreferences("hyperpods_session", 0)
            .getBoolean("automatic_audio_return", true))
        f.session.start()
        assertFalse("start reconciles a write completed before listener registration", f.state.automaticAudioReturn)
        assertEquals(false, f.snapshot().booleanValues["automatic_audio_return"])
        assertEquals(0, f.sink.available())
    }

    @Test fun importingAutomaticReturnPreferenceCannotGrantEnhancementOrRequestAudio() {
        val f = automaticReturnFixture()
        SystemEnhancementPreferences.setPaused(f.context, true)
        f.session.start()
        importAutomaticReturn(f, false)
        val writesBefore = f.writes.toList()
        val jobsBefore = f.jobs.keys.toSet()
        importAutomaticReturn(f, true, background = true)
        assertTrue(f.state.automaticAudioReturn)
        assertFalse(EnhancementAccess.active(f.context))
        assertNull(f.state.pendingAudioTakeover)
        assertEquals(writesBefore, f.writes)
        assertEquals(jobsBefore, f.jobs.keys.toSet())
        assertEquals(0, f.sink.available())
    }

    @Test fun peerCallBlocksFindAcquireAndRenewButAllowsRelease() {
        val f = Fixture("02:11:22:33:44:78")
        f.state.localMac = "02:11:22:33:44:79"
        ProtocolSession::class.java.getDeclaredField("runtimeHost").apply { isAccessible = true }
            .set(f.session, RuntimeHostEvidence(preciseRoutingReady = true, localAddress = f.state.localMac))
        f.information("A3049"); f.handshake()
        fun source(type: Int) = f.packet(byteArrayOf(4, 0, 4, 0, 0x0e, 0, 6, 5, 4, 3, 2, 2, type.toByte()))
        val lease = me.hyperpods.bridge.backend.FindRouteLease(f.address, f.state.controlSessionId,
            java.util.UUID.randomUUID(), me.hyperpods.bridge.backend.FindRouteLease.Action.ACQUIRE)
        source(2)
        assertFalse(me.hyperpods.bridge.backend.FindWearSafety.callActive(f.snapshot()))
        assertEquals(AirPodsResult.OK, f.session.applyFindRouteLease(lease))
        source(1)
        assertTrue(me.hyperpods.bridge.backend.FindWearSafety.callActive(f.snapshot()))
        assertEquals(AirPodsResult.ERR_NOT_READY, f.session.applyFindRouteLease(lease.copy(id = java.util.UUID.randomUUID())))
        assertEquals(AirPodsResult.ERR_NOT_READY, f.session.applyFindRouteLease(lease.copy(
            action = me.hyperpods.bridge.backend.FindRouteLease.Action.RENEW)))
        assertEquals(AirPodsResult.OK, f.session.applyFindRouteLease(lease.copy(
            action = me.hyperpods.bridge.backend.FindRouteLease.Action.RELEASE)))
    }

    @Test fun findProtectsBothUntilBatteryOrdersSingleWearWithoutRenewingIt() {
        for (other in 1..2) for (firstWorn in listOf(true, false)) for (rightFirst in listOf(true, false)) {
            val f = Fixture("02:11:22:33:44:71")
            f.information("A3049"); f.handshake()
            val a = if (firstWorn) 0 else other
            val b = if (firstWorn) other else 0
            f.packet(byteArrayOf(4, 0, 4, 0, 6, 0, a.toByte(), b.toByte()))
            val observed = f.state.wearObservedAtMs
            fun blocked(left: Boolean, age: Long) = me.hyperpods.bridge.backend.FindWearSafety.isWorn(
                f.snapshot(), f.address, f.state.controlSessionId, left, observed + age)
            assertTrue(blocked(true, 0) && blocked(false, 10_000))
            assertFalse(blocked(true, 10_001) || blocked(false, 10_001))
            val left = byteArrayOf(4, 1, 68, 2, 1)
            val right = byteArrayOf(2, 1, 90, 2, 1)
            android.os.SystemClock.sleep(100)
            f.packet(byteArrayOf(4, 0, 4, 0, 4, 0, 3) +
                (if (rightFirst) right + left else left + right) + byteArrayOf(8, 1, 0, 4, 1))
            assertEquals(observed, f.state.wearObservedAtMs)
            assertEquals(firstWorn != rightFirst, blocked(true, 100))
            assertEquals(firstWorn == rightFirst, blocked(false, 100))
        }
    }

    @Test fun automaticConnectionFollowsVerifiedProfileAcrossSelectionAndImport() {
        for (reject in listOf(false, true)) {
            val f = Fixture()
            val a = "02:11:22:33:44:61"
            val b = f.address
            fun profile(address: String) = f.context.getSharedPreferences(
                "hyperpods_session_device_${address.replace(':', '_')}", 0)
            val key = "automatic_connection"
            val pending = me.hyperpods.bridge.preferences.LocalPreferenceStore.CONNECTION_PENDING
            fun checkProfiles(first: Boolean, second: Boolean) {
                assertEquals(first, profile(a).getBoolean(key, !first))
                assertEquals(second, profile(b).getBoolean(key, !second))
            }
            profile(a).edit().putBoolean(key, true).commit()
            profile(b).edit().putBoolean(key, true).putBoolean(pending, true).commit()
            call(f.session, "bindDeviceSettings", a)
            val backend = me.hyperpods.bridge.backend.ProtocolAirPodsBackend(f.context)
            backend.javaClass.getDeclaredField("session").apply { isAccessible = true }.set(backend, f.session)
            fun disable(target: String) = backend.setExtendedConfigJson(me.hyperpods.bridge.backend.ScopedBooleanEditCodec.encode(
                me.hyperpods.bridge.backend.ScopedBooleanEdit(target, f.state.controlSessionId, "auto_connect", false)))
            assertEquals(a, f.snapshot().textValues["preference_owner"])
            assertEquals(AirPodsResult.ERR_NOT_READY, disable(b))
            assertEquals(AirPodsResult.ERR_SUPERSEDED, disable(a))
            assertEquals(AirPodsResult.ERR_NOT_READY, backend.setAutomaticConnectionEnabled(false))
            checkProfiles(true, true)
            assertTrue(profile(b).getBoolean(pending, false))
            f.session.applySavedConnectionPreferences(b)
            assertFalse(profile(b).getBoolean(pending, false))
            checkProfiles(true, true)
            if (reject) {
                f.information("unknown")
                assertFalse(f.session.confirmedControlReady)
                assertNotEquals(AirPodsResult.OK, disable(b))
                checkProfiles(true, true)
                f.state.selectedAddress = a
                f.state.connected = false
                assertEquals(AirPodsResult.OK, disable(a))
                checkProfiles(false, true)
            } else {
                f.information("A3049"); f.handshake()
                assertEquals(b, f.snapshot().textValues["preference_owner"])
                assertEquals(AirPodsResult.OK, disable(b))
                checkProfiles(true, false)
            }
        }
    }

    @Test fun nativeEditNeverEntersReplacementHandshakeOrReadySession() {
        for (ready in listOf(false, true)) {
            val f = Fixture()
            val backend = me.hyperpods.bridge.backend.ProtocolAirPodsBackend(f.context)
            backend.javaClass.getDeclaredField("session").apply { isAccessible = true }.set(backend, f.session)
            val old = me.hyperpods.bridge.backend.ScopedBooleanEdit("02:11:22:33:44:61", 77L, "conversation", true)
            if (ready) { f.information("A3049"); f.handshake() }
            val packets = f.recordControlPackets()
            fun send(edit: me.hyperpods.bridge.backend.ScopedBooleanEdit) =
                backend.setExtendedConfigJson(me.hyperpods.bridge.backend.ScopedBooleanEditCodec.encode(edit))
            assertNotEquals(AirPodsResult.OK, send(old))
            assertTrue(f.state.pendingControls.isEmpty())
            if (!ready) { f.information("A3049"); f.handshake() }
            assertFalse(f.session.conversational)
            assertTrue(packets.none { it.getOrNull(6)?.toInt() == 0x28 })
            assertEquals(AirPodsResult.OK, send(old.copy(address = f.address, sessionId = f.state.controlSessionId)))
            assertTrue(f.session.conversational)
            assertEquals(1, packets.count { it.getOrNull(6)?.toInt() == 0x28 })
        }
    }

    @Test fun p6ImportRefreshUsesTheBoundProfileAndCannotWriteOrStartAnAttempt() {
        val f = Fixture()
        call(f.session, "bindDeviceSettings", f.address)
        val settings = f.context.getSharedPreferences("hyperpods_session_device_${f.address.replace(':', '_')}", 0)
        f.state.settings.automaticConnectionEnabled = false
        settings.edit().putInt("stem_single", 4).putBoolean("automatic_connection", true)
            .putBoolean(me.hyperpods.bridge.preferences.LocalPreferenceStore.CONNECTION_PENDING, true).commit()
        val before = f.state.settings.stemPressActions.clone()
        val writes = f.writes.toList()
        val jobs = f.jobs.keys.toSet()
        f.state.selectedAddress = "AA:BB:CC:DD:EE:FE" // A switch is pending, but this session is still bound to A.
        f.session.refreshImportedLocalPreferences(f.state.selectedAddress)
        assertArrayEquals(before, f.state.settings.stemPressActions)
        f.session.refreshImportedLocalPreferences(f.address)
        assertEquals(4, f.session.stemPressAction(0))
        assertFalse("import may not enable auto-connect", f.state.settings.automaticConnectionEnabled)
        assertEquals(writes, f.writes)
        assertEquals(jobs, f.jobs.keys.toSet())
        assertEquals(0, f.sink.available())
        f.state.settings.automaticConnectionEnabled = true
        settings.edit().putBoolean("automatic_connection", false).commit()
        f.session.refreshImportedLocalPreferences(f.address)
        assertFalse(f.state.settings.automaticConnectionEnabled)
    }

    @Test fun p6ConnectionPreferencesWaitForExplicitApplicationAndDoNotReplayAgain() {
        val f = Fixture()
        call(f.session, "bindDeviceSettings", f.address)
        val pending = me.hyperpods.bridge.preferences.LocalPreferenceStore.CONNECTION_PENDING
        val settings = f.context.getSharedPreferences("hyperpods_session_device_${f.address.replace(':', '_')}", 0)
        f.state.settings.automaticConnectionEnabled = false
        settings.edit().putBoolean("automatic_connection", true).putBoolean(pending, true).commit()
        f.session.refreshImportedLocalPreferences(f.address)
        assertFalse(f.state.settings.automaticConnectionEnabled)
        assertTrue(settings.getBoolean(pending, false))
        f.session.applySavedConnectionPreferences()
        assertTrue(f.state.settings.automaticConnectionEnabled)
        assertFalse(settings.contains(pending))
        f.state.settings.automaticConnectionEnabled = false
        f.session.applySavedConnectionPreferences()
        assertFalse("a consumed import is not a standing write instruction", f.state.settings.automaticConnectionEnabled)
    }

    @Test fun staleChoicesAndMismatchedOfflineStemCannotWriteAnotherProfile() {
        val f = Fixture("02:11:22:33:44:75")
        val a = "02:11:22:33:44:74"
        f.information("A3049"); f.handshake()
        val backend = me.hyperpods.bridge.backend.ProtocolAirPodsBackend(f.context)
        backend.javaClass.getDeclaredField("session").apply { isAccessible = true }.set(backend, f.session)
        fun submit(id: String, address: String, session: Long = f.state.controlSessionId, offline: Boolean = false) =
            backend.setExtendedConfigJson(me.hyperpods.bridge.backend.ScopedChoiceEdit(address, session, id, 1, offline).encode())
        val packets = f.recordControlPackets()
        for (id in listOf("mic_mode", "double_click_interval", "stem_single", "stem_double", "stem_triple")) {
            assertEquals(AirPodsResult.ERR_SUPERSEDED, submit(id, a))
            assertEquals(AirPodsResult.ERR_SUPERSEDED, submit(id, f.address, f.state.controlSessionId + 1))
        }
        assertTrue(packets.isEmpty())
        assertEquals(AirPodsResult.OK, submit("mic_mode", f.address))
        assertEquals(AirPodsResult.OK, submit("double_click_interval", f.address))
        assertEquals(AirPodsResult.OK, submit("stem_single", f.address))
        call(f.session, "closeSocket")
        call(f.session, "bindDeviceSettings", a)
        val profile = f.context.getSharedPreferences("hyperpods_session_device_02_11_22_33_44_74", 0)
        f.state.selectedAddress = f.address
        assertEquals(AirPodsResult.ERR_NOT_READY, submit("stem_single", f.address, offline = true))
        assertEquals(AirPodsResult.ERR_NOT_READY, backend.setStemPressAction(0, 1))
        assertFalse(profile.contains("stem_single"))
        f.state.selectedAddress = a
        assertEquals(AirPodsResult.OK, submit("stem_single", a, offline = true))
        assertEquals(1, profile.getInt("stem_single", -1))
    }

    @Test fun delayedLinkUsesSelectedProfileWithoutGrantingWriteOwnership() {
        for (enabled in listOf(false, true)) {
            val f = Fixture("02:11:22:33:44:72")
            val a = "02:11:22:33:44:73"
            fun save(address: String, value: Boolean) = f.context.getSharedPreferences(
                "hyperpods_session_device_${address.replace(':', '_')}", 0).edit()
                .putBoolean("automatic_connection", value).commit()
            save(a, !enabled); save(f.address, enabled)
            call(f.session, "bindDeviceSettings", a)
            val adapter = BluetoothAdapter.getDefaultAdapter()
            Shadows.shadowOf(adapter).setEnabled(true)
            Shadows.shadowOf(adapter).setBondedDevices(setOf(f.device))
            Shadows.shadowOf(f.context as Application).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
            f.state.multiDeviceDesired = true
            assertEquals(AirPodsResult.OK, f.session.requestConnectDevice(f.address))
            val policy = f.state.connectionPolicy
            val deadline = field(policy, "requestedUntilMs") as Long
            val automatic = call(f.session, "automaticFor", f.address) as Boolean
            assertTrue(policy.canOpen(true, false, deadline - 1, automatic))
            android.os.SystemClock.sleep(20_001)
            call(f.session, "updateSystemLink", true)
            policy.observeInUse(true, deadline + 1)
            assertEquals(enabled, policy.canOpen(true, false, deadline + 1, automatic))
            assertEquals(enabled, call(f.session, "probeConnectBudgetMs") != 0L)
            assertEquals(a, f.snapshot().textValues["preference_owner"])
            assertEquals(!enabled, f.state.settings.automaticConnectionEnabled)
            assertTrue(f.writes.isEmpty())
        }
    }

    @Test fun explicitSelectionRetiresPreviousTargetLinkBeforeGrantingOfflineRequest() {
        for (automatic in listOf(true, false)) {
            val f = Fixture()
            val adapter = BluetoothAdapter.getDefaultAdapter()
            val nextAddress = "AA:BB:CC:DD:FF:%02X".format(++fixtureNumber)
            val nextDevice = adapter.getRemoteDevice(nextAddress)
            Shadows.shadowOf(adapter).setEnabled(true)
            Shadows.shadowOf(adapter).setBondedDevices(setOf(f.device, nextDevice))
            Shadows.shadowOf(f.context as Application).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
            f.state.multiDeviceDesired = true
            f.state.settings.automaticConnectionEnabled = automatic
            call(f.session, "updateSystemLink", true)
            f.state.connectionPolicy.observeInUse(true, android.os.SystemClock.elapsedRealtime())
            val oldSession = f.state.controlSessionId

            assertEquals(AirPodsResult.OK, f.session.requestConnectDevice(nextAddress))
            assertEquals(nextAddress, f.state.selectedAddress)
            assertTrue("selection retires the prior physical session", f.state.controlSessionId > oldSession)
            // The next connect-loop iteration observes B offline before canOpen().
            call(f.session, "updateSystemLink", false)
            val now = android.os.SystemClock.elapsedRealtime()
            assertTrue("B's first offline observation must preserve its explicit request",
                f.state.connectionPolicy.hasControlRequest(now))
            assertTrue("the first click may open B even with automatic connection disabled",
                f.state.connectionPolicy.canOpen(true, false, now, automatic))
            assertTrue("selection alone sends no headset settings", f.writes.isEmpty())
        }
    }

    @Test fun selectedTargetRealLinkLossPreservesOnlyTheOriginalExplicitWindow() {
        val f = Fixture()
        val adapter = BluetoothAdapter.getDefaultAdapter()
        Shadows.shadowOf(adapter).setEnabled(true)
        Shadows.shadowOf(adapter).setBondedDevices(setOf(f.device))
        Shadows.shadowOf(f.context as Application).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
        f.state.multiDeviceDesired = true
        f.state.settings.automaticConnectionEnabled = false
        call(f.session, "updateSystemLink", true)
        val requestedAt = android.os.SystemClock.elapsedRealtime()
        assertEquals(AirPodsResult.OK, f.session.requestConnectDevice(f.address))
        val policy = f.state.connectionPolicy
        val deadline = field(policy, "requestedUntilMs") as Long
        assertTrue(deadline > requestedAt && deadline - requestedAt <= 20_000L)
        // A real ACL loss retires link evidence, not the user's still-bounded request.
        repeat(2) {
            call(f.session, "updateSystemLink", true)
            call(f.session, "updateSystemLink", false)
        }
        assertFalse(f.state.systemLinkObservation == true)
        assertEquals("ACL churn cannot buy extra time", deadline, field(policy, "requestedUntilMs"))
        assertTrue(policy.hasControlRequest(deadline - 1))
        assertTrue(policy.canOpen(true, false, deadline - 1, false))
        assertFalse(policy.hasControlRequest(deadline))
        assertFalse(policy.canOpen(true, false, deadline, false))
        assertTrue("ACL observations send no headset settings", f.writes.isEmpty())
    }

    @Test fun explicitStopAndPolicyCancellationWithdrawTheRequestWindowImmediately() {
        val f = Fixture()
        call(f.session, "updateSystemLink", true)
        f.state.multiDeviceDesired = true
        val policy = f.state.connectionPolicy

        // Positive control: an explicit request really does create the bounded window.
        f.session.requestImmediateAttempt()
        val granted = android.os.SystemClock.elapsedRealtime()
        assertTrue("an explicit request must create a request window", policy.hasControlRequest(granted))
        assertTrue("the granted window stays bounded to 20 s: ${(field(policy, "requestedUntilMs") as Long) - granted} ms",
            (field(policy, "requestedUntilMs") as Long) - granted <= 20_000L)

        // Negative control: the same NONE reason the production stop path uses.
        policy.cancel(LinkDropReason.NONE)
        val cancelled = android.os.SystemClock.elapsedRealtime()
        assertFalse("an explicit cancel must leave no request window", policy.hasControlRequest(cancelled))
        assertFalse("a cancelled request cannot open the channel",
            policy.canOpen(true, false, cancelled, false))

        // The same through the real session stop: no request may outlive the retired session.
        f.session.requestImmediateAttempt()
        assertTrue(policy.hasControlRequest(android.os.SystemClock.elapsedRealtime()))
        f.session.stop()
        val stopped = android.os.SystemClock.elapsedRealtime()
        assertFalse("stopping the session must retire its explicit request", policy.hasControlRequest(stopped))
        assertFalse("a stopped session cannot open the channel", policy.canOpen(true, false, stopped, false))
        assertTrue("a stop sends no headset settings", f.writes.isEmpty())
    }

    @Test @Config(shadows = [ReturningDevice::class])
    fun passiveDiscoveryCannotAttachAnotherHeadsetsSystemLinkToTheRetiredIdentity() =
        passiveDiscoveryTarget(oldLink = false)

    @Test @Config(shadows = [ReturningDevice::class])
    fun passiveTargetChangePublishesEvenWhenBothSystemLinksWereUp() {
        val f = Fixture()
        call(f.session, "closeSocket")
        f.state.selectedAddress = ""
        f.state.systemLinkObservation = true
        f.state.running.set(false)
        f.state.settings.automaticConnectionEnabled = false
        f.state.multiDeviceDesired = true
        f.context.getSharedPreferences("hyperpods_session", Context.MODE_PRIVATE).edit()
            .putString("device_mac", f.address).putString("device_name", "办公室 AirPods").commit()
        val adapter = BluetoothAdapter.getDefaultAdapter()
        val replacement = adapter.getRemoteDevice("AA:BB:CC:DD:FF:01")
        Shadows.shadowOf(adapter).setEnabled(true)
        Shadows.shadowOf(adapter).setBondedDevices(linkedSetOf(replacement))
        Shadows.shadowOf(replacement).setName("旅行 AirPods")
        Shadows.shadowOf(replacement).setConnected(true)
        Shadows.shadowOf(f.context as Application).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
        assertEquals(replacement, call(f.session, "findAirPodsDevice"))
        assertEquals(true, call(f.session, "queryDeviceConnected", replacement))

        val systemReadObserved = java.util.concurrent.atomic.AtomicBoolean(false)
        val targetUpdateObserved = java.util.concurrent.atomic.AtomicBoolean(false)
        val observation = AtomicReference<me.hyperpods.bridge.backend.ControlUiSnapshot?>(null)
        val replayStages = java.util.concurrent.CopyOnWriteArrayList<String>()
        val previousTarget = AtomicReference<String?>(f.state.airPodsDevice?.address)
        val deviceShadow = Shadow.extract<ReturningDevice>(replacement)
        fun systemRead(): Boolean {
            deviceShadow.beforeConnected = ::systemRead
            systemReadObserved.set(true)
            replayStages.add("B BluetoothDevice.isConnected() read")
            replayStages.add("B BluetoothDevice.isConnected() returned true")
            return true
        }
        deviceShadow.beforeConnected = ::systemRead
        var observing = false
        f.session.onStateChanged = {
            if (observing) {
                val currentTarget = f.state.airPodsDevice?.address
                val priorTarget = previousTarget.getAndSet(currentTarget)
                if (currentTarget == replacement.address && priorTarget != currentTarget) {
                    targetUpdateObserved.set(true)
                    replayStages.add("B target updated: $priorTarget -> $currentTarget")
                }
                replayStages.add("onStateChanged target=$currentTarget systemLink=${f.state.systemLinkObservation}")
                if (systemReadObserved.get()) {
                    val published = f.session.uiSnapshot()
                    replayStages.add("observed snapshot deviceAddress=${published.deviceAddress}")
                    if (published.deviceAddress == replacement.address &&
                        observation.compareAndSet(null, published)) {
                        f.state.running.set(false)
                        (field(f.session, "connectionWake") as ConnectionWakeSignal)
                            .stop(f.state.connectLoopGeneration)
                    }
                }
            }
        }
        f.session.start()
        observing = true
        val loop = Thread { f.jobs.getValue("HyperPods-connect")() }.apply { isDaemon = true }
        try {
            loop.start()
            loop.join(3_000)
            val timedOut = loop.isAlive
            val diagnostic = if (timedOut) {
                val currentTarget = f.state.airPodsDevice?.address
                val stack = loop.stackTrace.joinToString("\n")
                val trace = f.session.connectionTrace().joinToString("\n")
                " (isConnectedRead=${systemReadObserved.get()}, bTargetUpdated=${targetUpdateObserved.get()}, " +
                    "capturedAddress=${observation.get()?.deviceAddress}, currentTarget=$currentTarget, " +
                    "systemLinkUp=${f.state.systemLinkObservation}, selected=${f.state.selectedAddress}, " +
                    "loopState=${loop.state})\nstages and onStateChanged:\n${replayStages.joinToString("\n")}" +
                    "\nloop thread stack:\n$stack\nconnectionTrace:\n$trace"
            } else ""
            assertFalse("The captured B observation must stop the bounded replay$diagnostic", timedOut)
        } finally {
            f.state.running.set(false)
            (field(f.session, "connectionWake") as ConnectionWakeSignal).stop(f.state.connectLoopGeneration)
            loop.join(1_000)
        }

        val captured = observation.get()
        assertNotNull("The real connection worker must publish B's observed system link", captured)
        assertEquals("System-only evidence belongs to B", replacement.address, captured!!.deviceAddress)
        assertNotEquals("A's remembered title cannot name B's audio connection",
            "办公室 AirPods", captured.textValues["display_device_name"])
        assertTrue("B's system link remains up", f.state.systemLinkObservation == true)
        assertEquals("The snapshot records B as system-only", 1, captured.linkState)
        assertFalse("A system link does not admit the control channel", captured.connected)
        assertFalse("Passive target discovery does not admit controls", f.session.confirmedControlReady)
        assertTrue("Passive discovery sends no headset settings", f.writes.isEmpty())
    }

    @Test @Config(shadows = [ReturningDevice::class])
    fun unknownNewDeviceLinkCannotInheritThePreviousDevicesConnectedFact() =
        passiveDiscoveryTarget(oldLink = true, unknownNewLink = true)

    private fun passiveDiscoveryTarget(
        oldLink: Boolean,
        unknownNewLink: Boolean = false,
        captureOnlyPublishedTarget: Boolean = false,
    ) {
        val f = Fixture()
        call(f.session, "closeSocket")
        f.state.selectedAddress = ""
        f.state.systemLinkObservation = oldLink
        f.state.running.set(false)
        f.state.settings.automaticConnectionEnabled = false
        f.state.multiDeviceDesired = true
        f.context.getSharedPreferences("hyperpods_session", Context.MODE_PRIVATE).edit()
            .putString("device_mac", f.address).putString("device_name", "办公室 AirPods").commit()
        val adapter = BluetoothAdapter.getDefaultAdapter()
        val replacement = adapter.getRemoteDevice("AA:BB:CC:DD:FF:01")
        Shadows.shadowOf(adapter).setEnabled(true)
        Shadows.shadowOf(adapter).setBondedDevices(linkedSetOf(replacement))
        Shadows.shadowOf(replacement).setName("旅行 AirPods")
        Shadows.shadowOf(replacement).setConnected(true)
        Shadows.shadowOf(f.context as Application).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
        assertEquals(replacement, call(f.session, "findAirPodsDevice"))
        assertEquals(true, call(f.session, "queryDeviceConnected", replacement))
        val systemReadObserved = java.util.concurrent.atomic.AtomicBoolean(false)
        val observation = AtomicReference<me.hyperpods.bridge.backend.ControlUiSnapshot?>(null)
        val replayStages = java.util.concurrent.CopyOnWriteArrayList<String>()
        val deviceShadow = Shadow.extract<ReturningDevice>(replacement)
        fun systemRead(): Boolean {
            deviceShadow.beforeConnected = ::systemRead
            systemReadObserved.set(true)
            if (captureOnlyPublishedTarget) replayStages.add("B BluetoothDevice.isConnected() read")
            if (unknownNewLink) {
                if (captureOnlyPublishedTarget) replayStages.add("B BluetoothDevice.isConnected() threw SecurityException")
                throw SecurityException("current target link unreadable")
            }
            if (captureOnlyPublishedTarget) replayStages.add("B BluetoothDevice.isConnected() returned true")
            return true
        }
        deviceShadow.beforeConnected = ::systemRead
        var observing = false
        f.session.onStateChanged = {
            if (observing && captureOnlyPublishedTarget) {
                replayStages.add("onStateChanged target=${f.state.airPodsDevice?.address} systemLink=${f.state.systemLinkObservation}")
            }
            if (observing && systemReadObserved.get() && observation.get() == null) {
                val currentTarget = f.state.airPodsDevice?.address
                val published = if (captureOnlyPublishedTarget) {
                    f.session.uiSnapshot().also {
                        replayStages.add("published deviceAddress=${it.deviceAddress} target=$currentTarget " +
                            "systemLink=${f.state.systemLinkObservation}")
                    }
                } else if (f.state.systemLinkObservation == true || currentTarget == replacement.address) {
                    f.session.uiSnapshot()
                } else null
                if (published != null &&
                    (!captureOnlyPublishedTarget || published.deviceAddress == replacement.address) &&
                    observation.compareAndSet(null, published)) {
                    f.state.running.set(false)
                    (field(f.session, "connectionWake") as ConnectionWakeSignal).stop(f.state.connectLoopGeneration)
                }
            }
        }
        f.session.start()
        observing = true
        val loop = Thread { f.jobs.getValue("HyperPods-connect")() }.apply { isDaemon = true }
        try {
            loop.start()
            loop.join(3_000)
            val timedOut = loop.isAlive
            val diagnostic = if (timedOut && captureOnlyPublishedTarget) {
                val targetStatus = "bRead=${systemReadObserved.get()}, airPodsDevice=${f.state.airPodsDevice?.address}, " +
                    "published=${observation.get()?.deviceAddress}, systemLink=${f.state.systemLinkObservation}, " +
                    "selected=${f.state.selectedAddress}, controlSession=${f.state.controlSessionId}, " +
                    "running=${f.state.running.get()}, loopState=${loop.state}"
                val stack = loop.stackTrace.joinToString("\n")
                val trace = f.session.connectionTrace().joinToString("\n")
                " ($targetStatus)\ncallbacks and reads:\n${replayStages.joinToString("\n")}" +
                    "\nworker stack:\n$stack\nconnectionTrace:\n$trace"
            } else ""
            assertFalse("The captured observation must stop the bounded replay$diagnostic", timedOut)
        } finally {
            f.state.running.set(false)
            (field(f.session, "connectionWake") as ConnectionWakeSignal).stop(f.state.connectLoopGeneration)
            loop.join(1_000)
        }

        val captured = observation.get()
        assertNotNull("The real connection worker must observe B's system link: " +
            org.robolectric.shadows.ShadowLog.getLogs().filter { it.type >= android.util.Log.WARN }
                .joinToString { "${it.tag}: ${it.msg} ${it.throwable}" }, captured)
        assertEquals("System-only evidence belongs to B, even without opening a control socket",
            replacement.address, captured!!.deviceAddress)
        assertNotEquals("A's remembered title cannot name B's audio connection",
            "办公室 AirPods", captured.textValues["display_device_name"])
        assertFalse("A paired discovery is not verified control admission", captured.connected)
        assertEquals(if (unknownNewLink) me.hyperpods.bridge.backend.ControlUiSnapshot.UNREAD_LINK_STATE else 1, captured.linkState)
        assertTrue("Passive discovery sends no headset settings", f.writes.isEmpty())
    }

    @Test @Config(application = NonVendorHostApplication::class,
        shadows = [DiscoveryAdapter::class, FrameworkResultReceiverTransport::class])
    fun unreadablePairedDiscoveryCannotRevokeTheExistingLinkOrExplicitConnectionWindow() =
        discoveryFailurePreservesConnectionRequest(failEnabled = false)

    @Test @Config(application = NonVendorHostApplication::class,
        shadows = [DiscoveryAdapter::class, FrameworkResultReceiverTransport::class])
    fun unreadableAdapterDiscoveryCannotRevokeTheExistingLinkOrExplicitConnectionWindow() =
        discoveryFailurePreservesConnectionRequest(failEnabled = true)

    @Test @Config(application = NonVendorHostApplication::class,
        shadows = [DiscoveryAdapter::class, FrameworkResultReceiverTransport::class])
    fun confirmedMissingSelectedPairStillRetiresThePreviousSystemLink() =
        discoveryFailurePreservesConnectionRequest(failEnabled = false, genuinelyMissing = true)

    private fun discoveryFailurePreservesConnectionRequest(failEnabled: Boolean, genuinelyMissing: Boolean = false) {
        val f = Fixture()
        call(f.session, "closeSocket")
        f.state.settings.automaticConnectionEnabled = false
        f.state.multiDeviceDesired = true
        val adapter = BluetoothAdapter.getDefaultAdapter()
        val shadow = Shadow.extract<DiscoveryAdapter>(adapter)
        shadow.setEnabled(true)
        shadow.setBondedDevices(if (genuinelyMissing) emptySet() else setOf(f.device))
        Shadows.shadowOf(f.context as Application).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
        call(f.session, "updateSystemLink", false)
        call(f.session, "updateSystemLink", true)
        f.session.requestImmediateAttempt()
        val policy = f.state.connectionPolicy
        val originalDeadline = field(policy, "requestedUntilMs") as Long
        val originalSession = f.state.controlSessionId
        val discoveryObserved = java.util.concurrent.atomic.AtomicBoolean(false)
        shadow.observed = { discoveryObserved.set(true) }
        shadow.failEnabled = failEnabled
        shadow.failBonds = !failEnabled && !genuinelyMissing
        val wake = field(f.session, "connectionWake") as ConnectionWakeSignal
        wake.start(f.state.connectLoopGeneration)
        val captured = AtomicReference<me.hyperpods.bridge.backend.ControlUiSnapshot?>()
        val failure = AtomicReference<Throwable?>()
        f.session.onStateChanged = {
            if (discoveryObserved.get() && captured.get() == null) {
                try {
                    captured.compareAndSet(null, f.session.uiSnapshot())
                } catch (error: Throwable) {
                    // notifyState isolates its listeners. Report the real error to JUnit.
                    failure.compareAndSet(null, error)
                } finally {
                    f.state.running.set(false)
                    wake.stop(f.state.connectLoopGeneration)
                }
            }
        }
        val loop = Thread {
            try { call(f.session, "tryConnectLoop", f.state.connectLoopGeneration) }
            catch (error: Throwable) { failure.compareAndSet(null, error) }
        }.apply { isDaemon = true }
        try {
            loop.start(); loop.join(3_000)
            val timedOut = loop.isAlive
            val diagnostic = if (timedOut) {
                " (discovery=${discoveryObserved.get()}, published=${captured.get()?.deviceAddress}, " +
                    "running=${f.state.running.get()}, worker=${loop.state}, failure=${failure.get()})" +
                    "\n${loop.stackTrace.joinToString("\n")}\n${f.session.connectionTrace().joinToString("\n")}"
            } else ""
            assertFalse("the actual worker stops after consuming this platform observation$diagnostic", timedOut)
            failure.get()?.let { throw AssertionError("recorded connection failed", it) }
        } finally {
            f.state.running.set(false); wake.stop(f.state.connectLoopGeneration); loop.join(1_000)
            shadow.failEnabled = false; shadow.failBonds = false; shadow.observed = null
        }
        assertEquals("the host answered without granting vendor support", false,
            (field(f.session, "runtimeHost") as RuntimeHostEvidence).vendorIdReady)
        val observation = captured.get()
        assertNotNull("the current loop must publish the observed result", observation)
        assertEquals("discovery does not invent a new physical control session", originalSession, observation!!.sessionId)
        assertEquals(f.address, observation.deviceAddress)
        assertFalse("neither unknown nor absent discovery admits control", observation.connected)
        assertTrue("no request writes are made without a readable current pair", f.writes.isEmpty())
        val now = android.os.SystemClock.elapsedRealtime()
        assertEquals("discovery must retain the original request deadline",
            originalDeadline, field(policy, "requestedUntilMs"))
        if (genuinelyMissing) {
            assertEquals(2, observation.linkState)
            // A genuinely absent pair cannot admit the protocol. Judge that from the session and
            // its writes, not from a policy argument that only restates the assertion.
            assertFalse("a confirmed-missing selected target cannot admit control",
                f.session.confirmedControlReady)
            assertEquals("a genuinely missing pair cannot be re-selected even by an explicit click",
                AirPodsResult.ERR_INVALID_ARG, f.session.requestConnectDevice(f.address))
            assertEquals("the failed selection cannot invent a new physical session",
                originalSession, f.state.controlSessionId)
            assertTrue("no request writes are made without a readable current pair", f.writes.isEmpty())
        } else {
            assertEquals("an unreadable paired list is not a new ACL-down observation", 1, observation.linkState)
            val deadline = field(policy, "requestedUntilMs") as Long
            assertTrue("the explicit click must still hold its bounded window", deadline > now)
            assertTrue("the click grants one explicit 20 s window, no longer: ${deadline - now} ms",
                deadline - now <= 20_000L)
            // Repeated real ACL edges must not buy a second window: the original 20 s still bounds it.
            policy.observeSystemLink(false, deadline - 10_000)
            policy.observeSystemLink(true, deadline - 9_000)
            policy.observeSystemLink(false, deadline - 5_000)
            policy.observeSystemLink(true, deadline - 4_000)
            assertEquals("repeated real ACL edges must not extend the explicit request window",
                deadline, field(policy, "requestedUntilMs") as Long)
            assertTrue("the request is still present 1 ms before its original deadline",
                policy.hasControlRequest(deadline - 1))
            assertFalse("the request expires exactly at its original deadline",
                policy.hasControlRequest(deadline))
            assertTrue("the next readable attempt is still permitted with automatic connection off",
                policy.canOpen(true, false, deadline - 1, false))
            assertFalse("a lapsed window cannot open the channel even for a manual retry",
                policy.canOpen(true, false, deadline, false))
            assertEquals("a later readable discovery retains the selected target", f.device,
                call(f.session, "findAirPodsDevice"))
            assertNotEquals(f.context.getString(R.string.connection_no_candidate), observation.textValues["status"])
        }
    }

    @Test fun partialInformationNameUpdateKeepsThisSessionsKnownMetadataAndPreferences() {
        val f = Fixture()
        f.packet(f.informationPacket("旧名称")); f.handshake()
        val prefs = f.context.getSharedPreferences("hyperpods_session", Context.MODE_PRIVATE)
        val otherAddress = "11:22:33:44:55:66"
        prefs.edit().putString("device_name:$otherAddress", "另一副名称")
            .putString("verified_device_model:$otherAddress", "A1523")
            .putBoolean("automatic_audio_return", false).commit()
        val profile = f.context.getSharedPreferences(
            "hyperpods_session_device_${f.address.replace(':', '_')}", Context.MODE_PRIVATE)
        profile.edit().putInt("stem_double", 3).putInt("mic_mode", 2).commit()
        val otherProfile = f.context.getSharedPreferences(
            "hyperpods_session_device_${otherAddress.replace(':', '_')}", Context.MODE_PRIVATE)
        otherProfile.edit().putInt("stem_double", 1).putBoolean("automatic_connection", false).commit()
        val beforeProfile = profile.all.toMap()
        val beforeOtherProfile = otherProfile.all.toMap()
        val packets = f.recordControlPackets()

        // The real parser accepts the identity/name fields with no trailing metadata.
        f.packet(f.informationPacket("当前新名称", metadata = listOf("Apple")))

        assertTrue(f.session.confirmedControlReady)
        assertEquals("当前新名称", f.snapshot().textValues["device_name"])
        assertEquals("8A123", f.snapshot().textValues["firmware"])
        assertEquals("serial", f.snapshot().textValues["serial"])
        assertEquals("8A123", prefs.getString("cached_firmware", null))
        assertEquals("serial", prefs.getString("cached_serial", null))
        assertEquals("当前新名称", prefs.getString("device_name:${f.address}", null))
        assertEquals("另一副名称", prefs.getString("device_name:$otherAddress", null))
        assertEquals("A1523", prefs.getString("verified_device_model:$otherAddress", null))
        assertFalse(prefs.getBoolean("automatic_audio_return", true))
        assertEquals(beforeProfile, profile.all)
        assertEquals(beforeOtherProfile, otherProfile.all)
        assertTrue("Receiving identity metadata never writes earbud settings", packets.isEmpty())
    }

    @Test fun packedFirmwareInformationPublishesAndCachesTheShortBuildLabel() {
        val f = Fixture()
        f.packet(f.informationPacket("AirPods", metadata =
            listOf("Apple", "serial", "9.1.47", "9.1.47.0",
                "hardware", "updater", "left", "right", "9503472")))
        f.handshake()

        assertTrue(f.session.confirmedControlReady)
        assertEquals("9B47", f.session.firmwareVersion)
        assertEquals("9B47", f.snapshot().textValues["firmware"])
        val prefs = f.context.getSharedPreferences("hyperpods_session", Context.MODE_PRIVATE)
        assertEquals("9B47", prefs.getString("cached_firmware", null))
    }

    @Test fun currentVersionReportUpdatesMetadataWithoutReplacingAnUnreportedName() {
        val f = Fixture()
        f.packet(f.informationPacket("保留名称")); f.handshake()
        val packets = f.recordControlPackets()
        f.packet(f.informationPacket("  ", metadata = listOf("Apple", "serial2", "9A456")))
        assertTrue(f.session.confirmedControlReady)
        assertEquals("保留名称", f.snapshot().textValues["device_name"])
        assertEquals("9A456", f.snapshot().textValues["firmware"])
        assertEquals("serial2", f.snapshot().textValues["serial"])
        val prefs = f.context.getSharedPreferences("hyperpods_session", Context.MODE_PRIVATE)
        assertEquals("保留名称", prefs.getString("device_name:${f.address}", null))
        assertEquals("9A456", prefs.getString("cached_firmware", null))
        assertEquals("serial2", prefs.getString("cached_serial", null))
        assertTrue(packets.isEmpty())
    }

    @Test fun newTargetWithoutMetadataCannotInheritRetiredTargetsFirmwareOrSerial() {
        val first = Fixture()
        first.packet(first.informationPacket("第一副")); first.handshake()
        assertEquals("8A123", first.snapshot().textValues["firmware"])
        first.session.stop()
        assertEquals("", first.session.firmwareVersion)
        assertEquals("", first.session.serialNumber)

        val next = Fixture("11:22:33:44:55:66")
        next.packet(next.informationPacket("第二副", model = "A1523", metadata = listOf("Apple")))
        next.handshake()
        assertTrue(next.session.confirmedControlReady)
        assertEquals("第二副", next.snapshot().textValues["device_name"])
        assertEquals("A1523", next.snapshot().textValues["model_number"])
        assertEquals("", next.snapshot().textValues["firmware"])
        assertEquals("", next.snapshot().textValues["serial"])
        val prefs = next.context.getSharedPreferences("hyperpods_session", Context.MODE_PRIVATE)
        assertEquals("第一副", prefs.getString("device_name:${first.address}", null))
        assertEquals("A3049", prefs.getString("verified_device_model:${first.address}", null))
        assertEquals("第二副", prefs.getString("device_name:${next.address}", null))
        assertEquals("A1523", prefs.getString("verified_device_model:${next.address}", null))
    }

    @Test fun currentHeadsetInformationReplacesRememberedNameWithoutRenamingTheBuds() {
        val f = Fixture()
        val oldName = "办公室 AirPods"
        val newName = "iPad 改过的 AirPods"
        val prefs = f.context.getSharedPreferences("hyperpods_session", Context.MODE_PRIVATE)
        prefs.edit().putString("device_mac", f.address)
            .putString("device_name", oldName).putString("device_name:${f.address}", oldName)
            .putString("device_name:11:22:33:44:55:66", "另一副 AirPods").commit()
        call(f.session, "closeSocket")
        f.state.running.set(true)
        f.state.localMac = "00:11:22:33:44:55"
        f.state.multiDeviceDesired = false
        val adapter = BluetoothAdapter.getDefaultAdapter()
        Shadows.shadowOf(adapter).setEnabled(true)
        Shadows.shadowOf(f.context as Application).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
        val replacement = Shadow.newInstanceOf(BluetoothSocket::class.java)
        f.nextSocket = replacement
        val attempt = ConnectionAttempt(f.state.controlSessionId, f.address)
        val failure = AtomicReference<Throwable?>()
        val worker = Thread {
            try { call(f.session, "connectDevice", f.device, attempt) }
            catch (error: Throwable) { failure.set(error) }
        }.apply { isDaemon = true }
        worker.start()
        worker.join(3_000)
        assertFalse("The recorded socket connect must finish", worker.isAlive)
        failure.get()?.let { throw AssertionError("recorded connection failed", it) }
        assertEquals(oldName, f.state.deviceName)
        val packets = mutableListOf<ByteArray>()
        Shadows.shadowOf(replacement).setOutputStream(object : PipedOutputStream() {
            override fun write(value: Int) = error("bulk write expected")
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                packets += bytes.copyOfRange(offset, offset + length)
            }
        })
        f.information("A3049", newName, source = replacement)
        f.jobs.getValue("HyperPods-handshake")()

        assertTrue(f.session.confirmedControlReady)
        assertEquals(newName, f.snapshot().textValues["device_name"])
        assertEquals(newName, f.snapshot().textValues["display_device_name"])
        assertEquals(newName, prefs.getString("device_name:${f.address}", null))
        assertEquals("另一副 AirPods", prefs.getString("device_name:11:22:33:44:55:66", null))
        assertFalse("A received name never emits RENAME",
            packets.any { it.getOrNull(4) == 0x1a.toByte() })
        val notification = me.hyperpods.bridge.service.NotificationCardState.from(f.snapshot(),
            me.hyperpods.bridge.service.NotificationPhase.IDLE, null)
        assertEquals(newName, notification.name)
        call(f.session, "closeSocket")
        assertEquals(newName, f.snapshot().textValues["display_device_name"])
    }

    @Test fun successfulLocalRenameShowsImmediatelyThenHeadsetReportWinsWithoutAnEcho() {
        val f = Fixture(); f.information("A3049", "原名"); f.handshake()
        val packets = f.recordControlPackets()
        val originalSession = f.state.controlSessionId
        val prefs = f.context.getSharedPreferences("hyperpods_session", 0)
        prefs.edit().putString("device_name:11:22:33:44:55:66", "另一副 AirPods").commit()
        assertEquals(AirPodsResult.OK, f.session.setDeviceName("小米新名称"))
        assertEquals("小米新名称", f.snapshot().textValues["device_name"])
        assertEquals("小米新名称", prefs.getString("device_name:${f.address}", null))

        // No matching INFORMATION ever arrives for the local write. The headset later
        // reports the iPad's new name on the same socket/session through the real parser.
        f.packet(f.informationPacket("之后在 iPad 改名"))
        assertEquals("The counterexample keeps the control session alive", originalSession, f.state.controlSessionId)
        assertTrue(f.session.confirmedControlReady)
        assertEquals("A missing echo cannot permanently mask current headset information",
            "之后在 iPad 改名", f.snapshot().textValues["device_name"])
        assertEquals("之后在 iPad 改名", f.snapshot().textValues["display_device_name"])
        assertEquals("之后在 iPad 改名", prefs.getString("device_name:${f.address}", null))
        assertEquals("另一副 AirPods", prefs.getString("device_name:11:22:33:44:55:66", null))
        val notification = me.hyperpods.bridge.service.NotificationCardState.from(f.snapshot(),
            me.hyperpods.bridge.service.NotificationPhase.IDLE, null)
        assertEquals("之后在 iPad 改名", notification.name)
        assertEquals("Only the explicit rename writes RENAME", 1,
            packets.count { it.getOrNull(4) == 0x1a.toByte() })
        call(f.session, "closeSocket")
        assertEquals("之后在 iPad 改名", f.snapshot().textValues["display_device_name"])
    }

    @Test fun unicodeRenameWireAndFreshReportPreserveTheWholeNameForThisTarget() {
        val f = Fixture(); f.information("A3049", "原名"); f.handshake()
        val packets = f.recordControlPackets()
        val prefs = f.context.getSharedPreferences("hyperpods_session", 0)
        prefs.edit().putString("device_name:11:22:33:44:55:66", "另一副🎧").commit()
        val names = listOf("我的🎧 100% \${iPad} '\"<&>", "耳".repeat(20) + "🎧", "🎧".repeat(16))
        for (name in names) {
            val bytes = name.toByteArray(Charsets.UTF_8)
            assertTrue(name.length <= 32 && bytes.size <= 64)
            assertEquals(AirPodsResult.OK, f.session.setDeviceName(" $name "))
            val rename = packets.last { it.getOrNull(4) == 0x1a.toByte() }
            assertArrayEquals(byteArrayOf(4, 0, 4, 0, 0x1a, 0, 1, bytes.size.toByte(), 0) + bytes, rename)
            f.packet(f.informationPacket(name))
            assertEquals(name, f.snapshot().textValues["device_name"])
            assertEquals(name, prefs.getString("device_name:${f.address}", null))
            assertEquals(name, me.hyperpods.bridge.service.NotificationCardState.from(f.snapshot(),
                me.hyperpods.bridge.service.NotificationPhase.IDLE, null).name)
        }
        val externalName = "iPad 的完整🎧名称 100% " + "书房".repeat(24)
        f.packet(f.informationPacket(externalName))
        assertEquals(externalName, f.snapshot().textValues["device_name"])
        assertEquals(externalName, prefs.getString("device_name:${f.address}", null))
        assertEquals(externalName, me.hyperpods.bridge.service.NotificationCardState.from(f.snapshot(),
            me.hyperpods.bridge.service.NotificationPhase.IDLE, null).name)
        assertEquals("另一副🎧", prefs.getString("device_name:11:22:33:44:55:66", null))
        assertEquals(names.size, packets.count { it.getOrNull(4) == 0x1a.toByte() })
        call(f.session, "closeSocket")
        assertEquals(externalName, f.snapshot().textValues["display_device_name"])
    }

    @Test fun matchingAndDifferentCurrentReportsAreBothNameFacts() {
        val f = Fixture(); f.information("A3049", "原名"); f.handshake()
        val packets = f.recordControlPackets()
        assertEquals(AirPodsResult.OK, f.session.setDeviceName("小米新名称"))
        f.packet(f.informationPacket("小米新名称"))
        assertEquals("小米新名称", f.snapshot().textValues["device_name"])
        f.packet(f.informationPacket("原名"))
        assertEquals("There is no request identity proving an old name is a stale echo",
            "原名", f.snapshot().textValues["device_name"])
        assertEquals(1, packets.count { it.getOrNull(4) == 0x1a.toByte() })
    }

    @Test fun rejectedLocalRenameDoesNotSuppressAFreshHeadsetName() {
        val f = Fixture(); f.information("A3049", "原名"); f.handshake()
        f.recordControlPackets(rejectPacket = 1)
        assertEquals(AirPodsResult.ERR_PROTOCOL, f.session.setDeviceName("未发送名称"))
        assertEquals("Failed writes retain the last headset name", "原名", f.snapshot().textValues["device_name"])
        assertEquals("原名", f.context.getSharedPreferences("hyperpods_session", 0)
            .getString("device_name:${f.address}", null))
        f.packet(f.informationPacket("耳机真实名称"))
        assertEquals("耳机真实名称", f.snapshot().textValues["device_name"])
    }

    @Test fun oldSocketAndSessionInformationCannotRenameTheCurrentTarget() {
        val f = Fixture(); f.information("A3049", "当前耳机名称"); f.handshake()
        val packets = f.recordControlPackets()
        val oldSocket = Shadow.newInstanceOf(BluetoothSocket::class.java)
        f.packet(f.informationPacket("旧连接名称"), source = oldSocket)
        f.packet(f.informationPacket("旧会话名称"), id = f.state.controlSessionId - 1)
        assertEquals("当前耳机名称", f.snapshot().textValues["device_name"])
        assertEquals("当前耳机名称", f.context.getSharedPreferences("hyperpods_session", 0)
            .getString("device_name:${f.address}", null))
        assertTrue("Old reports cannot trigger writes", packets.isEmpty())
        f.packet(f.informationPacket("当前报告名称"))
        assertEquals("当前报告名称", f.snapshot().textValues["device_name"])
    }

    @Test fun blankInformationNameKeepsTheSameTargetsRememberedPresentation() {
        val f = Fixture()
        f.state.deviceName = "保留名称"
        f.information("A3049", "  "); f.handshake()
        assertEquals("保留名称", f.snapshot().textValues["device_name"])
        assertEquals("保留名称", f.context.getSharedPreferences("hyperpods_session", 0)
            .getString("device_name:${f.address}", null))
    }

    @Test fun unverifiedInformationCannotReplaceRememberedName() {
        for (model in listOf("", "A2096", "A2968")) {
            val f = Fixture()
            val prefs = f.context.getSharedPreferences("hyperpods_session", Context.MODE_PRIVATE)
            prefs.edit().putString("device_mac", f.address).putString("device_name", "已知名称")
                .putString("device_name:${f.address}", "已知名称").commit()
            f.state.deviceName = "已知名称"
            f.information(model, "未核实名称")
            assertEquals("已知名称", prefs.getString("device_name", null))
            assertEquals("已知名称", prefs.getString("device_name:${f.address}", null))
            assertFalse(f.session.confirmedControlReady)
        }
    }

    companion object {
        private var fixtureNumber = 0
        private fun field(target: Any, name: String): Any? = target.javaClass.getDeclaredField(name)
            .apply { isAccessible = true }.get(target)
        private fun call(target: Any, name: String, vararg args: Any): Any? = target.javaClass.declaredMethods
            .single { it.name == name && it.parameterCount == args.size }.apply { isAccessible = true }
            .invoke(target, *args)
    }
}
