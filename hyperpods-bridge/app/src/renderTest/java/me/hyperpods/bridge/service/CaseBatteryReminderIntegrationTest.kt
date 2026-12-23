package me.hyperpods.bridge.service

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.lang.reflect.Proxy
import java.time.Duration
import me.hyperpods.bridge.backend.AirPodsBackend
import me.hyperpods.bridge.backend.CaseBatteryObservation
import me.hyperpods.bridge.backend.CaseBatteryState
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowSystemClock

/** Opt-in with hpUiRender: real preferences/notification owner, no Bluetooth or service startup. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    qualifiers = "zh-rCN-w400dp-h800dp-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class CaseBatteryReminderIntegrationTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val handler = Handler(Looper.getMainLooper())
    private val reminders = mutableListOf<CaseBatteryReminder>()
    private val nm: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private var sequence = 0L

    @Before fun reset() {
        CaseBatteryAlertPreferences.preferences(context).edit().clear().commit()
        nm.cancelAll()
        shadowOf(nm).setNotificationsEnabled(true)
    }

    @After fun close() {
        reminders.forEach { it.close() }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun reminder() = CaseBatteryReminder(context, handler).also { reminders += it }

    private fun state(level: Int = 20, status: Int = 2, link: Boolean = true, session: Long = 1) =
        CaseBatteryState(CaseBatteryObservation(ADDRESS, session, ++sequence,
            SystemClock.elapsedRealtime(), level, status), ADDRESS, link)

    private fun notification() = shadowOf(nm).getNotification(CaseBatteryReminder.NOTIFICATION_ID)

    @Test fun capturedReportSurvivesTheProbeClosingAndOnlyPostsOnce() {
        var live = state()
        val backend = Proxy.newProxyInstance(AirPodsBackend::class.java.classLoader,
            arrayOf(AirPodsBackend::class.java)) { _, method, _ ->
            when (method.name) {
                "caseBatteryObservation" -> live.observation
                "connectedDeviceAddress" -> live.deviceAddress
                "systemLinkUp" -> live.systemLinkUp
                else -> throw AssertionError("Unexpected backend call: ${method.name}")
            }
        } as AirPodsBackend
        val owner = reminder()
        val captured = CaseBatteryState.capture(backend)
        handler.post { owner.onBackendState(captured) }
        live = CaseBatteryState(null, "", true) // Deliberate control standby, not ACL loss.
        shadowOf(Looper.getMainLooper()).idle()
        val first = requireNotNull(notification())
        assertEquals("充电盒电量低", first.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("充电盒电量不高于 20%，记得充电。", first.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals("hyperpods_battery", first.channelId)
        assertEquals(0, first.flags and Notification.FLAG_ONGOING_EVENT)
        assertNotNull(first.contentIntent)
        owner.onBackendState(captured)
        owner.onBackendState(live)
        owner.onBackendState(state(19, session = 2))
        assertSame(first, notification())
        assertTrue(CaseBatteryAlertPreferences.wasNotified(context, ADDRESS))
    }

    @Test fun restoredDisplayCacheAndExpiredQueueNeverNotify() {
        val owner = reminder()
        owner.onBackendState(CaseBatteryState(null, ADDRESS, true))
        assertNull(notification())
        val queued = state()
        ShadowSystemClock.advanceBy(Duration.ofMillis(5_001))
        owner.onBackendState(queued)
        assertNull(notification())
    }

    @Test fun anUnknownInitialSystemLinkDoesNotDiscardARealReportOrCancelProbeStandby() {
        val owner = reminder()
        owner.onBackendState(state(link = false))
        val first = requireNotNull(notification())
        // Reflection may have supplied no ACL observation, even though AACP read succeeded.
        owner.onBackendState(CaseBatteryState(null, "", false))
        assertSame(first, notification())
        owner.onBackendState(state(19, link = false, session = 2))
        assertSame(first, notification())
        owner.onDisconnected(ADDRESS)
        assertNull(notification())
    }

    @Test fun dismissedNotificationStaysDismissedAcrossServiceRestartAndPreferenceToggles() {
        val owner = reminder()
        assertTrue(CaseBatteryAlertPreferences.enabled(context))
        owner.onBackendState(state())
        nm.cancel(45) // User swipes the dismissible notification.
        CaseBatteryAlertPreferences.setEnabled(context, false)
        CaseBatteryAlertPreferences.setEnabled(context, true)
        shadowOf(Looper.getMainLooper()).idle()
        owner.onBackendState(state(18))
        assertNull(notification())
        owner.close()
        val restarted = reminder()
        restarted.onBackendState(state(10))
        assertNull(notification())
        restarted.onBackendState(state(26, status = 5))
        restarted.onBackendState(state(20))
        assertNotNull(notification())
    }

    @Test fun preferenceListenerCancelsImmediatelyAndDoesNotTouchBudNotification() {
        val owner = reminder()
        owner.onBackendState(state())
        val bud = Notification.Builder(context, CaseBatteryReminder.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle("bud alert").build()
        nm.notify(43, bud)
        CaseBatteryAlertPreferences.setEnabled(context, false)
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(notification())
        assertSame(bud, shadowOf(nm).getNotification(43))
        assertTrue(CaseBatteryAlertPreferences.wasNotified(context, ADDRESS))
        owner.close()
        assertSame(bud, shadowOf(nm).getNotification(43))
    }

    @Test fun chargingAndPhysicalDisconnectCancelWithoutRearming() {
        val owner = reminder()
        owner.onBackendState(state())
        owner.onDisconnected("11:22:33:44:55:66")
        assertNotNull(notification())
        owner.onBackendState(state(20, status = 1))
        assertNull(notification())
        owner.onBackendState(state(10))
        assertNull(notification())
        owner.onBackendState(state(26, status = 1))
        owner.onBackendState(state())
        assertNotNull(notification())
        owner.onBackendState(CaseBatteryState(null, "", false))
        assertNull(notification())
        ShadowSystemClock.advanceBy(Duration.ofMillis(1))
        owner.onBackendState(state(10, session = 2))
        assertNull(notification())
    }

    @Test fun shutdownWithdrawsOnlyTheCaseNotificationAndPreservesTheCycle() {
        val owner = reminder()
        owner.onBackendState(state())
        owner.close()
        assertNull(notification())
        assertTrue(CaseBatteryAlertPreferences.wasNotified(context, ADDRESS))
    }

    @Test fun knownChargingWithdrawsEvenWhenTheFreshCaseLevelIsUnknown() {
        val owner = reminder()
        owner.onBackendState(state())
        assertNotNull(notification())
        owner.onBackendState(state(255, status = 5))
        assertNull(notification())
        assertTrue(CaseBatteryAlertPreferences.wasNotified(context, ADDRESS))
        owner.onBackendState(state(10))
        assertNull(notification())
    }

    @Test fun deniedPermissionDoesNotConsumeTheLowCycle() {
        val owner = reminder()
        shadowOf(nm).setNotificationsEnabled(false)
        owner.onBackendState(state())
        assertNull(notification())
        assertFalse(CaseBatteryAlertPreferences.wasNotified(context, ADDRESS))
        shadowOf(nm).setNotificationsEnabled(true)
        owner.onBackendState(state(19))
        assertNotNull(notification())
    }

    @Test fun blockedChannelDoesNotConsumeTheLowCycle() {
        nm.createNotificationChannel(NotificationChannel(CaseBatteryReminder.CHANNEL_ID, "battery",
            NotificationManager.IMPORTANCE_NONE))
        val owner = reminder()
        owner.onBackendState(state())
        assertNull(notification())
        assertFalse(CaseBatteryAlertPreferences.wasNotified(context, ADDRESS))
    }

    companion object { private const val ADDRESS = "AA:BB:CC:DD:EE:FF" }
}
