package me.hyperpods.bridge.ui

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import com.google.android.material.bottomsheet.BottomSheetDialog
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.CreationExtras
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec
import me.hyperpods.bridge.protocol.UiSessionRegistry
import me.hyperpods.bridge.service.OfficialWidgetPatcher
import me.hyperpods.bridge.ui.ConnectionRecoveryActivityTest.RecordingControl
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Exercise real Activity callbacks, dialogs, reads and LiveData. No transport, root or file I/O. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class ReturnRefreshReplayTest {
    class Fixture : MainActivity() {
        val device = RecordingControl()
        internal var injectedModel: DiagnosticsModel? = null
            private set
        val reads = AtomicInteger()
        val mainSnapshots = AtomicInteger()
        val backgroundSnapshots = AtomicInteger()
        val inspections = AtomicInteger()
        val repairs = AtomicInteger()
        val selected = AtomicInteger()
        var starts = 0
        var binds = 0
        var stateRequests = 0
        @Volatile var frame: ControlUiSnapshot? = null
        @Volatile var running = true
        val api: IAirPodsControl = object : IAirPodsControl by device {
            override fun isBridgeStarted(): Boolean {
                if (Thread.currentThread() !== Looper.getMainLooper().thread) reads.incrementAndGet()
                return running
            }
            override fun getUiSnapshot(): Bundle? {
                if (Thread.currentThread() === Looper.getMainLooper().thread) mainSnapshots.incrementAndGet()
                else backgroundSnapshots.incrementAndGet()
                return frame?.let(ControlUiSnapshotCodec::encode)
            }
            override fun requestConnectDevice(address: String): Int { selected.incrementAndGet(); return 0 }
        }

        override val defaultViewModelProviderFactory: ViewModelProvider.Factory
            get() {
                val delegate = super.defaultViewModelProviderFactory
                val app = application
                val inspectCount = inspections
                val repairCount = repairs
                return object : ViewModelProvider.Factory {
                    @Suppress("UNCHECKED_CAST")
                    override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T {
                        if (modelClass != DiagnosticsModel::class.java) return delegate.create(modelClass, extras)
                        return DiagnosticsModel(app, inspectFiles = {
                            inspectCount.incrementAndGet()
                            OfficialWidgetPatcher.Inspection(repairable = 1)
                        }, repairFiles = {
                            repairCount.incrementAndGet()
                            OfficialWidgetPatcher.Result(patched = 0, failed = 1)
                        }).also { injectedModel = it } as T
                    }
                }
            }

        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_HyperPodsBridge)
            super.onCreate(savedInstanceState)
        }
        override fun previewControl(): IAirPodsControl? = api.takeIf { intent.getBooleanExtra("preview", true) }
        override fun requestAppState(requestId: String) { stateRequests++ }
        override fun shouldShowBluetoothPermissionRationale(permission: String) = false
        override fun startService(service: Intent): ComponentName { starts++; return requireNotNull(service.component) }
        override fun startForegroundService(service: Intent) = startService(service)
        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean { binds++; return true }
        override fun unbindService(conn: ServiceConnection) = Unit
    }

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val main get() = shadowOf(Looper.getMainLooper())
    private val prefs get() = app.getSharedPreferences("hyperpods_settings", Context.MODE_PRIVATE)
    private val permissions get() = if (Build.VERSION.SDK_INT >= 31) arrayOf(
        Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN
    ) else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    private val adapter get() = app.getSystemService(BluetoothManager::class.java).adapter
    private val radio get() = shadowOf(adapter)
    private val action get() = Intent(BluetoothAdapter.ACTION_STATE_CHANGED).setPackage(app.packageName)
    private fun receivers() = shadowOf(app).getReceiversForIntent(action)
    private lateinit var controller: ActivityController<Fixture>
    private val activity get() = controller.get()
    private val model get() = ViewModelProvider(activity)[DiagnosticsModel::class.java]
    private val recovery get() = ViewModelProvider(activity)[ConnectionRecoveryModel::class.java]
    private val reads get() = activity.reads.get()
    private val panel get() = activity.findViewById<DiagnosticsView>(R.id.diagnosticsView)
    private val worker: ExecutorService get() = DiagnosticsModel::class.java.getDeclaredField("executor")
        .apply { isAccessible = true }.get(model) as ExecutorService

    @Before fun start() {
        HpControlBus.attach(null)
        UiSessionRegistry.resetForTest()
        DailyReadiness.invalidate()
        DiagnosticEventHistory.clear()
        prefs.edit().clear().putInt(OnboardingProgress.KEY, OnboardingProgress.COMPLETE).commit()
        shadowOf(app).grantPermissions(*permissions, Manifest.permission.BLUETOOTH,
            app.packageName + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        radio.setState(ON)
        launch(preview = true)
    }

    private fun launch(preview: Boolean, saved: Bundle? = null) {
        controller = Robolectric.buildActivity(Fixture::class.java,
            Intent(app, Fixture::class.java).putExtra("preview", preview))
        if (saved == null) controller.setup() else controller.setup(saved)
        main.idleFor(500, TimeUnit.MILLISECONDS)
        assertSame("only the counting widget operations may run", activity.injectedModel, model)
        assertSame(app, model.getApplication<Application>())
    }

    @After fun close() {
        if (::controller.isInitialized && !activity.isDestroyed) controller.close()
        HpControlBus.attach(null)
        UiSessionRegistry.resetForTest()
        DailyReadiness.invalidate()
        DiagnosticEventHistory.clear()
    }

    private fun open(page: String) {
        activity.openPage(page)
        main.idleFor(500, TimeUnit.MILLISECONDS)
    }

    private fun checks(): OnboardingView {
        open("onboarding")
        val guide = activity.findViewById<OnboardingView>(R.id.onboardingView)
        assertTrue(guide.findViewWithTag<View>("onboarding-primary").performClick())
        return guide
    }

    private fun diagnostics(online: Boolean = true) {
        activity.device.connected = online
        open("lab")
        assertNotNull(panel)
        assertFalse(model.report.scanned)
        assertEquals(0, reads)
    }

    private fun broadcast(real: Int, claimed: Int = real) {
        radio.setState(real)
        app.sendBroadcast(action.putExtra(BluetoothAdapter.EXTRA_STATE, claimed))
        main.idle()
    }

    // Deliver synchronously without unpausing an already posted diagnostic completion.
    private fun hint(real: Int) {
        radio.setState(real)
        receivers().single().onReceive(activity, action)
    }

    private fun passive() {
        assertEquals(0, activity.device.connectRequests)
        assertEquals(0, activity.selected.get())
        assertEquals(0, activity.starts)
        assertEquals(0, activity.binds)
        assertNull(shadowOf(activity).lastRequestedPermission)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    private fun flag(name: String) = MainActivity::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.getBoolean(activity)

    private fun deliverBinder() {
        val connection = MainActivity::class.java.getDeclaredField("conn").apply { isAccessible = true }
            .get(activity) as ServiceConnection
        val binder = Binder().apply { attachInterface(activity.api, "me.hyperpods.bridge.IAirPodsControl") }
        connection.onServiceConnected(ComponentName(activity, Fixture::class.java), binder)
    }

    private fun sample(session: Long = 10L, address: String = ADDRESS, code: String = "A3049",
        age: Long = 0L, connected: Boolean = true) = ControlUiSnapshot(session,
        SystemClock.elapsedRealtime() - age, address, connected, if (connected) 0 else 2,
        textValues = mapOf(ControlUiSnapshot.MODEL_NUMBER to code),
        intValues = mapOf("runtime_aacp_control_state" to 1, "runtime_aacp_read_state" to 1))

    private fun OnboardingView.status(item: String) =
        findViewWithTag<TextView>("setup-check-status-$item").text.toString()

    @Test @Config(sdk = [29, 35])
    fun guideSurvivesALateServiceRepaintAfterPowerOrPermissionLoss() {
        activity.device.publishConnected(true)
        main.idleFor(300, TimeUnit.MILLISECONDS)
        val guide = checks()
        val compat = guide.findViewWithTag<View>("onboarding-headphone-compat")
        assertEquals(View.VISIBLE, compat.visibility)
        val before = prefs.all.toMap()
        val stateRequests = activity.stateRequests
        activity.device.publishConnected(true)
        main.idle() // onStateChanged has queued the coalesced 60 ms refresh.
        broadcast(OFF, claimed = ON)
        assertEquals(View.GONE, compat.visibility)
        assertEquals(stateRequests, activity.stateRequests)
        main.idleFor(100, TimeUnit.MILLISECONDS)
        assertEquals(View.GONE, compat.visibility)
        assertEquals(activity.getString(R.string.setup_st_2), guide.status("BLUETOOTH_POWER"))
        assertTrue(guide.status("CONTROL_CONNECTION").contains(activity.getString(R.string.setup_hint_bt)))
        broadcast(ON, claimed = OFF)
        assertEquals(activity.getString(R.string.setup_st_1), guide.status("BLUETOOTH_POWER"))
        assertEquals(View.VISIBLE, compat.visibility)
        shadowOf(app).denyPermissions(*permissions)
        broadcast(ON)
        activity.device.publishConnected(true)
        main.idleFor(100, TimeUnit.MILLISECONDS)
        assertEquals(View.GONE, compat.visibility)
        val expectedBtDesc = activity.getString(
            if (android.os.Build.VERSION.SDK_INT >= 31) R.string.setup_choice_bt_desc
            else R.string.setup_choice_bt_desc_legacy
        )
        assertEquals(expectedBtDesc, guide.status("BLUETOOTH_PERMISSION"))
        assertEquals(activity.getString(R.string.setup_choice_perm_required),
            guide.findViewWithTag<TextView>("setup-check-badge-BLUETOOTH_PERMISSION").text.toString())
        assertTrue(guide.status("BLUETOOTH_POWER").contains(activity.getString(R.string.setup_hint_perm)))
        assertEquals(before, prefs.all)
        assertEquals(DiagnosticReport(), model.report)
        passive()
    }

    @Test fun stoppedBridgeCannotBeInitializedByAdapterHints() {
        val guide = checks()
        main.idleFor(300, TimeUnit.MILLISECONDS)
        activity.running = false
        val captures = activity.mainSnapshots.get()
        val requests = activity.stateRequests
        broadcast(OFF)
        broadcast(ON)
        assertEquals(captures, activity.mainSnapshots.get())
        assertEquals(requests, activity.stateRequests)
        assertEquals(View.GONE, guide.findViewWithTag<View>("onboarding-headphone-compat").visibility)
        passive()
    }

    @Test fun selectedHeadphonesNeedAnAcceptedFreshSessionOnEveryGuidePath() {
        val guide = checks()
        radio.setBondedDevices(setOf(adapter.getRemoteDevice(ADDRESS)))
        val compat = guide.findViewWithTag<View>("onboarding-headphone-compat")
        val ready = activity.getString(R.string.setup_st_1)
        fun rejected() {
            hint(BluetoothAdapter.STATE_TURNING_OFF)
            hint(ON)
            assertEquals(View.GONE, compat.visibility)
            assertNotEquals(ready, guide.status("CONTROL_CONNECTION"))
            guide.onDetect?.invoke()
            assertNotEquals(ready, guide.status("CONTROL_CONNECTION"))
            assertEquals(View.GONE, compat.visibility)
            assertTrue(recovery.recovery.pending)
        }
        assertTrue(recovery.begin(ADDRESS, SystemClock.elapsedRealtime()))
        activity.frame = sample()
        rejected() // no dispatch yet
        recovery.completeDispatch(recovery.requestGeneration, null, Result.success(0))
        rejected() // no baseline
        recovery.cancel()
        assertTrue(recovery.begin(ADDRESS, SystemClock.elapsedRealtime()))
        recovery.completeDispatch(recovery.requestGeneration, 10L, Result.success(0))
        rejected() // same address and same old session
        activity.device.publishConnected(true)
        main.idleFor(100, TimeUnit.MILLISECONDS)
        assertEquals(View.GONE, compat.visibility)
        assertNotEquals(ready, guide.status("CONTROL_CONNECTION"))
        activity.frame = sample(11, address = "00:11:22:33:44:99")
        rejected()
        activity.frame = sample(11, code = "")
        rejected()
        activity.frame = sample(11, age = 15_001)
        rejected()
        activity.frame = sample(11)
        hint(ON)
        assertEquals(View.VISIBLE, compat.visibility)
        assertEquals(ready, guide.status("CONTROL_CONNECTION"))
        assertTrue(descendants(compat).filterIsInstance<TextView>().any { it.text.contains("A3049") })
        assertTrue("passive paint must not complete the request", recovery.recovery.pending)
        // Continue must re-read, even when the last paint showed a valid session.
        val next = guide.findViewWithTag<Button>("onboarding-primary")
        assertTrue(next.isEnabled)
        activity.frame = sample(10)
        assertTrue(next.performClick())
        assertTrue("Permission stays granted so user is not blocked when earbuds disconnect", next.isEnabled)
        // Clicking Continue advances to Summary when Bluetooth permission is granted; go back to confirm stale session stayed rejected.
        assertTrue(activity.findViewById<View>(R.id.btnBack).performClick())
        assertNotEquals(ready, guide.status("CONTROL_CONNECTION"))
        assertEquals(View.GONE, guide.findViewWithTag<View>("onboarding-headphone-compat").visibility)
        passive()
    }

    private fun fence() { worker.submit(Runnable {}).get(5, TimeUnit.SECONDS) }
    private fun finishReads() {
        repeat(4) { fence(); main.idle() }
        assertFalse("the serial queue must drain", model.report.busy)
    }
    private fun blockWorker(block: () -> Unit) {
        val release = CountDownLatch(1)
        val gate = worker.submit(Runnable { check(release.await(10, TimeUnit.SECONDS)) })
        try { block() } finally {
            release.countDown()
            gate.get(10, TimeUnit.SECONDS)
        }
    }
    private fun completed(block: (List<DiagnosticReport>) -> Unit) {
        val frames = mutableListOf<DiagnosticReport>()
        val observer = Observer<DiagnosticReport> { if (!it.busy && it.scanned) frames.add(it) }
        val observed = model
        observed.state.observeForever(observer)
        frames.clear() // Exclude only LiveData's synchronous initial replay.
        DiagnosticEventHistory.clear()
        try { block(frames) } finally { observed.state.removeObserver(observer) }
    }
    private fun DiagnosticReport.detail(kind: DiagnosticKind) = items.single { it.kind == kind }.detail
    private fun widgetFailureText() = model.report.items.single { it.kind == DiagnosticKind.WIDGET }.extra.orEmpty()
    private fun hasWidgetFailure() = Regex("(失败\\s*1|Failed\\s*1)", RegexOption.IGNORE_CASE)
        .containsMatchIn(widgetFailureText())
    private fun checkRow(kind: DiagnosticKind, detail: Int) {
        assertEquals(detail, model.report.detail(kind))
        val score = model.report.score?.toString()
        assertEquals(score, panel.findViewWithTag<TextView>("diag-score-value").text.toString())
    }
    private fun descendants(view: View): List<View> = buildList {
        add(view)
        if (view is ViewGroup) repeat(view.childCount) { addAll(descendants(view.getChildAt(it))) }
    }
    private fun button(caption: Int) = descendants(panel).filterIsInstance<Button>().single {
        it.isShown && it.text.toString() == activity.getString(caption)
    }
    private fun bluetooth(detail: Int) = checkRow(DiagnosticKind.BLUETOOTH, detail)
    private fun connection(detail: Int) = checkRow(DiagnosticKind.CONNECTION, detail)
    private fun noReadyHistory() = assertTrue(DiagnosticEventHistory.snapshot().none {
        it.connection == SupportConnection.CONTROL_READY || it.connection == SupportConnection.SYSTEM_ONLY
    })

    @Test fun offSampleCannotWinAfterRapidOffOn() = bounce(ON, OFF, R.string.diag_bluetooth_ok)
    @Test fun onSampleCannotWinAfterRapidOnOff() = bounce(OFF, ON, R.string.diag_bluetooth_off)

    private fun bounce(initial: Int, intermediate: Int, expected: Int) {
        radio.setState(initial)
        diagnostics()
        model.scan()
        finishReads()
        completed { frames ->
            blockWorker { model.scan(); radio.setState(intermediate) }
            fence()
            repeat(4) { hint(initial) }
            finishReads()
            assertEquals(3, reads) // baseline, discarded sample, one follow-up
            assertEquals(expected, frames.single().detail(DiagnosticKind.BLUETOOTH))
            bluetooth(expected)
            repeat(4) { broadcast(initial) }
            finishReads()
            assertEquals(3, reads)
            if (initial == OFF) noReadyHistory()
            passive()
        }
    }

    @Test fun anUncertainSampleBecomesConclusiveWithoutSpinningOrPublishingTheWrongLink() {
        diagnostics()
        completed { frames ->
            radio.setState(BluetoothAdapter.STATE_TURNING_OFF)
            model.scan()
            fence()
            hint(OFF)
            finishReads()
            bluetooth(R.string.diag_bluetooth_off)
            connection(R.string.diag_disconnected)
            assertEquals(1, reads)
            assertEquals(1, frames.size)
            noReadyHistory()
        }
    }

    @Test fun secondChangeAfterFollowUpReadStillSupersedesItsFrame() {
        diagnostics()
        completed { frames ->
            model.scan()
            fence()
            hint(OFF)
            blockWorker { main.idle(); assertTrue(frames.isEmpty()) }
            fence()
            hint(ON)
            finishReads()
            assertEquals(3, reads)
            assertEquals(R.string.diag_bluetooth_ok, frames.single().detail(DiagnosticKind.BLUETOOTH))
            bluetooth(R.string.diag_bluetooth_ok)
            connection(R.string.diag_connected)
            assertEquals(listOf(SupportConnection.CONTROL_READY), DiagnosticEventHistory.snapshot().map { it.connection })
        }
    }

    @Test fun aPreviouslyPublishedDifferentValueAndLateLinkSignalsAreReconciled() {
        diagnostics()
        radio.setState(OFF)
        model.scan()
        finishReads()
        bluetooth(R.string.diag_bluetooth_off)
        connection(R.string.diag_disconnected)
        activity.frame = sample(connected = false).copy(linkState = 1)
        model.refreshConnection()
        connection(R.string.diag_disconnected)
        noReadyHistory()
        val observation = DiagnosticReader.observe()
        val support = DiagnosticSupportReader.read(app, DiagnosticReader.read(app, observation), observation)
        assertEquals(SupportConnection.OFFLINE, support.connection)
        assertEquals(SupportAvailability.UNVERIFIED,
            support.capabilities.single { it.capability == SupportCapability.CONTROL }.availability)
        noReadyHistory()
        broadcast(BluetoothAdapter.STATE_TURNING_ON)
        model.refreshConnection()
        connection(R.string.diag_disconnected)
        assertEquals(1, reads)
        broadcast(ON, claimed = OFF)
        finishReads()
        bluetooth(R.string.diag_bluetooth_ok)
        connection(R.string.diag_standby)
        assertEquals(2, reads)
        activity.frame = sample()
        shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_SCAN)
        broadcast(ON)
        finishReads()
        bluetooth(R.string.diag_bluetooth_permission)
        connection(R.string.diag_connected)
        assertEquals(3, reads)
        passive()
    }

    @Test fun repeatedReturnsDuringFirstScanPublishOneCurrentReport() {
        diagnostics()
        val notifications = shadowOf(app.getSystemService(NotificationManager::class.java))
        notifications.setNotificationsEnabled(true)
        completed { frames ->
            model.scan()
            fence()
            assertTrue(model.report.busy && !model.report.scanned)
            notifications.setNotificationsEnabled(false)
            shadowOf(app).denyPermissions(*permissions)
            repeat(4) { controller.pause().resume() }
            finishReads()
            assertEquals(2, reads)
            assertEquals(R.string.diag_notifications_issue, frames.single().detail(DiagnosticKind.NOTIFICATIONS))
            bluetooth(R.string.diag_bluetooth_permission)
            passive()
        }
    }

    @Test fun scansCoalesceAndConnectionChangesStillWinDuringTheFollowUp() {
        diagnostics()
        completed { frames ->
            model.scan()
            fence()
            repeat(5) { model.scan() }
            blockWorker { main.idle(); assertTrue(model.report.busy && !model.report.scanned) }
            fence()
            activity.device.connected = false
            model.refreshConnection()
            finishReads()
            assertEquals(2, reads)
            assertEquals(R.string.diag_disconnected, frames.single().detail(DiagnosticKind.CONNECTION))
            connection(R.string.diag_disconnected)
            noReadyHistory()
        }
    }

    @Test fun snapshotExpiringInTheMainQueueCannotEnterHistory() {
        diagnostics()
        ShadowSystemClock.advanceBy(20, TimeUnit.SECONDS)
        activity.frame = sample(age = 14_000)
        completed { frames ->
            model.scan()
            fence()
            ShadowSystemClock.advanceBy(2, TimeUnit.SECONDS)
            finishReads()
            assertEquals(R.string.diag_link_unknown, frames.single().detail(DiagnosticKind.CONNECTION))
            connection(R.string.diag_link_unknown)
            assertEquals(1, reads)
            noReadyHistory()
        }
    }

    @Test fun replacingTheBinderAfterSamplingRechecksOnlyConnectionAndService() {
        diagnostics()
        activity.frame = sample()
        completed { frames ->
            model.scan()
            fence()
            val replacement = object : IAirPodsControl by RecordingControl() {
                override fun isBridgeStarted() = true
                override fun getUiSnapshot() = ControlUiSnapshotCodec.encode(sample(11, connected = false))
            }
            HpControlBus.attach(replacement)
            finishReads()
            assertEquals(R.string.diag_disconnected, frames.single().detail(DiagnosticKind.CONNECTION))
            connection(R.string.diag_disconnected)
            assertEquals(1, reads)
            assertSame(replacement, HpControlBus.api)
            noReadyHistory()
        }
    }

    @Test fun stopBeforeFirstWorkerReadSkipsAllReadsUntilResume() {
        diagnostics()
        completed { frames ->
            blockWorker {
                model.scan()
                controller.pause().stop()
            }
            fence()
            main.idle()
            assertEquals(0, reads)
            assertTrue(frames.isEmpty())
            assertTrue(DiagnosticEventHistory.snapshot().isEmpty())
            radio.setState(OFF)
            controller.start().resume().visible()
            finishReads()
            assertEquals(1, reads)
            assertEquals(R.string.diag_bluetooth_off, frames.single().detail(DiagnosticKind.BLUETOOTH))
            noReadyHistory()
        }
    }

    @Test fun stopBeforeFirstCommitCannotRecordOrPublishThenRestartsOnce() = stopFirst(false, false)
    @Test fun stopAfterEnqueueSkipsTheQueuedFollowUpThenRestartsOnce() = stopFirst(true, false)
    @Test fun restartAheadOfAnOldCallbackCannotReleaseNewBusyOrRecordOldState() = stopFirst(false, true)

    private fun stopFirst(queued: Boolean, restartEarly: Boolean) {
        diagnostics()
        val staleReceiver = receivers().single()
        completed { frames ->
            model.scan()
            fence()
            activity.device.connected = false
            hint(OFF)
            model.refreshConnection()
            blockWorker {
                if (queued) main.idle()
                assertTrue(model.report.busy && !model.report.scanned)
                controller.pause().stop()
                assertTrue(receivers().isEmpty())
                staleReceiver.onReceive(activity, action)
                model.refreshConnection()
                model.scan()
                if (restartEarly) controller.start().resume().visible()
                main.idle()
                assertTrue(frames.isEmpty())
                assertTrue(DiagnosticEventHistory.snapshot().isEmpty())
                assertTrue(model.report.busy && !model.report.scanned)
            }
            if (!restartEarly) {
                fence()
                main.idle()
                assertEquals(1, reads)
                assertTrue(frames.isEmpty())
                assertTrue(DiagnosticEventHistory.snapshot().isEmpty())
                controller.start().resume().visible()
            }
            finishReads()
            assertEquals(1, receivers().size)
            assertEquals(2, reads)
            assertEquals(R.string.diag_bluetooth_off, frames.single().detail(DiagnosticKind.BLUETOOTH))
            bluetooth(R.string.diag_bluetooth_off)
            connection(R.string.diag_disconnected)
            assertEquals(listOf(SupportConnection.OFFLINE), DiagnosticEventHistory.snapshot().map { it.connection })
            passive()
        }
    }

    @Test fun clearWithAResultInTransitCannotPublishOrRescan() {
        diagnostics()
        val saved = model
        val queue = worker
        completed { frames ->
            saved.scan()
            fence()
            saved.scan()
            val before = saved.report
            activity.viewModelStore.clear()
            saved.scan()
            saved.refreshConnection()
            assertTrue(queue.awaitTermination(5, TimeUnit.SECONDS))
            main.idle()
            assertSame(before, saved.report)
            assertEquals(1, reads)
            assertTrue(frames.isEmpty())
            assertTrue(DiagnosticEventHistory.snapshot().isEmpty())
        }
    }

    @Test fun realBleStopDestroyAndLateCallbacksDoNotReadTheBoundService() {
        controller.close()
        app.getSharedPreferences("hyperpods_session", 0).edit().putString("device_mac", ADDRESS).commit()
        launch(preview = false)
        activity.frame = sample()
        deliverBinder()
        main.idleFor(200, TimeUnit.MILLISECONDS)
        assertTrue(activity.binds > 0)
        val ble = MainActivity::class.java.getDeclaredField("bleObservation").apply { isAccessible = true }
            .get(activity) as me.hyperpods.bridge.protocol.AndroidBleObservation
        assertEquals(ADDRESS, ble.snapshot().targetAddress)
        awaitLiveSnapshot()
        assertEquals(0, activity.mainSnapshots.get())
        assertTrue(activity.backgroundSnapshots.get() > 0)
        val snapshots = activity.mainSnapshots.get()
        val workerSnapshots = activity.backgroundSnapshots.get()
        val backgroundReads = reads
        val starts = activity.starts
        val requests = activity.stateRequests
        val bound = activity
        controller.pause().stop()
        assertTrue(receivers().isEmpty())
        bound.device.publishConnected(true)
        broadcast(OFF)
        main.idleFor(ConnectionRecovery.TIMEOUT_MS + 100, TimeUnit.MILLISECONDS)
        assertEquals(snapshots, bound.mainSnapshots.get())
        assertEquals(workerSnapshots, bound.backgroundSnapshots.get())
        assertEquals(backgroundReads, bound.reads.get())
        assertEquals(starts, bound.starts)
        assertEquals(requests, bound.stateRequests)
        assertEquals(0, bound.device.connectRequests + bound.selected.get())
        controller.destroy()
        main.idle()
        assertEquals(snapshots, bound.mainSnapshots.get())
        assertEquals(workerSnapshots, bound.backgroundSnapshots.get())
        assertEquals(backgroundReads, bound.reads.get())
        app.getSharedPreferences("hyperpods_session", 0).edit().remove("device_mac").commit()
    }

    @Test fun waitingForConnectionKeepsItsDeadlineWithoutAStoppedTimeoutRead() {
        diagnostics(online = false)
        assertTrue(model.beginConnectionRepair())
        controller.pause().stop()
        val mainReads = activity.mainSnapshots.get()
        main.idleFor(ConnectionRecovery.TIMEOUT_MS + 200, TimeUnit.MILLISECONDS)
        assertEquals(mainReads, activity.mainSnapshots.get())
        assertEquals(0, reads)
        assertTrue(model.report.busy)
        controller.start().resume().visible()
        finishReads()
        assertEquals(1, reads)
        assertEquals(activity.getString(R.string.diag_connection_timeout), model.report.notice)
        assertEquals(1, DiagnosticEventHistory.snapshot().count { it.kind == SupportEventKind.CONNECTION_TIMEOUT })
        passive()
    }

    @Test fun permissionBroadcastAloneCannotStartAnUnboundServiceOrAnInitialScan() {
        controller.close()
        shadowOf(app).denyPermissions(*permissions)
        launch(preview = false)
        diagnostics(online = false)
        broadcast(OFF)
        assertEquals(DiagnosticReport(), model.report)
        model.scan()
        finishReads()
        bluetooth(R.string.diag_bluetooth_permission)
        shadowOf(app).grantPermissions(*permissions)
        broadcast(OFF)
        finishReads()
        bluetooth(R.string.diag_bluetooth_off)
        broadcast(ON)
        finishReads()
        bluetooth(R.string.diag_bluetooth_ok)
        passive()
        assertFalse(recovery.recovery.pending)
    }

    @Test fun explicitSettingsConnectionWaitsForResumeAndDispatchesExactlyOnce() {
        val guide = checks()
        shadowOf(app).denyPermissions(*permissions)
        prefs.edit().putBoolean("asked_bluetooth_permission", true).commit()
        broadcast(OFF)
        assertTrue(guide.findViewWithTag<View>("setup-fix-CONTROL_CONNECTION").performClick())
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, shadowOf(activity).nextStartedActivity.action)
        controller.pause()
        shadowOf(app).grantPermissions(*permissions)
        broadcast(ON)
        assertTrue(flag("connectAfterPermission"))
        assertTrue(flag("onboardingConnectionRequested"))
        assertFalse(flag("pickerAfterPermission"))
        assertFalse(recovery.recovery.pending)
        assertEquals(activity.getString(R.string.setup_st_1), guide.status("BLUETOOTH_PERMISSION"))
        passive()
        controller.resume()
        assertEquals(1, activity.device.connectRequests)
        assertFalse(flag("connectAfterPermission"))
        broadcast(OFF)
        controller.pause().resume()
        assertEquals(1, activity.device.connectRequests)
        assertEquals(0, activity.selected.get() + activity.starts + activity.binds)
    }

    @Test fun permissionDenialRetiresTheRequestAndPermissionOnlyDoesNotCreateOne() {
        val guide = checks()
        shadowOf(app).denyPermissions(*permissions)
        broadcast(ON)
        assertTrue(guide.findViewWithTag<View>("setup-fix-CONTROL_CONNECTION").performClick())
        assertTrue(flag("connectAfterPermission"))
        val request = shadowOf(activity).lastRequestedPermission
        @Suppress("DEPRECATION")
        activity.onRequestPermissionsResult(request.requestCode, request.requestedPermissions,
            IntArray(request.requestedPermissions.size) { PackageManager.PERMISSION_DENIED })
        assertFalse(flag("connectAfterPermission"))
        assertFalse(flag("onboardingConnectionRequested"))
        assertTrue(guide.findViewWithTag<View>("setup-fix-BLUETOOTH_PERMISSION").performClick())
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, shadowOf(activity).nextStartedActivity.action)
        controller.pause()
        shadowOf(app).grantPermissions(*permissions)
        broadcast(ON)
        controller.resume()
        assertSame(request, shadowOf(activity).lastRequestedPermission)
        assertFalse(flag("pickerAfterPermission"))
        assertEquals(0, activity.starts + activity.binds + activity.device.connectRequests + activity.selected.get())
    }

    @Test fun diagnosticGrantStaysPassiveThroughBroadcastResultAndResume() {
        shadowOf(app).denyPermissions(*permissions)
        diagnostics(online = false)
        model.scan()
        finishReads()
        assertTrue(panel.findViewWithTag<Button>("diag-open-issues").performClick())
        val sheet = ShadowDialog.getLatestDialog() as BottomSheetDialog
        assertTrue(sheet.window!!.decorView.findViewWithTag<Button>("diag-sheet-action-bluetooth").performClick())
        val request = shadowOf(activity).lastRequestedPermission
        assertEquals(permissions.toSet(), request.requestedPermissions.toSet())
        assertFalse(flag("connectAfterPermission"))
        shadowOf(app).grantPermissions(*permissions)
        broadcast(ON)
        finishReads()
        assertFalse(flag("connectAfterPermission"))
        assertEquals(0, activity.device.connectRequests + activity.selected.get())
        @Suppress("DEPRECATION")
        activity.onRequestPermissionsResult(request.requestCode, request.requestedPermissions,
            IntArray(request.requestedPermissions.size) { PackageManager.PERMISSION_GRANTED })
        controller.pause().resume()
        finishReads()
        assertFalse(flag("connectAfterPermission"))
        assertFalse(recovery.recovery.pending)
        assertEquals(0, activity.device.connectRequests)
        assertEquals(0, activity.selected.get() + activity.starts + activity.binds)
    }

    @Test fun emptySettingsReturnRetiresTheClickBeforeAnIndependentGrant() {
        val guide = checks()
        shadowOf(app).denyPermissions(*permissions)
        prefs.edit().putBoolean("asked_bluetooth_permission", true).commit()
        broadcast(ON)
        guide.findViewWithTag<View>("setup-fix-CONTROL_CONNECTION").performClick()
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, shadowOf(activity).nextStartedActivity.action)
        controller.pause().resume()
        assertFalse(flag("connectAfterPermission"))
        assertFalse(flag("onboardingConnectionRequested"))
        assertTrue(guide.findViewWithTag<View>("setup-fix-BLUETOOTH_PERMISSION").performClick())
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, shadowOf(activity).nextStartedActivity.action)
        controller.pause()
        shadowOf(app).grantPermissions(*permissions)
        broadcast(ON)
        passive()
        controller.resume()
        controller.pause().resume()
        assertFalse(flag("connectAfterPermission"))
        assertFalse(flag("onboardingConnectionRequested"))
        assertFalse(recovery.recovery.pending)
        assertEquals(0, activity.device.connectRequests)
        assertEquals(0, activity.selected.get() + activity.starts + activity.binds)
    }

    @Test fun recreationAfterGrantResumesOnceAndAdapterSignalsCannotDispatchTheBinderRequest() {
        controller.close()
        prefs.edit().clear().commit()
        shadowOf(app).denyPermissions(*permissions)
        launch(preview = false)
        val guide = activity.findViewById<OnboardingView>(R.id.onboardingView)
        assertTrue(guide.findViewWithTag<View>("onboarding-primary").performClick())
        assertTrue(guide.findViewWithTag<View>("setup-fix-CONTROL_CONNECTION").performClick())
        val saved = Bundle()
        controller.saveInstanceState(saved)
        assertTrue(saved.getBoolean("hp_connect_after_permission"))
        controller.close()
        shadowOf(app).grantPermissions(*permissions)
        launch(preview = false, saved = saved)
        assertEquals(1, activity.binds)
        val startupCalls = activity.starts
        assertTrue(startupCalls > 0)
        assertTrue(recovery.recovery.pending)
        broadcast(OFF)
        broadcast(ON)
        assertEquals(0, activity.device.connectRequests + activity.selected.get())
        assertEquals(1, activity.binds)
        assertEquals(startupCalls, activity.starts)
        deliverBinder()
        controller.pause().resume()
        assertEquals(1, activity.device.connectRequests)
        assertEquals(0, activity.selected.get())
        assertFalse(flag("connectAfterPermission"))
    }

    private fun dialog(caption: Int): BottomSheetDialog {
        if (caption == R.string.diag_inspect_widget) {
            val row = panel.findViewWithTag<Button>("diag-widget-row")
            row.visibility = View.VISIBLE
            assertTrue(row.performClick())
        } else {
            assertTrue(button(caption).performClick())
        }
        val dialog = ShadowDialog.getLatestDialog() as BottomSheetDialog
        assertTrue(dialog.isShowing)
        return dialog
    }
    private fun BottomSheetDialog.confirm() =
        window!!.decorView.findViewWithTag<Button>("floating-confirm-positive").performClick()

    @Test fun permissionAndBluetoothPrerequisitesClearWithoutClearingAWidgetFailure() {
        diagnostics(online = false)
        model.scan()
        finishReads()
        assertTrue(dialog(R.string.diag_inspect_widget).confirm())
        finishReads()
        radio.setState(OFF)
        activity.device.connectResult = AirPodsResult.ERR_NOT_READY
        assertTrue(dialog(R.string.diag_repair).confirm())
        finishReads()
        val error = activity.getString(R.string.connect_bluetooth_off)
        assertEquals(error, model.report.notice)
        val widget = widgetFailureText()
        assertTrue("component failure remains on its own row", hasWidgetFailure())
        broadcast(ON)
        finishReads()
        assertNull(model.report.notice)
        assertEquals(widget, widgetFailureText())
        assertEquals(1, activity.repairs.get())
        assertEquals(1, activity.device.connectRequests)
        shadowOf(app).denyPermissions(*permissions)
        broadcast(ON)
        finishReads()
        assertTrue(model.beginConnectionRepair())
        model.updateConnectionRepair(ConnectionRecovery.State.PERMISSION)
        finishReads()
        assertEquals(activity.getString(R.string.connection_permission_detail), model.report.notice)
        assertFalse(model.report.notice.orEmpty().contains("Failed 1") ||
            model.report.notice.orEmpty().contains("失败1"))
        assertEquals(widget, widgetFailureText())
        shadowOf(app).grantPermissions(*permissions)
        broadcast(ON)
        finishReads()
        assertNull(model.report.notice)
        assertEquals(widget, widgetFailureText())
        assertEquals(1, activity.device.connectRequests)
        assertEquals(1, activity.repairs.get())
    }

    @Test fun passiveScansCannotReplayAConsumedComponentFailureNotice() {
        // Isolate the widget action. An offline repair also waits for an explicit reconnect.
        diagnostics(online = true)
        model.scan()
        finishReads()
        assertTrue(dialog(R.string.diag_inspect_widget).confirm())
        finishReads()
        assertTrue(model.report.widgetRepairNeeded && !model.report.reconnectNeeded)
        assertTrue(dialog(R.string.diag_repair).confirm())
        finishReads()
        assertEquals(1, activity.repairs.get())
        val componentFailure = widgetFailureText()
        assertTrue(hasWidgetFailure())
        assertNull(model.report.notice)
        val inspections = activity.inspections.get()
        model.scan()
        finishReads()
        assertNull(model.report.notice)
        assertEquals(componentFailure, widgetFailureText())
        assertEquals(inspections, activity.inspections.get())

        shadowOf(app).denyPermissions(*permissions)
        broadcast(ON)
        finishReads()
        assertEquals(R.string.diag_bluetooth_permission, model.report.detail(DiagnosticKind.BLUETOOTH))
        assertNull(model.report.notice)
        assertTrue(model.beginConnectionRepair())
        model.updateConnectionRepair(ConnectionRecovery.State.PERMISSION)
        finishReads()
        assertEquals(activity.getString(R.string.connection_permission_detail), model.report.notice)
        assertEquals(componentFailure, widgetFailureText())

        shadowOf(app).grantPermissions(*permissions)
        broadcast(ON)
        finishReads()
        assertNull(model.report.notice)
        model.scan()
        finishReads()
        assertNull(model.report.notice)
        assertEquals(componentFailure, widgetFailureText())
        assertEquals(inspections, activity.inspections.get())

        assertTrue(dialog(R.string.diag_inspect_widget).confirm())
        finishReads()
        assertFalse(hasWidgetFailure()) // A fresh component check updates its own state.
        assertEquals(inspections + 1, activity.inspections.get())
        assertEquals(1, activity.repairs.get())
        passive()
    }

    @Test fun busyInspectionKeepsConsentAndCancelNeverQueuesRootWork() {
        diagnostics()
        model.scan()
        finishReads()
        val first = dialog(R.string.diag_inspect_widget)
        blockWorker {
            hint(OFF)
            assertTrue(first.confirm())
            assertTrue(first.isShowing)
            assertEquals(activity.getString(R.string.diag_retry_when_idle), ShadowToast.getTextOfLatestToast())
            assertTrue(first.window!!.decorView.findViewWithTag<Button>("floating-confirm-negative").performClick())
            main.idle()
            assertFalse(first.isShowing)
        }
        finishReads()
        assertEquals(0, activity.inspections.get() + activity.repairs.get())
        val second = dialog(R.string.diag_inspect_widget)
        blockWorker {
            hint(ON)
            assertTrue(second.confirm())
            assertTrue(second.isShowing)
        }
        finishReads()
        assertEquals(0, activity.inspections.get())
        assertTrue(second.confirm())
        fence()
        hint(OFF)
        finishReads()
        assertFalse(second.isShowing)
        assertEquals(1, activity.inspections.get())
        assertEquals(0, activity.repairs.get())
        assertTrue(model.report.widgetRepairNeeded)
        passive()
    }

    @Test fun busyRepairNeedsAnotherClickAndReadbacksCannotReplayItOrExpandConsent() {
        diagnostics()
        model.scan()
        finishReads()
        assertTrue(dialog(R.string.diag_inspect_widget).confirm())
        finishReads()
        assertTrue(model.report.widgetRepairNeeded && !model.report.reconnectNeeded)
        val repair = dialog(R.string.diag_repair)
        blockWorker {
            hint(OFF)
            assertTrue(repair.confirm())
            assertTrue(repair.isShowing)
        }
        finishReads()
        assertTrue(model.report.reconnectNeeded)
        assertEquals(0, activity.repairs.get())
        assertTrue(repair.confirm())
        fence()
        hint(ON)
        blockWorker { main.idle() }
        fence()
        hint(OFF)
        finishReads()
        val failure = widgetFailureText()
        assertTrue(hasWidgetFailure())
        assertNull(model.report.notice)
        assertEquals(1, activity.repairs.get())
        assertEquals(3, activity.inspections.get())
        broadcast(ON)
        finishReads()
        assertNull(model.report.notice)
        assertEquals(failure, widgetFailureText())
        passive()
    }

    @Test fun confirmedRepairSurvivesStopButOnlyItsReadbackRunsOnReturn() {
        diagnostics()
        model.scan()
        finishReads()
        assertTrue(dialog(R.string.diag_inspect_widget).confirm())
        finishReads()
        val dialog = dialog(R.string.diag_repair)
        val before = reads
        completed { frames ->
            blockWorker {
                assertTrue(dialog.confirm())
                controller.pause().stop()
            }
            fence()
            main.idle()
            assertEquals(1, activity.repairs.get())
            assertEquals(before, reads)
            assertTrue(frames.isEmpty())
            assertTrue(DiagnosticEventHistory.snapshot().isEmpty())
            controller.start().resume().visible()
            finishReads()
            assertEquals(before + 1, reads)
            assertEquals(1, activity.repairs.get())
            assertEquals(3, activity.inspections.get())
            assertNull(frames.single().notice)
            assertTrue(Regex("(失败\\s*1|Failed\\s*1)", RegexOption.IGNORE_CASE)
                .containsMatchIn(frames.single().items.single { it.kind == DiagnosticKind.WIDGET }.extra.orEmpty()))
            passive()
        }
    }

    @Test fun connectionReadbackStaysBusyAndResolvesOnlyTheBluetoothPrerequisite() {
        diagnostics(online = false)
        model.scan()
        finishReads()
        activity.device.connectResult = AirPodsResult.ERR_NOT_READY
        val warning = activity.getString(R.string.connect_bluetooth_off)
        fun visibleWarning() = descendants(panel).filterIsInstance<TextView>().any {
            it.isShown && it.text.toString() == warning
        }
        completed { frames ->
            radio.setState(OFF)
            assertTrue(button(R.string.diag_repair).performClick())
            assertTrue(frames.isEmpty())
            finishReads()
            assertEquals(R.string.diag_bluetooth_off, frames.single().detail(DiagnosticKind.BLUETOOTH))
            assertEquals(warning, model.report.notice)
            assertTrue(visibleWarning())
            broadcast(ON)
            finishReads()
            bluetooth(R.string.diag_bluetooth_ok)
            connection(R.string.diag_disconnected)
            assertNull(model.report.notice)
            assertFalse(visibleWarning())
            assertEquals(2, frames.size)
            assertEquals(1, activity.device.connectRequests)
            assertEquals(0, activity.selected.get())
        }
    }

    @Test fun waitingRepairIgnoresHintsAndItsReadbackKeepsAnUnrelatedFailure() {
        diagnostics(online = false)
        model.scan()
        finishReads()
        completed { frames ->
            assertTrue(model.beginConnectionRepair())
            broadcast(OFF)
            assertTrue(model.report.busy && model.report.repairing)
            assertEquals(1, reads)
            model.failConnectionRepair(activity.getString(R.string.diag_connection_timeout))
            fence()
            hint(ON)
            finishReads()
            assertEquals(3, reads)
            assertEquals(activity.getString(R.string.diag_connection_timeout), frames.single().notice)
            bluetooth(R.string.diag_bluetooth_ok)
            passive()
        }
    }

    companion object {
        private const val ADDRESS = "00:11:22:33:44:55"
        private const val ON = BluetoothAdapter.STATE_ON
        private const val OFF = BluetoothAdapter.STATE_OFF
    }
}
