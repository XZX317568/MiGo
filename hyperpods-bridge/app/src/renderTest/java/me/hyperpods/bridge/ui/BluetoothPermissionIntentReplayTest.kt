package me.hyperpods.bridge.ui

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.Parcel
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.lifecycle.ViewModelProvider
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.R
import me.hyperpods.bridge.protocol.BleObservationReason
import me.hyperpods.bridge.protocol.BleObservationState
import me.hyperpods.bridge.protocol.UiSessionRegistry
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

/** Exercise the real buttons, permission launcher, navigation stack and Binder dispatch. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class BluetoothPermissionIntentReplayTest {
    class Fixture : MainActivity() {
        val device = ConnectionRecoveryActivityTest.RecordingControl()
        val selected = CopyOnWriteArrayList<String>()
        private val api = object : IAirPodsControl by device {
            override fun requestConnectDevice(address: String): Int {
                selected.add(address)
                return 0
            }
        }
        private val binder = Binder().apply { attachInterface(api, "me.hyperpods.bridge.IAirPodsControl") }
        private lateinit var connection: ServiceConnection
        var starts = 0
        var binds = 0
        val settledIntentBeforeServiceStart = CopyOnWriteArrayList<String?>()
        var failDetails = false
        var rationale = false

        override fun shouldShowBluetoothPermissionRationale(permission: String) = rationale
        override fun requestAppState(requestId: String) = Unit
        override fun pairedAirPodsCandidates() = listOf(PairedAirPodsDevice("Travel", ADDRESS))
        override fun startActivity(intent: Intent) {
            if (failDetails && intent.action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS) {
                throw ActivityNotFoundException("No details activity")
            }
            super.startActivity(intent)
        }
        override fun startForegroundService(service: Intent): ComponentName? = startService(service)
        override fun startService(service: Intent): ComponentName? {
            settledIntentBeforeServiceStart += getSharedPreferences("hyperpods_settings", 0)
                .getString("permission_connect_intent_last_settled_nonce", null)
            starts++
            return service.component
        }
        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
            binds++
            connection = conn
            return true
        }
        override fun unbindService(conn: ServiceConnection) = Unit
        fun deliverBinder() = connection.onServiceConnected(ComponentName(this, Fixture::class.java), binder)
    }

    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("hyperpods_settings", 0)
    private val main get() = shadowOf(Looper.getMainLooper())
    private val required get() = if (Build.VERSION.SDK_INT >= 31) arrayOf(
        Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN
    ) else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    private lateinit var controller: ActivityController<Fixture>
    private val activity get() = controller.get()
    private val model get() = ViewModelProvider(activity)[ConnectionRecoveryModel::class.java]
    private val root get() = activity.findViewById<View>(R.id.pageContainer)

    @Before fun reset() {
        HpControlBus.attach(null)
        UiSessionRegistry.resetForTest()
        DailyReadiness.invalidate()
        prefs.edit().clear().putInt(OnboardingProgress.KEY, OnboardingProgress.COMPLETE).commit()
        // Config.NONE omits the receiver permission merged by AndroidX on API 29.
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH,
            app.packageName + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        shadowOf(app).denyPermissions(*required)
    }

    @After fun close() {
        if (::controller.isInitialized) controller.close()
        HpControlBus.attach(null)
        UiSessionRegistry.resetForTest()
        DailyReadiness.invalidate()
    }

    private fun launch(guide: Boolean = false, details: Boolean = false) {
        if (guide) prefs.edit().putInt(OnboardingProgress.KEY, OnboardingProgress.WELCOME).commit()
        if (details) prefs.edit().putBoolean("asked_bluetooth_permission", true).commit()
        controller = Robolectric.buildActivity(Fixture::class.java).setup()
        if (guide) clickTag("onboarding-primary")
    }

    private fun restore(granted: Boolean) {
        val state = Bundle()
        controller.saveInstanceState(state)
        controller.close()
        if (granted) grant()
        controller = Robolectric.buildActivity(Fixture::class.java).setup(state)
    }

    private fun grant() = shadowOf(app).grantPermissions(*required)
    private fun reply(granted: Boolean, expected: Set<String> = required.toSet()) {
        val prompt = checkNotNull(shadowOf(activity).lastRequestedPermission)
        assertEquals(expected, prompt.requestedPermissions.toSet())
        // Deliver through Activity so Android clears its outstanding prompt before a retry.
        val result = Intent()
            .putExtra("android.content.pm.extra.REQUEST_PERMISSIONS_NAMES", prompt.requestedPermissions)
            .putExtra("android.content.pm.extra.REQUEST_PERMISSIONS_RESULTS", IntArray(prompt.requestedPermissions.size) {
                if (granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
            })
        Activity::class.java.getDeclaredMethod("dispatchRequestPermissionsResult", Int::class.javaPrimitiveType,
            Intent::class.java).apply { isAccessible = true }.invoke(activity, prompt.requestCode, result)
    }

    private fun copyBundle(source: Bundle): Bundle {
        val parcel = Parcel.obtain()
        return try {
            source.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            Bundle.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
    }

    private fun pendingIntentNonces(): Set<String> =
        listOfNotNull(prefs.getString(BluetoothConnectIntentLedger.KEY_PENDING_NONCE, null)).toSet()

    private fun refresh() {
        MainActivity::class.java.getDeclaredMethod("refresh").apply { isAccessible = true }.invoke(activity)
        main.idle()
    }

    private fun details() {
        val intent = checkNotNull(shadowOf(activity).nextStartedActivity)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, intent.action)
        assertEquals("package:${activity.packageName}", intent.data.toString())
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }

    private fun click(view: View) {
        assertTrue("Expected an enabled action ${view.tag}", view.isEnabled && view.isShown)
        assertTrue(view.performClick())
    }

    private fun clickTag(tag: String) {
        val view = root.findViewWithTag<View>(tag)
        // Step 2 hides inactive future action buttons so only the current blocker is emphasized.
        if (tag == CONNECT && !view.isShown) {
            val guide = root.findViewById<OnboardingView>(R.id.onboardingView)
            requireNotNull(guide.onResolve).invoke(OnboardingSetupChecks.Item.CONTROL_CONNECTION)
            return
        }
        click(view)
    }
    private fun button(view: View, label: Int) = click(descendants(view).filterIsInstance<Button>()
        .single { it.text.toString() == activity.getString(label) })

    private fun open(key: String) {
        activity.openPage(key)
        main.idleFor(500, TimeUnit.MILLISECONDS)
    }

    private fun diagnostic(label: Int) {
        val view = activity.findViewById<DiagnosticsView>(R.id.diagnosticsView)
        // Use production popup row actions without depending on timing or starting a widget scan.
        val offline = DiagnosticReader.connection(DiagnosticReader.Observation(started = true, connected = false, linkState = 2))
        val bluetooth = DiagnosticReader.read(activity, DiagnosticReader.Observation())
            .single { it.kind == DiagnosticKind.BLUETOOTH }
        val model = MainActivity::class.java.getDeclaredMethod("getDiagnosticsModel")
            .apply { isAccessible = true }.invoke(activity) as DiagnosticsModel
        @Suppress("UNCHECKED_CAST")
        val updates = DiagnosticsModel::class.java.getDeclaredField("updates")
            .apply { isAccessible = true }.get(model) as androidx.lifecycle.MutableLiveData<DiagnosticReport>
        updates.value = DiagnosticReport(listOf(bluetooth, offline))
        main.idle()
        click(view.findViewWithTag<Button>("diag-open-issues"))
        val sheet = org.robolectric.shadows.ShadowDialog.getLatestDialog() as com.google.android.material.bottomsheet.BottomSheetDialog
        val tag = when (label) {
            R.string.connection_grant_permission, R.string.connection_bluetooth_settings -> "diag-sheet-action-bluetooth"
            R.string.connection_retry -> "diag-sheet-action-connection"
            else -> error("Unexpected diagnostic action label: $label")
        }
        click(sheet.window!!.decorView.findViewWithTag<Button>(tag))
    }

    private fun picker() {
        open("connect")
        clickChooserRow()
    }

    private fun clickChooserRow() = click(descendants(root).filterIsInstance<IosRow>()
        .single { it.rowFeatureName() == "choose_paired_airpods" })

    private fun finishDeviceWork() {
        val executor = MainActivity::class.java.getDeclaredField("connectionExecutor")
            .apply { isAccessible = true }.get(activity) as ExecutorService
        executor.submit {}.get(5, TimeUnit.SECONDS)
        main.idle()
    }

    private fun flag(name: String) = MainActivity::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.getBoolean(activity)

    private fun noContinuation() {
        assertFalse(flag("connectAfterPermission"))
        assertFalse(flag("pickerAfterPermission"))
        assertFalse(flag("onboardingConnectionRequested"))
        assertFalse(model.recovery.pending)
        assertNull(model.requestAddress)
        assertEquals(0, activity.device.connectRequests)
        assertTrue(activity.selected.isEmpty())
    }

    private fun passive() {
        noContinuation()
        assertEquals(0, activity.starts)
        assertEquals(0, activity.binds)
        assertFalse(descendants(root).any { it is PairedAirPodsView })
    }

    private fun assertOneConnectionRequest() {
        assertTrue(model.recovery.pending)
        assertFalse(flag("connectAfterPermission"))
        assertFalse(flag("pickerAfterPermission"))
        assertEquals(1, activity.starts)
        assertEquals(1, activity.binds)
        activity.deliverBinder()
        controller.pause().resume()
        finishDeviceWork()
        assertEquals(1, activity.device.connectRequests)
        assertTrue(activity.selected.isEmpty())
        assertEquals(1, activity.starts)
        assertEquals(1, activity.binds)
    }

    @Test @Config(sdk = [29, 35])
    fun coldDiagnosticGrantStaysPassiveUntilTheUserRetries() {
        launch()
        open("lab")
        diagnostic(R.string.connection_grant_permission)
        passive()
        controller.pause()
        grant()
        reply(true)
        controller.resume()
        controller.pause().stop().start().resume().visible()
        passive()
        assertNotNull(activity.findViewById<View>(R.id.diagnosticsView))
        diagnostic(R.string.connection_retry)
        assertOneConnectionRequest()
    }

    @Test fun boundDiagnosticGrantCannotDispatchToAnExistingBinder() {
        grant()
        launch()
        activity.deliverBinder()
        val initialStarts = activity.starts
        shadowOf(app).denyPermissions(*required)
        open("lab")
        diagnostic(R.string.connection_grant_permission)
        grant()
        reply(true)
        controller.pause().resume()
        finishDeviceWork()
        noContinuation()
        assertEquals(initialStarts, activity.starts)
        assertEquals(1, activity.binds)
        assertTrue(HpControlBus.isBound)
        restore(granted = true)
        passive()
    }

    @Test fun aLateBinderFromBeforeRevocationCannotRegisterOrDispatchOnGrantOnly() {
        launch()
        button(activity.findViewById(R.id.connectionRecovery), R.string.connection_grant_permission)
        grant()
        reply(true)
        assertTrue(model.recovery.pending)
        assertEquals(1, activity.binds)
        shadowOf(app).denyPermissions(*required)
        open("lab")
        diagnostic(R.string.connection_grant_permission)
        details()
        controller.pause()
        grant()
        controller.resume()
        activity.deliverBinder()
        finishDeviceWork()
        assertFalse(HpControlBus.isBound)
        noContinuation()
        assertEquals(1, activity.starts)
        assertEquals(1, activity.binds)
    }

    @Test fun diagnosticDetailsGrantSurvivesRestoreAndOrdinaryHomeBindingStillWorks() {
        launch(details = true)
        open("lab")
        diagnostic(R.string.connection_grant_permission)
        details()
        restore(granted = true)
        controller.pause().resume()
        passive()
        assertNotNull(activity.findViewById<View>(R.id.diagnosticsView))
        activity.onBackPressedDispatcher.onBackPressed()
        main.idleFor(500, TimeUnit.MILLISECONDS)
        assertNotNull(activity.findViewById<View>(R.id.homeHeader))
        assertEquals(1, activity.starts)
        assertEquals(1, activity.binds)
        activity.deliverBinder()
        noContinuation()
    }

    @Test fun diagnosticRetryWhilePermissionIsMissingStillResumesOnce() {
        launch()
        open("lab")
        diagnostic(R.string.connection_retry)
        grant()
        reply(true)
        controller.pause().resume()
        assertOneConnectionRequest()
    }

    @Test fun emptyGuideDetailsReturnThenAnIndependentGrantCannotReviveConnect() {
        launch(guide = true, details = true)
        clickTag(CONNECT)
        details()
        controller.pause().resume()
        passive()
        clickTag(GRANT)
        details()
        restore(granted = true)
        controller.pause().resume()
        passive()
        assertEquals(activity.getString(R.string.setup_st_1),
            root.findViewWithTag<TextView>("setup-check-status-BLUETOOTH_PERMISSION").text.toString())
        clickTag(CONNECT)
        assertOneConnectionRequest()
    }

    @Test fun settingsReturnWithOnlyConnectDispatchesTheRestoredClickOnce() {
        launch(guide = true, details = true)
        clickTag(CONNECT)
        details()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        restore(granted = false)
        assertOneConnectionRequest()
    }

    @Test fun runtimeGrantOfOnlyConnectContinuesAfterAnEarlyResume() {
        launch(guide = true)
        clickTag(CONNECT)
        controller.pause().resume()
        assertTrue(flag("connectAfterPermission"))
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        reply(false) // Read the actual grant, not the return payload or the optional SCAN grant.
        assertOneConnectionRequest()
    }

    @Test fun scanGrantAloneCannotAuthorizeThePendingConnect() {
        launch(guide = true)
        clickTag(CONNECT)
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_SCAN)
        reply(true) // The result payload cannot replace actual CONNECT permission.
        passive()
    }

    @Test fun failedGuideSettingsLaunchCannotLeaveTheServiceGateOpen() {
        launch(guide = true, details = true)
        activity.failDetails = true
        clickTag(CONNECT)
        passive()
        activity.failDetails = false
        clickTag(GRANT)
        details()
        grant()
        controller.pause().resume()
        passive()
    }

    @Test fun homePermissionButtonIsAnExplicitRequestEvenWhenTheDialogIsRetried() {
        launch()
        val home = activity.findViewById<View>(R.id.connectionRecovery)
        button(home, R.string.connection_grant_permission)
        activity.rationale = true
        reply(false)
        passive()
        button(home, R.string.connection_grant_permission)
        grant()
        reply(true)
        controller.pause().resume()
        assertOneConnectionRequest()
    }

    @Test fun homeDetailsGrantDuringRecreationResumesOnlyOneRequest() {
        launch(details = true)
        button(activity.findViewById(R.id.connectionRecovery), R.string.connection_permission_open_settings)
        details()
        restore(granted = true)
        assertOneConnectionRequest()
    }

    @Test fun homeEmptyReturnAllowsLaterOrdinaryBindingWithoutAnExplicitRequest() {
        launch(details = true)
        button(activity.findViewById(R.id.connectionRecovery), R.string.connection_permission_open_settings)
        details()
        controller.pause().resume()
        passive()
        controller.pause()
        grant()
        controller.resume()
        assertEquals(1, activity.binds)
        activity.deliverBinder()
        noContinuation()
    }

    @Test fun chooserReturnsOnceAndOnlyASecondTapCanSendTheAddress() {
        launch(details = true)
        picker()
        details()
        controller.pause()
        grant()
        controller.resume()
        main.idleFor(500, TimeUnit.MILLISECONDS)
        finishDeviceWork()
        controller.pause().resume()
        noContinuation()
        assertEquals(0, activity.starts)
        assertEquals(0, activity.binds)
        clickTag(ADDRESS)
        assertEquals(1, activity.binds)
        activity.deliverBinder()
        finishDeviceWork()
        controller.pause().resume()
        finishDeviceWork()
        assertEquals(listOf(ADDRESS), activity.selected.toList())
        assertEquals(0, activity.device.connectRequests)
        assertEquals(1, activity.starts)
        assertEquals(1, activity.binds)
    }

    @Test fun retryingTheChooserPromptRestoresTheListWithoutSelectingAnAddress() {
        launch()
        picker()
        activity.rationale = true
        reply(false)
        passive()
        clickChooserRow()
        grant()
        reply(true)
        controller.pause().resume()
        main.idleFor(500, TimeUnit.MILLISECONDS)
        finishDeviceWork()
        assertTrue(root.findViewWithTag<View>(ADDRESS).isShown)
        noContinuation()
        assertEquals(0, activity.starts)
        assertEquals(0, activity.binds)
        activity.onBackPressedDispatcher.onBackPressed()
        main.idleFor(500, TimeUnit.MILLISECONDS)
        assertEquals(1, activity.binds)
        activity.deliverBinder()
        noContinuation()
    }

    @Test fun cancelledAndFailedChooserDetailsCannotRedirectALaterGrant() {
        launch(details = true)
        picker()
        details()
        controller.pause().resume()
        passive()
        activity.failDetails = true
        clickChooserRow()
        passive()
        activity.failDetails = false
        open("lab")
        diagnostic(R.string.connection_grant_permission)
        details()
        grant()
        controller.pause().resume()
        finishDeviceWork()
        passive()
        assertNotNull(activity.findViewById<View>(R.id.diagnosticsView))
    }

    @Test fun connectPageOmitsRetiredBleObservationPanel() {
        launch()
        open("connect")
        assertTrue(descendants(activity.findViewById(R.id.pageContainer)).filterIsInstance<BleObservationView>().none())
        controller.pause().resume()
        passive()
    }

    @Test fun newerPendingConnectSurvivesAnOlderBundleAndDispatchesOnlyOnce() {
        fun saveClick(): Bundle {
            button(activity.findViewById(R.id.connectionRecovery), R.string.connection_permission_open_settings)
            details()
            assertTrue(flag("connectAfterPermission"))
            assertEquals(0, activity.starts + activity.binds + activity.device.connectRequests)
            return Bundle().also { controller.saveInstanceState(it) }
        }

        launch(details = true)
        val oldState = saveClick()
        val oldNonce = checkNotNull(oldState.getString("hp_connect_intent_nonce"))
        controller.close()

        // A separate instance issues a second click before either permission result arrives.
        launch()
        assertEquals(setOf(oldNonce), pendingIntentNonces())
        val newState = saveClick()
        val newNonce = checkNotNull(newState.getString("hp_connect_intent_nonce"))
        assertNotEquals(oldNonce, newNonce)
        assertEquals(setOf(newNonce), pendingIntentNonces())
        controller.close()

        grant()
        controller = Robolectric.buildActivity(Fixture::class.java).setup(copyBundle(oldState))
        finishDeviceWork()
        passive()
        assertEquals(setOf(newNonce), pendingIntentNonces())
        assertNotEquals(newNonce, prefs.getString(BluetoothConnectIntentLedger.KEY_LAST_SETTLED, null))
        controller.close()

        controller = Robolectric.buildActivity(Fixture::class.java).setup(copyBundle(newState))
        assertOneConnectionRequest()
        assertEquals(listOf(newNonce), activity.settledIntentBeforeServiceStart.toList())
        assertTrue(pendingIntentNonces().isEmpty())
        controller.close()

        controller = Robolectric.buildActivity(Fixture::class.java).setup(copyBundle(newState))
        finishDeviceWork()
        passive()
        assertEquals(newNonce, prefs.getString(BluetoothConnectIntentLedger.KEY_LAST_SETTLED, null))
    }

    @Test fun consumedHomeIntentRejectsItsOldBundleButAllowsANewClick() {
        launch(details = true)
        button(activity.findViewById(R.id.connectionRecovery), R.string.connection_permission_open_settings)
        details()
        val oldState = Bundle()
        controller.saveInstanceState(oldState)
        val oldNonce = checkNotNull(oldState.getString("hp_connect_intent_nonce"))
        assertEquals(setOf(oldNonce), pendingIntentNonces())
        controller.close()

        grant()
        controller = Robolectric.buildActivity(Fixture::class.java).setup(copyBundle(oldState))
        assertOneConnectionRequest()
        val firstRestore = activity
        assertEquals(listOf(oldNonce), firstRestore.settledIntentBeforeServiceStart.toList())
        assertEquals(oldNonce, prefs.getString("permission_connect_intent_last_settled_nonce", null))
        assertFalse(pendingIntentNonces().contains(oldNonce))
        controller.close()

        // Replay the pre-grant state in a fresh Activity/ViewModel, as after process death.
        controller = Robolectric.buildActivity(Fixture::class.java).setup(copyBundle(oldState))
        passive()
        assertEquals(oldNonce, prefs.getString("permission_connect_intent_last_settled_nonce", null))

        shadowOf(app).denyPermissions(*required)
        activity.rationale = true
        refresh()
        button(activity.findViewById(R.id.connectionRecovery), R.string.connection_grant_permission)
        controller.pause()
        val newState = Bundle()
        controller.saveInstanceState(newState)
        val newNonce = checkNotNull(newState.getString("hp_connect_intent_nonce"))
        assertNotEquals(oldNonce, newNonce)
        controller.stop()
        grant()
        reply(true)
        // A saved Activity's result registry delivers its pending result at STARTED.
        assertEquals(0, activity.starts + activity.binds + activity.device.connectRequests)
        controller.start().resume().visible()
        assertTrue(model.recovery.pending)
        assertEquals(1, activity.starts)
        assertEquals(1, activity.binds)
        assertEquals(newNonce, prefs.getString("permission_connect_intent_last_settled_nonce", null))
        activity.deliverBinder()
        finishDeviceWork()
        assertEquals(1, activity.device.connectRequests)
        assertTrue(activity.selected.isEmpty())
        assertEquals(listOf(newNonce), activity.settledIntentBeforeServiceStart.toList())
    }

    @Test fun explicitGuideConnectionUsesTheDurableNonceAndCannotReplayItsOldBundle() {
        launch(guide = true)
        clickTag(CONNECT)
        val oldState = Bundle()
        controller.saveInstanceState(oldState)
        val nonce = checkNotNull(oldState.getString("hp_connect_intent_nonce"))
        assertTrue(flag("onboardingConnectionRequested"))
        controller.close()

        grant()
        controller = Robolectric.buildActivity(Fixture::class.java).setup(copyBundle(oldState))
        assertTrue(flag("onboardingConnectionRequested"))
        assertOneConnectionRequest()
        assertEquals(listOf(nonce), activity.settledIntentBeforeServiceStart.toList())
        controller.close()

        controller = Robolectric.buildActivity(Fixture::class.java).setup(copyBundle(oldState))
        passive()
        assertFalse(flag("onboardingConnectionRequested"))
        assertFalse(pendingIntentNonces().contains(nonce))
    }

    @Test fun anExpiredPermissionIntentIsRetiredWithoutStartingOrBindingTheService() {
        launch(guide = true)
        clickTag(CONNECT)
        val oldState = Bundle()
        controller.saveInstanceState(oldState)
        val nonce = checkNotNull(oldState.getString("hp_connect_intent_nonce"))
        controller.close()

        val expiredAt = System.currentTimeMillis() - BluetoothConnectIntentLedger.MAX_AGE_MS - 1
        prefs.edit()
            .putString(BluetoothConnectIntentLedger.KEY_PENDING_NONCE, nonce)
            .putLong(BluetoothConnectIntentLedger.KEY_PENDING_ISSUED_AT, expiredAt)
            .commit()
        grant()
        controller = Robolectric.buildActivity(Fixture::class.java).setup(copyBundle(oldState))
        passive()
        assertEquals(nonce, prefs.getString(BluetoothConnectIntentLedger.KEY_LAST_SETTLED, null))
        assertFalse(pendingIntentNonces().contains(nonce))
    }

    @Test @Config(sdk = [35])
    fun locationOnlyBleGrantKeepsTheExistingRequestWaitingForBinder() {
        grant()
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.ACCESS_FINE_LOCATION)
        launch()
        val home = activity.findViewById<View>(R.id.connectionRecovery)
        button(home, R.string.connection_retry)
        assertTrue(model.recovery.pending)
        assertTrue(flag("serviceBindingRegistered"))
        assertFalse(flag("serviceBound"))
        val generation = model.requestGeneration
        val initialStarts = activity.starts
        val initialBinds = activity.binds

        open("connect")
        assertTrue(descendants(activity.findViewById(R.id.pageContainer)).filterIsInstance<BleObservationView>().none())
        controller.pause().resume()
        assertTrue("The original Binder-waiting request must remain pending", model.recovery.pending)
        assertEquals(generation, model.requestGeneration)
        assertEquals(initialStarts, activity.starts)
        assertEquals(initialBinds, activity.binds)
        assertEquals(0, activity.device.connectRequests)

        activity.deliverBinder()
        activity.deliverBinder()
        finishDeviceWork()
        assertEquals(1, activity.device.connectRequests)
        assertTrue(activity.selected.isEmpty())
        assertEquals(initialStarts, activity.starts)
        assertEquals(initialBinds, activity.binds)
    }

    private companion object {
        const val ADDRESS = "00:11:22:33:44:55"
        const val CONNECT = "setup-fix-CONTROL_CONNECTION"
        const val GRANT = "setup-fix-BLUETOOTH_PERMISSION"
    }
}
