package me.hyperpods.bridge.service

import android.app.Application
import android.os.RemoteCallbackList
import android.os.SystemClock
import java.lang.reflect.Proxy
import java.time.Duration
import me.hyperpods.bridge.IAirPodsCallback
import me.hyperpods.bridge.backend.AirPodsBackend
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.protocol.DeviceSupportChannel
import me.hyperpods.bridge.widget.BatterySnapshotStore
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock

/** Real service fan-out. A newer report during a callback belongs to the next publication. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class StateFramePublicationReplayTest {
    @Test fun oneCaptureFeedsAllCallbacksAppAndWidgetDespiteMidPublicationChanges() {
        val context = RuntimeEnvironment.getApplication()
        android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 1)
        me.hyperpods.bridge.SystemHostFixture.install(context, "com.android.settings")
        me.hyperpods.bridge.xposed.SupportLeaseFixture.resetPublisher(context)
        me.hyperpods.bridge.protocol.FastConnectBattery.forget()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
        val address = "02:11:22:33:44:55"
        DeviceSupportChannel.publish(context, address, "A3049", 17, true)
        var captures = 0
        fun state(mode: Int, strength: Int, battery: Int) = ControlUiSnapshot(
            17, SystemClock.elapsedRealtime(), address, true, 0,
            mapOf("status" to "ready", "device_name" to "AirPods", "model_number" to "A3049",
                "battery_reading_at" to SystemClock.elapsedRealtime().toString(), "battery_sequence" to "4",
                "strength_sequence" to "2", "strength_observed_at" to SystemClock.elapsedRealtime().toString()),
            intValues = mapOf("noise_mode" to mode, "confirmed_noise_mode" to mode,
                "strength_value" to strength, "battery_left" to battery))
        var current = state(1, 25, 80)
        val backend = Proxy.newProxyInstance(AirPodsBackend::class.java.classLoader,
            arrayOf(AirPodsBackend::class.java)) { _, method, _ ->
            check(method.name == "uiSnapshot") { "publication reread ${method.name}" }
            captures++
            current
        } as AirPodsBackend
        val gate = BackendLifecycleGate({ backend }, {}, {})
        gate.acquire().close()
        val service = Robolectric.buildService(AirPodsControlService::class.java).get()
        fun field(name: String) = service.javaClass.getDeclaredField(name).apply { isAccessible = true }
        field("backendHolder").set(service, gate)
        @Suppress("UNCHECKED_CAST")
        val callbacks = field("callbacks").get(service) as RemoteCallbackList<IAirPodsCallback>
        val received = mutableListOf<Pair<Int, Int>>()
        val statuses = mutableListOf<String>()
        fun modeState(status: String) = ServiceModeState(
            me.hyperpods.bridge.backend.SharedModeOperation(sessionId = 17, address = address), status)
        field("modeState").set(service, modeState("captured status"))
        repeat(3) { index -> callbacks.register(object : IAirPodsCallback.Stub() {
            override fun onStateChanged(connected: Boolean, mode: Int, left: Int, right: Int,
                caseLevel: Int, ear: Boolean, conversation: Boolean, name: String?, status: String?) {
                if (index == 1) throw IllegalStateException("one failed client")
                received += mode to left
                statuses += status.orEmpty()
                current = state(2, 75, 50)
                field("modeState").set(service, modeState("next status"))
            }
            override fun onLinkState(state: Int) { assertEquals(0, state) }
        }) }
        val dispatch = service.javaClass.getDeclaredMethod("dispatchState", String::class.java)
            .apply { isAccessible = true }
        try {
            dispatch.invoke(service, "correlated-request")
            service.awaitStateReader()
            assertEquals("one backend capture regardless of subscriber count", 1, captures)
            assertEquals(listOf(1 to 80, 1 to 80), received)
            assertEquals(listOf("captured status", "captured status"), statuses)
            val message = shadowOf(context).broadcastIntents.last {
                it.action == AirPodsControlService.ACTION_STATE_CHANGED }
            assertEquals("correlated-request", message.getStringExtra(AirPodsControlService.EXTRA_APP_STATE_REQUEST))
            assertEquals(25, message.getIntExtra(AirPodsControlService.EXTRA_STRENGTH_VALUE, -1))
            assertEquals(80, message.getIntExtra(AirPodsControlService.EXTRA_BATTERY_LEFT, -1))
            assertEquals(1, BatterySnapshotStore.read(service).mode)
            assertEquals(80, BatterySnapshotStore.read(service).left)
            received.clear(); statuses.clear()
            dispatch.invoke(service, null)
            service.awaitStateReader()
            assertEquals(2, captures)
            assertEquals(listOf(2 to 50, 2 to 50), received)
            assertEquals(listOf("next status", "next status"), statuses)
        } finally { callbacks.kill(); gate.close() }
    }

    @Test fun passivePublicationNeverStartsAnAbsentBackend() {
        var creates = 0
        val gate = BackendLifecycleGate<AirPodsBackend>({ creates++; error("unexpected start") }, {}, {})
        val service = Robolectric.buildService(AirPodsControlService::class.java).get()
        service.javaClass.getDeclaredField("backendHolder").apply { isAccessible = true; set(service, gate) }
        service.javaClass.getDeclaredMethod("dispatchState", String::class.java).apply {
            isAccessible = true; invoke(service, null)
        }
        val card = service.javaClass.getDeclaredMethod("notificationCard").apply { isAccessible = true }
            .invoke(service) as NotificationCardState
        assertEquals(NotificationPhase.NOT_STARTED, card.phase)
        assertEquals(0, creates)
        gate.close()
    }
}
