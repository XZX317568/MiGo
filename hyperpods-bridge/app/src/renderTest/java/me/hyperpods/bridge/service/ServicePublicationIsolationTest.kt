package me.hyperpods.bridge.service

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import java.lang.reflect.Proxy
import java.time.Duration
import me.hyperpods.bridge.backend.AirPodsBackend
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.protocol.DeviceSupportChannel
import me.hyperpods.bridge.protocol.FastConnectBattery
import org.junit.Assert.*
import org.junit.Before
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
class ServicePublicationIsolationTest {
    @Before fun resetPublisher() {
        me.hyperpods.bridge.SystemHostFixture.install(RuntimeEnvironment.getApplication(), "com.android.settings")
        me.hyperpods.bridge.xposed.SupportLeaseFixture.resetPublisher(RuntimeEnvironment.getApplication())
        FastConnectBattery.forget()
    }

    @Test fun lowBatteryUsesOneAdmittedReadingAndWithdrawsOnExpiryOrReplacement() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
        val context = RuntimeEnvironment.getApplication()
        val address = "02:11:22:33:44:55"
        var readingAt = SystemClock.elapsedRealtime()
        var rightCharging = true
        var captures = 0
        var session = 17L
        var afterCapture: (() -> Unit)? = null
        val backend = Proxy.newProxyInstance(AirPodsBackend::class.java.classLoader,
            arrayOf(AirPodsBackend::class.java)) { _, method, _ ->
            check(method.name == "uiSnapshot") { "mixed low-battery snapshot with ${method.name}" }
            captures++
            ControlUiSnapshot(session, SystemClock.elapsedRealtime(), address, true, 0,
                mapOf("model_number" to "A3049", "battery_reading_at" to readingAt.toString()),
                mapOf("battery_right_charging" to rightCharging),
                mapOf("battery_left" to 18, "battery_right" to 19)).also { afterCapture?.invoke() }
        } as AirPodsBackend
        val gate = BackendLifecycleGate(create = { backend }, start = {}, stop = {})
        gate.acquire().close()
        val service = Robolectric.buildService(AirPodsControlService::class.java).get()
        service.javaClass.getDeclaredField("backendHolder").apply { isAccessible = true; set(service, gate) }
        val refresh = service.javaClass.getDeclaredMethod("refreshLowBatteryNotification").apply { isAccessible = true }
        val nm = context.getSystemService(android.app.NotificationManager::class.java)
        shadowOf(nm).setNotificationsEnabled(true)
        fun visible() = service.javaClass.getDeclaredField("lowBatteryVisible").let {
            it.isAccessible = true; it.get(service)
        }
        fun renew() = DeviceSupportChannel.publish(context, address, "A3049", session, true)
        try {
            renew()
            refresh.invoke(service)
            assertEquals(1, captures)
            assertEquals(setOf(LowBatteryAlert.LEFT), visible())
            assertNotNull(shadowOf(nm).getNotification(43))
            rightCharging = false
            refresh.invoke(service)
            assertEquals(setOf(LowBatteryAlert.LEFT, LowBatteryAlert.RIGHT), visible())
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(
                me.hyperpods.bridge.protocol.BatteryFreshness.STALE_AFTER_MS + 1))
            renew() // A fresh lease cannot make an old battery reading fresh.
            refresh.invoke(service)
            assertEquals(emptySet<Int>(), visible())
            assertNull(shadowOf(nm).getNotification(43))
            readingAt = SystemClock.elapsedRealtime()
            refresh.invoke(service)
            assertNotNull(shadowOf(nm).getNotification(43))
            afterCapture = { DeviceSupportChannel.publish(context, address, "A3049", 18, true) }
            refresh.invoke(service)
            assertEquals(emptySet<Int>(), visible())
            assertNull(shadowOf(nm).getNotification(43))
            afterCapture = null
            session = 18
            refresh.invoke(service)
            assertNotNull(shadowOf(nm).getNotification(43))
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(30_000))
            refresh.invoke(service)
            assertNull(shadowOf(nm).getNotification(43))
        } finally { gate.close(); nm.cancelAll() }
    }

    @Test fun a2dpEventsOnlyProbeTheExistingSelectedVerifiedAddress() {
        val context = RuntimeEnvironment.getApplication()
        val target = "02:11:22:33:44:55"
        val other = "02:AA:BB:CC:DD:EE"
        val stored = context.getSharedPreferences(DeviceSupportChannel.PREFS, 0)
        stored.edit().clear().putString(target, "A3049").putString(other, "A3049").commit()
        var snapshotTarget = target
        var creates = 0
        val probes = mutableListOf<String?>()
        val backend = Proxy.newProxyInstance(AirPodsBackend::class.java.classLoader,
            arrayOf(AirPodsBackend::class.java)) { _, method, args ->
            when (method.name) {
                "uiSnapshot" -> ControlUiSnapshot(17, SystemClock.elapsedRealtime(), snapshotTarget,
                    false, 0, emptyMap())
                "requestBatteryProbe" -> { probes += args?.firstOrNull() as String?; true }
                else -> throw AssertionError("unexpected backend call: ${method.name}")
            }
        } as AirPodsBackend
        val gate = BackendLifecycleGate(create = { creates++; backend }, start = {}, stop = {})
        val service = Robolectric.buildService(AirPodsControlService::class.java).get()
        service.javaClass.getDeclaredField("backendHolder").apply { isAccessible = true; set(service, gate) }
        val receive = service.javaClass.getDeclaredMethod("onA2dpProbe", String::class.java)
            .apply { isAccessible = true }
        try {
            receive.invoke(service, target)
            assertEquals("connection broadcasts do not initialize discovery", 0, creates)
            gate.acquire().close()
            for (address in listOf(null, "bad", "00:00:00:00:00:00", other)) receive.invoke(service, address)
            stored.edit().putString(target, "A2096").commit()
            receive.invoke(service, target)
            stored.edit().remove(target).commit()
            receive.invoke(service, target)
            stored.edit().putString(target, "A3049").commit()
            snapshotTarget = other
            receive.invoke(service, target)
            assertTrue(probes.isEmpty())
            snapshotTarget = target
            receive.invoke(service, target.lowercase())
            assertEquals("saved identity schedules verification with the original target", listOf(target), probes)
        } finally { gate.close() }
    }

    @Test fun openingRequestsRequireOriginalReadySessionBeforeRequestOrCancel() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
        val context = RuntimeEnvironment.getApplication()
        val address = "02:11:22:33:44:55"
        fun reading(session: Long = 17, ready: Boolean = true, model: String = "A3049") =
            ControlUiSnapshot(session, SystemClock.elapsedRealtime(), address, ready, 0,
                mapOf("model_number" to model))
        var snapshot = reading()
        val requests = mutableListOf<List<Any?>>()
        val cancels = mutableListOf<List<Any?>>()
        var afterCapture: (() -> Unit)? = null
        val backend = Proxy.newProxyInstance(AirPodsBackend::class.java.classLoader,
            arrayOf(AirPodsBackend::class.java)) { _, method, args ->
            when (method.name) {
                "uiSnapshot" -> snapshot.also { afterCapture?.invoke() }
                "requestOpeningBattery" -> { requests += args!!.toList(); true }
                "cancelOpeningBattery" -> { cancels += args!!.toList(); Unit }
                else -> throw AssertionError("unexpected backend call: ${method.name}")
            }
        } as AirPodsBackend
        val gate = BackendLifecycleGate(create = { backend }, start = {}, stop = {})
        gate.acquire().close()
        val service = Robolectric.buildService(AirPodsControlService::class.java).get()
        service.javaClass.getDeclaredField("backendHolder").apply { isAccessible = true; set(service, gate) }
        val receive = service.javaClass.getDeclaredMethod("onOpeningBatteryRequest", Intent::class.java)
            .apply { isAccessible = true }
        DeviceSupportChannel.publish(context, address, "A3049", 17, true)
        val original = requireNotNull(DeviceSupportChannel.token(address))
        fun request(token: DeviceSupportChannel.Token? = original, cancel: Boolean = false) {
            val intent = Intent(FastConnectBattery.ACTION_REQUEST)
                .putExtra(FastConnectBattery.EXTRA_ADDRESS, address)
                .putExtra(FastConnectBattery.EXTRA_OPENING_AT, 1L)
                .putExtra(FastConnectBattery.EXTRA_DEADLINE, 15_001L)
                .putExtra(FastConnectBattery.EXTRA_CANCEL, cancel)
            token?.attachTo(intent)
            receive.invoke(service, intent)
        }
        try {
            request(null)
            assertTrue(requests.isEmpty())
            request()
            assertEquals(listOf(address, 1L, 15_001L, original), requests.single())
            request(cancel = true)
            assertEquals(listOf(address, 1L, original), cancels.single())
            DeviceSupportChannel.publish(context, address, "A3049", 18, true)
            snapshot = reading(session = 18)
            request()
            request(cancel = true)
            assertEquals(1, requests.size)
            assertEquals(1, cancels.size)
            val current = requireNotNull(DeviceSupportChannel.token(address))
            snapshot = reading(session = 18, ready = false)
            request(current)
            assertEquals(1, requests.size)
            snapshot = reading(session = 18, model = "A2096")
            request(current)
            assertEquals(1, requests.size)
            snapshot = reading(session = 18)
            afterCapture = { DeviceSupportChannel.publish(context, address, "A3049", 19, true) }
            request(current)
            assertEquals("session changed while snapshot was read", 1, requests.size)
        } finally { gate.close() }
    }

    @Test fun appAndChargingBroadcastsKeepOneCapturedIdentityAndConfirmedReadback() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
        val context = RuntimeEnvironment.getApplication()
        val address = "02:11:22:33:44:55"
        val now = SystemClock.elapsedRealtime()
        val snapshot = ControlUiSnapshot(17, now, address, true, 0,
            mapOf("model_number" to "A3049", "battery_reading_at" to now.toString(),
                "battery_sequence" to "4", "strength_sequence" to "2", "strength_observed_at" to now.toString()),
            mapOf("battery_left_charging" to true),
            mapOf("battery_left" to 0, "battery_right" to 74, "battery_case" to 50,
                "adaptive_strength" to 90, "strength_value" to 63))
        var captures = 0
        val backend = Proxy.newProxyInstance(AirPodsBackend::class.java.classLoader,
            arrayOf(AirPodsBackend::class.java)) { _, method, _ ->
            check(method.name == "uiSnapshot") { "mixed snapshot with ${method.name}" }
            captures++
            snapshot
        } as AirPodsBackend
        val gate = BackendLifecycleGate(create = { backend }, start = {}, stop = {})
        gate.acquire().close()
        val service = Robolectric.buildService(AirPodsControlService::class.java).get()
        service.javaClass.getDeclaredField("backendHolder").apply { isAccessible = true; set(service, gate) }
        DeviceSupportChannel.publish(context, address, "A3049", 17, true)
        val original = requireNotNull(DeviceSupportChannel.token(address))
        val app = shadowOf(context)
        fun send() = service.javaClass.getDeclaredMethod("sendAppState", String::class.java)
            .apply { isAccessible = true }.invoke(service, "request")
        fun last() = app.broadcastIntents.last { it.action == AirPodsControlService.ACTION_STATE_CHANGED }
        try {
            send()
            assertEquals(1, captures)
            val data = last()
            assertEquals(address, data.getStringExtra(AirPodsControlService.EXTRA_DEVICE_ADDRESS))
            assertEquals(17L, data.getLongExtra(AirPodsControlService.EXTRA_BATTERY_SESSION, -1))
            assertEquals(17L, data.getLongExtra(AirPodsControlService.EXTRA_STRENGTH_SESSION, -1))
            assertEquals(4L, data.getLongExtra(AirPodsControlService.EXTRA_BATTERY_SEQUENCE, -1))
            assertEquals(2L, data.getLongExtra(AirPodsControlService.EXTRA_STRENGTH_SEQUENCE, -1))
            assertEquals("desired strength is not a firmware readback", 63,
                data.getIntExtra(AirPodsControlService.EXTRA_STRENGTH_VALUE, -1))
            val charging = service.javaClass.getDeclaredMethod("publishChargingState", ControlUiSnapshot::class.java)
                .apply { isAccessible = true }
            charging.invoke(service, snapshot)
            val published = app.broadcastIntents.last { it.action == AirPodsControlService.ACTION_CHARGING_STATE }
            assertEquals(original.publisher, published.getLongExtra("support_publisher", -1))
            assertEquals(original.session, published.getLongExtra("support_session", -1))
            assertEquals(address, published.getStringExtra(AirPodsControlService.EXTRA_DEVICE_ADDRESS))
            assertTrue(published.getBooleanExtra(AirPodsControlService.EXTRA_CHARGING_LEFT, false))
            assertEquals(4L, published.getLongExtra(AirPodsControlService.EXTRA_BATTERY_SEQUENCE, -1))
            assertEquals(now, published.getLongExtra(AirPodsControlService.EXTRA_CHARGING_READING_AT, -1))
            assertEquals(SystemClock.elapsedRealtime(),
                published.getLongExtra(AirPodsControlService.EXTRA_CHARGING_PUBLISHED_AT, -1))
            assertEquals("com.android.settings", published.`package`)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
            DeviceSupportChannel.publish(context, address, "A3049", 17, true)
            charging.invoke(service, snapshot)
            val keepalive = app.broadcastIntents.last { it.action == AirPodsControlService.ACTION_CHARGING_STATE }
            assertEquals("a stable service publication carries the original observation", now,
                keepalive.getLongExtra(AirPodsControlService.EXTRA_CHARGING_READING_AT, -1))
            assertEquals(4L, keepalive.getLongExtra(AirPodsControlService.EXTRA_BATTERY_SEQUENCE, -1))
            assertEquals(SystemClock.elapsedRealtime(),
                keepalive.getLongExtra(AirPodsControlService.EXTRA_CHARGING_PUBLISHED_AT, -1))
            assertTrue(keepalive.getLongExtra(AirPodsControlService.EXTRA_CHARGING_PUBLISHED_AT, -1) >
                published.getLongExtra(AirPodsControlService.EXTRA_CHARGING_PUBLISHED_AT, -1))

            DeviceSupportChannel.publish(context, address, "A3049", 18, true)
            val before = app.broadcastIntents.count { it.action == AirPodsControlService.ACTION_CHARGING_STATE }
            charging.invoke(service, snapshot)
            assertEquals("old sample cannot be relabelled with new same-address token", before,
                app.broadcastIntents.count { it.action == AirPodsControlService.ACTION_CHARGING_STATE })
            send()
            assertEquals(-1, last().getIntExtra(AirPodsControlService.EXTRA_BATTERY_LEFT, -9))
            assertEquals(-1, last().getIntExtra(AirPodsControlService.EXTRA_STRENGTH_VALUE, -9))
            assertFalse(last().getBooleanExtra(AirPodsControlService.EXTRA_CHARGING_LEFT, true))
        } finally { gate.close() }
    }
}
