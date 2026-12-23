package me.hyperpods.bridge.ui

import android.app.Application
import android.content.Context
import android.os.Looper
import android.os.SystemClock
import android.view.ContextThemeWrapper
import android.widget.TextView
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModelStore
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Real diagnostic models and enhancement view; only the bound service is replaced. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "zh-rCN-w400dp-h800dp-mdpi", application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class DiagnosticFrameReplayTest {
    @Test fun scoreHeroFitsNarrowLargeText() {
        RuntimeEnvironment.setFontScale(1.8f)
        try {
            val view = DiagnosticsView(context)
            val scoreValue = view.findViewWithTag<TextView>("diag-score-value")
            val openIssues = view.findViewWithTag<TextView>("diag-open-issues")
            val scan = view.findViewWithTag<TextView>("diag-scan")
            val width = (320 * view.resources.displayMetrics.density).toInt()
            val items = listOf(
                DiagnosticItem(DiagnosticKind.BLUETOOTH, R.string.diag_bluetooth_title, DiagnosticLevel.OK, R.string.diag_bluetooth_ok),
                DiagnosticItem(DiagnosticKind.CONNECTION, R.string.diag_connection_title, DiagnosticLevel.ISSUE, R.string.diag_disconnected, DiagnosticAction.RECONNECT),
                DiagnosticItem(DiagnosticKind.BACKGROUND, R.string.row_background_unrestricted, DiagnosticLevel.ISSUE, R.string.diag_background_issue, DiagnosticAction.BACKGROUND),
            )
            view.render(DiagnosticReport(items))
            view.measure(android.view.View.MeasureSpec.makeMeasureSpec(width, android.view.View.MeasureSpec.EXACTLY), 0)
            view.layout(0, 0, width, view.measuredHeight)
            assertEquals("60", scoreValue.text.toString())
            assertEquals(android.view.View.VISIBLE, openIssues.visibility)
            for (text in listOf(scoreValue, openIssues, scan)) {
                assertEquals(text.text.length, text.layout.getLineEnd(text.lineCount - 1))
                assertEquals(0, text.layout.getEllipsisCount(text.lineCount - 1))
                assertTrue(text.layout.height <= text.height)
            }
            val ready = ControlUiSnapshot(1L, 100L, "AA:BB:CC:DD:EE:FF", true, 0,
                intValues = mapOf("runtime_native_island_state" to 1, "runtime_precise_route_state" to 1,
                    "runtime_vendor_id_state" to 1, "runtime_multi_device_state" to 1))
            val xiaomi = DeviceCapabilityDetector.classify("Xiaomi", "Redmi", emptyMap(),
                listOf(1, 1, 1), ready, 100L, true, false)
            view.refreshCapabilityRows(xiaomi)
            assertEquals(android.view.View.VISIBLE, view.findViewWithTag<android.view.View>("diag-widget-row").visibility)
            val base = DeviceCapabilityDetector.classify("Xiaomi", "Redmi", emptyMap(),
                emptyList(), null, 100L, null, false)
            view.refreshCapabilityRows(base)
            assertEquals(android.view.View.GONE, view.findViewWithTag<android.view.View>("diag-widget-row").visibility)
        } finally { RuntimeEnvironment.setFontScale(1f) }
    }

    private val store = ViewModelStore()
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val context: Context get() = ContextThemeWrapper(app, R.style.Theme_HyperPodsBridge)

    private class Control : IAirPodsControl.Default() {
        var started: Boolean? = true
        var current = capture()
        var legacy = false
        var captures = 0
        var connectedReads = 0
        var linkReads = 0
        var onCapture: (() -> Unit)? = null
        override fun isBridgeStarted(): Boolean = started ?: throw android.os.DeadObjectException()
        override fun isConnected(): Boolean { connectedReads++; return current.connected }
        override fun getConnectedDeviceAddress() = current.deviceAddress
        override fun getModelNumber() = current.textValues[ControlUiSnapshot.MODEL_NUMBER].orEmpty()
        override fun getNoiseMode() = -1
        override fun getStatusMessage() = ""
        override fun getLinkState(): Int { linkReads++; return current.linkState }
        override fun getUiSnapshot(): android.os.Bundle? {
            captures++
            val result = if (legacy) null else ControlUiSnapshotCodec.encode(current)
            onCapture?.invoke()
            return result
        }
        fun resetCounts() { captures = 0; connectedReads = 0; linkReads = 0 }
    }

    @org.junit.Before fun enableBluetooth() {
        val application = RuntimeEnvironment.getApplication()
        shadowOf(application).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.BLUETOOTH_SCAN)
        shadowOf(application.getSystemService(android.bluetooth.BluetoothManager::class.java).adapter)
            .setState(android.bluetooth.BluetoothAdapter.STATE_ON)
    }

    @After fun cleanup() {
        store.clear()
        HpControlBus.attach(null)
        DiagnosticEventHistory.clear()
    }

    private fun diagnostics(): DiagnosticsModel = DiagnosticsModel(app).also {
        store.put("diagnostics", it)
        (it.state as MutableLiveData).value = DiagnosticReport(listOf(
            DiagnosticItem(DiagnosticKind.CONNECTION, R.string.diag_connection_title,
                DiagnosticLevel.UNKNOWN, R.string.diag_link_unknown)))
    }

    private fun support(): DiagnosticSupportModel = DiagnosticSupportModel(app).also { store.put("support", it) }

    private fun load(model: DiagnosticSupportModel): DiagnosticExportSnapshot {
        model.load()
        repeat(300) {
            if (model.current.busy) {
                Thread.sleep(10)
                shadowOf(Looper.getMainLooper()).idle()
            }
        }
        assertFalse("finite report load must finish", model.current.busy)
        assertFalse("report load must succeed", model.current.failed)
        return requireNotNull(model.current.snapshot)
    }

    @Test fun oneExportKeepsItsSummaryAndConnectionCheckFromTheSameCapture() {
        val control = Control()
        HpControlBus.attach(control)
        control.resetCounts()
        control.onCapture = { control.current = capture(connected = false, runtime = 2) }
        val report = load(support())
        val connection = report.checks.single { it.kind == DiagnosticKind.CONNECTION }
        println("DIAGNOSTIC_EXPORT captures=${control.captures} summary=${report.connection} check=${connection.level}")
        assertEquals(SupportConnection.CONTROL_READY, report.connection)
        assertEquals(DiagnosticLevel.OK, connection.level)
        assertEquals(SupportAvailability.AVAILABLE,
            report.capabilities.single { it.capability == SupportCapability.MULTI_DEVICE }.availability)
        assertEquals(1, control.captures)
    }

    @Test fun passiveDiagnosticsAndEnhancementRowsReuseThePaintThenAcceptTheNextObservation() {
        val control = Control()
        HpControlBus.attach(control)
        val model = diagnostics()
        val page = SystemEnhancementsView(context)
        val status = page.findViewWithTag<TextView>("setup-multi_device-state")
        control.current = capture(connected = false, runtime = 2)
        control.resetCounts()
        HpControlBus.withPresentation {
            model.refreshConnection()
            page.refreshRuntime()
            assertEquals(R.string.diag_connected, model.report.items.single().detail)
            assertEquals(context.getString(R.string.enhanced_setup_available), status.text.toString())
        }
        println("DIAGNOSTIC_PAINT extraCaptures=${control.captures}")
        assertEquals(0, control.captures)
        HpControlBus.notifyChanged()
        HpControlBus.withPresentation {
            model.refreshConnection()
            page.refreshRuntime()
            assertEquals(R.string.diag_disconnected, model.report.items.single().detail)
            assertEquals(context.getString(R.string.enhanced_setup_unsupported), status.text.toString())
        }
    }

    @Test fun missingRuntimeEvidenceIsNotFilledFromALaterSnapshot() {
        val control = Control().apply { current = capture().copy(intValues = emptyMap()) }
        HpControlBus.attach(control)
        val page = SystemEnhancementsView(context)
        control.current = capture()
        HpControlBus.withPresentation {
            page.refreshRuntime()
            assertEquals(context.getString(R.string.enhanced_setup_unconfirmed),
                page.findViewWithTag<TextView>("setup-multi_device-state").text.toString())
        }
    }

    @Test fun stoppedOrUnreadableBridgeDoesNotTriggerLazyBackendReads() {
        val control = Control()
        HpControlBus.attach(control)
        for (started in listOf(false, null)) {
            control.started = started
            control.resetCounts()
            assertEquals(DiagnosticLevel.UNKNOWN, DiagnosticReader.connection().level)
            assertEquals(0, control.captures + control.connectedReads + control.linkReads)
        }
    }

    @Test fun expiredOrFutureSnapshotCannotMakeTheConnectionCheckClaimReadiness() {
        val control = Control()
        HpControlBus.attach(control)
        for (at in listOf(SystemClock.elapsedRealtime() - 15_001, SystemClock.elapsedRealtime() + 1_000)) {
            control.current = capture().copy(capturedAtElapsedMs = at)
            control.resetCounts()
            assertEquals(DiagnosticLevel.UNKNOWN, DiagnosticReader.connection().level)
            assertEquals(1, control.captures)
            assertEquals(0, control.connectedReads + control.linkReads)
        }
    }

    @Test fun aReportReadCannotPublishTheRetiredBinding() {
        val old = Control()
        val replacement = Control().apply { current = capture(connected = false, runtime = 2) }
        HpControlBus.attach(old)
        old.onCapture = { old.onCapture = null; HpControlBus.attach(replacement) }
        assertEquals(DiagnosticLevel.UNKNOWN, DiagnosticReader.connection().level)
        assertSame(replacement, HpControlBus.api)
        assertEquals(R.string.diag_disconnected, DiagnosticReader.connection().detail)
    }

    @Test fun legacyDiagnosticsAndUnscopedRefreshStillReadTheCurrentService() {
        val control = Control().apply { legacy = true }
        HpControlBus.attach(control)
        assertEquals(R.string.diag_connected, DiagnosticReader.connection().detail)
        control.current = capture(connected = false).copy(linkState = 1)
        assertEquals(R.string.diag_standby, DiagnosticReader.connection().detail)
        control.current = capture(connected = false)
        assertEquals(R.string.diag_disconnected, DiagnosticReader.connection().detail)
        control.legacy = false
        control.current = capture()
        HpControlBus.notifyChanged()
        val page = SystemEnhancementsView(context)
        control.current = capture(runtime = 2)
        page.refreshRuntime()
        assertEquals(context.getString(R.string.enhanced_setup_unsupported),
            page.findViewWithTag<TextView>("setup-multi_device-state").text.toString())
    }

    @Test fun explicitReportLoadReadsFreshStateEvenWhenTheUiIsPaintingAnOlderFrame() {
        val control = Control()
        HpControlBus.attach(control)
        control.current = capture(connected = false, runtime = 2)
        HpControlBus.withPresentation {
            val report = load(support())
            assertEquals(SupportConnection.OFFLINE, report.connection)
            assertEquals(DiagnosticLevel.ISSUE, report.checks.single { it.kind == DiagnosticKind.CONNECTION }.level)
        }
    }

    companion object {
        private fun capture(connected: Boolean = true, runtime: Int = 1) = ControlUiSnapshot(
            1, SystemClock.elapsedRealtime(), "AA:BB:CC:DD:EE:01", connected, if (connected) 0 else 2,
            textValues = mapOf("model_number" to if (connected) "A3049" else "",
                "runtime_multi_device_reason" to if (runtime == 1) "session_readback_observed" else "hardware_unsupported"),
            intValues = mapOf("runtime_multi_device_state" to runtime))
    }
}
