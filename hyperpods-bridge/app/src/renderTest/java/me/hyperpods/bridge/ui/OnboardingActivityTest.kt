package me.hyperpods.bridge.ui

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.ViewModelProvider
import java.io.File
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.R
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec
import me.hyperpods.bridge.protocol.UiSessionRegistry
import me.hyperpods.bridge.service.LidPopupPreferences
import me.hyperpods.bridge.ui.ConnectionRecoveryActivityTest.RecoveryTestActivity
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/** Real startup/navigation/permission callbacks; the existing fixture intercepts only service I/O. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "zh-rCN-w400dp-h800dp-mdpi",
    application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class OnboardingActivityTest {
    private val controllers = mutableListOf<ActivityController<RecoveryTestActivity>>()
    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("hyperpods_settings", 0)

    @Before fun freshInstallation() {
        prefs.edit().clear().commit()
        DeviceCapabilityDetector.clearCachedRootForTest()
        HpControlBus.attach(null)
        UiSessionRegistry.resetForTest()
        shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(app.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(false)
        Settings.Secure.putString(app.contentResolver, Settings.Secure.ANDROID_ID, "aabbccddeeff0011")
    }

    @After fun closeActivities() {
        controllers.asReversed().forEach { it.close() }
        controllers.clear()
        DeviceCapabilityDetector.clearCachedRootForTest()
        HpControlBus.attach(null)
        UiSessionRegistry.resetForTest()
        RuntimeEnvironment.setFontScale(1f)
    }

    @Test fun firstOpenShowsFreeFeaturesWithoutAPermissionOrService() {
        val controller = launch()
        val activity = controller.get()
        assertStep(activity, OnboardingProgress.WELCOME)
        assertNull(activity.findViewById<View>(R.id.rowName))
        assertNull(shadowOf(activity).lastRequestedPermission)
        assertTrue(activity.serviceStarts.isEmpty())
        assertEquals(0, activity.bindRequests)
        grantBluetooth()
        controller.pause().resume()
        assertTrue("Granting access elsewhere must not start control behind the welcome page", activity.serviceStarts.isEmpty())
        assertEquals(0, activity.bindRequests)
    }

    @Test fun importingFromWelcomeDoesNotAdvanceTheGuideOrStartControlOnReturn() {
        val controller = launch()
        val activity = controller.get()
        val progress = prefs.all
        click(activity, "onboarding-import-preferences")
        assertEquals(PreferenceTransferActivity::class.java.name,
            shadowOf(activity).nextStartedActivity.component?.className)
        assertEquals(progress, prefs.all)
        grantBluetooth()
        controller.pause().resume()
        assertStep(activity, OnboardingProgress.WELCOME)
        assertTrue(activity.serviceStarts.isEmpty())
        assertEquals(0, activity.bindRequests)
    }

    @Test fun skippingIsRememberedAndDoesNotPromptOnTheNextLaunch() {
        val first = launch()
        val activity = first.get()
        assertTrue(activity.findViewById<View>(R.id.btnNavAction).performClick())
        assertHome(activity)
        assertEquals(OnboardingProgress.COMPLETE, prefs.getInt(OnboardingProgress.KEY, -1))
        assertNull(shadowOf(activity).lastRequestedPermission)
        first.close()
        controllers.remove(first)
        val reopened = launch().get()
        assertHome(reopened)
        assertNull(shadowOf(reopened).lastRequestedPermission)
        assertTrue(reopened.serviceStarts.isEmpty())
    }

    @Test fun threeStepGuideCanBeSkippedWithoutPermissionsOrPayment() {
        val activity = launch().get()
        click(activity, "onboarding-primary")
        assertStep(activity, OnboardingProgress.CONNECT)
        click(activity, "onboarding-secondary")
        assertStep(activity, OnboardingProgress.SUMMARY)
        assertEquals(activity.getString(R.string.onboarding_tier_badge_base),
            guide(activity).findViewWithTag<TextView>("onboarding-summary-tier-badge").text.toString())
        assertEquals(activity.getString(R.string.setup_access_later),
            guide(activity).findViewWithTag<TextView>("onboarding-summary-bluetooth").text.toString())
        assertEquals(activity.getString(R.string.setup_summary_next_later),
            guide(activity).findViewWithTag<TextView>("onboarding-summary-next").text.toString())
        assertEquals(activity.getString(R.string.onboarding_summary_start),
            button(activity, "onboarding-primary").text.toString())
        click(activity, "onboarding-primary")
        assertHome(activity)
        assertNull(shadowOf(activity).lastRequestedPermission)
        assertTrue(activity.serviceStarts.isEmpty())
    }

    @Test fun userEnvironmentChoiceGatesRootProbeWithoutRunningSu() {
        val activity = launch().get()
        click(activity, "onboarding-primary")
        val guide = guide(activity)
        val probeBtn = guide.findViewWithTag<View>("onboarding-probe-root")
        assertFalse(guide.findViewWithTag<View>("onboarding-tier-card").isShown)
        assertFalse("默认未选 Root 时应隐藏探测入口", probeBtn.isShown)
        click(activity, "onboarding-advanced")
        assertTrue(guide.findViewWithTag<View>("onboarding-tier-card").isShown)
        click(activity, "onboarding-choice-root")
        assertTrue("用户选有 Root 后才显示探测入口", probeBtn.isShown)
        click(activity, "onboarding-advanced")
        assertFalse(probeBtn.isShown)
        click(activity, "onboarding-advanced")
        assertTrue("折叠不清除使用方式", probeBtn.isShown)
        assertTrue("主按钮直接承接蓝牙授权动作", button(activity, "onboarding-primary").isEnabled)
        assertEquals(activity.getString(R.string.setup_grant), button(activity, "onboarding-primary").text.toString())
        assertNull(shadowOf(activity).lastRequestedPermission)
        assertTrue(activity.serviceStarts.isEmpty())
    }

    @Test fun summaryCanReturnToChecksWithoutWritingOrFinishingTheGuide() {
        val activity = launch().get()
        click(activity, "onboarding-primary")
        click(activity, "onboarding-secondary")
        assertStep(activity, OnboardingProgress.SUMMARY)
        val before = LidPopupPreferences.enabled(activity)
        assertTrue(activity.findViewById<View>(R.id.btnBack).performClick())
        assertStep(activity, OnboardingProgress.CONNECT)
        assertEquals(before, LidPopupPreferences.enabled(activity))
        assertNotEquals(OnboardingProgress.COMPLETE, prefs.getInt(OnboardingProgress.KEY, -1))
        assertTrue(activity.serviceStarts.isEmpty())
        assertNull(shadowOf(activity).lastRequestedPermission)
    }

    @Test fun summaryShowsGrantedBluetoothWithoutClaimingAirPodsAreConnected() {
        val controller = launch()
        val activity = controller.get()
        click(activity, "onboarding-primary")
        grantBluetooth()
        controller.pause().resume()
        click(activity, "onboarding-primary")
        assertStep(activity, OnboardingProgress.SUMMARY)
        val guide = guide(activity)
        assertEquals(activity.getString(R.string.setup_access_allowed),
            guide.findViewWithTag<TextView>("onboarding-summary-bluetooth").text.toString())
        assertEquals(activity.getString(R.string.setup_notifications_off),
            guide.findViewWithTag<TextView>("onboarding-summary-notifications").text.toString())
        assertEquals(activity.getString(R.string.setup_summary_next),
            guide.findViewWithTag<TextView>("onboarding-summary-next").text.toString())
        assertTrue(activity.serviceStarts.isEmpty())
    }

    @Test fun summaryRestoresUnconfirmedResultsWithAnAccessibleWayBack() =
        renderUnconfirmedSummary("summary-unconfirmed", 400, 800, 1f)

    @Test @Config(qualifiers = "en-rUS-w320dp-h640dp-mdpi")
    fun largeEnglishSummaryKeepsResultsAndReviewActionsReadable() =
        renderUnconfirmedSummary("summary-unconfirmed-english-large", 320, 640, 1.8f)

    private fun renderUnconfirmedSummary(name: String, width: Int, height: Int, fontScale: Float) {
        RuntimeEnvironment.setFontScale(fontScale)
        prefs.edit().putInt(OnboardingProgress.KEY, OnboardingProgress.SUMMARY)
            .putStringSet(OnboardingSetupFlow.KEY, setOf("adaptive_volume:PENDING_ON", "conversation:FAILED",
                "lid_popup_enabled:LOCAL_OFF", "lid_island_enabled:LOCAL_ON", "multi_device:KEPT")).commit()
        val activity = launch().get()
        val root = activity.findViewById<ViewGroup>(R.id.appRoot)
        layout(root, width, height)
        val badge = guide(activity).findViewWithTag<TextView>("onboarding-summary-tier-badge")
        assertTrue(badge.isShown)
        assertEquals(activity.getString(R.string.onboarding_tier_badge_base), badge.text.toString())
        assertTrue(prefs.getStringSet(OnboardingSetupFlow.KEY, emptySet())!!.contains("adaptive_volume:UNCONFIRMED_ON"))
        assertTextFits(guide(activity))
        capture(root, name)
        val scroll = guide(activity).findViewById<NestedScrollView>(R.id.pageScroll)
        scroll.scrollTo(0, scroll.getChildAt(0).height)
        layout(root, width, height)
        assertTextFits(guide(activity))
        capture(root, "$name-bottom")
        val primary = button(activity, "onboarding-primary")
        assertTrue(primary.isEnabled && primary.isFocusable)
        assertTrue(primary.height >= 48)
        assertTrue(activity.serviceStarts.isEmpty())
        assertNull(shadowOf(activity).lastRequestedPermission)
    }

    @Test fun legacyFeatureStepMigratesToSummaryWithoutWritingPreferences() {
        val store = LidPopupPreferences.preferences(app)
        val key = LidPopupPreferences.FEATURE_ID
        store.edit().remove(key).commit()
        try {
            prefs.edit().putInt(
                OnboardingProgress.KEY,
                OnboardingProgress.FIRST_FEATURE + OnboardingFeatureControls.Feature.LID_POPUP.ordinal,
            ).commit()
            val activity = launch().get()
            assertStep(activity, OnboardingProgress.SUMMARY)
            assertFalse(store.contains(key))
            assertTrue(activity.findViewById<View>(R.id.btnBack).performClick())
            assertStep(activity, OnboardingProgress.CONNECT)
            assertFalse(store.contains(key))
            assertTrue(activity.serviceStarts.isEmpty())
            assertEquals(0, activity.bindRequests)
            assertNull(shadowOf(activity).lastRequestedPermission)
        } finally {
            store.edit().remove(key).commit()
        }
    }

    @Test fun guideFinishesWithoutStartingService() {
        val activity = launch().get()
        click(activity, "onboarding-primary")
        click(activity, "onboarding-secondary")
        assertStep(activity, OnboardingProgress.SUMMARY)
        click(activity, "onboarding-primary")
        assertHome(activity)
        assertTrue(activity.serviceStarts.isEmpty())
    }

    @Test fun unfinishedStepSurvivesRecreationAndAFreshActivity() {
        val controller = launch()
        click(controller.get(), "onboarding-primary")
        assertEquals(OnboardingProgress.CONNECT, prefs.getInt(OnboardingProgress.KEY, -1))
        controller.recreate()
        assertStep(controller.get(), OnboardingProgress.CONNECT)
        assertNull(shadowOf(controller.get()).lastRequestedPermission)
        assertTrue(controller.get().serviceStarts.isEmpty())
        controller.close()
        controllers.remove(controller)
        val reopened = launch().get()
        assertStep(reopened, OnboardingProgress.CONNECT)
        assertTrue(reopened.findViewById<View>(R.id.btnBack).performClick())
        assertStep(reopened, OnboardingProgress.WELCOME)
        reopened.onBackPressedDispatcher.onBackPressed()
        assertHome(reopened)
    }

    @Test fun settingsCanReplayTheGuideWithoutClearingCompletionOrTheReturnRoute() {
        val controller = launch()
        val activity = controller.get()
        openGuideFromHelp(activity)
        click(activity, "onboarding-primary")
        controller.recreate()
        val restored = controller.get()
        assertStep(restored, OnboardingProgress.CONNECT)
        assertEquals(OnboardingProgress.COMPLETE, prefs.getInt(OnboardingProgress.KEY, -1))
        assertEquals(restored.getString(R.string.onboarding_close), restored.findViewById<TextView>(R.id.btnNavAction).text)
        restored.findViewById<View>(R.id.btnNavAction).performClick()
        assertEquals(restored.getString(R.string.help_settings_title), restored.findViewById<TextView>(R.id.tvNavTitle).text)
        assertNull(shadowOf(restored).lastRequestedPermission)
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h640dp-mdpi")
    fun englishReplaySummaryFitsAndReturnsToHelp() = assertReplaySummary("Back to Help & Settings", "replay-summary-en")

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    fun chineseReplaySummaryFitsAndReturnsToHelp() = assertReplaySummary("返回帮助与设置", "replay-summary-zh")

    private fun assertReplaySummary(expectedTitle: String, evidenceName: String) {
        RuntimeEnvironment.setFontScale(1.8f)
        val controller = launch()
        openGuideFromHelp(controller.get())
        click(controller.get(), "onboarding-primary")
        click(controller.get(), "onboarding-secondary")
        controller.recreate()
        val activity = controller.get()
        assertStep(activity, OnboardingProgress.SUMMARY)
        val root = activity.findViewById<ViewGroup>(R.id.appRoot)
        layout(root, 320, 640)
        val primary = button(activity, "onboarding-primary")
        assertEquals(expectedTitle, primary.text.toString())
        assertTrue(primary.isShown && primary.isEnabled && primary.height >= 48)
        assertTextFits(primary)
        capture(root, evidenceName)
        click(activity, "onboarding-primary")
        assertEquals(activity.getString(R.string.help_settings_title), activity.findViewById<TextView>(R.id.tvNavTitle).text)
        assertEquals(OnboardingProgress.COMPLETE, prefs.getInt(OnboardingProgress.KEY, -1))
    }

    private fun openGuideFromHelp(activity: MainActivity) {
        activity.findViewById<View>(R.id.btnNavAction).performClick()
        activity.openPage("more")
        idle(400)
        val title = descendants(activity.findViewById(R.id.pageContainer)).filterIsInstance<TextView>()
            .single { it.text.toString() == activity.getString(R.string.onboarding_title) }
        var entry: View = title
        while (entry !is IosRow) entry = entry.parent as View
        assertTrue(entry.isEnabled)
        assertTrue(entry.performClick())
        idle(400)
        assertStep(activity, OnboardingProgress.WELCOME)
    }

    @Test fun connectButtonUsesTheExistingPermissionAndSingleDispatchPath() {
        val activity = launch().get()
        click(activity, "onboarding-primary")
        assertNull(shadowOf(activity).lastRequestedPermission)
        click(activity, "setup-fix-CONTROL_CONNECTION")
        val permission = shadowOf(activity).lastRequestedPermission
        assertNotNull(permission)
        assertEquals(setOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN),
            permission.requestedPermissions.toSet())
        assertTrue(activity.serviceStarts.isEmpty())
        grantBluetooth()
        replyToPermission(activity, granted = true)
        assertEquals(1, activity.bindRequests)
        deliverBinder(activity)
        invoke(activity, "dispatchConnectionRequest")
        assertEquals(1, activity.controlFixture.connectRequests)
        assertTrue("Bluetooth permission granted allows proceeding even if earbuds are not nearby",
            button(activity, "onboarding-primary").isEnabled)
        assertEquals("Bluetooth permission must not chain into notifications", permission.requestCode,
            shadowOf(activity).lastRequestedPermission.requestCode)
        assertFalse(prefs.getBoolean("asked_notification_permission", false))
        activity.controlFixture.publishConnected(true)
        idle(100)
        // Connection status updates honestly while allowing users to proceed.
        assertTrue(button(activity, "onboarding-primary").isEnabled)
        click(activity, "onboarding-primary")
        assertStep(activity, OnboardingProgress.SUMMARY)
    }

    @Test fun deniedBluetoothStaysSkippableAndSettingsReturnConnectsExactlyOnce() {
        val controller = launch()
        val activity = controller.get()
        click(activity, "onboarding-primary")
        click(activity, "setup-fix-CONTROL_CONNECTION")
        replyToPermission(activity, granted = false)
        assertStep(activity, OnboardingProgress.CONNECT)
        assertTrue(button(activity, "onboarding-secondary").isShown)
        assertEquals(activity.getString(R.string.onboarding_permission_settings),
            button(activity, "setup-fix-BLUETOOTH_PERMISSION").text)
        click(activity, "setup-fix-CONTROL_CONNECTION")
        val settings = shadowOf(activity).nextStartedActivity
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, settings.action)
        assertEquals("package:${activity.packageName}", settings.data.toString())
        controller.pause()
        grantBluetooth()
        controller.resume()
        deliverBinder(activity)
        controller.pause().resume()
        assertEquals(1, activity.controlFixture.connectRequests)
        assertStep(activity, OnboardingProgress.CONNECT)
    }

    @Test fun permissionOnlyRecoveryAfterTwoDenialsWaitsForExplicitConnect() {
        val controller = launch()
        val activity = controller.get()
        val shadow = shadowOf(activity)
        val connect = "setup-fix-CONTROL_CONNECTION"
        val permissionOnly = "setup-fix-BLUETOOTH_PERMISSION"
        val bluetooth = setOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        fun permissionStatus() = guide(activity)
            .findViewWithTag<TextView>("setup-check-status-BLUETOOTH_PERMISSION").text.toString()

        assertStep(activity, OnboardingProgress.WELCOME)
        click(activity, "onboarding-primary")
        assertStep(activity, OnboardingProgress.CONNECT)
        val expectedBtDesc = activity.getString(
            if (android.os.Build.VERSION.SDK_INT >= 31) R.string.setup_choice_bt_desc
            else R.string.setup_choice_bt_desc_legacy
        )
        assertEquals(expectedBtDesc, permissionStatus())
        assertEquals(activity.getString(R.string.setup_choice_perm_required),
            guide(activity).findViewWithTag<TextView>("setup-check-badge-BLUETOOTH_PERMISSION").text.toString())
        assertNull(shadow.lastRequestedPermission)
        click(activity, connect)
        val first = shadow.lastRequestedPermission
        assertNotNull(first)
        assertEquals(bluetooth, first.requestedPermissions.toSet())
        activity.rationaleForBluetooth = true
        replyToPermission(activity, granted = false)

        click(activity, permissionOnly)
        val second = shadow.lastRequestedPermission
        assertNotNull(second)
        assertNotSame(first, second)
        assertEquals(bluetooth, second.requestedPermissions.toSet())
        activity.rationaleForBluetooth = false
        replyToPermission(activity, granted = false)
        click(activity, permissionOnly)
        val settings = shadow.nextStartedActivity
        assertNotNull(settings)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, settings.action)
        assertEquals("package:${activity.packageName}", settings.data.toString())

        controller.pause()
        grantBluetooth()
        controller.resume()
        assertStep(activity, OnboardingProgress.CONNECT)
        assertEquals(activity.getString(R.string.setup_st_1), permissionStatus())
        controller.pause().resume()
        assertStep(activity, OnboardingProgress.CONNECT)
        assertEquals(activity.getString(R.string.setup_st_1), permissionStatus())
        assertEquals("serviceStarts", 0, activity.serviceStarts.size)
        assertEquals("bindRequests", 0, activity.bindRequests)
        assertEquals("connectRequests", 0, activity.controlFixture.connectRequests)

        click(activity, connect)
        assertEquals(1, activity.bindRequests)
        deliverBinder(activity)
        assertEquals(1, activity.controlFixture.connectRequests)
    }

    @Test fun permissionGrantedDuringRecreationKeepsTheStepAndExplicitConnectionIntent() {
        val original = launch()
        click(original.get(), "onboarding-primary")
        click(original.get(), "setup-fix-CONTROL_CONNECTION")
        val saved = Bundle()
        original.saveInstanceState(saved)
        assertTrue(saved.getBoolean("hp_connect_after_permission"))
        original.close()
        controllers.remove(original)
        grantBluetooth()
        val restored = launch(saved).get()
        assertStep(restored, OnboardingProgress.CONNECT)
        deliverBinder(restored)
        invoke(restored, "dispatchConnectionRequest")
        assertEquals(1, restored.controlFixture.connectRequests)
        assertFalse(field<Boolean>(restored, "connectAfterPermission"))
        assertEquals(OnboardingProgress.CONNECT, prefs.getInt(OnboardingProgress.KEY, -1))
    }

    @Test fun closingGuideRetiresItsWaitingConnectionAndKeepsANewHomeRequestUsable() {
        val activity = launch().get()
        click(activity, "onboarding-primary")
        grantBluetooth()
        click(activity, "setup-fix-CONTROL_CONNECTION")
        assertEquals(1, activity.bindRequests)
        assertTrue(connectionModel(activity).recovery.pending)

        assertTrue(activity.findViewById<View>(R.id.btnNavAction).performClick())
        assertHome(activity)
        deliverBinder(activity)

        assertEquals("A late Binder must not submit the dismissed guide's request",
            0, activity.controlFixture.connectRequests)
        assertFalse(connectionModel(activity).recovery.pending)
        invoke(activity, "reconnect")
        assertEquals("A new home action remains usable", 1, activity.controlFixture.connectRequests)
        activity.controlFixture.publishConnected(true)
        idle(100)
        assertTrue(activity.controlFixture.connected)
    }

    @Test fun closingGuideRetiresALatePermissionResultWithoutStartingControl() {
        val activity = launch().get()
        click(activity, "onboarding-primary")
        click(activity, "setup-fix-CONTROL_CONNECTION")
        assertTrue(field<Boolean>(activity, "connectAfterPermission"))
        // The permission result can be queued while the user leaves this guide.
        assertTrue(activity.findViewById<View>(R.id.btnNavAction).performClick())
        grantBluetooth()
        replyToPermission(activity, granted = true)

        assertHome(activity)
        assertFalse(field<Boolean>(activity, "connectAfterPermission"))
        assertTrue("An unowned permission callback must not start the service", activity.serviceStarts.isEmpty())
        assertEquals(0, activity.bindRequests)
        assertFalse(connectionModel(activity).recovery.pending)
        invoke(activity, "reconnect")
        deliverBinder(activity)
        assertEquals("Fresh manual intent still works after cancellation", 1, activity.controlFixture.connectRequests)
    }

    @Test fun sharedCompletionRetiresALateBinderBeforeAnotherResume() {
        val first = launch().get()
        click(first, "onboarding-primary")
        grantBluetooth()
        click(first, "setup-fix-CONTROL_CONNECTION")
        val second = launch().get()
        assertTrue(second.findViewById<View>(R.id.btnNavAction).performClick())
        // Two windows can stay resumed; a binding callback need not wait for onResume.
        deliverBinder(first)

        assertEquals("Shared completion must retire the old guide before dispatch",
            0, first.controlFixture.connectRequests)
        assertHome(first)
        assertFalse(connectionModel(first).recovery.pending)
    }

    @Test fun sharedCompletionRetiresALatePermissionResultBeforeAnotherResume() {
        val first = launch().get()
        click(first, "onboarding-primary")
        click(first, "setup-fix-CONTROL_CONNECTION")
        val second = launch().get()
        assertTrue(second.findViewById<View>(R.id.btnNavAction).performClick())
        grantBluetooth()
        replyToPermission(first, granted = true)

        assertHome(first)
        assertFalse(field<Boolean>(first, "connectAfterPermission"))
        assertTrue(first.serviceStarts.isEmpty())
        assertEquals(0, first.bindRequests)
        assertFalse(connectionModel(first).recovery.pending)
    }

    @Test fun sharedCompletionRetiresHiddenBinderWithoutRenderingUntilResume() {
        val controller = launch()
        val first = controller.get()
        click(first, "onboarding-primary")
        grantBluetooth()
        click(first, "setup-fix-CONTROL_CONNECTION")
        controller.pause().stop()
        val second = launch().get()
        assertTrue(second.findViewById<View>(R.id.btnNavAction).performClick())
        val readsBefore = first.controlFixture.connectedReads
        deliverBinder(first)

        assertEquals(0, first.controlFixture.connectRequests)
        assertFalse(connectionModel(first).recovery.pending)
        assertEquals("Hidden cancellation must not read Binder to repair the UI",
            readsBefore, first.controlFixture.connectedReads)
        assertNotNull("Hidden route is dismissed when it returns", first.findViewById<View>(R.id.onboardingView))
        controller.start().resume()
        assertHome(first)
    }

    @Test fun restoredCompletedGuideRetiresItsSavedPermissionIntent() {
        val original = launch()
        click(original.get(), "onboarding-primary")
        click(original.get(), "setup-fix-CONTROL_CONNECTION")
        val saved = Bundle()
        original.saveInstanceState(saved)
        assertTrue(saved.getBoolean("hp_connect_after_permission"))
        original.close()
        controllers.remove(original)
        val second = launch().get()
        assertTrue(second.findViewById<View>(R.id.btnNavAction).performClick())
        grantBluetooth()
        val restored = launch(saved).get()
        assertHome(restored)
        // Ordinary home binding is allowed; the canceled explicit guide request is not.
        deliverBinder(restored)

        assertEquals(0, restored.controlFixture.connectRequests)
        assertFalse(field<Boolean>(restored, "connectAfterPermission"))
        assertFalse(field<Boolean>(restored, "onboardingConnectionRequested"))
        assertFalse(connectionModel(restored).recovery.pending)
    }

    @Test fun aStaleMultiWindowConnectCannotReviveTheCompletedGuide() {
        val first = launch().get()
        click(first, "onboarding-primary")
        val second = launch().get()
        assertTrue(second.findViewById<View>(R.id.btnNavAction).performClick())
        click(first, "setup-fix-CONTROL_CONNECTION")

        assertNull("A stale guide button cannot request new permission", shadowOf(first).lastRequestedPermission)
        assertHome(first)
        assertFalse(field<Boolean>(first, "connectAfterPermission"))
        assertTrue(first.serviceStarts.isEmpty())
    }

    @Test fun notificationsAreOptionalAndDoNotStartTheBluetoothService() {
        val activity = launch().get()
        click(activity, "onboarding-primary")
        click(activity, "onboarding-notifications")
        val request = shadowOf(activity).lastRequestedPermission
        assertEquals(listOf(Manifest.permission.POST_NOTIFICATIONS), request.requestedPermissions.toList())
        assertTrue(activity.serviceStarts.isEmpty())
        assertEquals(0, activity.bindRequests)
        replyToPermission(activity, granted = false)
        click(activity, "onboarding-notifications")
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, shadowOf(activity).nextStartedActivity.action)
        assertEquals(request.requestCode, shadowOf(activity).lastRequestedPermission.requestCode)
        assertStep(activity, OnboardingProgress.CONNECT)
        click(activity, "onboarding-secondary")
        assertStep(activity, OnboardingProgress.SUMMARY)
    }

    @Test fun previousUsersAreMigratedButNewPermissionRequestsNeverFinishTheGuide() {
        prefs.edit().putBoolean("asked_bluetooth_permission", true).commit()
        val existing = launch()
        assertHome(existing.get())
        assertEquals(OnboardingProgress.COMPLETE, prefs.getInt(OnboardingProgress.KEY, -1))
        existing.close()
        controllers.remove(existing)
        prefs.edit().putInt(OnboardingProgress.KEY, 2).commit() // Former unfinished overview on disk.
        val unfinished = launch().get()
        assertStep(unfinished, OnboardingProgress.CONNECT)
        assertEquals(OnboardingProgress.CONNECT, prefs.getInt(OnboardingProgress.KEY, -1))
        assertNull(shadowOf(unfinished).lastRequestedPermission)
    }

    @Test fun completionInAnotherTaskDismissesAResumedAutomaticGuide() {
        val first = launch()
        first.pause().stop()
        val second = launch()
        second.get().findViewById<View>(R.id.btnNavAction).performClick()
        second.pause().stop()
        first.start().resume()
        assertHome(first.get())
        assertEquals(OnboardingProgress.COMPLETE, prefs.getInt(OnboardingProgress.KEY, -1))
        assertNull(shadowOf(first.get()).lastRequestedPermission)
    }

    @Test fun aStaleMultiWindowContinueCannotReopenTheCompletedGuide() {
        val first = launch()
        val second = launch()
        second.get().findViewById<View>(R.id.btnNavAction).performClick()
        // Both windows may remain resumed; there need not be another onResume before this tap.
        click(first.get(), "onboarding-primary")
        assertHome(first.get())
        assertEquals(OnboardingProgress.COMPLETE, prefs.getInt(OnboardingProgress.KEY, -1))
        assertHome(launch().get())
    }

    @Test fun manuallyReopenedGuideSurvivesPauseWithCompletionAlreadyRecorded() {
        val controller = launch()
        val activity = controller.get()
        activity.findViewById<View>(R.id.btnNavAction).performClick()
        activity.openPage("onboarding")
        idle(400)
        click(activity, "onboarding-primary")
        controller.pause().stop().start().resume()
        assertStep(activity, OnboardingProgress.CONNECT)
        assertEquals(OnboardingProgress.COMPLETE, prefs.getInt(OnboardingProgress.KEY, -1))
    }

    @Test fun installerUpdateTimestampsDoNotMarkAFreshInstallationComplete() {
        @Suppress("DEPRECATION")
        val info = app.packageManager.getPackageInfo(app.packageName, 0)
        info.firstInstallTime = 1_000
        info.lastUpdateTime = 2_000
        shadowOf(app.packageManager).installPackage(info)
        val activity = launch().get()
        assertStep(activity, OnboardingProgress.WELCOME)
        assertEquals(OnboardingProgress.WELCOME, prefs.getInt(OnboardingProgress.KEY, -1))
    }

    @Test fun staleBareCompletedRecordWithoutUserCompletionShowsTheGuide() {
        prefs.edit().putInt(OnboardingProgress.KEY, OnboardingProgress.COMPLETE).commit()
        val first = launch()
        val activity = first.get()
        assertStep(activity, OnboardingProgress.WELCOME)
        // Skipping stores the explicit completion marker alongside the legacy value.
        assertTrue(activity.findViewById<View>(R.id.btnNavAction).performClick())
        assertHome(activity)
        assertTrue(prefs.getBoolean(OnboardingProgress.KEY_COMPLETED, false))
        assertEquals(OnboardingProgress.COMPLETE, prefs.getInt(OnboardingProgress.KEY, -1))
        assertHome(launch().get())
    }

    @Test fun skipClickDuringTheLaunchAnimationIsIgnored() {
        val intent = Intent(app, MainActivity::class.java)
            .setAction(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
        val controller = Robolectric.buildActivity(MainActivity::class.java, intent).setup()
        try {
            val activity = controller.get()
            assertStep(activity, OnboardingProgress.WELCOME)
            val overlay: MiGoLaunchView? = field(activity, "launchOverlay")
            assertNotNull("launcher start must show the launch emblem", overlay)
            // An accessibility auto-skip can click the nav action before the window has focus.
            assertTrue(activity.findViewById<View>(R.id.btnNavAction).performClick())
            assertStep(activity, OnboardingProgress.WELCOME)
            assertFalse(prefs.getBoolean(OnboardingProgress.KEY_COMPLETED, false))
            overlay!!.finishLaunch()
            assertTrue(activity.findViewById<View>(R.id.btnNavAction).performClick())
            assertHome(activity)
            assertTrue(prefs.getBoolean(OnboardingProgress.KEY_COMPLETED, false))
        } finally {
            controller.close()
        }
    }

    @Test fun hostEvidenceToggleDoesNotAlterCheckResults() {
        val activity = launch().get()
        click(activity, "onboarding-primary")
        click(activity, "onboarding-advanced")
        // NO_ROOT hides Xiaomi host evidence and compatibility shortcut cleanly.
        assertFalse(guide(activity).findViewWithTag<View>("setup-host-evidence").isShown)
        assertFalse(guide(activity).findViewWithTag<View>("onboarding-open-compatibility").isShown)
        enableXiaomiHostEvidence(activity)
        val before = guide(activity).findViewWithTag<TextView>("setup-check-status-BLUETOOTH_PERMISSION").text.toString()
        invoke(activity, "refresh")
        assertStep(activity, OnboardingProgress.CONNECT)
        assertEquals(before, guide(activity).findViewWithTag<TextView>("setup-check-status-BLUETOOTH_PERMISSION").text.toString())
        assertTrue(guide(activity).findViewWithTag<View>("setup-host-evidence").isShown)
        click(activity, "setup-host-evidence")
        assertNull(shadowOf(activity).lastRequestedPermission)
        assertTrue(activity.serviceStarts.isEmpty())
    }

    @Test fun lightThreeStepRender() = render("light", 400, 800, 1f)

    @Test fun connectedHeadphonesShowHonestCompatibilityRows() {
        shadowOf(RuntimeEnvironment.getApplication().getSystemService(android.bluetooth.BluetoothManager::class.java).adapter)
            .setState(android.bluetooth.BluetoothAdapter.STATE_ON)
        val activity = launch().get()
        click(activity, "onboarding-primary")
        click(activity, "setup-fix-CONTROL_CONNECTION")
        grantBluetooth()
        replyToPermission(activity, granted = true)
        deliverBinder(activity)
        val snapshot = ControlUiSnapshot(1, SystemClock.elapsedRealtime(), "00:00:00:00:00:01",
            connected = true, linkState = 0,
            textValues = mapOf(ControlUiSnapshot.MODEL_NUMBER to "A3049"),
            intValues = mapOf("runtime_aacp_control_state" to 1, "runtime_aacp_read_state" to 1))
        installSnapshotProxy(activity, snapshot)
        activity.controlFixture.publishConnected(true)
        idle(300)
        awaitLiveSnapshot()

        val detail = guide(activity).findViewWithTag<View>("onboarding-headphone-compat")
        assertTrue("Connected step 2 must show the honest compatibility block", detail.isShown)
        val texts = texts(guide(activity))
        assertTrue(texts.contains(activity.getString(R.string.onboarding_compat_headphone)))
        assertTrue(texts.contains(activity.getString(R.string.onboarding_compat_control)))
        assertTrue(texts.contains(activity.getString(R.string.onboarding_compat_readback)))
        assertTrue(texts.contains(activity.getString(R.string.onboarding_pill_supported)))
        assertTrue(texts.contains(activity.getString(R.string.onboarding_pill_ready)))
        assertTrue("Bluetooth permission granted lets users continue without blocking on remaining checks",
            button(activity, "onboarding-primary").isEnabled)
        assertEquals("The explicit connect click dispatches exactly once", 1,
            activity.controlFixture.connectRequests)
        layout(activity.findViewById(R.id.appRoot), 400, 800)
        capture(activity.findViewById(R.id.appRoot), "onboarding-connect-compat")
    }

    @Test fun unsupportedHeadphonesShowOneHonestUnsupportedRow() {
        shadowOf(RuntimeEnvironment.getApplication().getSystemService(android.bluetooth.BluetoothManager::class.java).adapter)
            .setState(android.bluetooth.BluetoothAdapter.STATE_ON)
        val activity = launch().get()
        click(activity, "onboarding-primary")
        click(activity, "setup-fix-CONTROL_CONNECTION")
        grantBluetooth()
        replyToPermission(activity, granted = true)
        deliverBinder(activity)
        installSnapshotProxy(activity, ControlUiSnapshot(1, SystemClock.elapsedRealtime(),
            "00:00:00:00:00:02", connected = false, linkState = 2,
            textValues = mapOf(ControlUiSnapshot.STATUS to "unsupported"),
            intValues = mapOf("identity_result" to me.hyperpods.bridge.AirPodsResult.ERR_UNSUPPORTED)))
        activity.controlFixture.publishConnected(false)
        idle(300)
        awaitLiveSnapshot()

        val guide = guide(activity)
        val detail = guide.findViewWithTag<View>("onboarding-headphone-compat")
        // An explicitly rejected model keeps one honest unsupported row, nothing more.
        assertTrue(detail.isShown)
        val texts = texts(guide)
        assertTrue(texts.contains(activity.getString(R.string.onboarding_compat_model_support)))
        assertTrue(texts.contains(activity.getString(R.string.onboarding_pill_unsupported)))
    }

    @Test fun xiaomiHostsShowHonestEnvironmentPrecheck() {
        val activity = launch().get()
        click(activity, "onboarding-primary")
        assertStep(activity, OnboardingProgress.CONNECT)
        click(activity, "onboarding-advanced")
        enableXiaomiHostEvidence(activity)
        invoke(activity, "refresh")
        assertTrue(guide(activity).findViewWithTag<View>("setup-host-evidence").isShown)
        click(activity, "setup-host-evidence")

        val guide = guide(activity)
        assertEquals(activity.getString(R.string.onboarding_compat_summary_ready, 1),
            guide.findViewWithTag<TextView>("onboarding-compat-summary").text)
        assertEquals(activity.getString(R.string.onboarding_pill_ready),
            guide.findViewWithTag<TextView>("onboarding-surface-pill-system_bluetooth").text)
        assertEquals(activity.getString(R.string.onboarding_pill_on_demand),
            guide.findViewWithTag<TextView>("onboarding-surface-pill-system_island").text)
        assertTrue(guide.findViewWithTag<View>("onboarding-open-compatibility").isShown)
        layout(activity.findViewById(R.id.appRoot), 400, 800)
        assertTextFits(guide)
        capture(activity.findViewById(R.id.appRoot), "onboarding-enhancements-precheck")
        assertTrue(activity.serviceStarts.isEmpty())
        assertNull(shadowOf(activity).lastRequestedPermission)
    }

    @Test fun smallLargeTextPrecheckNeverClips() {
        RuntimeEnvironment.setFontScale(1.8f)
        val activity = launch().get()
        click(activity, "onboarding-primary")
        click(activity, "onboarding-advanced")
        enableXiaomiHostEvidence(activity)
        invoke(activity, "refresh")
        assertTrue(guide(activity).findViewWithTag<View>("setup-host-evidence").isShown)
        click(activity, "setup-host-evidence")
        layout(activity.findViewById(R.id.appRoot), 320, 640)
        assertTextFits(guide(activity))
        capture(activity.findViewById(R.id.appRoot), "onboarding-enhancements-precheck-small")
    }

    @Test fun compatibilityEntryOpensDiagnosticWithoutFinishingOrService() {
        val activity = launch().get()
        click(activity, "onboarding-primary")
        click(activity, "onboarding-advanced")
        enableXiaomiHostEvidence(activity)
        invoke(activity, "refresh")
        assertTrue(guide(activity).findViewWithTag<View>("onboarding-open-compatibility").isShown)
        click(activity, "onboarding-open-compatibility")
        idle(300)

        assertEquals(OnboardingProgress.CONNECT, prefs.getInt(OnboardingProgress.KEY, -1))
        assertTrue(activity.serviceStarts.isEmpty())
        val next = shadowOf(activity).nextStartedActivity
        assertNotNull(next)
        assertEquals(DiagnosticSupportActivity::class.java.name, next.component?.className)
    }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h800dp-night-mdpi")
    fun darkThreeStepRender() = render("dark", 400, 800, 1f)

    @Test @Config(qualifiers = "en-rUS-w400dp-h800dp-mdpi")
    fun englishThreeStepRender() = render("english", 400, 800, 1f)

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    fun smallLargeTextThreeStepRender() = render("small-large-text", 320, 640, 1.8f)

    @Test @Config(qualifiers = "en-rUS-w320dp-h640dp-mdpi")
    fun englishSmallLargeTextThreeStepRender() = render("english-small-large-text", 320, 640, 1.8f)

    @Test @Config(qualifiers = "en-rUS-w320dp-h640dp-night-mdpi")
    fun englishDarkSmallLargeTextThreeStepRender() = render("english-dark-small-large-text", 320, 640, 1.8f)

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-night-mdpi")
    fun darkSmallLargeTextThreeStepRender() = render("dark-small-large-text", 320, 640, 1.8f)

    @Test @Config(qualifiers = "zh-rCN-w900dp-h900dp-mdpi")
    fun tabletGuideHidesTheSidebarAndKeepsReadableLineLengths() = render("tablet", 900, 900, 1f)

    @Test @Config(qualifiers = "zh-rCN-w800dp-h400dp-land-mdpi")
    fun landscapeKeepsThePrimaryAndSkipActionsReachable() = render("landscape", 800, 400, 1f)

    private fun render(name: String, width: Int, height: Int, fontScale: Float) {
        RuntimeEnvironment.setFontScale(fontScale)
        val activity = launch().get()
        val root = activity.findViewById<ViewGroup>(R.id.appRoot)
        for (step in OnboardingProgress.pages) {
            layout(root, width, height)
            capture(root, "$name-step-${step + 1}")
            assertStep(activity, step)
            assertGuideBar(activity, name)
            val guide = guide(activity)
            val scroll = guide.findViewById<NestedScrollView>(R.id.pageScroll)
            assertTextFits(guide)
            if (fontScale >= 1.5f) {
                when (step) {
                    OnboardingProgress.CONNECT -> {
                        val intro = guide.findViewWithTag<TextView>("onboarding-check-intro")
                        assertTrue("Check directions remain concise at large text sizes",
                            intro.layout.lineCount <= if (name.startsWith("english")) 5 else 3)
                        val lastLine = intro.text.subSequence(
                            intro.layout.getLineStart(intro.layout.lineCount - 1),
                            intro.layout.getLineEnd(intro.layout.lineCount - 1)).toString()
                            .trim().trimEnd('.', '。', ';', '；')
                        assertTrue("Check directions do not leave a one-character final line: $lastLine",
                            lastLine.length > 1)
                        assertFalse(guide.findViewWithTag<View>("onboarding-tier-card").isShown)
                        assertWithinScrollViewport(scroll,
                            guide.findViewWithTag("onboarding-check-title-BLUETOOTH_PERMISSION"), height)
                        assertTrue(guide.findViewWithTag<View>(
                            "onboarding-check-card-BLUETOOTH_PERMISSION").isShown)
                        assertEquals(activity.getString(R.string.setup_how_0),
                            guide.findViewWithTag<TextView>("setup-check-help-BLUETOOTH_PERMISSION").text.toString())
                        assertEquals(View.VISIBLE,
                            guide.findViewWithTag<View>("setup-fix-BLUETOOTH_PERMISSION").visibility)
                        assertEquals(View.GONE,
                            guide.findViewWithTag<View>("setup-fix-BLUETOOTH_POWER").visibility)
                    }
                    OnboardingProgress.SUMMARY -> {
                        val badge = guide.findViewWithTag<TextView>("onboarding-summary-tier-badge")
                        assertTrue(badge.isShown)
                        assertWithinScrollViewport(scroll, badge, height)
                    }
                }
            }
            for (tag in listOf("onboarding-primary", "onboarding-secondary")) {
                val action = button(activity, tag)
                if (!action.isShown) continue
                val rect = Rect(0, 0, action.width, action.height)
                root.offsetDescendantRectToMyCoords(action, rect)
                assertTrue("Action must stay in viewport: $tag $rect", rect.top >= 0 && rect.bottom <= height)
                assertTrue("$tag height ${action.height}", action.height >=
                    if (tag == "onboarding-secondary") 44 else 48)
                assertTrue("Tablet CTA must not stretch edge to edge", action.width <= 560)
            }
            val sidebar = activity.findViewById<View>(R.id.categorySidebar)
            if (sidebar != null) assertFalse("Setup cannot be bypassed accidentally through the tablet sidebar", sidebar.isShown)
            val skip = activity.findViewById<View>(R.id.btnNavAction)
            assertTrue(skip.isShown && skip.isEnabled)
            if (fontScale >= 1.5f && step == OnboardingProgress.WELCOME) {
                assertEquals(activity.getString(R.string.setup_full_skip_compact), (skip as TextView).text)
                assertEquals(activity.getString(R.string.setup_full_skip), skip.contentDescription)
            }
            val maxScroll = (scroll.getChildAt(0).height - scroll.height).coerceAtLeast(0)
            if (maxScroll > 0) {
                scroll.scrollTo(0, maxScroll)
                layout(root, width, height)
                capture(root, "$name-step-${step + 1}-bottom")
                assertGuideBar(activity, name)
                assertTextFits(guide)
                assertEquals("All explanatory content remains reachable", maxScroll, scroll.scrollY)
            }
            if (step == OnboardingProgress.WELCOME) click(activity, "onboarding-primary")
            else if (step != OnboardingProgress.SUMMARY) click(activity, "onboarding-secondary")
        }
        assertNull(shadowOf(activity).lastRequestedPermission)
        assertTrue(activity.serviceStarts.isEmpty())
        click(activity, "onboarding-primary")
        layout(root, width, height)
        assertHome(activity)
        assertNull("Home must release the guide title", activity.findViewById<TextView>(R.id.tvNavTitle).contentDescription)
        activity.findViewById<View>(R.id.categorySidebar)?.let { assertTrue(it.isShown) }
    }

    private fun assertGuideBar(activity: MainActivity, name: String) {
        val title = activity.findViewById<TextView>(R.id.tvNavTitle)
        val back = activity.findViewById<View>(R.id.btnBack)
        val skip = activity.findViewById<TextView>(R.id.btnNavAction)
        if (name.contains("dark")) {
            assertEquals(Configuration.UI_MODE_NIGHT_YES,
                activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
        }
        val full = activity.getString(R.string.onboarding_title)
        if (name.startsWith("english")) {
            assertEquals("Setup", title.text.toString())
            assertEquals("Getting started", title.contentDescription?.toString())
        } else {
            assertEquals(full, title.text.toString())
        }
        assertEquals(full, (title.contentDescription ?: title.text).toString())
        assertTrue("The guide title must be visible", title.isShown && title.width > 0)
        assertEquals(1, title.lineCount)
        assertTextFits(title)
        assertTrue("Title must clear Back", !back.isShown || back.right <= title.left)
        assertTrue("Title must clear Skip", title.right <= skip.left)
        assertTrue(skip.isShown && skip.isEnabled)
        assertEquals(activity.getString(R.string.setup_full_skip), skip.contentDescription)
        assertEquals(1, skip.lineCount)
        assertEquals(0, skip.layout.getEllipsisCount(0))
        assertEquals(skip.text.length, skip.layout.getLineEnd(0))
    }

    private fun enableXiaomiHostEvidence(activity: MainActivity) {
        installHostPackage("com.android.settings")
        installHostPackage("com.milink.service")
        installHostPackage("com.miui.securitycenter")
        android.provider.Settings.Global.putInt(app.contentResolver,
            android.provider.Settings.Global.BOOT_COUNT, 1)
        me.hyperpods.bridge.service.HostCapabilityEvidence.record(activity,
            me.hyperpods.bridge.service.HostCapabilityEvidence.SETTINGS, wired = true,
            observed = SystemClock.elapsedRealtime())
    }

    private fun launch(saved: Bundle? = null): ActivityController<RecoveryTestActivity> {
        val intent = Intent(app, RecoveryTestActivity::class.java).putExtra("use_preview", false)
        val controller = Robolectric.buildActivity(RecoveryTestActivity::class.java, intent)
        controllers.add(controller)
        if (saved == null) controller.setup() else controller.setup(saved)
        return controller
    }

    private fun guide(activity: MainActivity): OnboardingView = activity.findViewById(R.id.onboardingView)
    private fun connectionModel(activity: MainActivity): ConnectionRecoveryModel =
        ViewModelProvider(activity)[ConnectionRecoveryModel::class.java]
    private fun button(activity: MainActivity, tag: String): Button = guide(activity).findViewWithTag(tag)
    private fun click(activity: MainActivity, tag: String) { assertTrue(button(activity, tag).performClick()) }
    private fun assertStep(activity: MainActivity, expected: Int) {
        assertNotNull(guide(activity))
        assertTrue(guide(activity).isShown)
        assertEquals(expected, field<Int>(activity, "onboardingStep"))
    }
    private fun assertHome(activity: MainActivity) {
        assertNull(activity.findViewById<View>(R.id.onboardingView))
        assertNotNull(activity.findViewById<View>(R.id.homeHeader))
    }
    private fun assertWithinScrollViewport(scroll: NestedScrollView, child: View, height: Int) {
        val bounds = Rect(0, 0, child.width, child.height)
        scroll.offsetDescendantRectToMyCoords(child, bounds)
        assertTrue("Important onboarding content must be visible above the footer: ${child.tag} $bounds",
            bounds.top >= scroll.paddingTop && bounds.bottom <= minOf(height, scroll.height - scroll.paddingBottom))
    }
    private fun grantBluetooth() = shadowOf(app).grantPermissions(
        Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
    private fun replyToPermission(activity: MainActivity, granted: Boolean) {
        val request = shadowOf(activity).lastRequestedPermission
        @Suppress("DEPRECATION")
        activity.onRequestPermissionsResult(request.requestCode, request.requestedPermissions,
            IntArray(request.requestedPermissions.size) {
                if (granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
            })
    }
    private fun deliverBinder(activity: RecoveryTestActivity) {
        field<ServiceConnection>(activity, "conn").onServiceConnected(
            ComponentName(activity, me.hyperpods.bridge.service.AirPodsControlService::class.java),
            activity.controlFixture.asBinder())
    }
    private fun installSnapshotProxy(activity: RecoveryTestActivity, snapshot: ControlUiSnapshot) {
        val device = activity.controlFixture
        val proxy = object : IAirPodsControl by device {
            override fun getUiSnapshot(): Bundle = ControlUiSnapshotCodec.encode(snapshot)
        }
        val binder = android.os.Binder().apply { attachInterface(proxy, "me.hyperpods.bridge.IAirPodsControl") }
        field<ServiceConnection>(activity, "conn").onServiceConnected(
            ComponentName(activity, me.hyperpods.bridge.service.AirPodsControlService::class.java), binder)
        awaitLiveSnapshot()
    }
    private fun installHostPackage(name: String) {
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = name
            versionName = "1"
            @Suppress("DEPRECATION") versionCode = 1
            applicationInfo = ApplicationInfo().apply {
                packageName = name
                flags = ApplicationInfo.FLAG_SYSTEM
            }
        })
    }
    private fun invoke(activity: MainActivity, method: String) {
        MainActivity::class.java.getDeclaredMethod(method).apply { isAccessible = true }.invoke(activity)
    }
    @Suppress("UNCHECKED_CAST")
    private fun <T> field(activity: MainActivity, name: String): T = MainActivity::class.java
        .getDeclaredField(name).apply { isAccessible = true }.get(activity) as T
    private fun idle(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)
    private fun layout(root: View, width: Int, height: Int) {
        repeat(3) {
            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, width, height)
            root.viewTreeObserver.dispatchOnGlobalLayout()
            idle(16)
        }
    }
    private fun texts(view: View) = descendants(view).filterIsInstance<TextView>().map { it.text.toString() }
    private fun descendants(view: View): List<View> = buildList {
        add(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) addAll(descendants(view.getChildAt(index)))
    }
    private fun assertTextFits(view: View) {
        for (text in descendants(view).filterIsInstance<TextView>().filter { it.isShown && it.text.isNotBlank() }) {
            val layout = text.layout
            assertNotNull("Text must be laid out: ${text.text}", layout)
            assertEquals("No hidden trailing text: ${text.text}", text.text.length, layout.getLineEnd(layout.lineCount - 1))
            for (line in 0 until layout.lineCount) {
                assertEquals("No ellipsized guide text: ${text.text}", 0, layout.getEllipsisCount(line))
                assertTrue("No horizontal clipping: ${text.text}", layout.getLineMax(line) <=
                    text.width - text.compoundPaddingLeft - text.compoundPaddingRight + 1f)
            }
            assertTrue("No vertical clipping: ${text.text}", layout.height <=
                text.height - text.compoundPaddingTop - text.compoundPaddingBottom)
        }
    }
    private fun capture(root: View, name: String) {
        val dir = System.getenv("HP_RENDER_EVIDENCE_DIR")?.let { File(it).apply { mkdirs() } } ?: return
        val output = File(dir, "$name.png")
        assertFalse("Do not overwrite earlier evidence", output.exists())
        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        try {
            root.draw(Canvas(bitmap))
            output.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
    }
}
