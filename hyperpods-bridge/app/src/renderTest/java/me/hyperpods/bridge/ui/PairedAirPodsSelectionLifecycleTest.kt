package me.hyperpods.bridge.ui

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.lifecycle.ViewModelProvider
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec
import me.hyperpods.bridge.protocol.BleObservationReason
import me.hyperpods.bridge.protocol.BleObservationState
import me.hyperpods.bridge.service.AirPodsControlService
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBluetoothAdapter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    qualifiers = "zh-rCN-w400dp-h900dp-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class PairedAirPodsSelectionLifecycleTest {
    class Scenario {
        @Volatile var snapshot: ControlUiSnapshot? = makeSnapshot(10, ADDRESS_A, true)
        @Volatile var malformed = false
        @Volatile var bridgeStarted = false
        @Volatile var reportedLinkState = 0
        @Volatile var readSnapshot: (() -> ControlUiSnapshot?)? = null
        @Volatile var selected: String? = null
        @Volatile var autoRequests = 0
        @Volatile var automaticRequestResult = AirPodsResult.OK
        @Volatile var automaticConnectionEnabled = false
        val localPreferenceWrites = mutableListOf<Boolean>()
        @Volatile var request: (String) -> Int = { AirPodsResult.OK }
        @Volatile var candidates: () -> List<PairedAirPodsDevice> = {
            listOf(PairedAirPodsDevice("旅行耳机", ADDRESS_A), PairedAirPodsDevice("旅行耳机", ADDRESS_B))
        }
        val api = object : IAirPodsControl.Default() {
            override fun isBridgeStarted() = bridgeStarted
            override fun getLinkState() = reportedLinkState
            override fun getUiSnapshot(): Bundle? = if (malformed) Bundle()
                // The real service includes local connection preferences even while disconnected.
                else (readSnapshot?.invoke() ?: snapshot)?.let {
                    it.copy(booleanValues = it.booleanValues + ("auto_connect" to automaticConnectionEnabled),
                        textValues = it.textValues + ("preference_owner" to it.deviceAddress))
                }?.let(ControlUiSnapshotCodec::encode)
            override fun isConnected() = snapshot?.connected == true
            // Match every UI information getter even when this scenario supplies
            // no such detail; generated AIDL Default otherwise returns null.
            override fun getDeviceName() = ""
            override fun getConnectedDeviceAddress() = snapshot?.deviceAddress.orEmpty()
            override fun getModelNumber() = snapshot?.textValues?.get(ControlUiSnapshot.MODEL_NUMBER).orEmpty()
            override fun getModelName() = ""
            override fun getFirmwareVersion() = ""
            override fun getSerialNumber() = ""
            override fun getStatusMessage() = snapshot?.textValues?.get(ControlUiSnapshot.STATUS).orEmpty()
            override fun requestConnect(): Int { autoRequests++; return automaticRequestResult }
            override fun requestConnectDevice(address: String): Int { selected = address; return request(address) }
            override fun isAutomaticConnectionEnabled() = automaticConnectionEnabled
            override fun setExtendedConfigJson(json: String): Int {
                val edit = (me.hyperpods.bridge.backend.ScopedBooleanEditCodec.decode(json) as
                    me.hyperpods.bridge.backend.ScopedBooleanEditCodec.Decoded.Edit).value
                check(edit.id == "auto_connect" && edit.address == snapshot?.deviceAddress && edit.sessionId == snapshot?.sessionId)
                val enabled = edit.target
                automaticConnectionEnabled = enabled
                localPreferenceWrites += enabled
                return AirPodsResult.OK
            }
        }
    }

    class Fixture : MainActivity() {
        val scenario = nextScenario
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_HyperPodsBridge)
            super.onCreate(savedInstanceState)
        }
        override fun previewControl() = scenario.api
        override fun requestAppState(requestId: String) = Unit
        override fun pairedAirPodsCandidates() = scenario.candidates()
        companion object { lateinit var nextScenario: Scenario }
    }

    @Before fun setup() {
        HpControlBus.attach(null)
        // Robolectric builds a fresh Application per test; lifecycle caches the first factory.
        resetAndroidViewModelFactory()
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("hyperpods_settings", 0).edit().clear().commit()
        grantPermissions()
        Fixture.nextScenario = Scenario()
    }

    @After fun reset() {
        HpControlBus.attach(null); RuntimeEnvironment.setFontScale(1f)
        resetAndroidViewModelFactory()
    }

    private fun resetAndroidViewModelFactory() {
        ViewModelProvider.AndroidViewModelFactory::class.java.getDeclaredField("sInstance")
            .apply { isAccessible = true }.set(null, null)
    }

    @Implements(BluetoothAdapter::class)
    class UnreadableBluetoothAdapter : ShadowBluetoothAdapter() {
        var failBondedRead = false
        var failEnabledRead = false
        @Implementation override fun getBondedDevices(): Set<BluetoothDevice>? {
            if (failBondedRead) throw IllegalStateException("Bluetooth list unavailable")
            return super.getBondedDevices()
        }
        @Implementation override fun isEnabled(): Boolean {
            if (failEnabledRead) throw IllegalStateException("Bluetooth state unavailable")
            return super.isEnabled()
        }
    }

    @Test @Config(shadows = [UnreadableBluetoothAdapter::class])
    fun unreadablePairedListCannotBecomeBluetoothOffInThePicker() =
        assertServiceSelectionNotReady(enabled = true, unreadableBonds = true, unreadableState = false)

    @Test @Config(shadows = [UnreadableBluetoothAdapter::class])
    fun unreadableBluetoothStateCannotBecomeBluetoothOffInThePicker() =
        assertServiceSelectionNotReady(enabled = true, unreadableBonds = false, unreadableState = true)

    @Test @Config(shadows = [UnreadableBluetoothAdapter::class])
    fun confirmedBluetoothOffStillExplainsHowToRestoreSelection() =
        assertServiceSelectionNotReady(enabled = false, unreadableBonds = false, unreadableState = false)

    private fun assertServiceSelectionNotReady(enabled: Boolean, unreadableBonds: Boolean, unreadableState: Boolean) {
        completeOnboarding()
        val scenario = Fixture.nextScenario
        scenario.snapshot = makeSnapshot(10, ADDRESS_A, false, "")
        val service = Robolectric.buildService(AirPodsControlService::class.java).get()
        val control = service.javaClass.getDeclaredField("binder").let {
            it.isAccessible = true; it.get(service) as IAirPodsControl
        }
        val adapter = service.getSystemService(BluetoothManager::class.java).adapter
        val bluetooth = Shadow.extract<UnreadableBluetoothAdapter>(adapter)
        bluetooth.setEnabled(enabled)
        bluetooth.setBondedDevices(setOf(adapter.getRemoteDevice(ADDRESS_B)))
        val results = java.util.concurrent.CopyOnWriteArrayList<Int>()
        scenario.request = { address ->
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken("me.hyperpods.bridge.IAirPodsControl")
                data.writeString(address)
                assertTrue(control.asBinder().transact(IBinder.FIRST_CALL_TRANSACTION + 77, data, reply, 0))
                reply.readException()
                reply.readInt().also(results::add)
            } finally { data.recycle(); reply.recycle() }
        }
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            openPicker(activity)
            bluetooth.failBondedRead = unreadableBonds
            bluetooth.failEnabledRead = unreadableState
            pickerRow(activity, ADDRESS_B).performClick()
            await { model(activity).requestError != null }

            assertEquals(listOf(AirPodsResult.ERR_NOT_READY), results)
            assertFalse("A rejected preflight must not start the backend", control.isBridgeStarted)
            assertFalse(model(activity).dispatchAccepted)
            assertFalse(model(activity).recovery.pending)
            val message = if (!enabled) R.string.connect_bluetooth_off else R.string.connection_service_title
            assertEquals(activity.getString(message), model(activity).requestError)
            assertMessage(activity, message)
            assertFalse(texts(activity).contains(activity.getString(R.string.paired_airpods_unsupported)))
            assertFalse(texts(activity).contains(activity.getString(R.string.paired_airpods_connected)))
            assertTrue("The failed choice remains retryable", pickerRow(activity, ADDRESS_B).isEnabled)
            refresh(activity)
            assertMessage(activity, message)
            assertEquals("Refreshing the result never resubmits a rejected choice", 1, results.size)
        } finally {
            bluetooth.failBondedRead = false
            bluetooth.failEnabledRead = false
            controller.close()
        }
    }

    @Test @Config(qualifiers = "en-rUS")
    fun unknownDeviceDoesNotClaimAProModelInEnglish() = assertGenericUnknownDevice()

    @Test @Config(qualifiers = "zh-rCN")
    fun unknownDeviceDoesNotClaimAProModelInChinese() = assertGenericUnknownDevice()

    private fun assertGenericUnknownDevice() {
        completeOnboarding()
        Fixture.nextScenario.snapshot = makeSnapshot(10, ADDRESS_A, false, "")
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            refresh(activity)
            val title = MainActivity::class.java.getDeclaredField("navTitle").apply { isAccessible = true }
                .get(activity) as TextView
            assertEquals("An unknown model must stay generic in the rendered home title", "AirPods", title.text.toString())
            val display = MainActivity::class.java.getDeclaredMethod("deviceDisplayName").apply { isAccessible = true }
                .invoke(activity)
            assertEquals("The same fallback is used when opening another page", "AirPods", display)
            assertEquals("The fallback must not initiate a connection", 0, Fixture.nextScenario.autoRequests)
        } finally { controller.close() }
    }

    @Test @Config(qualifiers = "zh-rCN")
    fun rejectedModelMessageRendersTheRealChineseUnsupportedString() =
        assertLocalizedUnsupportedRecovery("此设备不受支持，仅支持非 Max AirPods。")

    @Test @Config(qualifiers = "en-rUS")
    fun rejectedModelMessageRendersTheRealEnglishUnsupportedString() =
        assertLocalizedUnsupportedRecovery("This device is not supported. Choose AirPods other than Max.")

    private fun assertLocalizedUnsupportedRecovery(expected: String) {
        completeOnboarding()
        val scenario = Fixture.nextScenario
        scenario.bridgeStarted = true
        scenario.snapshot = makeSnapshot(11, ADDRESS_A, false, "", expected,
            AirPodsResult.ERR_UNSUPPORTED).copy(linkState = 1)
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            val surface = activity.findViewById<ConnectionRecoveryView>(R.id.connectionRecovery)
            assertEquals("the rejection text must be the real localized resource for this locale",
                expected, activity.getString(R.string.paired_airpods_unsupported))
            assertTrue("the recovery surface must render the real localized text",
                descendants(surface).filterIsInstance<TextView>().any { it.text.toString() == expected })
            val action = descendants(surface).filterIsInstance<android.widget.Button>().single {
                it.text.toString() == activity.getString(R.string.paired_airpods_title)
            }
            assertTrue("the recovery action keeps its localized business copy", action.performClick())
            await { descendants(page(activity)).any { it.tag == ADDRESS_B } }
            assertEquals("a confirmed rejection cannot be retried by ordinary discovery",
                0, scenario.autoRequests)
            assertNull("opening the picker does not resubmit anything", scenario.selected)
            assertTrue("the opened picker keeps its own localized business copy",
                texts(activity).contains(activity.getString(R.string.paired_airpods_help)))
        } finally { controller.close() }
    }

    @Test @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun rejectedCurrentModelOffersPairedSelectionInsteadOfAnIneffectiveRetry() {
        completeOnboarding()
        RuntimeEnvironment.setFontScale(1.8f)
        val scenario = Fixture.nextScenario
        scenario.bridgeStarted = true
        scenario.snapshot = makeSnapshot(11, ADDRESS_A, false, "", "不支持此型号：A2096",
            AirPodsResult.ERR_UNSUPPORTED).copy(linkState = 1)
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            val surface = activity.findViewById<ConnectionRecoveryView>(R.id.connectionRecovery)
            assertTrue(descendants(surface).filterIsInstance<TextView>().any {
                it.text.toString() == activity.getString(R.string.paired_airpods_unsupported)
            })
            val action = descendants(surface).filterIsInstance<android.widget.Button>().single {
                it.text.toString() == activity.getString(R.string.paired_airpods_title)
            }
            renderUnsupportedRecovery(surface)
            assertTrue(action.performClick())
            await { descendants(page(activity)).any { it.tag == ADDRESS_B } }
            assertEquals("A confirmed rejection cannot be retried by ordinary discovery", 0, scenario.autoRequests)
            assertNull("Opening the picker preserves the current target until a choice", scenario.selected)
            pickerRow(activity, ADDRESS_B).performClick()
            await { scenario.selected == ADDRESS_B && model(activity).dispatchAccepted }
            scenario.snapshot = makeSnapshot(12, ADDRESS_B, true)
            refresh(activity)
            assertMessage(activity, R.string.paired_airpods_connected)
            invoke(activity, "finishPageTransition")
            invoke(activity, "goBack")
            invoke(activity, "finishPageTransition")
            refresh(activity)
            assertEquals(View.GONE, activity.findViewById<View>(R.id.connectionRecovery).visibility)
        } finally { controller.close() }
    }

    @Test fun aCurrentRejectionEndsAnOrdinaryRequestAndShowsAnEffectiveNextAction() {
        completeOnboarding()
        val scenario = Fixture.nextScenario
        scenario.snapshot = makeSnapshot(10, ADDRESS_A, false, "")
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            invoke(activity, "reconnect")
            assertTrue(model(activity).recovery.pending)
            assertEquals(1, scenario.autoRequests)
            scenario.snapshot = makeSnapshot(11, ADDRESS_A, false, "", "不支持此型号：A2096",
                AirPodsResult.ERR_UNSUPPORTED)
            refresh(activity)
            assertFalse("An explicit device rejection ends the pending connection immediately",
                model(activity).recovery.pending)
            val action = descendants(activity.findViewById(R.id.connectionRecovery))
                .filterIsInstance<android.widget.Button>().single {
                    it.text.toString() == activity.getString(R.string.paired_airpods_title)
                }
            assertTrue(action.isEnabled)
            action.performClick()
            await { descendants(page(activity)).any { it.tag == ADDRESS_B } }
            assertEquals(1, scenario.autoRequests)
        } finally { controller.close() }
    }

    @Test fun diagnosticsCannotCallARejectedModelHealthyBluetoothStandby() {
        completeOnboarding()
        val scenario = Fixture.nextScenario
        scenario.bridgeStarted = true
        scenario.reportedLinkState = 1
        scenario.snapshot = makeSnapshot(11, ADDRESS_A, false, "", "不支持此型号：A2096",
            AirPodsResult.ERR_UNSUPPORTED).copy(linkState = 1)
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            activity.openPage("lab")
            invoke(activity, "finishPageTransition")
            val diagnostics = diagnosticsModel(activity)
            diagnostics.scan()
            await { diagnostics.report.scanned && !diagnostics.report.busy }
            val connection = diagnostics.report.items.single { it.kind == DiagnosticKind.CONNECTION }
            assertEquals(DiagnosticLevel.ISSUE, connection.level)
            assertEquals(R.string.paired_airpods_unsupported, connection.detail)
            val repair = descendants(page(activity)).filterIsInstance<android.widget.Button>()
                .single { it.text.toString() == activity.getString(R.string.diag_repair) }
            assertEquals(View.VISIBLE, repair.visibility)
            assertTrue(repair.isEnabled)
            repair.performClick()
            await { descendants(page(activity)).any { it.tag == ADDRESS_B } }
            assertEquals(0, scenario.autoRequests)
            assertNull(scenario.selected)
        } finally { controller.close() }
    }

    @Test fun diagnosticsStopsWaitingWhenTheCurrentModelIsRejected() {
        completeOnboarding()
        val scenario = Fixture.nextScenario
        scenario.bridgeStarted = true
        scenario.snapshot = makeSnapshot(10, ADDRESS_A, false, "")
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            activity.openPage("lab")
            invoke(activity, "finishPageTransition")
            val diagnostics = diagnosticsModel(activity)
            diagnostics.scan()
            await { diagnostics.report.scanned && !diagnostics.report.busy }
            val repair = descendants(page(activity)).filterIsInstance<android.widget.Button>()
                .single { it.text.toString() == activity.getString(R.string.diag_repair) }
            repair.performClick()
            assertEquals(1, scenario.autoRequests)
            assertTrue(diagnostics.report.busy && diagnostics.report.repairing)
            scenario.snapshot = makeSnapshot(11, ADDRESS_A, false, "", "不支持此型号：A2096",
                AirPodsResult.ERR_UNSUPPORTED)
            refresh(activity)
            await { !diagnostics.report.busy }
            assertEquals(activity.getString(R.string.paired_airpods_unsupported), diagnostics.report.notice)
            assertFalse(diagnostics.report.repairing)
            descendants(page(activity)).filterIsInstance<android.widget.Button>()
                .single { it.text.toString() == activity.getString(R.string.diag_repair) }.performClick()
            await { descendants(page(activity)).any { it.tag == ADDRESS_B } }
            assertEquals("Diagnostic recovery opens the effective selection entry", 1, scenario.autoRequests)
            assertNull(scenario.selected)
        } finally { controller.close() }
    }

    @Test fun anotherTargetsRejectionCannotCancelANewExplicitSelection() {
        completeOnboarding()
        val scenario = Fixture.nextScenario
        scenario.snapshot = makeSnapshot(11, ADDRESS_A, false, "", "不支持此型号：A2096",
            AirPodsResult.ERR_UNSUPPORTED)
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            openPicker(activity)
            pickerRow(activity, ADDRESS_B).performClick()
            await { model(activity).dispatchAccepted }
            refresh(activity)
            assertTrue("The old target's rejection does not settle B's pending verification",
                model(activity).recovery.pending)
            assertMessage(activity, R.string.paired_airpods_verifying)
            scenario.snapshot = makeSnapshot(12, ADDRESS_B, true)
            refresh(activity)
            assertMessage(activity, R.string.paired_airpods_connected)
            assertEquals(0, scenario.autoRequests)
        } finally { controller.close() }
    }

    @Test fun missingIdentityKeepsOrdinaryRetryWithoutCallingTheDeviceUnsupported() {
        completeOnboarding()
        val scenario = Fixture.nextScenario
        scenario.snapshot = makeSnapshot(11, ADDRESS_A, false, "", "未能确认型号",
            AirPodsResult.ERR_NOT_READY)
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            val surface = activity.findViewById<ConnectionRecoveryView>(R.id.connectionRecovery)
            assertFalse(descendants(surface).filterIsInstance<TextView>().any {
                it.text.toString() == activity.getString(R.string.paired_airpods_unsupported)
            })
            invoke(activity, "requestBluetoothPermissionOrOpenSettings")
            assertEquals(1, scenario.autoRequests)
            assertNull(scenario.selected)
            assertTrue(model(activity).recovery.pending)
        } finally { controller.close() }
    }

    @Test fun authorizingBluetoothAfterARejectionReturnsToSelectionInsteadOfDiscovery() {
        completeOnboarding()
        val scenario = Fixture.nextScenario
        scenario.snapshot = makeSnapshot(11, ADDRESS_A, false, "", "不支持此型号：A2096",
            AirPodsResult.ERR_UNSUPPORTED)
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(
                Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
            activity.getSharedPreferences("hyperpods_settings", 0).edit()
                .putBoolean("asked_bluetooth_permission", true).commit()
            refresh(activity)
            val action = descendants(activity.findViewById(R.id.connectionRecovery))
                .filterIsInstance<android.widget.Button>().single {
                    it.text.toString() == activity.getString(R.string.connection_permission_open_settings)
                }
            action.performClick()
            assertEquals(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                shadowOf(activity).nextStartedActivity.action)
            grantPermissions()
            invoke(activity, "onResume")
            await { descendants(page(activity)).any { it.tag == ADDRESS_B } }
            assertEquals(0, scenario.autoRequests)
            assertNull(scenario.selected)
        } finally { controller.close() }
    }

    @Test fun onboardingUsesTheSameRejectedDeviceRecoveryAction() {
        val scenario = Fixture.nextScenario
        scenario.snapshot = makeSnapshot(11, ADDRESS_A, false, "", "不支持此型号：A2096",
            AirPodsResult.ERR_UNSUPPORTED)
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            activity.openPage("onboarding")
            invoke(activity, "finishPageTransition")
            val detect = descendants(page(activity)).filterIsInstance<android.widget.Button>()
                .single { it.tag == "onboarding-primary" }
            assertEquals(activity.getString(R.string.setup_detect), detect.text.toString())
            assertTrue(detect.performClick())
            refresh(activity)
            val action = descendants(page(activity)).filterIsInstance<android.widget.Button>()
                .single { it.tag == "setup-fix-PAIRED_TARGET" }
            assertEquals(activity.getString(R.string.setup_pair), action.text.toString())
            assertTrue(action.isEnabled)
            assertEquals(0, scenario.autoRequests)
            assertTrue(action.performClick())
            await { descendants(page(activity)).any { it.tag == ADDRESS_B } }
            assertEquals(0, scenario.autoRequests)
            assertNull(scenario.selected)
        } finally { controller.close() }
    }

    private fun renderUnsupportedRecovery(surface: ConnectionRecoveryView) {
        surface.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        surface.layout(0, 0, 320, surface.measuredHeight)
        for (text in descendants(surface).filterIsInstance<TextView>()) {
            val layout = text.layout ?: continue
            for (line in 0 until layout.lineCount) {
                assertEquals("No ellipsis: ${text.text}", 0, layout.getEllipsisCount(line))
                assertTrue("No clipping: ${text.text}", layout.getLineMax(line) <=
                    text.width - text.compoundPaddingLeft - text.compoundPaddingRight + 1f)
            }
        }
        val folder = System.getenv("HP_RENDER_EVIDENCE_DIR")?.let { java.io.File(it).apply { mkdirs() } } ?: return
        val bitmap = android.graphics.Bitmap.createBitmap(surface.width, surface.height,
            android.graphics.Bitmap.Config.ARGB_8888)
        try {
            surface.draw(android.graphics.Canvas(bitmap))
            java.io.File(folder, "unsupported-recovery-320-large.png").outputStream().use {
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
        } finally { bitmap.recycle() }
    }

    @Test fun supersededSelectionExplainsTheChangedTargetAndKeepsThePickerUsable() {
        val scenario = Fixture.nextScenario
        scenario.request = { -11 }
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            openPicker(activity)
            pickerRow(activity, ADDRESS_A).performClick()
            await { model(activity).requestError != null }

            assertEquals("连接目标已更改，已取消此前请求。", model(activity).requestError)
            assertFalse(model(activity).dispatchAccepted)
            assertFalse(model(activity).recovery.pending)
            assertFalse(texts(activity).contains(activity.getString(R.string.connect_bluetooth_off)))
            assertTrue(pickerRow(activity, ADDRESS_B).isEnabled)

            scenario.request = { AirPodsResult.OK }
            pickerRow(activity, ADDRESS_B).performClick()
            await { scenario.selected == ADDRESS_B && model(activity).dispatchAccepted }
            scenario.snapshot = makeSnapshot(11, ADDRESS_B, true)
            refresh(activity)
            assertMessage(activity, R.string.paired_airpods_connected)
            assertEquals(0, scenario.autoRequests)
        } finally { controller.close() }
    }

    @Test @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun selectingAnUnpairedStaleCandidateKeepsOtherDevicesUsableAndExplainsRefresh() {
        val scenario = Fixture.nextScenario
        scenario.request = { address ->
            if (address == ADDRESS_B) AirPodsResult.ERR_NOT_CONNECTED else AirPodsResult.OK
        }
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            openPicker(activity)
            pickerRow(activity, ADDRESS_B).performClick()
            await { model(activity).requestError != null }

            renderPickerFeedback(activity, "stale-bond.png")
            assertMessage(activity, R.string.paired_airpods_invalid)
            assertFalse("A stale selected bond does not mean every AirPods has been unpaired",
                texts(activity).contains(activity.getString(R.string.connect_no_paired)))
            assertTrue("The other bonded candidate remains an effective recovery action",
                pickerRow(activity, ADDRESS_A).isEnabled)
            pickerRow(activity, ADDRESS_A).performClick()
            await { scenario.selected == ADDRESS_A && model(activity).dispatchAccepted }
            scenario.snapshot = makeSnapshot(11, ADDRESS_A, true)
            refresh(activity)
            assertMessage(activity, R.string.paired_airpods_connected)
            assertEquals(0, scenario.autoRequests)
        } finally { controller.close() }
    }

    @Test fun rejectedSelectionDoesNotHideTheStillConnectedFindCardAfterBack() {
        Fixture.nextScenario.request = { AirPodsResult.ERR_NOT_CONNECTED }
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            openPicker(activity)
            pickerRow(activity, ADDRESS_B).performClick()
            await { model(activity).requestError != null }
            assertMessage(activity, R.string.paired_airpods_invalid)
            invoke(activity, "finishPageTransition")
            activity.onBackPressedDispatcher.onBackPressed()
            invoke(activity, "finishPageTransition")
            activity.openPage("find")
            invoke(activity, "finishPageTransition")
            refresh(activity)
            assertTrue(page(activity).findViewById<View>(R.id.rowFindRight).isShown)
            assertFalse(model(activity).selectionReady(Fixture.nextScenario.snapshot))
        } finally { controller.close() }
    }

    @Test fun ordinaryDiscoveryWithoutBondsKeepsItsNoPairedDeviceAdvice() {
        completeOnboarding()
        val scenario = Fixture.nextScenario
        scenario.snapshot = makeSnapshot(10, "", false, "")
        scenario.automaticRequestResult = AirPodsResult.ERR_NOT_CONNECTED
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            invoke(activity, "reconnect")
            assertEquals(activity.getString(R.string.connect_no_paired), model(activity).requestError)
            assertEquals(1, scenario.autoRequests)
            assertNull(scenario.selected)
            assertFalse(model(activity).recovery.pending)
        } finally { controller.close() }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun connectionPageKeepsTheReadbackAndOneBatteryRow() {
        completeOnboarding()
        Fixture.nextScenario.apply {
            bridgeStarted = true
            automaticConnectionEnabled = true
            snapshot = makeSnapshot(10, ADDRESS_A, false, "").copy(booleanValues = mapOf(
                "enhancement_entitled" to false, "enhancements_paused" to false,
                "automatic_audio_return" to true))
        }
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            assertEquals("MiGo", activity.getString(R.string.app_name))
            activity.openPage("connect")
            invoke(activity, "finishPageTransition")
            shadowOf(Looper.getMainLooper()).idleFor(400, TimeUnit.MILLISECONDS)
            val root = activity.findViewById<View>(R.id.appRoot)
            val nav = root.findViewById<TextView>(R.id.tvNavTitle)
            assertEquals(activity.getString(R.string.product_connections_title), nav.text.toString())
            assertNull(ViewCompat.getStateDescription(nav))
            assertTrue(root.findViewById<View>(R.id.btnBack).isShown)
            assertTrue("连接与设备页不再展示多余的广播刷新电量条",
                descendants(page(activity)).filterIsInstance<BleObservationView>().isEmpty())
            val rows = descendants(page(activity)).filterIsInstance<IosRow>().filter { it.isShown }
            assertEquals(2, rows.size)
            assertTrue(descendants(rows.last()).filterIsInstance<IosSwitch>().single().isChecked)
            val policy = root.findViewById<AutomaticReturnView>(R.id.automaticReturnPolicy)
            val choices = descendants(policy).filterIsInstance<IosOptionRow>()
            assertEquals(listOf(false, true), choices.map { it.isSelected })
            assertTrue(choices.all { it.isShown && !it.isEnabled && !it.performClick() })
            val setup = descendants(policy).filterIsInstance<Button>().single()
            assertTrue(setup.isShown && setup.isEnabled)
            for (width in listOf(394, 320, 300)) {
                val height = 806
                root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                root.layout(0, 0, width, height)
                val labels = descendants(page(activity)).filterIsInstance<TextView>()
                    .filter { it.isShown && it.text.isNotBlank() }
                assertEquals(listOf(R.string.paired_airpods_title, R.string.row_auto_connect,
                    R.string.audio_return_policy_title, R.string.audio_return_manual,
                    R.string.audio_return_automatic, R.string.peer_audio_setup).map { activity.getString(it) },
                    labels.map { it.text.toString() })
                labels.forEach { label ->
                    assertEquals(label.text.toString(), 1, label.lineCount)
                    assertEquals(label.text.toString(), 0, label.layout.getEllipsisCount(0))
                }
                System.getenv("HP_RENDER_EVIDENCE_DIR")?.let { folder ->
                    val file = File(folder, "MiGo-connect-$width.png")
                    file.parentFile?.mkdirs()
                    assertFalse(file.exists())
                    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                    try {
                        root.draw(Canvas(bitmap))
                        file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                    } finally { bitmap.recycle() }
                }
            }
            var opened = false
            policy.onSetup = { opened = true }
            assertTrue(setup.performClick() && opened)
        } finally { controller.close() }
    }

    @Test fun unentitledControlStandbyKeepsLocalPreferenceAndPickerUsableWithoutHosts() {
        completeOnboarding()
        val scenario = Fixture.nextScenario
        scenario.bridgeStarted = true
        scenario.snapshot = makeSnapshot(10, ADDRESS_A, false, "").copy(
            linkState = 1, booleanValues = mapOf("enhancement_entitled" to false, "enhancements_paused" to false))
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            assertEquals(activity.getString(R.string.app_status_system_only),
                ViewCompat.getStateDescription(activity.findViewById(R.id.tvNavTitle)))
            activity.openPage("connect")
            invoke(activity, "finishPageTransition")
            shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
            val automatic = descendants(page(activity)).filterIsInstance<IosRow>().single { row ->
                descendants(row).filterIsInstance<TextView>().any {
                    it.text.toString() == activity.getString(R.string.row_auto_connect)
                }
            }
            assertTrue(automatic.isShown)
            assertTrue(automatic.isEnabled)
            automatic.performClick()
            awaitSwitchWriter()
            assertEquals(listOf(true), scenario.localPreferenceWrites)
            val choose = descendants(page(activity)).filterIsInstance<IosRow>().single { row ->
                descendants(row).filterIsInstance<TextView>().any {
                    it.text.toString() == activity.getString(R.string.paired_airpods_title)
                }
            }
            assertTrue(choose.isShown)
            assertTrue(choose.isEnabled)
            choose.performClick()
            await { descendants(page(activity)).any { it.tag == ADDRESS_B } }
            assertTrue(pickerRow(activity, ADDRESS_B).isEnabled)
            assertTrue(scenario.automaticConnectionEnabled)
            assertNull(scenario.selected)
            assertEquals(0, scenario.autoRequests)
        } finally { controller.close() }
    }

    @Test fun pausedEnhancementDoesNotBlockOldAirPodsSelectionOrInventListeningControls() {
        completeOnboarding()
        val scenario = Fixture.nextScenario
        scenario.snapshot = makeSnapshot(10, ADDRESS_A, true).copy(
            booleanValues = mapOf("enhancement_entitled" to true, "enhancements_paused" to true))
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            openPicker(activity)
            pickerRow(activity, ADDRESS_B).performClick()
            await { scenario.selected == ADDRESS_B && model(activity).dispatchAccepted }
            scenario.snapshot = makeSnapshot(11, ADDRESS_B, true, "A1523").copy(
                booleanValues = mapOf("enhancement_entitled" to true, "enhancements_paused" to true))
            refresh(activity)
            assertMessage(activity, R.string.paired_airpods_connected)
            invoke(activity, "finishPageTransition")
            invoke(activity, "goBack")
            invoke(activity, "finishPageTransition")
            refresh(activity)
            shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
            assertEquals(View.GONE, activity.findViewById<View>(R.id.connectionRecovery).visibility)
            assertEquals("Known AirPods 1 cannot acquire ANC merely because enhancement is entitled",
                View.GONE, activity.findViewById<View>(R.id.segNoise).visibility)
            assertEquals(0, scenario.autoRequests)
        } finally { controller.close() }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun homeBatteryLabelsFitWithoutExtraBleRefreshPanel() = homeBatteryReplay(390, 1f, "")

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun homeBatteryLabelsFitNarrowLargeText() = homeBatteryReplay(320, 1.8f, "-large")

    private fun homeBatteryReplay(width: Int, scale: Float, suffix: String) {
        RuntimeEnvironment.setFontScale(scale)
        completeOnboarding()
        val scenario = Fixture.nextScenario
        scenario.bridgeStarted = true
        val empty = displaySnapshot(10, ADDRESS_A, "办公室 AirPods", -1)
        scenario.snapshot = empty
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            shadowOf(Looper.getMainLooper()).idleFor(400, TimeUnit.MILLISECONDS)
            assertTrue("首页不再展示多余的广播刷新电量条",
                descendants(activity.findViewById(R.id.pageContainer)).filterIsInstance<BleObservationView>().isEmpty())
            fun capture(name: String) {
                val root = activity.findViewById<View>(R.id.appRoot)
                root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(844, View.MeasureSpec.EXACTLY))
                root.layout(0, 0, width, 844)
                System.getenv("HP_RENDER_EVIDENCE_DIR")?.let { folder ->
                    val file = File(folder, "home-care-$name$suffix.png")
                    file.parentFile?.mkdirs()
                    assertFalse(file.exists())
                    val bitmap = Bitmap.createBitmap(width, 844, Bitmap.Config.ARGB_8888)
                    try {
                        root.draw(Canvas(bitmap))
                        file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                    } finally { bitmap.recycle() }
                }
            }
            capture("missing")
            scenario.snapshot = displaySnapshot(10, ADDRESS_A, "办公室 AirPods", 100)
            invoke(activity, "refreshHeader")
            assertEquals("100%", activity.findViewById<TextView>(R.id.tvBatteryLeft).text.toString())
            val current = displaySnapshot(11, ADDRESS_B, "旅行 AirPods", 86)
            scenario.snapshot = current.copy(intValues = current.intValues + ("battery_right" to 63))
            invoke(activity, "refreshHeader")
            assertEquals("旅行 AirPods", activity.findViewById<TextView>(R.id.tvNavTitle).text.toString())
            assertEquals("86%", activity.findViewById<TextView>(R.id.tvBatteryLeft).text.toString())
            assertEquals("63%", activity.findViewById<TextView>(R.id.tvBatteryRight).text.toString())
            capture("read")
            for (id in listOf(R.id.tvBatteryLeft, R.id.tvBatteryRight, R.id.tvBatteryCase)) {
                val label = activity.findViewById<TextView>(id)
                val text = label.layout
                assertEquals(0, label.scrollX)
                assertEquals(1, label.lineCount)
                assertTrue("Leading battery digits clipped", text.getLineLeft(0) >= 0)
                assertTrue("Trailing battery digits clipped", text.getLineRight(0) <= label.width + 1)
            }
            assertEquals(0, scenario.autoRequests)
            assertNull(scenario.selected)
        } finally { controller.close() }
    }

    @Test fun soundPageShowsRealSwitchesWithoutUnknownDashHint() {
        completeOnboarding()
        val scenario = Fixture.nextScenario
        val empty = displaySnapshot(10, ADDRESS_A, "办公室 AirPods", 80)
        scenario.snapshot = empty
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            activity.openPage("sounds")
            fun settle() {
                refresh(activity)
                shadowOf(Looper.getMainLooper()).idleFor(400, TimeUnit.MILLISECONDS)
            }
            settle()
            val page = page(activity)
            assertTrue("音频与路径页不再显示“—表示开关状态未知”小字",
                descendants(page).filterIsInstance<TextView>()
                    .none { it.isShown && it.text.toString() == activity.getString(R.string.sound_settings_pending) })
            val earRow = descendants(page).filterIsInstance<IosRow>().single { it.rowFeatureName() == "ear_detection" }
            assertTrue(earRow.isShown && earRow.isEnabled)
            val sw = descendants(earRow).filterIsInstance<IosSwitch>().single()
            assertTrue("自动人耳检测保持真实开关可见", sw.isShown)
            assertTrue("默认保持开启态", sw.isChecked)
        } finally { controller.close() }
    }

    @Test fun oneHeaderRefreshKeepsTheNameAndBatteryFromTheSameDeviceObservation() {
        completeOnboarding()
        val scenario = Fixture.nextScenario
        val first = displaySnapshot(10, ADDRESS_A, "办公室 AirPods", 41)
        val replacement = displaySnapshot(11, ADDRESS_B, "旅行 AirPods", 86)
        scenario.snapshot = first
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
            var reads = 0
            scenario.readSnapshot = {
                if (reads++ == 0) first else replacement
            }

            invoke(activity, "refreshHeader")

            assertEquals("办公室 AirPods", activity.findViewById<TextView>(R.id.tvNavTitle).text.toString())
            assertEquals("One render cannot put B's battery beneath A's name", "41%",
                activity.findViewById<TextView>(R.id.tvBatteryLeft).text.toString())
            assertEquals("Identity, readiness and battery share one immutable observation", 1, reads)
        } finally { scenario.readSnapshot = null; controller.close() }
    }

    @Test fun aNewHeaderSnapshotCannotInheritThePreviousConnectionCachesReadyLabel() {
        completeOnboarding()
        val scenario = Fixture.nextScenario
        scenario.snapshot = displaySnapshot(10, ADDRESS_A, "办公室 AirPods", 41)
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
            HpControlBus.invalidateConnectionRead()
            assertTrue(HpControlBus.isConnected)
            scenario.snapshot = scenario.snapshot!!.copy(connected = false, linkState = 2)

            // BLE observation calls this directly, before the 120ms cache expires.
            invoke(activity, "refreshHeader")

            assertNotEquals("The new observation withdrew control readiness",
                activity.getString(R.string.product_control_ready),
                ViewCompat.getStateDescription(activity.findViewById(R.id.tvNavTitle)))
            assertEquals("—", activity.findViewById<TextView>(R.id.tvBatteryLeft).text.toString())
        } finally { controller.close() }
    }

    @Test fun aSystemOnlyObservationKeepsAudioConnectionSeparateFromControlReadiness() {
        completeOnboarding()
        val scenario = Fixture.nextScenario
        scenario.bridgeStarted = true
        scenario.snapshot = displaySnapshot(10, ADDRESS_A, "办公室 AirPods", 41)
            .copy(connected = false, linkState = 1)
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            invoke(activity, "refreshHeader")
            assertEquals(activity.getString(R.string.app_status_system_only),
                ViewCompat.getStateDescription(activity.findViewById(R.id.tvNavTitle)))
            assertEquals("—", activity.findViewById<TextView>(R.id.tvBatteryLeft).text.toString())
        } finally { controller.close() }
    }

    @Test fun aPickerWithoutALocalRequestFollowsAnotherClientsCurrentDevice() {
        val scenario = Fixture.nextScenario
        scenario.candidates = {
            listOf(PairedAirPodsDevice("办公室 AirPods", ADDRESS_A, "A3049", current = true),
                PairedAirPodsDevice("旅行 AirPods", ADDRESS_B, "A3049"))
        }
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            openPicker(activity)
            assertTrue(pickerRow(activity, ADDRESS_A).isSelected)
            assertNull(model(activity).requestAddress)

            scenario.snapshot = makeSnapshot(11, ADDRESS_B, true)
            refresh(activity)

            assertFalse("The old device must lose its current-connection badge", pickerRow(activity, ADDRESS_A).isSelected)
            assertTrue("An external client can change the current device", pickerRow(activity, ADDRESS_B).isSelected)
            assertTrue(pickerRow(activity, ADDRESS_B).contentDescription.contains(activity.getString(R.string.paired_device_current)))
            assertNull(model(activity).requestAddress)
            assertEquals(0, scenario.autoRequests)
        } finally { controller.close() }
    }

    @Test fun disconnectedPickerRowsKeepHistoricalVerificationWithoutClaimingACurrentConnection() {
        val scenario = Fixture.nextScenario
        scenario.candidates = {
            listOf(PairedAirPodsDevice("办公室 AirPods", ADDRESS_A, "A3049", current = true),
                PairedAirPodsDevice("旅行 AirPods", ADDRESS_B))
        }
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            openPicker(activity)
            scenario.snapshot = makeSnapshot(11, ADDRESS_A, false, "")

            refresh(activity)

            val row = pickerRow(activity, ADDRESS_A)
            assertFalse(row.isSelected)
            assertTrue("Losing control does not erase historical supported identity",
                row.contentDescription.contains(activity.getString(R.string.paired_device_verified)))
            assertFalse(row.contentDescription.contains(activity.getString(R.string.paired_device_current)))
        } finally { controller.close() }
    }

    @Test fun aListResultCapturedForThePreviousDeviceCannotRestoreItsCurrentBadge() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val scenario = Fixture.nextScenario
        scenario.candidates = {
            entered.countDown()
            check(release.await(3, TimeUnit.SECONDS))
            listOf(PairedAirPodsDevice("办公室 AirPods", ADDRESS_A, "A3049", current = true),
                PairedAirPodsDevice("旅行 AirPods", ADDRESS_B, "A3049"))
        }
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            invoke(activity, "openPairedAirPods")
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            scenario.snapshot = makeSnapshot(11, ADDRESS_B, true)
            refresh(activity)
            release.countDown()
            await { descendants(page(activity)).any { it.tag == ADDRESS_B } }

            assertFalse(pickerRow(activity, ADDRESS_A).isSelected)
            assertTrue(pickerRow(activity, ADDRESS_B).isSelected)
            assertEquals(0, scenario.autoRequests)
        } finally { release.countDown(); controller.close() }
    }

    @Test fun duplicateConnectionObservationsDoNotReplaceThePickerRows() {
        val scenario = Fixture.nextScenario
        scenario.candidates = {
            listOf(PairedAirPodsDevice("办公室 AirPods", ADDRESS_A, "A3049", current = true),
                PairedAirPodsDevice("旅行 AirPods", ADDRESS_B, "A3049"))
        }
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            openPicker(activity)
            val original = pickerRow(activity, ADDRESS_A)
            refresh(activity)
            refresh(activity)
            assertSame("Duplicate events preserve the same focused row", original, pickerRow(activity, ADDRESS_A))
        } finally { controller.close() }
    }

    @Test fun aListCompletingAfterStopDefersItsConnectionReadUntilThePageReturns() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val scenario = Fixture.nextScenario
        scenario.candidates = {
            entered.countDown()
            check(release.await(3, TimeUnit.SECONDS))
            listOf(PairedAirPodsDevice("办公室 AirPods", ADDRESS_A, "A3049", current = true),
                PairedAirPodsDevice("旅行 AirPods", ADDRESS_B, "A3049"))
        }
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            invoke(activity, "openPairedAirPods")
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            controller.pause().stop()
            var reads = 0
            scenario.snapshot = makeSnapshot(11, ADDRESS_B, true)
            scenario.readSnapshot = { reads++; scenario.snapshot }
            release.countDown()
            await { descendants(page(activity)).any { it.tag == ADDRESS_B } }
            assertEquals("An offscreen list completion cannot restart Binder observation", 0, reads)

            controller.start().resume()

            assertFalse(pickerRow(activity, ADDRESS_A).isSelected)
            assertTrue(pickerRow(activity, ADDRESS_B).isSelected)
        } finally { release.countDown(); scenario.readSnapshot = null; controller.close() }
    }

    @Test fun sameAddressRequiresAcceptedRequestAndFreshSupportedReadySession() {
        val release = CountDownLatch(1)
        val scenario = Fixture.nextScenario
        scenario.request = { release.await(3, TimeUnit.SECONDS); AirPodsResult.OK }
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            openPicker(activity)
            select(activity, ADDRESS_A)
            await { scenario.selected != null }
            refresh(activity)
            assertTrue(model(activity).recovery.pending)
            assertFalse(model(activity).selectionReady(scenario.snapshot))
            assertMessage(activity, R.string.paired_airpods_verifying)
            release.countDown()
            await { model(activity).dispatchAccepted }
            refresh(activity)
            assertTrue("The previous same-address session cannot complete verification", model(activity).recovery.pending)
            scenario.snapshot = makeSnapshot(11, ADDRESS_A, false, "A3049")
            refresh(activity)
            assertTrue("Model before handshake still waits", model(activity).recovery.pending)
            scenario.snapshot = makeSnapshot(11, ADDRESS_A, true, "unknown")
            refresh(activity)
            assertTrue("Readiness without supported identity still waits", model(activity).recovery.pending)
            scenario.snapshot = makeSnapshot(11, ADDRESS_A, false, "")
            refresh(activity)
            assertTrue("Handshake before model still waits", model(activity).recovery.pending)
            scenario.snapshot = makeSnapshot(11, ADDRESS_A, true)
            refresh(activity)
            assertFalse(model(activity).recovery.pending)
            assertMessage(activity, R.string.paired_airpods_connected)
            assertEquals(0, scenario.autoRequests)
        } finally { release.countDown(); controller.close() }
    }

    @Test fun lateDispatchResultSurvivesActivityRecreationWithoutResending() {
        val release = CountDownLatch(1)
        val scenario = Fixture.nextScenario
        var requests = 0
        scenario.request = { requests++; release.await(3, TimeUnit.SECONDS); AirPodsResult.OK }
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val original = controller.get()
            openPicker(original)
            select(original, ADDRESS_A)
            await { requests == 1 }
            val retained = model(original)
            val deadline = SystemClock.elapsedRealtime() + retained.recovery.remainingMs(SystemClock.elapsedRealtime())!!
            controller.recreate()
            val recreated = controller.get()
            assertSame(retained, model(recreated))
            release.countDown()
            await { retained.dispatchAccepted }
            assertEquals(1, requests)
            assertEquals(deadline, SystemClock.elapsedRealtime() + retained.recovery.remainingMs(SystemClock.elapsedRealtime())!!)
            scenario.snapshot = makeSnapshot(11, ADDRESS_A, true)
            refresh(recreated)
            assertFalse(retained.recovery.pending)
            await { texts(recreated).contains(recreated.getString(R.string.paired_airpods_connected)) }
        } finally { release.countDown(); controller.close() }
    }

    @Test fun slowSocketAndLateIdentityRemainPendingUntilTheSupportedSessionIsReady() {
        val scenario = Fixture.nextScenario
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            openPicker(activity)
            select(activity, ADDRESS_A)
            await { model(activity).dispatchAccepted }
            // Socket opens at 10s, INFORMATION follows 15.545s later.
            scenario.snapshot = makeSnapshot(11, ADDRESS_A, false, "")
            shadowOf(Looper.getMainLooper()).idleFor(21, TimeUnit.SECONDS)
            refresh(activity)
            assertTrue("Identification is still within the allowed socket + identity budget", model(activity).recovery.pending)
            assertMessage(activity, R.string.paired_airpods_verifying)
            shadowOf(Looper.getMainLooper()).idleFor(5, TimeUnit.SECONDS)
            scenario.snapshot = makeSnapshot(11, ADDRESS_A, true)
            refresh(activity)
            assertFalse(model(activity).recovery.pending)
            assertNull(model(activity).requestError)
            assertMessage(activity, R.string.paired_airpods_connected)
            assertEquals(0, scenario.autoRequests)
        } finally { controller.close() }
    }

    @Test fun selectionStillExpiresAtTheCombinedSocketAndIdentityBound() {
        val scenario = Fixture.nextScenario
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            openPicker(activity)
            select(activity, ADDRESS_A)
            await { model(activity).dispatchAccepted }
            scenario.snapshot = makeSnapshot(11, ADDRESS_A, false, "")
            val remaining = model(activity).recovery.remainingMs(SystemClock.elapsedRealtime())!!
            assertTrue("Selection must cover the complete 32s attempt", remaining > 31_000L)
            shadowOf(Looper.getMainLooper()).idleFor(remaining - 1, TimeUnit.MILLISECONDS)
            assertTrue(model(activity).recovery.pending)
            shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.MILLISECONDS)
            assertFalse(model(activity).recovery.pending)
            assertMessage(activity, R.string.paired_airpods_unconfirmed)
            assertEquals(0, scenario.autoRequests)
        } finally { controller.close() }
    }

    @Test fun supersededDispatchCannotRejectOrCompleteNewerSelection() {
        val release = CountDownLatch(1)
        val scenario = Fixture.nextScenario
        scenario.request = { address ->
            if (address == ADDRESS_A) {
                release.await(3, TimeUnit.SECONDS)
                AirPodsResult.ERR_UNSUPPORTED
            } else {
                scenario.snapshot = makeSnapshot(12, ADDRESS_B, true)
                AirPodsResult.OK
            }
        }
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            openPicker(activity)
            select(activity, ADDRESS_A)
            await { scenario.selected == ADDRESS_A }
            shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.SECONDS)
            assertFalse(model(activity).recovery.pending)
            select(activity, ADDRESS_B)
            release.countDown()
            await { scenario.selected == ADDRESS_B && model(activity).dispatchAccepted }
            refresh(activity)
            assertNull(model(activity).requestError)
            assertFalse(model(activity).recovery.pending)
            assertMessage(activity, R.string.paired_airpods_connected)
        } finally { release.countDown(); controller.close() }
    }

    @Test fun absentOrMalformedBaselineNeverReusesOldReadiness() {
        for (malformed in listOf(false, true)) {
            val scenario = Scenario().apply { snapshot = null; this.malformed = malformed }
            Fixture.nextScenario = scenario
            val controller = Robolectric.buildActivity(Fixture::class.java).setup()
            try {
                val activity = controller.get()
                openPicker(activity)
                select(activity, ADDRESS_A)
                await { model(activity).dispatchAccepted }
                scenario.malformed = false
                scenario.snapshot = makeSnapshot(11, ADDRESS_A, true)
                refresh(activity)
                assertTrue(model(activity).recovery.pending)
                assertMessage(activity, R.string.paired_airpods_verifying)
                shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.SECONDS)
                assertFalse(model(activity).recovery.pending)
                assertMessage(activity, R.string.paired_airpods_unconfirmed)
            } finally { controller.close() }
        }
    }

    @Test fun rejectionStatusBelongsOnlyToTheSelectedNewSession() {
        val scenario = Fixture.nextScenario
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            openPicker(activity)
            select(activity, ADDRESS_B)
            await { model(activity).dispatchAccepted }
            scenario.snapshot = makeSnapshot(11, ADDRESS_A, false, "", "另一个设备的拒绝信息", AirPodsResult.ERR_UNSUPPORTED)
            refresh(activity)
            assertTrue(model(activity).recovery.pending)
            assertMessage(activity, R.string.paired_airpods_verifying)
            scenario.snapshot = makeSnapshot(12, ADDRESS_B, false, "", "不支持此型号：A2096", AirPodsResult.ERR_UNSUPPORTED)
            refresh(activity)
            assertFalse(model(activity).recovery.pending)
            assertTrue(texts(activity).contains("不支持此型号：A2096"))
            assertEquals(0, scenario.autoRequests)
        } finally { controller.close() }
    }

    @Test fun identityTimeoutStopsWaitingWithItsReasonAndDoesNotRetry() {
        val scenario = Fixture.nextScenario
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            openPicker(activity)
            select(activity, ADDRESS_A)
            await { model(activity).dispatchAccepted }
            scenario.snapshot = makeSnapshot(11, ADDRESS_A, false, "", "未能确认型号", AirPodsResult.ERR_NOT_READY)
            refresh(activity)
            assertFalse(model(activity).recovery.pending)
            assertTrue(texts(activity).contains("未能确认型号"))
            shadowOf(Looper.getMainLooper()).idleFor(21, TimeUnit.SECONDS)
            assertEquals(0, scenario.autoRequests)
            assertEquals(ADDRESS_A, scenario.selected)
        } finally { controller.close() }
    }

    @Test fun automaticIdentityRecoveryClearsTheSelectedDevicesOldFailure() {
        val scenario = Fixture.nextScenario
        RuntimeEnvironment.getApplication().getSharedPreferences("hyperpods_settings", 0).edit()
            .putInt(OnboardingProgress.KEY, OnboardingProgress.COMPLETE).commit()
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            openPicker(activity)
            select(activity, ADDRESS_A)
            await { model(activity).dispatchAccepted }
            scenario.snapshot = makeSnapshot(11, ADDRESS_A, false, "", "未能确认型号", AirPodsResult.ERR_NOT_READY)
            refresh(activity)
            assertEquals("未能确认型号", model(activity).requestError)
            // Neither a different target nor the original ready session completes this request.
            for (snapshot in listOf(makeSnapshot(12, ADDRESS_B, true), makeSnapshot(10, ADDRESS_A, true))) {
                scenario.snapshot = snapshot
                refresh(activity)
                assertEquals("未能确认型号", model(activity).requestError)
            }
            scenario.snapshot = makeSnapshot(13, ADDRESS_A, true)
            refresh(activity)
            assertNull(model(activity).requestError)
            assertFalse(model(activity).recovery.pending)
            assertMessage(activity, R.string.paired_airpods_connected)
            invoke(activity, "finishPageTransition")
            invoke(activity, "goBack")
            invoke(activity, "finishPageTransition")
            refresh(activity)
            assertEquals(View.GONE, activity.findViewById<View>(R.id.connectionRecovery).visibility)
            assertEquals(0, scenario.autoRequests)
            assertEquals(ADDRESS_A, scenario.selected)
        } finally { controller.close() }
    }

    @Test fun rejectedDispatchCannotBeClearedByAnUnrelatedSuccessfulConnection() {
        val scenario = Fixture.nextScenario
        scenario.request = { AirPodsResult.ERR_UNSUPPORTED }
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            openPicker(activity)
            select(activity, ADDRESS_A)
            await { model(activity).requestError != null }
            val error = model(activity).requestError
            scenario.snapshot = makeSnapshot(12, ADDRESS_A, true)
            refresh(activity)
            assertFalse(model(activity).dispatchAccepted)
            assertEquals(error, model(activity).requestError)
            assertTrue(texts(activity).contains(error))
            assertEquals(0, scenario.autoRequests)
        } finally { controller.close() }
    }

    @Test fun returningToACompletedPickerFollowsTheOtherWindowsNewConnection() {
        val scenario = Fixture.nextScenario
        RuntimeEnvironment.getApplication().getSharedPreferences("hyperpods_settings", 0).edit()
            .putInt(OnboardingProgress.KEY, OnboardingProgress.COMPLETE).commit()
        val first = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = first.get()
            openPicker(activity)
            select(activity, ADDRESS_A)
            await { model(activity).dispatchAccepted }
            scenario.snapshot = makeSnapshot(11, ADDRESS_A, true)
            refresh(activity)
            assertMessage(activity, R.string.paired_airpods_connected)
            invoke(activity, "finishPageTransition")
            invoke(activity, "goBack")
            invoke(activity, "finishPageTransition")
            first.pause().stop()

            val second = Robolectric.buildActivity(Fixture::class.java).setup()
            try {
                openPicker(second.get())
                select(second.get(), ADDRESS_B)
                await { scenario.selected == ADDRESS_B && model(second.get()).dispatchAccepted }
                scenario.snapshot = makeSnapshot(12, ADDRESS_B, true)
                refresh(second.get())
                assertMessage(second.get(), R.string.paired_airpods_connected)
            } finally { second.close() }

            first.start().resume()
            refresh(activity)
            assertEquals("A completed old selection cannot manufacture a recovery card for the live device",
                View.GONE, activity.findViewById<View>(R.id.connectionRecovery).visibility)
            val target = MainActivity::class.java.getDeclaredMethod("observationTarget").apply {
                isAccessible = true
            }.invoke(activity)
            assertEquals("Battery observation must follow the active device after the old intent completes",
                ADDRESS_B, target)
            assertNull(model(activity).requestAddress)
            assertEquals(0, scenario.autoRequests)
        } finally { first.close() }
    }

    @Test @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun disconnectingAfterSuccessfulSelectionDoesNotBecomeAModelVerificationFailure() {
        val scenario = Fixture.nextScenario
        scenario.candidates = {
            listOf(PairedAirPodsDevice("旅行耳机", ADDRESS_A, "A3049"),
                PairedAirPodsDevice("旅行耳机", ADDRESS_B))
        }
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            openPicker(activity)
            select(activity, ADDRESS_A)
            await { model(activity).dispatchAccepted }
            scenario.snapshot = makeSnapshot(11, ADDRESS_A, true)
            refresh(activity)
            assertMessage(activity, R.string.paired_airpods_connected)
            scenario.snapshot = makeSnapshot(12, ADDRESS_A, false, "")

            refresh(activity)
            await { !texts(activity).contains(activity.getString(R.string.paired_airpods_loading)) }
            renderPickerFeedback(activity)
            assertFalse("Losing a connection does not invalidate a model that was already verified",
                texts(activity).contains(activity.getString(R.string.paired_airpods_unconfirmed)))
            await { texts(activity).contains(activity.getString(R.string.paired_airpods_select)) }

            assertNull("A completed request no longer owns this disconnected session", model(activity).requestAddress)
            assertFalse(texts(activity).contains(activity.getString(R.string.paired_airpods_connected)))
            assertEquals(0, scenario.autoRequests)
        } finally { controller.close() }
    }

    private fun renderPickerFeedback(activity: MainActivity, filename: String = "selection-disconnected.png") {
        val panel = descendants(page(activity)).filterIsInstance<PairedAirPodsView>().single()
        panel.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        panel.layout(0, 0, 400, panel.measuredHeight)
        val bitmap = android.graphics.Bitmap.createBitmap(panel.width, panel.height,
            android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)
        canvas.drawColor(activity.getColor(R.color.hp_grouped_bg))
        panel.draw(canvas)
        val output = java.io.File(System.getProperty("hp.connection.artifacts",
            "build/reports/ui-render/paired-usability"), filename)
        output.parentFile.mkdirs()
        output.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    @Test fun completedSelectionDoesNotOwnAnotherTargetsPendingIdentity() {
        val scenario = Fixture.nextScenario
        RuntimeEnvironment.getApplication().getSharedPreferences("hyperpods_settings", 0).edit()
            .putInt(OnboardingProgress.KEY, OnboardingProgress.COMPLETE).commit()
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            openPicker(activity)
            select(activity, ADDRESS_A)
            await { model(activity).dispatchAccepted }
            scenario.snapshot = makeSnapshot(11, ADDRESS_A, true)
            refresh(activity)
            assertFalse(model(activity).recovery.pending)
            controller.pause().stop()
            // Another legitimate client selected B while this page was hidden.
            scenario.snapshot = makeSnapshot(12, ADDRESS_B, false, "")
            controller.start().resume()
            refresh(activity)
            assertNull("The old successful request must stop pinning observation to A", model(activity).requestAddress)
            assertNull(model(activity).requestError)
            await { texts(activity).contains(activity.getString(R.string.paired_airpods_select)) }
            assertFalse("The picker cannot keep A's success while B has not confirmed its identity",
                texts(activity).contains(activity.getString(R.string.paired_airpods_connected)))
            assertEquals(0, scenario.autoRequests)
        } finally { controller.close() }
    }

    @Test fun timedOutSelectionWaitingBehindAListReadNeverDispatchesLater() {
        val release = CountDownLatch(1)
        Fixture.nextScenario.candidates = { release.await(3, TimeUnit.SECONDS); emptyList() }
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            invoke(activity, "openPairedAirPods")
            select(activity, ADDRESS_A)
            shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.SECONDS)
            assertFalse(model(activity).recovery.pending)
            release.countDown()
            await { texts(activity).contains(activity.getString(R.string.paired_airpods_unconfirmed)) }
            assertNull(Fixture.nextScenario.selected)
            assertEquals(0, Fixture.nextScenario.autoRequests)
        } finally { release.countDown(); controller.close() }
    }

    @Test fun revokedPickerAccessRetiresQueuedSelectionEvenWhenGrantedBeforeTheQueueRuns() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val scenario = Fixture.nextScenario
        scenario.candidates = { started.countDown(); release.await(3, TimeUnit.SECONDS); emptyList() }
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            invoke(activity, "openPairedAirPods")
            await { started.count == 0L }
            select(activity, ADDRESS_B)
            assertTrue(model(activity).recovery.pending)
            shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(
                Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
            refresh(activity)
            assertNull(model(activity).requestAddress)
            assertFalse(model(activity).recovery.pending)
            scenario.candidates = { listOf(PairedAirPodsDevice("重选耳机", ADDRESS_B)) }
            grantPermissions()
            invoke(activity, "onResume")
            release.countDown()
            await { texts(activity).contains("重选耳机") }
            assertNull(scenario.selected)
            assertEquals(0, scenario.autoRequests)
        } finally { release.countDown(); controller.close() }
    }

    @Test fun revokedPickerActionOpensAppSettingsOnceAndRequiresANewSelection() {
        val scenario = Fixture.nextScenario
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            openPicker(activity)
            activity.getSharedPreferences("hyperpods_settings", 0).edit()
                .putBoolean("asked_bluetooth_permission", true).commit()
            shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(
                Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
            refresh(activity)
            val button = descendants(page(activity)).filterIsInstance<IosOptionRow>().single {
                it.contentDescription == activity.getString(R.string.connection_permission_open_settings)
            }
            assertTrue(button.performClick())
            assertEquals(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                shadowOf(activity).nextStartedActivity.action)
            grantPermissions()
            invoke(activity, "onResume")
            await { descendants(page(activity)).any { it.tag == ADDRESS_B } }
            assertMessage(activity, R.string.paired_airpods_refresh)
            assertNull(shadowOf(activity).nextStartedActivity)
            assertNull(scenario.selected)
            assertEquals(0, scenario.autoRequests)
            assertTrue(pickerRow(activity, ADDRESS_B).performClick())
            await { scenario.selected == ADDRESS_B }
        } finally { controller.close() }
    }

    @Test fun permissionLossReturnsToPickerWithoutAutomaticDiscovery() {
        val scenario = Fixture.nextScenario
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            openPicker(activity)
            shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(
                Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
            select(activity, ADDRESS_B)
            assertNull(scenario.selected)
            assertEquals(0, scenario.autoRequests)
            grantPermissions()
            invoke(activity, "onResume")
            await { descendants(page(activity)).any { it.tag == ADDRESS_B } }
            assertNull(scenario.selected)
            assertEquals(0, scenario.autoRequests)
            select(activity, ADDRESS_B)
            await { scenario.selected == ADDRESS_B }
        } finally { controller.close() }
    }

    @Test fun failedReadShowsRecoveryWithoutExposingRawErrorsOrClaimingNoBonds() {
        val scenario = Fixture.nextScenario
        scenario.candidates = { error("internal diagnostic text") }
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            invoke(activity, "openPairedAirPods")
            await { texts(activity).contains(activity.getString(R.string.paired_airpods_read_failed)) }
            assertFalse(texts(activity).contains(activity.getString(R.string.paired_airpods_empty)))
            assertFalse(texts(activity).any { it.contains("internal diagnostic text") })
            scenario.candidates = { listOf(PairedAirPodsDevice("旅行耳机", ADDRESS_B)) }
            assertTrue(descendants(page(activity)).filterIsInstance<IosOptionRow>().single {
                it.contentDescription == activity.getString(R.string.paired_airpods_refresh)
            }.performClick())
            await { texts(activity).contains("旅行耳机") }
            assertNull(scenario.selected)
            assertEquals(0, scenario.autoRequests)
        } finally { controller.close() }
    }

    @Test fun emptyAndStaleListsCannotSelectADeviceOrClearLoadingEarly() {
        val first = CountDownLatch(1)
        val second = CountDownLatch(1)
        var loads = 0
        Fixture.nextScenario.candidates = {
            if (++loads == 1) {
                first.await(3, TimeUnit.SECONDS)
                listOf(PairedAirPodsDevice("过期列表", ADDRESS_A))
            } else { second.await(3, TimeUnit.SECONDS); emptyList() }
        }
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            invoke(activity, "openPairedAirPods")
            await { loads == 1 }
            val panel = descendants(page(activity)).filterIsInstance<PairedAirPodsView>().single()
            MainActivity::class.java.getDeclaredMethod("loadPairedAirPods", PairedAirPodsView::class.java).apply {
                isAccessible = true; invoke(activity, panel)
            }
            refresh(activity)
            assertMessage(activity, R.string.paired_airpods_loading)
            assertFalse(descendants(panel).filterIsInstance<IosOptionRow>().first().isEnabled)
            first.countDown()
            await { loads == 2 }
            assertFalse(descendants(panel).any { it.tag == ADDRESS_A })
            assertMessage(activity, R.string.paired_airpods_loading)
            second.countDown()
            await { texts(activity).contains(activity.getString(R.string.paired_airpods_empty)) }
            assertNull(Fixture.nextScenario.selected)
        } finally { first.countDown(); second.countDown(); controller.close() }
    }

    @Test fun queuedReadsForAbandonedPickersAreSkippedBeforeTheLatestPickerLoads() {
        completeOnboarding()
        val release = CountDownLatch(1)
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val scenario = Fixture.nextScenario
        scenario.candidates = {
            if (reads.incrementAndGet() == 1) release.await(10, TimeUnit.SECONDS)
            listOf(PairedAirPodsDevice("当前列表", ADDRESS_A), PairedAirPodsDevice("最新候选", ADDRESS_B))
        }
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            invoke(activity, "openPairedAirPods")
            await { reads.get() == 1 }
            repeat(3) {
                invoke(activity, "finishPageTransition")
                activity.onBackPressedDispatcher.onBackPressed()
                invoke(activity, "finishPageTransition")
                assertTrue(descendants(page(activity)).any { it.id == R.id.homeHeader })
                invoke(activity, "openPairedAirPods")
            }
            assertMessage(activity, R.string.paired_airpods_loading)
            release.countDown()
            await { descendants(page(activity)).any { it.tag == ADDRESS_B } }
            assertEquals("Only the in-flight query and latest visible picker need Bluetooth reads", 2, reads.get())
            assertTrue(pickerRow(activity, ADDRESS_B).isEnabled)
            assertNull(scenario.selected)
            assertEquals(0, scenario.autoRequests)
        } finally { release.countDown(); controller.close() }
    }

    @Test fun leavingTheLatestPickerRetiresItsQueuedReadsBeforeBluetoothIsQueried() {
        completeOnboarding()
        val release = CountDownLatch(1)
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val scenario = Fixture.nextScenario
        scenario.candidates = {
            if (reads.incrementAndGet() == 1) release.await(10, TimeUnit.SECONDS)
            listOf(PairedAirPodsDevice("旧页面候选", ADDRESS_B))
        }
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            invoke(activity, "openPairedAirPods")
            await { reads.get() == 1 }
            repeat(2) {
                invoke(activity, "finishPageTransition")
                activity.onBackPressedDispatcher.onBackPressed()
                invoke(activity, "finishPageTransition")
                invoke(activity, "openPairedAirPods")
            }
            invoke(activity, "finishPageTransition")
            activity.onBackPressedDispatcher.onBackPressed()
            invoke(activity, "finishPageTransition")
            val executor = MainActivity::class.java.getDeclaredField("connectionExecutor").apply {
                isAccessible = true
            }.get(activity) as java.util.concurrent.ExecutorService
            release.countDown()
            executor.submit {}.get(3, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("An abandoned queue must not issue more paired-device queries", 1, reads.get())
            assertTrue(descendants(page(activity)).any { it.id == R.id.homeHeader })
            assertNull(scenario.selected)
            assertEquals(0, scenario.autoRequests)
        } finally { release.countDown(); controller.close() }
    }

    @Test fun systemBluetoothReturnRefreshesAddedRemovedAndRenamedCandidatesWithoutConnecting() {
        val scenario = Fixture.nextScenario
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            openPicker(activity)
            assertTrue(pickerRow(activity, ADDRESS_A).isSelected)
            descendants(page(activity)).filterIsInstance<IosOptionRow>().single {
                it.contentDescription.toString() == activity.getString(R.string.paired_airpods_settings)
            }.performClick()
            val request = shadowOf(activity).nextStartedActivityForResult
            assertEquals(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS, request.intent.action)
            controller.pause().stop()
            val addedAddress = "00:11:22:33:44:77"
            scenario.candidates = { listOf(PairedAirPodsDevice("日常耳机", ADDRESS_A),
                PairedAirPodsDevice("新配对耳机", addedAddress)) }
            // Settings commonly returns CANCELED even after the user changed its state.
            activity.activityResultRegistry.dispatchResult(request.requestCode, android.app.Activity.RESULT_CANCELED, null)
            controller.start().resume().visible()
            await { descendants(page(activity)).any { it.tag == addedAddress } }
            assertFalse(descendants(page(activity)).any { it.tag == ADDRESS_B })
            assertTrue(pickerRow(activity, ADDRESS_A).contentDescription.toString().contains("日常耳机"))
            assertTrue(pickerRow(activity, ADDRESS_A).isSelected)
            assertNull(scenario.selected)
            assertEquals(0, scenario.autoRequests)
        } finally { controller.close() }
    }

    @Test fun systemBluetoothCancellationKeepsCurrentChoiceWithoutConnecting() {
        val scenario = Fixture.nextScenario
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            openPicker(activity)
            descendants(page(activity)).filterIsInstance<IosOptionRow>().single {
                it.contentDescription.toString() == activity.getString(R.string.paired_airpods_settings)
            }.performClick()
            val request = shadowOf(activity).nextStartedActivityForResult
            controller.pause().stop()
            activity.activityResultRegistry.dispatchResult(request.requestCode, android.app.Activity.RESULT_CANCELED, null)
            controller.start().resume().visible()
            await { descendants(page(activity)).filterIsInstance<IosOptionRow>().any {
                it.tag == ADDRESS_A && it.isSelected && it.isEnabled
            } }
            assertNotNull(pickerRow(activity, ADDRESS_B))
            assertNull(scenario.selected)
            assertEquals(0, scenario.autoRequests)
        } finally { controller.close() }
    }

    @Test fun systemBluetoothReturnWithRevokedPermissionDoesNotReadOrConnect() {
        val scenario = Fixture.nextScenario
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            openPicker(activity)
            descendants(page(activity)).filterIsInstance<IosOptionRow>().single {
                it.contentDescription.toString() == activity.getString(R.string.paired_airpods_settings)
            }.performClick()
            val request = shadowOf(activity).nextStartedActivityForResult
            controller.pause().stop()
            val reads = java.util.concurrent.atomic.AtomicInteger()
            scenario.candidates = { reads.incrementAndGet(); emptyList() }
            shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(
                Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
            activity.activityResultRegistry.dispatchResult(request.requestCode, android.app.Activity.RESULT_CANCELED, null)
            controller.start().resume().visible()
            shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
            assertMessage(activity, R.string.connect_permission_required)
            assertFalse("Revoked access must remove old device names and actions",
                descendants(page(activity)).any { it.tag == ADDRESS_A || it.tag == ADDRESS_B })
            assertMessage(activity, R.string.connection_grant_permission)
            assertEquals(0, reads.get())
            assertNull(shadowOf(activity).lastRequestedPermission)
            assertNull(scenario.selected)
            assertEquals(0, scenario.autoRequests)
        } finally { controller.close() }
    }

    @Test fun revocationDuringListReadDropsLateDevicesAndGrantRefreshesOnlyTheList() {
        val scenario = Fixture.nextScenario
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            openPicker(activity)
            val stale = pickerRow(activity, ADDRESS_B)
            scenario.candidates = {
                started.countDown()
                release.await(3, TimeUnit.SECONDS)
                finished.countDown()
                listOf(PairedAirPodsDevice("stale", ADDRESS_A))
            }
            invoke(activity, "openPairedAirPods")
            await { started.count == 0L }
            shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(
                Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
            refresh(activity)
            assertMessage(activity, R.string.connection_grant_permission)
            assertFalse(stale.performClick())
            release.countDown()
            await { finished.count == 0L }
            shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
            assertFalse(descendants(page(activity)).any { it.tag == ADDRESS_A || it.tag == ADDRESS_B })
            val reloads = java.util.concurrent.atomic.AtomicInteger()
            scenario.candidates = {
                reloads.incrementAndGet()
                listOf(PairedAirPodsDevice("fresh", ADDRESS_B))
            }
            grantPermissions()
            invoke(activity, "onResume")
            await { texts(activity).contains("fresh") }
            refresh(activity)
            assertEquals(1, reloads.get())
            assertNull(scenario.selected)
            assertEquals(0, scenario.autoRequests)
            assertNull(shadowOf(activity).lastRequestedPermission)
        } finally { release.countDown(); controller.close() }
    }

    @Test fun lateSystemBluetoothResultDoesNotReopenAnAbandonedPicker() {
        val scenario = Fixture.nextScenario
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            openPicker(activity)
            descendants(page(activity)).filterIsInstance<IosOptionRow>().single {
                it.contentDescription.toString() == activity.getString(R.string.paired_airpods_settings)
            }.performClick()
            val request = shadowOf(activity).nextStartedActivityForResult
            invoke(activity, "finishPageTransition")
            activity.onBackPressedDispatcher.onBackPressed()
            invoke(activity, "finishPageTransition")
            assertTrue(descendants(page(activity)).any { it.id == R.id.homeHeader })
            val reads = java.util.concurrent.atomic.AtomicInteger()
            scenario.candidates = { reads.incrementAndGet(); emptyList() }
            activity.activityResultRegistry.dispatchResult(request.requestCode, android.app.Activity.RESULT_CANCELED, null)
            shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
            assertTrue(descendants(page(activity)).any { it.id == R.id.homeHeader })
            assertEquals(0, reads.get())
            assertNull(scenario.selected)
            assertEquals(0, scenario.autoRequests)
        } finally { controller.close() }
    }

    private fun openPicker(activity: Fixture) {
        invoke(activity, "openPairedAirPods")
        await { descendants(page(activity)).any { it.tag == ADDRESS_B } }
    }
    private fun pickerRow(activity: MainActivity, address: String): IosOptionRow =
        descendants(page(activity)).filterIsInstance<IosOptionRow>().single { it.tag == address }
    private fun completeOnboarding() {
        RuntimeEnvironment.getApplication().getSharedPreferences("hyperpods_settings", 0).edit()
            .putInt(OnboardingProgress.KEY, OnboardingProgress.COMPLETE).commit()
    }
    private fun select(activity: MainActivity, address: String) {
        MainActivity::class.java.getDeclaredMethod("reconnect", String::class.java).apply {
            isAccessible = true; invoke(activity, address)
        }
    }
    private fun model(activity: MainActivity) = ViewModelProvider(activity)[ConnectionRecoveryModel::class.java]
    private fun diagnosticsModel(activity: MainActivity) =
        ViewModelProvider(activity)[DiagnosticsModel::class.java].also {
            // The cached AndroidViewModelFactory must hand back this test's Application, otherwise
            // every resource string read here comes from another Robolectric sandbox.
            assertSame("the diagnostics model must own this test's Application",
                RuntimeEnvironment.getApplication(), it.getApplication<Application>())
        }
    private fun refresh(activity: MainActivity) {
        HpControlBus.invalidateConnectionRead()
        invoke(activity, "refresh")
    }
    private fun invoke(activity: MainActivity, name: String) {
        MainActivity::class.java.getDeclaredMethod(name).apply { isAccessible = true; invoke(activity) }
    }
    private fun assertMessage(activity: MainActivity, res: Int) {
        assertTrue("Expected ${activity.getString(res)} in ${texts(activity)}", texts(activity).contains(activity.getString(res)))
    }
    private fun texts(activity: MainActivity) = descendants(page(activity)).filterIsInstance<TextView>().map { it.text.toString() }
    private fun page(activity: MainActivity) = activity.findViewById<ViewGroup>(R.id.pageContainer).let { it.getChildAt(it.childCount - 1) }
    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
    private fun await(predicate: () -> Boolean) {
        repeat(100) {
            shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
            if (predicate()) return
            Thread.sleep(5)
        }
        assertTrue("Asynchronous selection state", predicate())
    }
    private fun grantPermissions() = shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(
        Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)

    companion object {
        private const val ADDRESS_A = "00:11:22:33:44:55"
        private const val ADDRESS_B = "00:11:22:33:44:66"
        private fun displaySnapshot(session: Long, address: String, name: String, battery: Int) =
            makeSnapshot(session, address, true).copy(
                textValues = mapOf(ControlUiSnapshot.MODEL_NUMBER to "A3049",
                    ControlUiSnapshot.STATUS to "", "display_device_name" to name,
                    "display_model_number" to "A3049", "battery_reading_at" to SystemClock.elapsedRealtime().toString()),
                booleanValues = mapOf("notification_battery_fresh" to true),
                intValues = mapOf("battery_left" to battery, "battery_right" to battery))
        private fun makeSnapshot(session: Long, address: String, ready: Boolean, model: String = "A3049",
            status: String = "", result: Int? = null) = ControlUiSnapshot(session, SystemClock.elapsedRealtime(), address,
            ready, if (ready) 0 else 2, textValues = mapOf(ControlUiSnapshot.MODEL_NUMBER to model,
                ControlUiSnapshot.STATUS to status), intValues = result?.let { mapOf("identity_result" to it) }.orEmpty())
    }
}

