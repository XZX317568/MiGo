package me.hyperpods.bridge.ui

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.widget.AppCompatButton
import androidx.lifecycle.ViewModelProvider
import java.io.File
import java.time.Duration
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.IAirPodsCallback
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.service.AirPodsControlService
import me.hyperpods.bridge.R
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock

/**
 * Opt-in with -PhpUiRender. Run against the integrated MainActivity and page_home,
 * not copies of their reconnect/dispatch logic. The test Activity intercepts only
 * Android service operations; no real service, Bluetooth or permission dialog runs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    manifest = Config.NONE,
    qualifiers = "zh-rCN-w400dp-h800dp-mdpi",
    application = Application::class
)
@LooperMode(LooperMode.Mode.PAUSED)
class ConnectionRecoveryActivityTest {
    private val controllers = mutableListOf<ActivityController<RecoveryTestActivity>>()
    private lateinit var originalClock: () -> Long

    @Before fun setUp() {
        originalClock = HpControlBus.monotonicMs
        HpControlBus.monotonicMs = { SystemClock.elapsedRealtime() }
        HpControlBus.attach(null)
        UiSessionRegistry.resetForTest()
        RuntimeEnvironment.getApplication().getSharedPreferences("hyperpods_settings", 0).edit()
            .putInt(OnboardingProgress.KEY, OnboardingProgress.COMPLETE).commit()
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.POST_NOTIFICATIONS,
            // Config.NONE omits AndroidX's manifest-merged receiver permission;
            // pre-33 ContextCompat verifies it while emulating RECEIVER_NOT_EXPORTED.
            RuntimeEnvironment.getApplication().packageName +
                ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
        )
    }

    @After fun tearDown() {
        controllers.asReversed().forEach { it.close() }
        controllers.clear()
        HpControlBus.attach(null)
        HpControlBus.monotonicMs = originalClock
        UiSessionRegistry.resetForTest()
    }

    @Test fun stoppedStateCallbacksDoNotReadBinderAndResumeGetsTheLatestState() {
        val controller = launch()
        val activity = controller.get()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
        controller.pause().stop()
        activity.controlFixture.connectedReads = 0

        repeat(3) {
            activity.controlFixture.publishConnected(true)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        }

        assertEquals("A stopped page must not read Binder on each state push",
            0, activity.controlFixture.connectedReads)
        controller.start().resume().visible()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
        assertTrue("Returning to the page must read current state", activity.controlFixture.connectedReads > 0)
        assertRecovery(activity, ConnectionRecovery.State.HIDDEN)
    }

    @Test fun stoppingCancelsAnAlreadyCoalescedPageRefresh() {
        val controller = launch()
        val activity = controller.get()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
        activity.controlFixture.publishConnected(true)
        shadowOf(Looper.getMainLooper()).idle()
        controller.pause().stop()
        activity.controlFixture.connectedReads = 0

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))

        assertEquals("The 60ms coalesced UI refresh must not survive onStop",
            0, activity.controlFixture.connectedReads)
    }

    @Test fun stoppedBatteryBroadcastsDoNotReadBinder() {
        val controller = launch()
        val activity = controller.get()
        activity.controlFixture.publishConnected(true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
        controller.pause().stop()
        activity.controlFixture.connectedReads = 0

        repeat(3) {
            RuntimeEnvironment.getApplication().sendBroadcast(
                Intent(AirPodsControlService.ACTION_STATE_CHANGED)
                    .setPackage(activity.packageName)
                    .putExtra(AirPodsControlService.EXTRA_DEVICE_ADDRESS, "00:00:00:00:00:01"))
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        }

        assertEquals("A stopped page must not parse current-session broadcasts through Binder",
            0, activity.controlFixture.connectedReads)
    }

    @Test fun hiddenConnectionDeadlineDoesNotRefreshUiAndStillExpiresOnReturn() {
        val controller = launch()
        val activity = controller.get()
        reconnect(activity)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
        controller.pause().stop()
        activity.controlFixture.connectedReads = 0

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ConnectionRecovery.TIMEOUT_MS))

        assertEquals("A retained deadline must not repaint the stopped page",
            0, activity.controlFixture.connectedReads)
        controller.start().resume().visible()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
        assertRecovery(activity, ConnectionRecovery.State.RETRY)
        assertFalse(recovery(activity).pending)
        assertEquals("Returning must not issue another request", 1, activity.controlFixture.connectRequests)
    }

    @Test fun stoppingDoesNotCancelAnExplicitRequestWaitingForItsBinder() {
        val controller = launch(preview = false)
        val activity = controller.get()
        reconnect(activity)
        controller.pause().stop()

        deliverBinder(activity)
        deliverBinder(activity)

        assertEquals("The user-authorized request still dispatches once", 1,
            activity.controlFixture.connectRequests)
        assertTrue(recovery(activity).pending)
        controller.start().resume().visible()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
        assertRecovery(activity, ConnectionRecovery.State.CONNECTING)
        assertEquals(1, activity.controlFixture.connectRequests)
    }

    @Test fun stoppingOneWindowDoesNotSuspendTheOtherWindow() {
        val first = launch()
        val second = launch()
        first.pause().stop()
        val visible = second.get()
        visible.controlFixture.connectedReads = 0

        visible.controlFixture.publishConnected(true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))

        assertTrue("The remaining visible window still reads state", visible.controlFixture.connectedReads > 0)
        assertRecovery(visible, ConnectionRecovery.State.HIDDEN)
        assertTrue(UiSessionRegistry.isAnySurfaceVisible())
    }

    @Test fun aBinderArrivingAfterStopDefersObservationUntilThePageReturns() {
        val controller = launch(preview = false)
        val activity = controller.get()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
        controller.pause().stop()
        activity.controlFixture.connectedReads = 0

        deliverBinder(activity)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))

        assertEquals("A delayed passive binding must not wake stopped UI readers",
            0, activity.controlFixture.connectedReads)
        assertEquals(0, activity.controlFixture.connectRequests)
        controller.start().resume().visible()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
        awaitLiveSnapshot()
        assertTrue(activity.controlFixture.connectedReads > 0)
    }

    @Test fun aVisibleWindowsFanOutDoesNotRefreshAHiddenWindowsViews() {
        val first = launch()
        val second = launch()
        class RowObserver(activity: MainActivity) : View(activity), HpControlBus.Client {
            var refreshes = 0
            override fun onHpStateChanged() {
                refreshes++
                HpControlBus.read(false) { it.isConnected }
            }
        }
        val hiddenRow = RowObserver(first.get())
        val visibleRow = RowObserver(second.get())
        first.get().findViewById<ViewGroup>(R.id.appRoot).addView(hiddenRow, ViewGroup.LayoutParams(1, 1))
        second.get().findViewById<ViewGroup>(R.id.appRoot).addView(visibleRow, ViewGroup.LayoutParams(1, 1))
        HpControlBus.register(hiddenRow)
        HpControlBus.register(visibleRow)
        try {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
            hiddenRow.refreshes = 0
            visibleRow.refreshes = 0
            first.pause().stop()
            visibleRow.visibility = View.GONE
            assertTrue(hiddenRow.isAttachedToWindow)
            assertTrue(visibleRow.isAttachedToWindow)
            HpControlBus.notifyChanged()

            assertEquals("An attached row in the hidden window must not receive UI work", 0, hiddenRow.refreshes)
            assertEquals("An unsupported/GONE row in a visible window can become available again",
                1, visibleRow.refreshes)

            first.start().resume().visible()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
            assertTrue("The returning window receives the fresh state", hiddenRow.refreshes > 0)
        } finally {
            HpControlBus.unregister(hiddenRow)
            HpControlBus.unregister(visibleRow)
        }
    }

    @Test fun aBinderArrivingBetweenStartAndResumeBecomesVisibleOnResume() {
        val intent = Intent(RuntimeEnvironment.getApplication(), RecoveryTestActivity::class.java)
            .putExtra("use_preview", false)
        val controller = Robolectric.buildActivity(RecoveryTestActivity::class.java, intent)
        controllers += controller
        controller.create().start().postCreate(null)
        val activity = controller.get()
        activity.controlFixture.connected = true

        deliverBinder(activity)
        controller.resume().visible()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
        awaitLiveSnapshot()
        assertTrue(HpControlBus.isBound)
        assertTrue(HpControlBus.isConnected)
        assertRecovery(activity, ConnectionRecovery.State.HIDDEN)
    }

    @Test fun boundDoubleClickDispatchesExactlyOnceAndDoesNotStartASecondPath() {
        val activity = launch().get()

        reconnect(activity)
        reconnect(activity)
        invoke(activity, "dispatchConnectionRequest")

        assertEquals(1, activity.controlFixture.connectRequests)
        assertRecovery(activity, ConnectionRecovery.State.CONNECTING)
        assertEquals("The header must describe the same pending request as the recovery action",
            activity.getString(R.string.connection_connecting_action),
            androidx.core.view.ViewCompat.getStateDescription(activity.findViewById(R.id.tvNavTitle)))
        assertFalse(primary(activity).isEnabled)
        assertTrue("An already-bound reconnect needs no service-start intent", activity.serviceStarts.isEmpty())
        assertNoConnectIntent(activity)
    }

    @Test fun waitingForTheBinderDispatchesOnceWhenTheRealBindingCallbackArrives() {
        val activity = launch(preview = false).get()
        assertTrue("Normal cold startup must still request a service binding", activity.bindRequests > 0)
        assertEquals("Cold binding alone is not an explicit connection request", 0,
            activity.controlFixture.connectRequests)
        assertFalse(recovery(activity).pending)

        reconnect(activity)
        reconnect(activity)
        invoke(activity, "dispatchConnectionRequest")
        assertEquals(0, activity.controlFixture.connectRequests)
        assertRecovery(activity, ConnectionRecovery.State.CONNECTING)

        deliverBinder(activity)
        invoke(activity, "dispatchConnectionRequest")
        deliverBinder(activity)

        assertEquals(1, activity.controlFixture.connectRequests)
        assertRecovery(activity, ConnectionRecovery.State.CONNECTING)
        assertNoConnectIntent(activity)
    }

    @Test fun permanentlyDeniedPermissionOpensThisAppsDetailsAndResumesOnReturn() {
        val activity = launch().get()
        denyBluetooth()
        activity.getSharedPreferences("hyperpods_settings", 0).edit()
            .putBoolean("asked_bluetooth_permission", true).commit()
        invoke(activity, "refresh")
        assertRecovery(activity, ConnectionRecovery.State.PERMISSION)
        assertEquals("前往应用设置", primary(activity).text.toString())

        primary(activity).performClick()

        val settingsIntent = shadowOf(activity).nextStartedActivity
        assertEquals(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, settingsIntent.action)
        assertEquals("package:${activity.packageName}", settingsIntent.data.toString())
        assertTrue(field<Boolean>(activity, "connectAfterPermission"))

        grantBluetooth()
        invoke(activity, "onResume")
        assertFalse(field<Boolean>(activity, "connectAfterPermission"))
        assertEquals(1, activity.controlFixture.connectRequests)
        assertRecovery(activity, ConnectionRecovery.State.CONNECTING)
        assertNoConnectIntent(activity)
    }

    @Test @Config(sdk = [29, 30])
    fun olderAndroidOffersTheLocationPermissionRequiredByTheActualService() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val service = Robolectric.buildService(AirPodsControlService::class.java).get()
        val serviceApi = AirPodsControlService::class.java.getDeclaredField("binder").let {
            it.isAccessible = true; it.get(service) as IAirPodsControl
        }
        assertEquals(AirPodsResult.ERR_PERMISSION, serviceApi.requestConnect())
        assertEquals(AirPodsResult.ERR_PERMISSION, serviceApi.requestConnectDevice("00:11:22:33:44:55"))
        val activity = launch().get()
        assertRecovery(activity, ConnectionRecovery.State.PERMISSION)
        assertTrue(primary(activity).performClick())
        val request = shadowOf(activity).lastRequestedPermission
        assertNotNull("The recovery action must launch the permission the service requires", request)
        assertEquals(listOf(Manifest.permission.ACCESS_FINE_LOCATION), request.requestedPermissions.toList())
        assertEquals(0, activity.controlFixture.connectRequests)
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        @Suppress("DEPRECATION")
        activity.onRequestPermissionsResult(request.requestCode, request.requestedPermissions,
            IntArray(request.requestedPermissions.size) { PackageManager.PERMISSION_GRANTED })
        assertEquals(1, activity.controlFixture.connectRequests)
        assertRecovery(activity, ConnectionRecovery.State.CONNECTING)
        assertNoConnectIntent(activity)
    }

    @Test @Config(sdk = [29, 30])
    fun olderAndroidDeniedLocationUsesAppSettingsAndContinuesOnReturn() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        app.getSharedPreferences("hyperpods_settings", 0).edit()
            .putBoolean("asked_bluetooth_permission", true).commit()
        val activity = launch().get()
        assertRecovery(activity, ConnectionRecovery.State.PERMISSION)
        assertEquals("前往应用设置", primary(activity).text.toString())
        assertTrue(primary(activity).performClick())
        val settings = shadowOf(activity).nextStartedActivity
        assertEquals(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, settings.action)
        assertEquals("package:${activity.packageName}", settings.data.toString())
        assertEquals(0, activity.controlFixture.connectRequests)
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        invoke(activity, "onResume")
        assertEquals(1, activity.controlFixture.connectRequests)
        assertRecovery(activity, ConnectionRecovery.State.CONNECTING)
    }

    @Test fun modernAndroidDoesNotRequireTheLegacyLocationPermission() {
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val activity = launch().get()
        assertRecovery(activity, ConnectionRecovery.State.DISCONNECTED)
        reconnect(activity)
        assertEquals(1, activity.controlFixture.connectRequests)
        assertRecovery(activity, ConnectionRecovery.State.CONNECTING)
        assertNull(shadowOf(activity).lastRequestedPermission)
    }

    @Test fun coldStartupBindingWithoutAnExplicitRequestDoesNotRequestConnect() {
        val activity = launch(preview = false).get()

        deliverBinder(activity)
        invoke(activity, "dispatchConnectionRequest")

        assertEquals(0, activity.controlFixture.connectRequests)
        assertFalse(recovery(activity).pending)
        assertRecovery(activity, ConnectionRecovery.State.DISCONNECTED)
    }

    @Test fun recreationWhileWaitingForTheBinderKeepsTheExplicitRequest() {
        val controller = launch(preview = false)
        val original = controller.get()
        reconnect(original)
        shadowOf(Looper.getMainLooper()).idleFor(4_000, TimeUnit.MILLISECONDS)
        val request = recovery(original)
        val deadline = SystemClock.elapsedRealtime() + request.remainingMs(SystemClock.elapsedRealtime())!!

        controller.recreate()
        val recreated = controller.get()
        val pendingAfterRotation = recovery(recreated).pending
        deliverBinder(recreated)
        invoke(recreated, "dispatchConnectionRequest")
        println("RECOVERY_ROTATION pending=$pendingAfterRotation dispatched=${recreated.controlFixture.connectRequests} remaining=${recovery(recreated).remainingMs(SystemClock.elapsedRealtime())}")

        assertEquals("Rotation must not lose an explicit request that was waiting for its Binder", 1,
            recreated.controlFixture.connectRequests)
        assertTrue(pendingAfterRotation)
        assertSame(request, recovery(recreated))
        assertEquals("Rotation does not restart the 15-second budget", deadline,
            SystemClock.elapsedRealtime() + recovery(recreated).remainingMs(SystemClock.elapsedRealtime())!!)
        assertRecovery(recreated, ConnectionRecovery.State.CONNECTING)
        assertNoConnectIntent(recreated)
    }

    @Test fun recreationAfterDispatchKeepsWaitingWithoutResendingOrExtendingItsDeadline() {
        val controller = launch()
        val original = controller.get()
        reconnect(original)
        assertEquals(1, original.controlFixture.connectRequests)
        shadowOf(Looper.getMainLooper()).idleFor(7_000, TimeUnit.MILLISECONDS)
        val deadline = SystemClock.elapsedRealtime() + recovery(original).remainingMs(SystemClock.elapsedRealtime())!!

        controller.recreate()
        val recreated = controller.get()
        val stateBeforeClick = field<ConnectionRecovery.State?>(surface(recreated), "displayedState", ConnectionRecoveryView::class.java)
        deliverBinder(recreated)
        reconnect(recreated)
        println("RECOVERY_ROTATION dispatchedBefore=1 stateAfter=$stateBeforeClick duplicateRequests=${recreated.controlFixture.connectRequests}")

        assertEquals("Recreating the UI is not a second connection request", 0,
            recreated.controlFixture.connectRequests)
        assertRecovery(recreated, ConnectionRecovery.State.CONNECTING)
        assertEquals(recreated.getString(R.string.connection_connecting_action),
            androidx.core.view.ViewCompat.getStateDescription(recreated.findViewById(R.id.tvNavTitle)))
        assertFalse(primary(recreated).isEnabled)
        val remaining = recovery(recreated).remainingMs(SystemClock.elapsedRealtime())!!
        assertEquals(deadline, SystemClock.elapsedRealtime() + remaining)
        shadowOf(Looper.getMainLooper()).idleFor(remaining, TimeUnit.MILLISECONDS)
        assertRecovery(recreated, ConnectionRecovery.State.RETRY)
        assertNotEquals(recreated.getString(R.string.connection_connecting_action),
            androidx.core.view.ViewCompat.getStateDescription(recreated.findViewById(R.id.tvNavTitle)))
        assertTrue(primary(recreated).isEnabled)
    }

    @Test fun recreationAfterConnectionTimeoutKeepsTheRetryState() {
        val controller = launch()
        reconnect(controller.get())
        shadowOf(Looper.getMainLooper()).idleFor(ConnectionRecovery.TIMEOUT_MS, TimeUnit.MILLISECONDS)
        assertRecovery(controller.get(), ConnectionRecovery.State.RETRY)

        controller.recreate()

        assertRecovery(controller.get(), ConnectionRecovery.State.RETRY)
        assertEquals(0, controller.get().controlFixture.connectRequests)
        assertFalse(recovery(controller.get()).pending)
    }

    @Test fun recreationAfterTheDeadlineCannotDispatchTheOldUnsentRequest() {
        val controller = launch(preview = false)
        reconnect(controller.get())
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(ConnectionRecovery.TIMEOUT_MS + 1))

        controller.recreate()
        val recreated = controller.get()
        deliverBinder(recreated)

        assertRecovery(recreated, ConnectionRecovery.State.RETRY)
        assertFalse(recovery(recreated).pending)
        assertFalse(handler(recreated).hasCallbacks(timeout(recreated)))
        assertEquals(0, recreated.controlFixture.connectRequests)
    }

    @Test fun finishingTheActivityDoesNotGiveANewLaunchItsOldRequest() {
        val original = launch(preview = false)
        reconnect(original.get())
        original.get().finish()
        original.close()
        controllers.remove(original)

        val next = launch(preview = false).get()
        deliverBinder(next)

        assertFalse(recovery(next).pending)
        assertEquals(0, next.controlFixture.connectRequests)
        assertRecovery(next, ConnectionRecovery.State.DISCONNECTED)
    }

    @Test fun aLateBinderCannotDispatchAnExpiredRequestBeforeTheTimeoutRunnableRuns() {
        val activity = launch(preview = false).get()
        reconnect(activity)
        assertTrue(handler(activity).hasCallbacks(timeout(activity)))

        // Deep sleep advances elapsedRealtime but not Handler uptime. This makes
        // dispatch itself prove it expires the request, rather than relying on
        // the scheduled timeout to happen first.
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(ConnectionRecovery.TIMEOUT_MS + 1))
        assertTrue("The Handler timeout has deliberately not run yet", recovery(activity).pending)
        deliverBinder(activity)
        invoke(activity, "dispatchConnectionRequest")

        assertEquals(0, activity.controlFixture.connectRequests)
        assertFalse(recovery(activity).pending)
        assertRecovery(activity, ConnectionRecovery.State.RETRY)
        assertFalse(handler(activity).hasCallbacks(timeout(activity)))
    }

    @Test fun aMissingBinderStillReachesRetryAtTheSingleScheduledTimeout() {
        val activity = launch(preview = false).get()
        reconnect(activity)

        shadowOf(Looper.getMainLooper()).idleFor(ConnectionRecovery.TIMEOUT_MS, TimeUnit.MILLISECONDS)

        assertEquals(0, activity.controlFixture.connectRequests)
        assertFalse(recovery(activity).pending)
        assertRecovery(activity, ConnectionRecovery.State.RETRY)
        assertTrue(primary(activity).isEnabled)
        assertFalse(handler(activity).hasCallbacks(timeout(activity)))
    }

    @Test fun aRejectedRequestImmediatelyOffersRetryInsteadOfLeavingTheSpinner() {
        val activity = launch().get()
        activity.controlFixture.connectResult = -4

        reconnect(activity)

        assertEquals(1, activity.controlFixture.connectRequests)
        assertFalse(recovery(activity).pending)
        assertRecovery(activity, ConnectionRecovery.State.RETRY)
        assertTrue(primary(activity).isEnabled)
        assertFalse(handler(activity).hasCallbacks(timeout(activity)))
    }

    @Test fun aBinderFailureImmediatelyOffersRetryInsteadOfLeavingTheSpinner() {
        val activity = launch().get()
        activity.controlFixture.connectFailure = IllegalStateException("test binder unavailable")

        reconnect(activity)

        assertEquals(1, activity.controlFixture.connectRequests)
        assertFalse(recovery(activity).pending)
        assertRecovery(activity, ConnectionRecovery.State.RETRY)
        assertTrue(primary(activity).isEnabled)
        assertFalse(handler(activity).hasCallbacks(timeout(activity)))
    }

    @Test fun acceptedIsNotConnectedButAConfirmedConnectionHidesRecovery() {
        val activity = launch().get()
        reconnect(activity)
        assertEquals(1, activity.controlFixture.connectRequests)
        assertRecovery(activity, ConnectionRecovery.State.CONNECTING)

        activity.controlFixture.publishConnected(true)
        shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)

        assertRecovery(activity, ConnectionRecovery.State.HIDDEN)
        assertFalse(recovery(activity).pending)
        assertFalse(handler(activity).hasCallbacks(timeout(activity)))
        invoke(activity, "dispatchConnectionRequest")
        assertEquals(1, activity.controlFixture.connectRequests)
    }

    @Test fun permissionActionCancelsPendingAndResumesOneRequestAfterAuthorization() {
        val activity = launch().get()
        reconnect(activity)
        assertTrue(recovery(activity).pending)
        denyBluetooth()
        invoke(activity, "refresh")
        assertRecovery(activity, ConnectionRecovery.State.PERMISSION)
        assertTrue(primary(activity).isEnabled)

        assertTrue(primary(activity).performClick())

        assertFalse("The permission action must not be swallowed by pending", recovery(activity).pending)
        assertTrue(field<Boolean>(activity, "connectAfterPermission"))
        assertFalse(handler(activity).hasCallbacks(timeout(activity)))
        val request = shadowOf(activity).lastRequestedPermission
        assertNotNull("The actual permission launcher must be invoked", request)
        assertEquals(setOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN),
            request.requestedPermissions.toSet())
        assertEquals(1, activity.controlFixture.connectRequests)

        grantBluetooth()
        @Suppress("DEPRECATION")
        activity.onRequestPermissionsResult(request.requestCode, request.requestedPermissions,
            IntArray(request.requestedPermissions.size) { PackageManager.PERMISSION_GRANTED })

        assertFalse(field<Boolean>(activity, "connectAfterPermission"))
        assertEquals("One new explicit request resumes after permission is granted", 2,
            activity.controlFixture.connectRequests)
        assertRecovery(activity, ConnectionRecovery.State.CONNECTING)
        assertNoConnectIntent(activity)
    }

    @Test fun pendingPermissionIntentSurvivesActivityRecreation() {
        val original = launch(preview = false)
        val activity = original.get()
        reconnect(activity)
        denyBluetooth()
        reconnect(activity)
        assertTrue(field<Boolean>(activity, "connectAfterPermission"))
        val savedState = Bundle()
        original.saveInstanceState(savedState)
        assertTrue(savedState.getBoolean("hp_connect_after_permission"))
        original.close()
        controllers.remove(original)

        // Authorization may finish while the old instance is being destroyed.
        // A fresh Activity must consume the saved explicit intent, not merely bind.
        grantBluetooth()
        val recreated = launch(preview = false, savedState = savedState).get()
        assertFalse(field<Boolean>(recreated, "connectAfterPermission"))
        assertTrue(recovery(recreated).pending)
        deliverBinder(recreated)
        invoke(recreated, "dispatchConnectionRequest")

        assertEquals(1, recreated.controlFixture.connectRequests)
        assertRecovery(recreated, ConnectionRecovery.State.CONNECTING)
        assertNoConnectIntent(recreated)
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h800dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aLongTitleAvoidsBackAndDoneEvenWhenOnlyTheActionWidthChanges() {
        val activity = launch().get()
        activity.openPage("device")
        shadowOf(Looper.getMainLooper()).idleFor(400, TimeUnit.MILLISECONDS)
        activity.openRenamePage(activity.findViewById(R.id.rowName))
        shadowOf(Looper.getMainLooper()).idleFor(400, TimeUnit.MILLISECONDS)
        val title = activity.findViewById<TextView>(R.id.tvNavTitle)
        val back = activity.findViewById<View>(R.id.btnBack)
        val done = activity.findViewById<TextView>(R.id.btnNavAction)
        val bar = activity.findViewById<View>(R.id.navBar)
        title.text = "一副名字非常非常长的 AirPods Pro 耳机设备"
        layoutNarrow(activity)
        val before = navGeometry(title, back, done)
        println("nav before widening: $before")
        assertEquals(before, View.VISIBLE, back.visibility)
        assertEquals(before, View.VISIBLE, done.visibility)
        assertTitleBetween(title, back, done)
        assertEquals(before, expectedTitleLimit(activity, back, done), title.maxWidth)
        val firstLimit = title.maxWidth
        val barWidth = bar.width
        val firstDoneWidth = done.width

        // Same bar bounds; only a child changes size. This exercises the global
        // layout listener, not a manual call to fitNavTitle or a bar-size change.
        // Native graphics matters: legacy ShadowPaint measures character count,
        // ignoring textSize, so its 1.6x font need not make this child any wider.
        done.setTextSize(TypedValue.COMPLEX_UNIT_PX, done.textSize * 1.6f)
        layoutNarrow(activity)

        val after = navGeometry(title, back, done)
        val diagnostic = "before=[$before]; after=[$after]"
        println("nav after widening: $after")
        assertEquals(diagnostic, barWidth, bar.width)
        assertTrue("The test must actually widen Done: $diagnostic", done.width > firstDoneWidth)
        val edge = activity.resources.getDimensionPixelSize(R.dimen.hp_page_margin)
        val backReserve = back.right + edge
        val actionReserve = bar.width - done.left + edge
        assertTrue("Wider Done must exceed Back's reservation to change max(back, action): $diagnostic",
            actionReserve > backReserve)
        assertEquals(diagnostic, expectedTitleLimit(activity, back, done), title.maxWidth)
        assertTrue("A wider governing action must reduce the title allowance: $diagnostic", title.maxWidth < firstLimit)
        assertTitleBetween(title, back, done)
        val settledLimit = title.maxWidth
        layoutNarrow(activity)
        assertEquals("The title constraint must settle instead of oscillating: ${navGeometry(title, back, done)}",
            settledLimit, title.maxWidth)

        val root = activity.findViewById<View>(R.id.appRoot)
        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bitmap))
        val output = File(System.getenv("HP_RENDER_EVIDENCE_DIR") ?: "../../docs/uxdaily1-evidence/native-render",
            "nav-long-title.png")
        output.parentFile.mkdirs()
        output.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private fun launch(preview: Boolean = true, savedState: Bundle? = null): ActivityController<RecoveryTestActivity> {
        val intent = Intent(RuntimeEnvironment.getApplication(), RecoveryTestActivity::class.java)
            .putExtra("use_preview", preview)
        val controller = Robolectric.buildActivity(RecoveryTestActivity::class.java, intent)
        controllers.add(controller)
        if (savedState == null) controller.setup() else controller.setup(savedState)
        return controller
    }

    private fun reconnect(activity: MainActivity) = invoke(activity, "reconnect")
    private fun recovery(activity: MainActivity): ConnectionRecovery =
        ViewModelProvider(activity)[ConnectionRecoveryModel::class.java].recovery
    private fun handler(activity: MainActivity): Handler = field(activity, "uiHandler")
    private fun timeout(activity: MainActivity): Runnable = field(activity, "connectionTimeout")
    private fun surface(activity: MainActivity): ConnectionRecoveryView = activity.findViewById(R.id.connectionRecovery)
    private fun primary(activity: MainActivity): AppCompatButton =
        field(surface(activity), "primary", ConnectionRecoveryView::class.java)

    private fun deliverBinder(activity: RecoveryTestActivity) {
        // Preview-based scenarios did not create an Android registration. This explicit
        // delivery seam establishes the same prerequisite as a real binding callback.
        val registered = MainActivity::class.java.getDeclaredField("serviceBindingRegistered")
        registered.isAccessible = true
        if (!registered.getBoolean(activity)) invoke(activity, "startAndBind")
        field<ServiceConnection>(activity, "conn").onServiceConnected(SERVICE, activity.controlFixture.asBinder())
        awaitLiveSnapshot()
    }

    private fun assertRecovery(activity: MainActivity, expected: ConnectionRecovery.State) {
        val surface = surface(activity)
        assertEquals(expected, field<ConnectionRecovery.State?>(surface, "displayedState", ConnectionRecoveryView::class.java))
        assertEquals(if (expected == ConnectionRecovery.State.HIDDEN) View.GONE else View.VISIBLE, surface.visibility)
    }

    private fun assertNoConnectIntent(activity: RecoveryTestActivity) {
        assertFalse("requestConnect must not be duplicated through the old request_connect intent",
            activity.serviceStarts.any { it.getBooleanExtra("request_connect", false) })
    }

    private fun grantBluetooth() = shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(
        Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)

    private fun denyBluetooth() = shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(
        Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)

    private fun invoke(target: MainActivity, name: String) {
        MainActivity::class.java.getDeclaredMethod(name).apply { isAccessible = true }.invoke(target)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(target: Any, name: String, owner: Class<*> = MainActivity::class.java): T =
        owner.getDeclaredField(name).apply { isAccessible = true }.get(target) as T

    private fun layoutNarrow(activity: MainActivity) {
        val root = activity.findViewById<View>(R.id.appRoot)
        val bar = activity.findViewById<View>(R.id.navBar)
        // One layout measures the action; global layout sets maxWidth; the next
        // pass measures the title against it. No arbitrary sleeps or unbounded idle.
        repeat(3) {
            root.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, 320, 800)
            bar.viewTreeObserver.dispatchOnGlobalLayout()
        }
    }

    private fun assertTitleBetween(title: TextView, back: View, done: View) {
        val diagnostic = navGeometry(title, back, done)
        assertTrue("Some title must remain visible: $diagnostic", title.width > 0)
        assertTrue("The title must not paint under Back: $diagnostic", title.left >= back.right)
        assertTrue("The title must not paint under Done: $diagnostic", title.right <= done.left)
    }

    private fun expectedTitleLimit(activity: MainActivity, back: View, done: View): Int {
        val bar = activity.findViewById<View>(R.id.navBar)
        val edge = activity.resources.getDimensionPixelSize(R.dimen.hp_page_margin)
        return (bar.width - maxOf(back.right + edge, bar.width - done.left + edge) * 2).coerceAtLeast(0)
    }

    private fun navGeometry(title: TextView, back: View, done: View): String {
        val bar = title.parent as View
        fun bounds(view: View) = "[${view.left},${view.top},${view.right},${view.bottom}]" +
            " measured=${view.measuredWidth}x${view.measuredHeight} layoutRequested=${view.isLayoutRequested}"
        val actionText = (done as? TextView)?.let { " text='${it.text}' textSize=${it.textSize}" }.orEmpty()
        return "bar=${bounds(bar)} direction=${bar.layoutDirection}; back=${bounds(back)}; " +
            "title=${bounds(title)} maxWidth=${title.maxWidth}; done=${bounds(done)}$actionText"
    }

    /** All logic under test is inherited; only external Android operations are recorded. */
    class RecoveryTestActivity : MainActivity() {
        val controlFixture = RecordingControl()
        val serviceStarts = mutableListOf<Intent>()
        var bindRequests = 0
            private set
        var rationaleForBluetooth = false

        override fun shouldShowBluetoothPermissionRationale(permission: String): Boolean =
            rationaleForBluetooth

        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_HyperPodsBridge)
            super.onCreate(savedInstanceState)
        }

        override fun previewControl(): IAirPodsControl? =
            if (intent.getBooleanExtra("use_preview", true)) controlFixture else null

        override fun requestAppState(requestId: String) = Unit

        override fun startService(service: Intent): ComponentName {
            serviceStarts.add(Intent(service))
            return service.component ?: SERVICE
        }

        override fun startForegroundService(service: Intent): ComponentName {
            serviceStarts.add(Intent(service))
            return service.component ?: SERVICE
        }

        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
            bindRequests++
            return true // Delivery is explicit, so tests can cover a delayed Binder.
        }

        override fun unbindService(conn: ServiceConnection) = Unit
    }

    /** Default is the same light AIDL seam used by the existing preview fixture. */
    class RecordingControl : IAirPodsControl.Default() {
        var connected = false
        var connectResult = 0
        var connectFailure: RuntimeException? = null
        var connectRequests = 0
            private set
        private val callbacks = mutableListOf<IAirPodsCallback>()
        private val localBinder: IBinder by lazy {
            Binder().apply { attachInterface(this@RecordingControl, "me.hyperpods.bridge.IAirPodsControl") }
        }

        override fun asBinder(): IBinder = localBinder
        var connectedReads = 0
        override fun isConnected(): Boolean {
            connectedReads++
            return connected
        }
        override fun getLinkState(): Int = if (connected) 0 else 2
        override fun getDeviceName(): String = "AirPods Pro"
        override fun getModelNumber(): String = "A3063"
        override fun getModelName(): String = "AirPods Pro 3"
        override fun getFirmwareVersion(): String = ""
        override fun getSerialNumber(): String = ""
        override fun getConnectedDeviceAddress(): String = if (connected) "00:00:00:00:00:01" else ""
        override fun getStatusMessage(): String = ""
        override fun getToggle(id: String): Boolean = id == "allow_off"
        override fun getBatteryLeft(): Int = -1
        override fun getBatteryRight(): Int = -1
        override fun getBatteryCase(): Int = -1
        override fun registerCallback(callback: IAirPodsCallback) { if (callback !in callbacks) callbacks.add(callback) }
        override fun unregisterCallback(callback: IAirPodsCallback) { callbacks.remove(callback) }
        override fun requestConnect(): Int {
            connectRequests++
            connectFailure?.let { throw it }
            return connectResult
        }

        fun publishConnected(value: Boolean) {
            connected = value
            callbacks.toList().forEach {
                it.onStateChanged(value, 0, -1, -1, -1, false, false, "AirPods Pro", "")
            }
        }
    }

    companion object {
        private val SERVICE = ComponentName("me.hyperpods.bridge", "me.hyperpods.bridge.service.AirPodsControlService")
    }
}

/** Drain the serial capture, its main-thread delivery and any superseding capture.
 * Do not advance virtual time or run delayed connection deadlines. */
internal fun awaitLiveSnapshot() {
    val bus = HpControlBus::class.java
    val reader = bus.getDeclaredField("stateReader").apply { isAccessible = true }
        .get(HpControlBus) as java.util.concurrent.ExecutorService
    val active = bus.getDeclaredField("activeRead").apply { isAccessible = true }
    val main = shadowOf(Looper.getMainLooper())
    main.idle()
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (active.get(HpControlBus) != null) {
        reader.submit {}.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
        main.idle()
    }
}
