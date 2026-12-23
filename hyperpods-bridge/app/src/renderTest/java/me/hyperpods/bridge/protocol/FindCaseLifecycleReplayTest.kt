package me.hyperpods.bridge.protocol

import android.Manifest
import android.app.Application
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanRecord
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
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
import org.robolectric.shadows.ShadowBluetoothLeScanner
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/** Actual platform callbacks and scheduler, without private production-field injection. */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    shadows = [FindCaseLifecycleReplayTest.Gatt::class, FindCaseLifecycleReplayTest.Scanner::class])
class FindCaseLifecycleReplayTest {
    @Implements(BluetoothLeScanner::class)
    class Scanner : ShadowBluetoothLeScanner() {
        var failStart = false
        @Implementation override fun startScan(filters: List<ScanFilter>?, settings: ScanSettings, callback: ScanCallback) {
            if (failStart) throw SecurityException("scan denied")
            super.startScan(filters, settings, callback)
        }
    }
    @Implements(BluetoothGatt::class)
    class Gatt : ShadowBluetoothGatt() {
        @org.robolectric.annotation.RealObject private lateinit var actual: BluetoothGatt
        var service: BluetoothGattService? = null
        var discoveries = 0
        var closes = 0
        var failDisconnect = false
        var failWrite = false
        var failDiscover = false
        val writes = mutableListOf<List<Byte>>()
        @Implementation override fun discoverServices(): Boolean {
            discoveries++
            if (failDiscover) throw SecurityException("discovery denied")
            return true
        }
        @Implementation override fun getServices(): List<BluetoothGattService> = listOfNotNull(service)
        @Implementation override fun getService(uuid: UUID): BluetoothGattService? = service?.takeIf { it.uuid == uuid }
        @Implementation override fun setCharacteristicNotification(c: BluetoothGattCharacteristic, enabled: Boolean) = enabled
        @Implementation(minSdk = 33)
        override fun writeCharacteristic(c: BluetoothGattCharacteristic, value: ByteArray, type: Int): Int {
            if (failWrite) throw SecurityException("write denied")
            writes += value.toList()
            android.os.Handler(Looper.getMainLooper()).post { gattCallback.onCharacteristicWrite(actual, c, 0) }
            return BluetoothStatusCodes.SUCCESS
        }
        @Implementation override fun disconnect() {
            if (failDisconnect) throw SecurityException("permission revoked")
            super.disconnect()
        }
        @Implementation override fun close() { closes++; super.close() }
    }

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val adapter get() = app.getSystemService(BluetoothManager::class.java).adapter
    private val finder by lazy { FindMyCaseSound(app) }
    private val messages = mutableListOf<String>()
    private val target = "AA:BB:CC:DD:EE:01"
    private val identityKey = ByteArray(16) { (it + 1).toByte() }
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    @Before fun setup() {
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        shadowOf(adapter.getRemoteDevice(target)).setBondState(BluetoothDevice.BOND_BONDED)
        app.getSharedPreferences("hyperpods_lid_identity", 0).edit()
            .putString("address", target).putString("key", LidIdentity.hex(identityKey)).commit()
    }
    @After fun cleanup() { finder.stop(); idle() }

    private fun start(events: MutableList<String> = messages): ScanCallback {
        assertTrue(finder.play(target) { events += it })
        return shadowOf(adapter.bluetoothLeScanner).scanCallbacks.single()
    }
    private fun result(address: String = "12:34:56:78:90:AB", rssi: Int = -50): ScanResult {
        // Real IRK-resolvable addresses let lifecycle tests exercise multiple owned candidates.
        val prand = byteArrayOf(0x40, 0, if (address.endsWith("AB")) 1 else 2)
        val input = ByteArray(16).also { prand.copyInto(it, 13) }
        val cipher = javax.crypto.Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(identityKey.reversedArray(), "AES"))
        val verified = (prand + cipher.doFinal(input).takeLast(3)).joinToString(":") { "%02X".format(it) }
        val device = ShadowBluetoothDevice.newInstance(verified)
        val record = ReflectionHelpers.callStaticMethod<ScanRecord>(ScanRecord::class.java, "parseFromBytes",
            ClassParameter.from(ByteArray::class.java, byteArrayOf(4, 0xff.toByte(), 0x4c, 0, 0x12, 0)))
        return ScanResult(device, record, rssi, 1)
    }
    private fun connect(scan: ScanCallback, address: String = "12:34:56:78:90:AB"): BluetoothGatt {
        val found = result(address)
        scan.onScanResult(1, found)
        return shadowOf(found.device).bluetoothGatts.last()
    }
    private fun sounding(g: BluetoothGatt, protocol: String = "FINDMY"): Gatt {
        val ids = when (protocol) {
            "FINDMY" -> "0000fd44-0000-1000-8000-00805f9b34fb" to "4F860003-943B-49EF-BED4-2F730304427A"
            "DULT" -> "15190001-12F4-C226-88ED-2AC5579F2A85" to "8E0C0001-1D68-FB92-BF61-48377421680E"
            else -> "7DFC9000-7D1C-4951-86AA-8D9728F8D66C" to "7DFC9001-7D1C-4951-86AA-8D9728F8D66C"
        }
        val s = Shadow.extract<Gatt>(g)
        s.service = BluetoothGattService(UUID.fromString(ids.first), BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
            addCharacteristic(BluetoothGattCharacteristic(UUID.fromString(ids.second),
                BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE))
        }
        s.gattCallback.onConnectionStateChange(g, 0, BluetoothProfile.STATE_CONNECTED)
        s.gattCallback.onServicesDiscovered(g, 0)
        return s
    }

    @Test fun oldScanFailureCannotFinishRestartedScan() {
        val old = start(); finder.stop(); val current = start(); idle()
        messages.clear(); old.onScanFailed(2); idle()
        assertTrue(finder.isBusy())
        assertEquals(setOf(current), shadowOf(adapter.bluetoothLeScanner).scanCallbacks.toSet())
        assertTrue(messages.isEmpty())
    }
    @Test fun oldScanResultCannotConnectAfterStopOrRestart() {
        val old = start(); finder.stop()
        val found = result(); old.onScanResult(1, found)
        assertTrue(shadowOf(found.device).bluetoothGatts.isEmpty())
        start(); old.onScanResult(1, found)
        assertTrue(shadowOf(found.device).bluetoothGatts.isEmpty())
    }
    @Test fun oldGattConnectedCannotDiscoverAfterRestart() {
        val old = connect(start()); val s = Shadow.extract<Gatt>(old)
        finder.stop(); start()
        s.gattCallback.onConnectionStateChange(old, 0, BluetoothProfile.STATE_CONNECTED)
        assertEquals(0, s.discoveries)
    }
    @Test fun oldServicesCannotWriteOrCancelNewDiscoveryTimeout() {
        val old = connect(start()); val s = sounding(old)
        finder.stop(); val current = connect(start(), "12:34:56:78:90:AC")
        shadowOf(current).gattCallback.onConnectionStateChange(current, 0, BluetoothProfile.STATE_CONNECTED)
        s.writes.clear(); s.gattCallback.onServicesDiscovered(old, 0)
        advance(10_000)
        assertTrue(s.writes.isEmpty())
        assertTrue(shadowOf(current).isClosed)
    }
    @Test fun oldDisconnectCannotFinishNewSound() {
        val old = connect(start()); sounding(old); finder.stop()
        val current = connect(start(), "12:34:56:78:90:AC"); sounding(current); idle()
        messages.clear()
        shadowOf(old).gattCallback.onConnectionStateChange(old, 0, BluetoothProfile.STATE_DISCONNECTED); idle()
        assertTrue(finder.isBusy()); assertFalse(shadowOf(current).isClosed)
        assertTrue(messages.isEmpty())
    }
    @Test fun queuedProgressAndStopCannotLeakToNewCaller() {
        start(); finder.stop()
        val next = mutableListOf<String>(); start(next); idle()
        assertEquals(2, next.size)
        assertTrue(next.none { it == "已停止查找充电盒" })
    }
    @Test fun disconnectFailureStillClosesGattAndAllowsRetry() {
        val g = connect(start()); val s = Shadow.extract<Gatt>(g); s.failDisconnect = true
        finder.stop()
        assertEquals(1, s.closes); assertFalse(finder.isBusy())
        finder.stop(); assertEquals(1, s.closes)
        start()
    }
    @Test fun secondCallerDoesNotStealProgress() {
        val scan = start(); idle(); messages.clear()
        val rejected = mutableListOf<String>()
        assertFalse(finder.play { rejected += it })
        scan.onScanFailed(2); idle()
        assertEquals(listOf("查找充电盒已在进行中"), rejected)
        assertTrue(messages.single().contains("BLE 扫描失败 code=2"))
        assertFalse(finder.isBusy())
    }
    @Test fun startupFailureReleasesBusyAndReportsReason() {
        shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_SCAN)
        assertFalse(finder.play(target) { messages += it }); idle()
        assertFalse(finder.isBusy()); assertTrue(messages.single().contains("缺少蓝牙"))
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_SCAN); start()
    }
    @Test fun stopFrameIsFindMyOnlyAndRevokesDelayedWrites() {
        for (protocol in listOf("FINDMY", "DULT", "AIRTAG")) {
            val g = connect(start()); val s = sounding(g, protocol)
            advance(399); assertTrue(s.writes.isEmpty())
            advance(1)
            val expected = when (protocol) {
                "FINDMY" -> listOf<Byte>(1, 0, 3)
                "DULT" -> listOf<Byte>(0, 3)
                else -> listOf(0xaf.toByte())
            }
            assertEquals(listOf(expected), s.writes)
            finder.stop(); val count = s.writes.size
            assertEquals(if (protocol == "FINDMY") 2 else 1, count)
            if (protocol == "FINDMY") assertEquals(listOf<Byte>(1, 1, 3), s.writes.last())
            advance(20_000); assertEquals(count, s.writes.size)
            assertFalse(finder.isBusy()); assertTrue(shadowOf(g).isClosed)
        }
    }
    @Test fun lateDisconnectAfterStopCannotRewriteStopMessage() {
        val g = connect(start()); sounding(g); idle(); messages.clear()
        finder.stop(); shadowOf(g).gattCallback.onConnectionStateChange(g, 0, BluetoothProfile.STATE_DISCONNECTED)
        idle(); assertEquals(listOf("已停止查找充电盒"), messages)
    }
    @Test fun startupExceptionReleasesBusyAndCanRetry() {
        val scanner = Shadow.extract<Scanner>(adapter.bluetoothLeScanner)
        scanner.failStart = true
        assertFalse(finder.play(target) { messages += it }); idle()
        assertFalse(finder.isBusy()); assertTrue(messages.single().contains("BLE 扫描失败"))
        scanner.failStart = false; start()
    }
    @Test fun stopWriteFailureStillClosesAndPublishesStop() {
        val g = connect(start()); val s = sounding(g); idle(); messages.clear()
        s.failWrite = true; finder.stop(); idle()
        assertFalse(finder.isBusy()); assertEquals(1, s.closes)
        assertEquals(listOf("已停止查找充电盒"), messages)
        assertTrue(org.robolectric.shadows.ShadowLog.getLogsForTag("HyperPods/FindCase")
            .any { it.msg == "stop frame write failed" && it.throwable is SecurityException })
    }
    @Test fun stoppedScannerCallbacksCannotInterruptItsOwnGatt() {
        val scan = start(); val g = connect(scan); sounding(g); idle(); messages.clear()
        scan.onScanFailed(2); scan.onScanResult(1, result("12:34:56:78:90:AC")); idle()
        assertTrue(finder.isBusy()); assertFalse(shadowOf(g).isClosed)
        assertTrue(messages.isEmpty())
    }
    @Test fun oldGattWithinSameSessionCannotInterruptNextCandidate() {
        val scan = start()
        val next = result("12:34:56:78:90:AC", -80); scan.onScanResult(1, next)
        val old = connect(scan)
        shadowOf(old).gattCallback.onServicesDiscovered(old, 0) // no sound service
        advance(399); assertTrue(shadowOf(next.device).bluetoothGatts.isEmpty())
        advance(1)
        val current = shadowOf(next.device).bluetoothGatts.single(); sounding(current)
        val oldShadow = Shadow.extract<Gatt>(old)
        oldShadow.gattCallback.onConnectionStateChange(old, 0, BluetoothProfile.STATE_CONNECTED)
        oldShadow.gattCallback.onServicesDiscovered(old, 0)
        oldShadow.gattCallback.onConnectionStateChange(old, 0, BluetoothProfile.STATE_DISCONNECTED)
        assertEquals(0, oldShadow.discoveries)
        assertTrue(finder.isBusy()); assertFalse(shadowOf(current).isClosed)
    }
    @Test fun unsupportedServiceStillClosesWhenDisconnectThrows() {
        val g = connect(start()); val s = Shadow.extract<Gatt>(g); s.failDisconnect = true
        s.gattCallback.onServicesDiscovered(g, 0)
        assertEquals(1, s.closes)
        advance(400); assertFalse(finder.isBusy())
    }
    @Test fun soundEndsAtOriginalDeadlineAndRepeatStopDoesNotEraseTerminalStatus() {
        val g = connect(start()); val s = sounding(g)
        advance(17_999); assertTrue(finder.isBusy()); assertFalse(shadowOf(g).isClosed)
        advance(1); assertFalse(finder.isBusy()); assertEquals(1, s.closes)
        assertTrue(messages.last().startsWith("⑤ 查找结束"))
        val count = s.writes.size; advance(5_000); assertEquals(count, s.writes.size)
        start(); idle(); messages.clear(); finder.stop(); finder.stop(); idle()
        assertEquals(listOf("已停止查找充电盒"), messages)
    }
    @Test fun oldRetryAndSoundDeadlineCannotEndNewScan() {
        val old = connect(start())
        shadowOf(old).gattCallback.onServicesDiscovered(old, 0) // schedules retry at 400ms
        finder.stop(); start(); advance(400); assertTrue(finder.isBusy())
        finder.stop(); val g = connect(start()); sounding(g)
        advance(1_000); finder.stop(); start(); advance(17_000)
        assertTrue(finder.isBusy()) // new scan still has 3s, old sound deadline is due now
    }
    @Test fun discoveryExceptionClosesGattAndAllowsRestart() {
        val g = connect(start())
        val s = Shadow.extract<Gatt>(g).apply { failDiscover = true }
        val callbackResult = runCatching {
            s.gattCallback.onConnectionStateChange(g, 0, BluetoothProfile.STATE_CONNECTED)
        }
        idle()
        advance(400)
        assertFalse("Failed service discovery must release busy", finder.isBusy())
        assertTrue("Platform exception must stay inside the callback", callbackResult.isSuccess)
        assertEquals(1, s.closes)
        assertTrue(shadowOf(g).isClosed)
        assertTrue(messages.any { it.contains("discoverServices 失败") })
        assertTrue(messages.last().contains("未找到可响的充电盒广播"))
        assertTrue(shadowOf(adapter.bluetoothLeScanner).scanCallbacks.isEmpty())
        start()
    }

    @Test fun discoveryExceptionMovesToNextCandidateWithoutRevivingOldGatt() {
        val scan = start()
        val next = result("12:34:56:78:90:AC", -80)
        scan.onScanResult(1, next)
        val old = connect(scan)
        val oldShadow = Shadow.extract<Gatt>(old).apply { failDiscover = true }
        val callbackResult = runCatching {
            oldShadow.gattCallback.onConnectionStateChange(old, 0, BluetoothProfile.STATE_CONNECTED)
        }
        idle()
        advance(400)
        val nextGatts = shadowOf(next.device).bluetoothGatts
        assertEquals("Failed discovery must advance to the queued candidate", 1, nextGatts.size)
        assertTrue(callbackResult.isSuccess)
        assertEquals(1, oldShadow.closes)
        val current = nextGatts.single()
        val currentShadow = sounding(current)
        oldShadow.gattCallback.onConnectionStateChange(old, 0, BluetoothProfile.STATE_CONNECTED)
        oldShadow.gattCallback.onServicesDiscovered(old, 0)
        oldShadow.gattCallback.onConnectionStateChange(old, 0, BluetoothProfile.STATE_DISCONNECTED)
        advance(400)
        assertEquals(1, oldShadow.discoveries)
        assertTrue(oldShadow.writes.isEmpty())
        assertTrue(currentShadow.writes.isNotEmpty())
        assertTrue(finder.isBusy())
        assertFalse(shadowOf(current).isClosed)
    }

    @Test fun scanTimeoutAndStatusCallbacksKeepOriginalContractOutsideOwnerLock() {
        val held = mutableListOf<Boolean>()
        assertTrue(finder.play(target) { held += Thread.holdsLock(finder); messages += it })
        assertFalse(finder.play { held += Thread.holdsLock(finder) })
        advance(19_999); assertTrue(finder.isBusy())
        advance(1); assertFalse(finder.isBusy())
        assertTrue(messages.last().contains("已确认归属的候选 0 个"))
        assertTrue(held.isNotEmpty()); assertTrue(held.none { it })
    }
}
