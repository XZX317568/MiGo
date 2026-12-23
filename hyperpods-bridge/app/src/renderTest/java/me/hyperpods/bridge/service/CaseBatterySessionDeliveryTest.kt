package me.hyperpods.bridge.service

import android.app.Application
import android.app.NotificationManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.lang.reflect.Proxy
import java.time.Duration
import me.hyperpods.bridge.backend.AirPodsBackend
import me.hyperpods.bridge.backend.CaseBatteryObservation
import me.hyperpods.bridge.backend.CaseBatteryState
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.protocol.DeviceSupportChannel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class CaseBatterySessionDeliveryTest {
    @Test fun queuedCaseReportSurvivesOnlyItsExplicitProbeRetirement() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
        val context = RuntimeEnvironment.getApplication()
        val address = "02:11:22:33:44:55"
        val other = "02:AA:BB:CC:DD:EE"
        val now = SystemClock.elapsedRealtime()
        val nm = context.getSystemService(NotificationManager::class.java)
        shadowOf(nm).setNotificationsEnabled(true)
        CaseBatteryAlertPreferences.preferences(context).edit().clear().commit()
        fun snapshot(session: Long, ready: Boolean, target: String = address, retired: Long = 0) =
            ControlUiSnapshot(session, now, target, ready, if (ready) 0 else 1,
                mapOf("model_number" to if (ready) "A3049" else "", "retired_case_session" to "$retired"))
        var current = snapshot(17, true)
        val service = Robolectric.buildService(AirPodsControlService::class.java).get()
        val reminder = CaseBatteryReminder(service, Handler(Looper.getMainLooper()))
        service.javaClass.getDeclaredField("caseBatteryReminder").apply { isAccessible = true; set(service, reminder) }
        val deliver = service.javaClass.getDeclaredMethod("deliverCaseBatteryState", ControlUiSnapshot::class.java,
            CaseBatteryState::class.java, DeviceSupportChannel.Token::class.java).apply { isAccessible = true }
        DeviceSupportChannel.publish(context, address, "A3049", 17, true)
        val original = requireNotNull(DeviceSupportChannel.token(address))
        val captured = CaseBatteryState(CaseBatteryObservation(address, 17, 1, now, 20, 2), address, true)
        fun send(state: CaseBatteryState = captured, token: DeviceSupportChannel.Token? = original) =
            deliver.invoke(service, current, state, token)
        fun notification() = shadowOf(nm).getNotification(45)
        try {
            send(token = null)
            assertNull(notification())
            // A generic close (even the immediately following session) cannot reuse the sample.
            DeviceSupportChannel.publish(context, address, "A3049", 17, false)
            current = snapshot(18, false)
            send()
            assertNull(notification())
            current = snapshot(18, false, retired = 17)
            send()
            assertNotNull(notification())
            assertTrue(CaseBatteryAlertPreferences.wasNotified(context, address))
            // Reselecting the same address withdraws presentation without rearming its low cycle.
            current = snapshot(19, false)
            send()
            assertNull(notification())
            assertTrue(CaseBatteryAlertPreferences.wasNotified(context, address))
            DeviceSupportChannel.publish(context, other, "A3049", 20, true)
            current = snapshot(20, true, other)
            send()
            assertNull(notification())
            val newToken = requireNotNull(DeviceSupportChannel.token(other))
            val newReport = CaseBatteryState(CaseBatteryObservation(other, 20, 1, now, 19, 2), other, true)
            send(newReport, newToken)
            assertNotNull(notification())
            // The old callback cannot erase or replace a current notification.
            val visible = notification()
            send()
            assertSame(visible, notification())
            current = snapshot(21, false, other)
            send(newReport, newToken)
            assertNull(notification())
        } finally { reminder.close(); nm.cancelAll() }
    }
}
