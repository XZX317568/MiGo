package me.hyperpods.bridge.protocol

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Looper
import android.view.ContextThemeWrapper
import android.widget.Button
import me.hyperpods.bridge.R
import me.hyperpods.bridge.ui.BleObservationView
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

/** The real foreground observation entry and access gate; Android scanning is only recorded. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class BleObservationPlatformReplayTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val adapter get() = app.getSystemService(BluetoothManager::class.java).adapter
    private val scanner get() = shadowOf(adapter.bluetoothLeScanner)
    private var observation: AndroidBleObservation? = null
    private val target = "00:11:22:33:44:55"

    @Before fun setup() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, true)
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.ACCESS_COARSE_LOCATION)
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        shadowOf(app.getSystemService(LocationManager::class.java)).setLocationEnabled(true)
        shadowOf(adapter).setEnabled(true)
        shadowOf(adapter.getRemoteDevice(target)).setBondState(BluetoothDevice.BOND_BONDED)
    }

    @After fun cleanup() { observation?.close() }

    private fun start(): AndroidBleObservation =
        AndroidBleObservation(app) {}.also {
            observation = it
            it.setTarget(target)
            it.setForeground(true)
        }

    @Test fun nearbyPermissionAndApproximateLocationCannotStartAnUnfilteredBatteryScan() {
        val active = start()
        assertEquals("Manifest keeps location-sensitive manufacturer advertisements",
            BleObservationReason.PERMISSION, active.snapshot().reason)
        assertFalse(active.snapshot().scanning)
        assertTrue(scanner.activeScans.isEmpty())
        val requested = AndroidBleObservation.requiredPermissions().toSet()
        assertTrue(requested.contains(Manifest.permission.ACCESS_FINE_LOCATION))
        assertTrue("Android 12+ requests approximate and precise location together",
            requested.contains(Manifest.permission.ACCESS_COARSE_LOCATION))

        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        active.refresh()
        assertTrue(active.snapshot().scanning)
        assertEquals(1, scanner.activeScans.size)
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        active.recheckAccess()
        assertEquals(BleObservationReason.PERMISSION, active.snapshot().reason)
        assertFalse(active.snapshot().scanning)
        assertTrue(scanner.activeScans.isEmpty())
    }

    @Test @Config(sdk = [29])
    fun minimumSdkKeepsItsExistingFineLocationAdmission() {
        assertEquals(setOf(Manifest.permission.ACCESS_FINE_LOCATION),
            AndroidBleObservation.requiredPermissions().toSet())
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val active = start()
        assertTrue(active.snapshot().scanning)
        assertEquals(1, scanner.activeScans.size)
        shadowOf(app.getSystemService(LocationManager::class.java)).setLocationEnabled(false)
        active.recheckAccess()
        assertEquals(BleObservationReason.LOCATION_OFF, active.snapshot().reason)
        assertTrue(scanner.activeScans.isEmpty())
    }

    @Test fun permissionApprovalRestoresTheVisibleRefreshActionWithoutStartingAScan() {
        // Begin with SCAN missing so this callback path is reachable before the location fix too.
        shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_SCAN)
        val view = BleObservationView(ContextThemeWrapper(app, R.style.Theme_HyperPodsBridge))
        val active = AndroidBleObservation(app, view::showState).also { observation = it }
        var permissionActions = 0
        view.onFixAccess = { permissionActions++ }
        view.onRefresh = active::refresh
        active.setTarget(target)
        active.setForeground(true)
        val button = (0 until view.childCount).map { view.getChildAt(it) }.filterIsInstance<Button>().single()
        assertEquals(app.getString(R.string.ble_observation_grant), button.text.toString())

        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.ACCESS_FINE_LOCATION)
        // MainActivity's permission result and onResume both call this production entry.
        active.recheckAccess()
        assertFalse("Granting permission does not authorize another scan", active.snapshot().scanning)
        assertTrue(scanner.activeScans.isEmpty())
        assertEquals(app.getString(R.string.ble_observation_refresh), button.text.toString())
        button.performClick()
        assertEquals(0, permissionActions)
        assertTrue(active.snapshot().scanning)
        assertEquals(1, scanner.activeScans.size)
    }

    @Test fun availabilityRechecksPreserveCancellationAndActualScannerFailure() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val cancelled = start()
        cancelled.cancel()
        cancelled.recheckAccess()
        assertEquals(BleObservationReason.CANCELLED, cancelled.snapshot().reason)
        assertTrue(scanner.activeScans.isEmpty())
        cancelled.close()

        val failed = start()
        scanner.scanCallbacks.single().onScanFailed(ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED)
        shadowOf(Looper.getMainLooper()).idle()
        failed.recheckAccess()
        assertEquals(BleObservationReason.UNSUPPORTED, failed.snapshot().reason)
        assertFalse(failed.snapshot().scanning)
        assertTrue(scanner.activeScans.isEmpty())
    }
}
