package me.hyperpods.bridge.protocol

import android.Manifest
import android.app.Application
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanRecord
import android.bluetooth.le.ScanResult
import android.os.Looper
import java.time.Duration
import java.util.UUID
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
import org.robolectric.shadows.ShadowBluetoothDevice
import org.robolectric.shadows.ShadowBluetoothGatt
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/** Actual scanner/GATT callbacks and timers. Never accesses a real Bluetooth device. */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    shadows = [BoundaryFindCaseReplayTest.Gatt::class])
class BoundaryFindCaseReplayTest {
    @Implements(BluetoothGatt::class)
    class Gatt : ShadowBluetoothGatt() {
        var service: BluetoothGattService? = null
        var rejectWrites = false
        var attempted = 0
        var accepted = 0
        @Implementation override fun discoverServices() = true
        @Implementation override fun getServices(): List<BluetoothGattService> = listOfNotNull(service)
        @Implementation override fun getService(uuid: UUID): BluetoothGattService? = service?.takeIf { it.uuid == uuid }
        @Implementation override fun setCharacteristicNotification(c: BluetoothGattCharacteristic, enabled: Boolean) = enabled
        @Implementation(minSdk = 33)
        override fun writeCharacteristic(c: BluetoothGattCharacteristic, value: ByteArray, type: Int): Int {
            attempted++
            if (rejectWrites) return BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY
            accepted++
            return BluetoothStatusCodes.SUCCESS
        }
        @Implementation(maxSdk = 32)
        override fun writeCharacteristic(c: BluetoothGattCharacteristic): Boolean {
            attempted++
            if (rejectWrites) return false
            accepted++
            return true
        }
    }

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val adapter get() = app.getSystemService(BluetoothManager::class.java).adapter
    private val finder by lazy { FindMyCaseSound(app) }
    private val events = mutableListOf<String>()
    private val pairedAddress = "AA:BB:CC:DD:EE:01"
    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    @Before fun prepare() {
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
    }
    @After fun release() { finder.stop(); shadowOf(Looper.getMainLooper()).idle() }

    private fun advertise(address: String): BluetoothDevice {
        assertTrue(finder.play(pairedAddress) { events += it })
        val scan: ScanCallback = shadowOf(adapter.bluetoothLeScanner).scanCallbacks.single()
        val device = ShadowBluetoothDevice.newInstance(address)
        val record = ReflectionHelpers.callStaticMethod<ScanRecord>(ScanRecord::class.java, "parseFromBytes",
            ClassParameter.from(ByteArray::class.java, byteArrayOf(4, 0xff.toByte(), 0x4c, 0, 0x12, 0)))
        scan.onScanResult(1, ScanResult(device, record, -50, 1))
        return device
    }
    private fun connectTarget(): BluetoothGatt = shadowOf(advertise(pairedAddress)).bluetoothGatts.single()

    private fun startSound(gatt: BluetoothGatt, reject: Boolean = false): Gatt {
        val state = Shadow.extract<Gatt>(gatt)
        state.rejectWrites = reject
        state.service = BluetoothGattService(UUID.fromString("0000fd44-0000-1000-8000-00805f9b34fb"),
            BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
            addCharacteristic(BluetoothGattCharacteristic(UUID.fromString("4F860003-943B-49EF-BED4-2F730304427A"),
                BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE))
        }
        state.gattCallback.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_CONNECTED)
        state.gattCallback.onServicesDiscovered(gatt, 0)
        return state
    }

    @Test fun unverifiedNeighbourMustNotReceiveCaseSoundCommands() {
        val device = advertise("12:34:56:78:90:AB")
        advance(1_500)
        assertTrue("Unverified neighbour must receive no connection or writes", shadowOf(device).bluetoothGatts.isEmpty())
    }

    @Test fun absentConnectionCallbackMustReleaseBusyStateWithinBoundedTime() {
        val gatt = connectTarget()
        advance(120_000)
        println("AUDIT callback-absent after120sec busy=${finder.isBusy()} closed=${shadowOf(gatt).isClosed}")
        assertFalse("No connection callback leaves finder permanently busy", finder.isBusy())
    }

    @Test fun entirelyRejectedWritesMustNotReportInstructionsWritten() {
        val gatt = connectTarget()
        val state = startSound(gatt, reject = true)
        advance(19_000)
        assertTrue(state.attempted > 0)
        assertEquals(0, state.accepted)
        println("AUDIT write-rejection attempted=${state.attempted} accepted=${state.accepted} final=${events.lastOrNull()}")
        assertFalse("All platform writes failed but UI claims instructions were written",
            events.any { it.contains("已写指令") })
    }

    @Test @Config(sdk = [32]) fun legacyBooleanWriteRejectionAlsoStopsAndReportsFailure() {
        val gatt = connectTarget()
        val state = startSound(gatt, reject = true)
        advance(400)
        assertFalse(finder.isBusy()); assertEquals(1, state.attempted); assertEquals(0, state.accepted)
        assertTrue(events.last().contains("蓝牙未受理写入"))
    }

    @Test fun explicitCancelReleasesPendingConnectionAndAllowsNewAttempt() {
        val gatt = connectTarget()
        finder.stop()
        assertFalse(finder.isBusy())
        assertTrue(shadowOf(gatt).isClosed)
        assertTrue(finder.play(pairedAddress) { events += it })
    }

    @Test fun writesWaitForCompletionAndAnAsynchronousFailureTerminates() {
        val gatt = connectTarget()
        val state = startSound(gatt)
        advance(2_500)
        assertEquals("No second in-flight write", 1, state.attempted)
        state.gattCallback.onCharacteristicWrite(gatt, state.service!!.characteristics.single(), BluetoothGatt.GATT_FAILURE)
        advance(1)
        assertFalse(finder.isBusy())
        assertTrue(events.last().contains("写入失败"))
        advance(20_000); assertEquals(1, state.attempted)
    }

    @Test fun missingWriteCallbackTimesOutWithoutClaimingCompletion() {
        val gatt = connectTarget()
        val state = startSound(gatt)
        advance(3_400)
        assertFalse(finder.isBusy()); assertTrue(shadowOf(gatt).isClosed)
        assertEquals(1, state.accepted)
        assertTrue(events.last().contains("写入结果超时"))
        state.gattCallback.onCharacteristicWrite(gatt, state.service!!.characteristics.single(), 0)
        advance(10_000); assertEquals(1, state.attempted)
    }
}
