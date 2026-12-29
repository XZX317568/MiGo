package me.hyperpods.bridge.protocol

import android.app.Application
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.media.AudioManager
import android.os.SystemClock
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.time.Duration
import me.hyperpods.bridge.backend.AppBatterySnapshot
import me.hyperpods.bridge.protocol.bluetooth.BluetoothConnectionManager
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSystemClock

/** Real session lock and notification write. Host events never select or reconnect a device. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class OpeningBatteryProbeReplayTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val address = "AA:BC:CC:DD:EE:%02X".format(++fixtureNumber)
    private val other = "AA:BB:CC:DD:EE:11"
    private lateinit var session: ProtocolSession
    private lateinit var state: SessionState
    private lateinit var socket: BluetoothSocket
    private lateinit var sink: PipedInputStream
    private lateinit var output: PipedOutputStream
    private lateinit var support: DeviceSupportChannel.Token
    private var opened = 0L

    @Before fun ready() {
        ShadowSystemClock.advanceBy(Duration.ofSeconds(120))
        context.getSharedPreferences("hyperpods_session", 0).edit().clear().commit()
        session = ProtocolSession(context)
        state = field(session, "state") as SessionState
        state.airPodsDevice = context.getSystemService(BluetoothManager::class.java).adapter.getRemoteDevice(address)
        Shadows.shadowOf(state.airPodsDevice!!).setConnected(true)
        socket = Shadow.newInstanceOf(BluetoothSocket::class.java)
        sink = PipedInputStream(); output = PipedOutputStream(sink)
        Shadows.shadowOf(socket).setOutputStream(output); socket.connect()
        @Suppress("UNCHECKED_CAST")
        val transport = (field(session, "transport\$delegate") as Lazy<AacpSessionTransport<BluetoothSocket>>).value
        transport.admit(socket)
        state.running.set(true); state.connected = true; state.controlReady = true
        state.identityHandshakeComplete = true; state.advanceControlSession(); state.modelNumber = "A3049"
        state.selectedAddress = address; state.systemLinkObservation = true
        DeviceSupportChannel.publish(context, address, "A3049", state.controlSessionId, true)
        support = DeviceSupportChannel.token(address)!!
        opened = SystemClock.elapsedRealtime()
    }

    @After fun cleanup() {
        state.running.set(false)
        DeviceSupportChannel.publish(context, address, "A3049", state.controlSessionId, false)
        BluetoothConnectionManager.aacpSocket = null
        socket.close(); output.close(); sink.close()
    }

    private fun request(target: String = address, origin: DeviceSupportChannel.Token? = support) =
        session.requestOpeningBattery(target, opened, opened + 15_000L, origin)
    private fun budget() = state.connectionPolicy.probeConnectBudgetMs(SystemClock.elapsedRealtime())

    @Test fun currentOriginRefreshesOnceWithoutCreatingAnAudioOrProbeSession() {
        assertTrue(request()); assertTrue(sink.available() > 0)
        val firstWrite = sink.available(); sink.read(ByteArray(firstWrite))
        assertTrue(request()); assertEquals(0, sink.available())
        assertNull(budget()); assertFalse(state.immediateAttempt)
        assertTrue(state.pendingControls.isEmpty()); assertNull(state.pendingAudioTakeover)
        assertTrue(session.confirmedControlReady)
    }

    @Test fun unknownUnreadyDisconnectedAndMismatchedTargetsCannotStartAProbe() {
        assertFalse(request(other))
        state.controlReady = false; assertFalse(request()); state.controlReady = true
        state.identityHandshakeComplete = false; assertFalse(request()); state.identityHandshakeComplete = true
        state.connected = false; assertFalse(request()); state.connected = true
        for (model in listOf("", "A2096", "A2968", "A3140")) {
            state.modelNumber = model; assertFalse(request())
        }
        state.modelNumber = "A3049"
        Shadows.shadowOf(state.airPodsDevice!!).setConnected(false); assertFalse(request())
        assertEquals(0, sink.available()); assertNull(budget()); assertFalse(state.immediateAttempt)
    }

    @Test fun missingExpiredAndForeignPublisherAuthorizationCannotWrite() {
        assertFalse(request(origin = support.copy(publisher = support.publisher + 1L)))
        DeviceSupportChannel.publish(context, address, "A3049", state.controlSessionId, false)
        assertFalse(request()); assertFalse(request(origin = null))
        DeviceSupportChannel.publish(context, address, "A3049", state.controlSessionId, true)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(30)); opened = SystemClock.elapsedRealtime()
        assertFalse(request()); assertEquals(0, sink.available()); assertNull(budget())
    }

    @Test fun sameAddressReplacementRejectsOldOriginAndOldCancellationInsideSessionLock() {
        val oldSupport = support
        synchronized(state.pendingControls) {
            state.advanceControlSession()
            DeviceSupportChannel.publish(context, address, "A3049", state.controlSessionId, true)
            support = DeviceSupportChannel.token(address)!!
        }
        assertFalse(request(origin = oldSupport)); assertEquals(0, sink.available())
        assertTrue(request()); val written = sink.available(); assertTrue(written > 0)
        sink.read(ByteArray(written))
        session.cancelOpeningBattery(address, opened, oldSupport)
        assertTrue(request()); assertEquals(0, sink.available())
        session.cancelOpeningBattery(address, opened, support)
        assertFalse(request()); assertTrue(session.confirmedControlReady); assertNull(budget())
    }

    @Test fun cancellationBeforeDeliveryRejectsThatOpeningButKeepsTheNextOne() {
        session.cancelOpeningBattery(address, opened, support)
        assertFalse(request()); assertEquals(0, sink.available())
        val oldOpening = opened
        ShadowSystemClock.advanceBy(Duration.ofMillis(1)); opened = SystemClock.elapsedRealtime()
        assertTrue(request()); val written = sink.available(); sink.read(ByteArray(written))
        session.cancelOpeningBattery(address, oldOpening, support)
        assertTrue(request()); assertEquals(0, sink.available())
        assertNull(budget()); assertTrue(session.confirmedControlReady)
    }

    @Test fun peerCallsPendingControlsAndUserCancellationKeepTheirOwnership() {
        state.peerHoldsAudio = true; assertFalse(request()); state.peerHoldsAudio = false
        state.otherDeviceTookOver = true; assertFalse(request()); state.otherDeviceTookOver = false
        val audio = context.getSystemService(AudioManager::class.java)
        audio.mode = AudioManager.MODE_IN_COMMUNICATION; assertFalse(request()); audio.mode = AudioManager.MODE_NORMAL
        state.pendingControls["test"] = PendingControl(state.controlSessionId, address) { 0 }
        assertFalse(request()); state.pendingControls.clear()
        state.connectionPolicy.cancel(LinkDropReason.USER_DISCONNECTED); assertFalse(request())
        assertEquals(0, sink.available()); assertNull(budget())
    }

    @Test fun freshZeroIsReusedAndOnlyExpiredBatteryCausesARefresh() {
        state.lastBatteryReadingAtMs = opened
        state.appBatteryReport = AppBatterySnapshot(sessionId = state.controlSessionId,
            left = AppBatterySnapshot.Slot(0))
        assertTrue(request()); assertEquals(0, sink.available())
        state.lastBatteryReadingAtMs = opened - BatteryFreshness.STALE_AFTER_MS - 1
        assertTrue(request()); assertTrue(sink.available() > 0); assertNull(budget())
    }

    @Test fun localThreeArgumentCallerUsesCurrentAuthorizationWithinTheSameLock() {
        assertTrue(session.requestOpeningBattery(address, opened, opened + 15_000L))
        assertTrue(sink.available() > 0)
    }

    companion object {
        private var fixtureNumber = 0
        private fun field(target: Any, name: String): Any? = target.javaClass.getDeclaredField(name)
            .apply { isAccessible = true }.get(target)
    }
}
