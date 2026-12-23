package me.hyperpods.bridge.service

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.os.SystemClock
import java.lang.reflect.Proxy
import java.time.Duration
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.AirPodsBackend
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.protocol.LinkState
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock

/**
 * 2026-11-13 B1a / D-18：常驻通知已与电量解耦（固定标题 + 固定正文），重发判据从
 * 「整张卡片 + 语言配置 + 电量相对时间」换成了渲染器的 repaintSignature（两条文案 + 点击落点）。
 *
 * 这条用例原本证明"同一个读数重发时，通知上的电量年龄会跟着时间往前走"。现在新事实是**反过来的**：
 *  ① 电量相对时间前进**不再**触发重画（旧签名把电池年龄算进去，于是每包电量都重画一张一样的通知）；
 *  ② 点击落点变化**仍然**触发重画（否则换设备后点开的还是上一台）；
 *  ③ 判据就是 repaintSignature，且它对电量时间免疫 —— 两处都用相等性钉住。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class NotificationBatteryAgeReplayTest {

    @Test fun advancingTheDisplayedBatteryAgeDoesNotRepaintTheFixedNotice() = withService { service, publish, _ ->
        val first = publish()
        assertFixedNotice(service, first)
        val signatureBefore = renderer(service).repaintSignature(card(service))
        ShadowSystemClock.advanceBy(Duration.ofSeconds(288))
        val later = publish()
        assertSame("电量相对时间前进不许重画固定通知", first, later)
        assertEquals("重发判据必须对电量时间免疫",
            signatureBefore, renderer(service).repaintSignature(card(service)))
    }

    @Test fun changingTheClickTargetStillRepaintsTheNotice() = withService { service, publish, session ->
        val first = publish()
        val signatureBefore = renderer(service).repaintSignature(card(service))
        session.id = 8
        val later = publish()
        assertNotSame("换会话必须重画：否则点开的还是上一台", first, later)
        assertNotEquals("点击落点是签名的一部分",
            signatureBefore, renderer(service).repaintSignature(card(service)))
    }

    /** 真实 Notification 对象上的新事实：固定标题正文、没有按钮、没有自定义/展开视图。 */
    private fun assertFixedNotice(service: AirPodsControlService, notification: Notification) {
        assertTrue("通知不许再有按钮", notification.actions.isNullOrEmpty())
        assertNull("通知不许再有自定义内容", notification.contentView)
        assertNull("通知不许再有展开面", notification.bigContentView)
        assertEquals(service.getString(R.string.notification_title),
            notification.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty())
        assertEquals(service.getString(R.string.notification_text),
            notification.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty())
    }

    private fun card(service: AirPodsControlService): NotificationCardState =
        AirPodsControlService::class.java.getDeclaredMethod("notificationCard")
            .apply { isAccessible = true }.invoke(service) as NotificationCardState

    private fun renderer(service: AirPodsControlService) = NotificationCardRenderer(service)

    private class Session(var id: Long = 7L)

    private fun withService(block: (AirPodsControlService, () -> Notification, Session) -> Unit) {
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
        val observed = SystemClock.elapsedRealtime()
        val session = Session()
        val service = Robolectric.buildService(AirPodsControlService::class.java).get()
        val backend = Proxy.newProxyInstance(AirPodsBackend::class.java.classLoader,
            arrayOf(AirPodsBackend::class.java)) { _, method, _ ->
            check(method.name == "uiSnapshot") { "unexpected backend call ${method.name}" }
            ControlUiSnapshot(session.id, SystemClock.elapsedRealtime(), "AA:BB:CC:DD:EE:FF",
                false, LinkState.SYSTEM_ONLY.code(),
                textValues = mapOf("display_model_number" to "A3049", "display_device_name" to "AirPods Pro",
                    "passive_battery_source" to "ble_verified",
                    "passive_battery_address" to "AA:BB:CC:DD:EE:FF",
                    "passive_battery_observed_at" to observed.toString(),
                    "passive_battery_case_observed_at" to observed.toString()),
                booleanValues = mapOf("passive_battery_available" to true),
                intValues = mapOf("passive_battery_left" to 60, "passive_battery_right" to 70,
                    "passive_battery_case" to 30))
        } as AirPodsBackend
        val gate = BackendLifecycleGate(create = { backend }, start = {}, stop = {})
        gate.acquire().close()
        AirPodsControlService::class.java.getDeclaredField("backendHolder").apply {
            isAccessible = true
            set(service, gate)
        }
        val notify = AirPodsControlService::class.java.getDeclaredMethod("notifyServiceState").apply {
            isAccessible = true
        }
        val manager = service.getSystemService(NotificationManager::class.java)
        try {
            block(service, {
                notify.invoke(service)
                service.awaitStateReader()
                shadowOf(manager).allNotifications.single()
            }, session)
        } finally {
            manager.cancelAll()
            gate.close()
        }
    }
}
