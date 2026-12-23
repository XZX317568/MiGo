package me.hyperpods.bridge.service

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import java.lang.reflect.Proxy
import java.time.Duration
import me.hyperpods.bridge.backend.AirPodsBackend
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.protocol.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Exercise the real service publishers, not a second implementation of their freshness rules. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class WidgetBatteryServiceReplayTest {
    @org.junit.Before fun currentBoot() {
        me.hyperpods.bridge.SystemHostFixture.installBatteryHosts(RuntimeEnvironment.getApplication())
        android.provider.Settings.Global.putInt(RuntimeEnvironment.getApplication().contentResolver,
            android.provider.Settings.Global.BOOT_COUNT, 1)
    }
    @Test fun aSnapshotReadFinishingAfterServiceDestructionCannotReviveTheTile() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
        val context = RuntimeEnvironment.getApplication()
        val address = "00:11:22:33:44:55"
        val snapshot = ControlUiSnapshot(7L, SystemClock.elapsedRealtime(), address, true, 0,
            mapOf("model_number" to "A3049", "battery_reading_at" to SystemClock.elapsedRealtime().toString()),
            emptyMap(), mapOf("battery_left" to 74, "battery_right" to 70, "battery_case" to 50))
        var afterCapture: (() -> Unit)? = null
        var stops = 0
        val backend = Proxy.newProxyInstance(AirPodsBackend::class.java.classLoader,
            arrayOf(AirPodsBackend::class.java)) { _, method, _ ->
            when (method.name) {
                "uiSnapshot" -> snapshot.also { afterCapture?.invoke() }
                else -> throw AssertionError("unexpected backend call: ${method.name}")
            }
        } as AirPodsBackend
        val gate = BackendLifecycleGate(create = { backend }, start = {}, stop = { stops++ })
        gate.acquire().close()
        val controller = Robolectric.buildService(AirPodsControlService::class.java).create()
        val service = controller.get()
        AirPodsControlService::class.java.getDeclaredField("backendHolder").apply {
            isAccessible = true
            set(service, gate)
        }
        DeviceSupportChannel.publish(context, address, "A3049", 7L, true)
        val publish = AirPodsControlService::class.java.getDeclaredMethod("publishWidgetState").apply {
            isAccessible = true
        }
        try {
            publish.invoke(service)
            assertTrue(me.hyperpods.bridge.widget.BatterySnapshotStore.read(context).connected)
            // Suspend the production read at its return boundary while real onDestroy runs.
            // The active lease keeps backend stop deferred until the old publisher exits.
            afterCapture = { controller.destroy() }
            publish.invoke(service)
            val after = me.hyperpods.bridge.widget.BatterySnapshotStore.read(context)
            assertEquals("destroy invalidation must survive an earlier in-flight read", 0L, after.updatedMs)
            assertFalse(after.connected)
            assertEquals(1, stops)
        } finally {
            afterCapture = null
            gate.close()
        }
    }

    @Test fun repeatsCannotRenewBatteryOrChargeAndDisconnectWithdrawsCharge() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
        var readingAt = SystemClock.elapsedRealtime()
        var leftCharging = true
        var rightCharging = false
        var caseCharging = true
        var connected = true
        var systemLink = true
        var address = "00:11:22:33:44:55"
        var model = "A3049"
        var session = 7L
        var afterCapture: (() -> Unit)? = null
        val backend = Proxy.newProxyInstance(AirPodsBackend::class.java.classLoader,
            arrayOf(AirPodsBackend::class.java)) { _, method, _ ->
            when (method.name) {
                "uiSnapshot" -> ControlUiSnapshot(session, SystemClock.elapsedRealtime(), address,
                    connected, if (connected) 0 else if (systemLink) 1 else 2,
                    mapOf("model_number" to model, "battery_reading_at" to readingAt.toString()),
                    mapOf("battery_left_charging" to leftCharging, "battery_right_charging" to rightCharging,
                        "battery_case_charging" to caseCharging),
                    mapOf("battery_left" to 0, "battery_right" to 74, "battery_case" to 50))
                    .also { afterCapture?.invoke() }
                else -> throw AssertionError("unexpected backend call: ${method.name}")
            }
        } as AirPodsBackend
        val gate = BackendLifecycleGate(create = { backend }, start = {}, stop = {})
        gate.acquire().close()
        val service = Robolectric.buildService(AirPodsControlService::class.java).get()
        AirPodsControlService::class.java.getDeclaredField("backendHolder").apply {
            isAccessible = true
            set(service, gate)
        }
        val app = shadowOf(RuntimeEnvironment.getApplication())
        val context = RuntimeEnvironment.getApplication()
        SystemEnhancementPreferences.setPaused(context, false)
        fun renew() = DeviceSupportChannel.publish(context, address, model, session, true)
        renew()
        FastConnectBattery.forget()
        fun publish(expectBroadcast: Boolean = true) {
            val before = app.broadcastIntents.size
            AirPodsControlService::class.java.getDeclaredMethod(
                "publishFastConnectBattery", Boolean::class.javaPrimitiveType).apply { isAccessible = true }.invoke(service, false)
            val copies = app.broadcastIntents.drop(before).filter { it.action == WidgetChargeContract.ACTION }
            if (!expectBroadcast) {
                assertEquals("duplicate cleared payload should not wake widget hosts", 0, copies.size)
                return
            }
            assertEquals(2, copies.size)
            assertEquals(setOf("com.miui.home", "com.miui.personalassistant"), copies.map { it.`package` }.toSet())
            fun extras(intent: Intent) = intent.extras!!.keySet().associateWith { intent.extras!!.get(it) }
            assertEquals(extras(copies[0]), extras(copies[1]))
        }
        fun last(action: String): Intent = app.broadcastIntents.last { it.action == action }
        fun charge() = last(WidgetChargeContract.ACTION)
        publish()
        val firstDeadline = charge().getLongExtra(WidgetChargeContract.EXTRA_VALID_UNTIL, 0)
        assertTrue(firstDeadline > System.currentTimeMillis())
        assertTrue("public MAML cannot outlive publisher lease", firstDeadline - System.currentTimeMillis() <= 30_000L)
        assertEquals(WidgetChargeContract.validUntilSec(firstDeadline),
            charge().getIntExtra(WidgetChargeContract.EXTRA_VALID_UNTIL_SEC, -1))
        assertEquals(1, charge().getIntExtra(WidgetChargeContract.EXTRA_CHARGE_LEFT, -1))
        assertEquals(0, charge().getIntExtra(WidgetChargeContract.EXTRA_CHARGE_RIGHT, -1))
        assertEquals(10, charge().getIntExtra(WidgetChargeContract.EXTRA_ART_ID, -1))
        assertEquals(readingAt, last(BatteryFeedContract.ACTION).getLongExtra(BatteryFeedContract.EXTRA_READING_AT, -1))
        SystemEnhancementPreferences.setPaused(context, true)
        publish()
        assertEquals(0, charge().getIntExtra(WidgetChargeContract.EXTRA_CHARGE_LEFT, -1))
        assertEquals(0L, charge().getLongExtra(WidgetChargeContract.EXTRA_VALID_UNTIL, -1))
        assertEquals(0, charge().getIntExtra(WidgetChargeContract.EXTRA_VALID_UNTIL_SEC, -1))
        assertEquals("free battery feed remains available", readingAt,
            last(BatteryFeedContract.ACTION).getLongExtra(BatteryFeedContract.EXTRA_READING_AT, -1))
        SystemEnhancementPreferences.setPaused(context, false)
        publish()
        assertEquals(1, charge().getIntExtra(WidgetChargeContract.EXTRA_CHARGE_LEFT, -1))

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(599))
        renew()
        publish()
        // Robolectric advances Android's monotonic clock, not java.lang.System's wall clock.
        // Renewing the lease cannot make the original battery reading fresh again.
        val remaining = charge().getLongExtra(WidgetChargeContract.EXTRA_VALID_UNTIL, -1) - System.currentTimeMillis()
        assertTrue("repeat tick must not renew the deadline: $remaining", remaining in 1L..1_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        renew()
        publish()
        assertEquals(0, charge().getIntExtra(WidgetChargeContract.EXTRA_CHARGE_LEFT, -1))
        assertEquals(0L, charge().getLongExtra(WidgetChargeContract.EXTRA_VALID_UNTIL, -1))

        readingAt = SystemClock.elapsedRealtime()
        publish()
        assertEquals(1, charge().getIntExtra(WidgetChargeContract.EXTRA_CHARGE_LEFT, -1))
        connected = false
        publish()
        // 控制通道让出（探针收尾）不是设备断开：刚读到的读数仍要留在桌面，直到 TTL。
        assertEquals("control standby keeps the freshly read charge on the desktop", 1,
            charge().getIntExtra(WidgetChargeContract.EXTRA_CHARGE_LEFT, -1))
        assertEquals(WidgetChargeContract.validUntilSec(charge().getLongExtra(WidgetChargeContract.EXTRA_VALID_UNTIL, 0)),
            charge().getIntExtra(WidgetChargeContract.EXTRA_VALID_UNTIL_SEC, -1))
        // 数字那一包也要在：待命期是保留读数唯一存在的状态，不能只留充电角标。
        val standbyFeed = last(BatteryFeedContract.ACTION)
        assertFalse("standby must not withdraw the feed",
            standbyFeed.getBooleanExtra(BatteryFeedContract.EXTRA_CLEAR, false))
        assertEquals("standby republishes the retained reading, not a zero timestamp",
            readingAt, standbyFeed.getLongExtra(BatteryFeedContract.EXTRA_READING_AT, -1))
        assertEquals(74, standbyFeed.getIntExtra(BatteryFeedContract.EXTRA_RIGHT, -1))
        systemLink = false
        publish()
        assertEquals(0, charge().getIntExtra(WidgetChargeContract.EXTRA_CHARGE_LEFT, -1))
        assertEquals(0L, charge().getLongExtra(WidgetChargeContract.EXTRA_VALID_UNTIL, -1))
        connected = true
        systemLink = true
        afterCapture = { DeviceSupportChannel.publish(context, address, model, session + 1, true) }
        publish(expectBroadcast = false)
        assertEquals("old snapshot cannot borrow same-address new session", 0L,
            charge().getLongExtra(WidgetChargeContract.EXTRA_VALID_UNTIL, -1))
        afterCapture = null
        session++
        renew()
        for (slot in 0..2) {
            readingAt = SystemClock.elapsedRealtime()
            leftCharging = slot == 0; rightCharging = slot == 1; caseCharging = slot == 2
            publish()
            val keys = listOf(WidgetChargeContract.EXTRA_CHARGE_LEFT, WidgetChargeContract.EXTRA_CHARGE_RIGHT, WidgetChargeContract.EXTRA_CHARGE_CASE)
            keys.forEachIndexed { index, key -> assertEquals(if (index == slot) 1 else 0, charge().getIntExtra(key, -1)) }
            connected = false; systemLink = false
            publish()
            for (key in keys) assertEquals(0, charge().getIntExtra(key, -1))
            connected = true; systemLink = true
        }
        connected = false
        address = "00:11:22:33:44:66"
        publish(expectBroadcast = false)
        assertEquals("old charge must not follow a new target", 0L,
            charge().getLongExtra(WidgetChargeContract.EXTRA_VALID_UNTIL, -1))
        connected = true
        model = "A2096"
        publish(expectBroadcast = false)
        assertEquals("excluded model cannot refresh charge", 0L,
            charge().getLongExtra(WidgetChargeContract.EXTRA_VALID_UNTIL, -1))
        model = "A3049"
        // 让保留读数带上一个可断言的充电位（上一轮循环最后停在盒子上）。
        leftCharging = true; rightCharging = false; caseCharging = false
        renew()
        publish()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
        publish()
        // 控制租约过期不再等于桌面没读数：展示跟真实读数时刻走，TTL 才是终点。
        assertEquals("control lease expiry cannot blank a fresh reading", 1,
            charge().getIntExtra(WidgetChargeContract.EXTRA_CHARGE_LEFT, -1))
        assertTrue(charge().getLongExtra(WidgetChargeContract.EXTRA_VALID_UNTIL, -1) > System.currentTimeMillis())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(570))
        publish()
        assertEquals("the reading TTL still ends it", 0L,
            charge().getLongExtra(WidgetChargeContract.EXTRA_VALID_UNTIL, -1))
        assertEquals(0, charge().getIntExtra(WidgetChargeContract.EXTRA_VALID_UNTIL_SEC, -1))
        assertEquals(0, charge().getIntExtra(WidgetChargeContract.EXTRA_ART_ID, -1))
        gate.close()
    }
}
