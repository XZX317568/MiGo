package me.hyperpods.bridge.protocol

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat

/** Activity-owned, main-thread-only observation. Does not bind/start the service or request su. */
internal class AndroidBleObservation(context: Context, changed: (BleObservationState) -> Unit) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private var watching = false
    private var closed = false
    private val controller = ForegroundBleObservationController(
        AndroidScanner(),
        object : BleObservationScheduler {
            override fun nowMs() = SystemClock.elapsedRealtime()
            override fun after(delayMs: Long, task: () -> Unit): BleObservationCancellation {
                val callback = Runnable { task() }
                main.postDelayed(callback, delayMs)
                return BleObservationCancellation { main.removeCallbacks(callback) }
            }
        },
        ::access,
        { LidIdentity.forBleObservation(app, it) },
        changed
    )
    private val bluetoothChanged = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) { controller.recheckAccess() }
    }

    fun setTarget(address: String?) { requireMainThread(); controller.setTarget(address) }
    fun snapshot(): BleObservationState { requireMainThread(); return controller.snapshot() }
    fun refresh() { requireMainThread(); controller.refresh() }
    fun cancel() { requireMainThread(); controller.cancel() }
    fun recheckAccess() { requireMainThread(); controller.recheckAccess() }

    fun setForeground(visible: Boolean) {
        requireMainThread()
        if (closed) return
        if (visible && !watching) {
            ContextCompat.registerReceiver(app, bluetoothChanged, IntentFilter().apply {
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
                addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                addAction(LocationManager.MODE_CHANGED_ACTION)
            }, ContextCompat.RECEIVER_EXPORTED)
            watching = true
        }
        controller.setForeground(visible)
        if (!visible) unwatch()
    }

    fun close() {
        requireMainThread()
        if (closed) return
        closed = true
        controller.close()
        unwatch()
        main.removeCallbacksAndMessages(null)
    }

    private fun unwatch() {
        if (!watching) return
        watching = false
        app.unregisterReceiver(bluetoothChanged)
    }

    @SuppressLint("MissingPermission")
    private fun access(target: String): BleObservationReason? {
        if (requiredPermissions().any { ContextCompat.checkSelfPermission(app, it) !=
                PackageManager.PERMISSION_GRANTED }) return BleObservationReason.PERMISSION
        if (!app.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE))
            return BleObservationReason.UNSUPPORTED
        return try {
            val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter
                ?: return BleObservationReason.UNSUPPORTED
            if (!adapter.isEnabled) return BleObservationReason.BLUETOOTH_OFF
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S &&
                app.getSystemService(LocationManager::class.java)?.isLocationEnabled != true)
                return BleObservationReason.LOCATION_OFF
            if (adapter.getRemoteDevice(target).bondState != BluetoothDevice.BOND_BONDED)
                return BleObservationReason.NOT_PAIRED
            null
        } catch (_: SecurityException) { BleObservationReason.PERMISSION }
          catch (_: Exception) { BleObservationReason.SCAN_FAILED }
    }

    private inner class AndroidScanner : BleObservationScanner {
        @SuppressLint("MissingPermission")
        override fun start(listener: BleObservationScanner.Listener): BleObservationCancellation {
            val scanner = app.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner
                ?: throw IllegalStateException("BLE scanner unavailable")
            val callback = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) { deliver(result) }
                override fun onBatchScanResults(results: MutableList<ScanResult>) { results.forEach(::deliver) }
                override fun onScanFailed(errorCode: Int) {
                    val reason = when (errorCode) {
                        SCAN_FAILED_SCANNING_TOO_FREQUENTLY -> BleObservationReason.RATE_LIMITED
                        SCAN_FAILED_FEATURE_UNSUPPORTED -> BleObservationReason.UNSUPPORTED
                        else -> BleObservationReason.SCAN_FAILED
                    }
                    main.post { listener.failed(reason) }
                }
                private fun deliver(result: ScanResult) {
                    try {
                        val raw = result.scanRecord?.getManufacturerSpecificData(76) ?: return
                        if (VerifiedLidState.lidOpen(raw) == null) return
                        val data = raw.copyOf()
                        val address = result.device.address
                        val observedAt = result.timestampNanos / 1_000_000L
                        main.post { listener.result(address, data, observedAt) }
                    } catch (_: SecurityException) {
                        main.post { if (!closed) controller.recheckAccess() }
                    }
                }
            }
            // Existing HyperOS case scanning observes empty manufacturer-filter results on some
            // ROMs. Use one low-power, bounded scan; parse only Apple proximity data locally.
            val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                .setReportDelay(0).build()
            try {
                scanner.startScan(emptyList(), settings, callback)
            } catch (failure: Exception) {
                runCatching { scanner.stopScan(callback) }
                throw failure
            }
            return BleObservationCancellation { runCatching { scanner.stopScan(callback) }; Unit }
        }
    }

    private fun requireMainThread() { check(Looper.myLooper() === Looper.getMainLooper()) }

    companion object {
        /** Request only from a user action. Foreground entry itself never opens a permission prompt. */
        fun requiredPermissions(): Array<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            // The manifest intentionally keeps location-sensitive manufacturer advertisements
            // (no neverForLocation), so Nearby devices alone cannot deliver these scan results.
            // Android 12+ requires coarse and fine location in the same runtime request.
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }
}
