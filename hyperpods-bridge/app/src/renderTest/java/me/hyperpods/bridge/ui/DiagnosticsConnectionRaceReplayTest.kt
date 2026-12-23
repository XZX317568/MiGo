package me.hyperpods.bridge.ui

import android.app.Application
import android.os.Looper
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModelStore
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.R
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** A connection event can arrive after a scan read began but before its result reaches the UI. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class DiagnosticsConnectionRaceReplayTest {
    @After fun reset() {
        HpControlBus.attach(null)
        DiagnosticEventHistory.clear()
    }

    @Test fun disconnectDuringScanCannotFinishWithAnOldConnectedReport() = race(initial = true)

    @Test fun recoveryDuringScanCannotFinishWithAnOldRetryAction() = race(initial = false)

    private fun race(initial: Boolean) {
        val application = RuntimeEnvironment.getApplication()
        shadowOf(application).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.BLUETOOTH_SCAN)
        shadowOf(application.getSystemService(android.bluetooth.BluetoothManager::class.java).adapter)
            .setState(android.bluetooth.BluetoothAdapter.STATE_ON)
        val connected = AtomicBoolean(initial)
        val blockNext = AtomicBoolean(false)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        HpControlBus.attach(object : IAirPodsControl.Default() {
            override fun isBridgeStarted() = true
            override fun isConnected(): Boolean {
                val observed = connected.get()
                if (blockNext.compareAndSet(true, false)) {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
                return observed
            }
            override fun getLinkState() = if (connected.get()) 0 else 2
            override fun getConnectedDeviceAddress() = "AA:BB:CC:DD:EE:FF"
        })
        val model = DiagnosticsModel(RuntimeEnvironment.getApplication())
        val store = ViewModelStore().apply { put("diagnostics", model) }
        val rendered = mutableListOf<DiagnosticItem>()
        val observer = Observer<DiagnosticReport> { report ->
            if (!report.busy) report.items.singleOrNull { it.kind == DiagnosticKind.CONNECTION }?.let(rendered::add)
        }
        model.state.observeForever(observer)
        try {
            blockNext.set(true)
            model.scan()
            assertTrue("the real background scan must reach its connection read", entered.await(5, TimeUnit.SECONDS))
            assertTrue(model.report.busy)
            connected.set(!initial)
            // MainActivity.refresh() forwards this real connection event while the scan is busy.
            model.refreshConnection()
            release.countDown()
            repeat(200) {
                if (model.report.busy) {
                    Thread.sleep(10)
                    shadowOf(Looper.getMainLooper()).idle()
                }
            }
            assertFalse("the finite scan must finish", model.report.busy)
            val expectedDetail = if (initial) R.string.diag_disconnected else R.string.diag_connected
            val expectedAction = if (initial) DiagnosticAction.RECONNECT else DiagnosticAction.NONE
            assertTrue("a completed diagnostic report must be published", rendered.isNotEmpty())
            assertTrue("a newer connection event must supersede the in-flight read",
                rendered.all { it.detail == expectedDetail && it.action == expectedAction })
        } finally {
            release.countDown()
            model.state.removeObserver(observer)
            store.clear()
        }
    }
}
