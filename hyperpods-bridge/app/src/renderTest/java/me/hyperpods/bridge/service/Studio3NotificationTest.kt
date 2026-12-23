package me.hyperpods.bridge.service

import android.app.Notification
import android.os.SystemClock
import java.lang.reflect.Proxy
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.AirPodsBackend
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 2026-11-13 B1a / D-18：常驻通知已与「型号 → 模式目录」解耦（固定标题 + 固定正文、零 actions、
 * 无自定义视图）。所以这条用例守的三件新事实变成：
 *  ① 任何型号下通知都没有按钮、没有自定义内容、没有展开面（旧断言「Studio3 只出现两格模式动作」
 *     是 D-18 之前的钉，已作废）；
 *  ② 按型号算出来的模式目录仍然正确（[NotificationCardState.modes]，App 与注入页都读它）；
 *  ③ 真正的命令通道仍按型号与模式拒绝（ERR_UNSUPPORTED / ERR_INVALID_ARG）——
 *     这条以前是靠通知上那几个按钮间接覆盖的，现在直接打在 requestNoiseMode 上。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = android.app.Application::class)
class Studio3NotificationTest {
    @Test fun theFixedNoticeHasNoActionsWhileTheModeCommandCatalogueStillHolds() {
        var number = "A1914"
        val backend = Proxy.newProxyInstance(AirPodsBackend::class.java.classLoader,
            arrayOf(AirPodsBackend::class.java)) { _, method, _ -> when (method.name) {
                "isConnected", "systemLinkUp" -> true
                "modelNumber" -> number
                "uiSnapshot" -> me.hyperpods.bridge.backend.ControlUiSnapshot(7, 1000,
                    "AA:BB:CC:DD:EE:FF", true, 0, mapOf("model_number" to number),
                    intValues = mapOf("confirmed_noise_mode" to 1))
                "noiseMode" -> 1
                "batteryLeft" -> 72
                "batteryRight" -> -1
                "lastBatteryReadingAtMs" -> SystemClock.elapsedRealtime()
                else -> throw AssertionError("unexpected backend call: ${method.name}")
            } } as AirPodsBackend
        val gate = BackendLifecycleGate(create = { backend }, start = {}, stop = {})
        gate.acquire().close()
        val service = Robolectric.buildService(AirPodsControlService::class.java).get()
        AirPodsControlService::class.java.getDeclaredField("backendHolder").apply {
            isAccessible = true; set(service, gate)
        }
        val build = AirPodsControlService::class.java.getDeclaredMethod("buildServiceNotification").apply { isAccessible = true }
        val capture = AirPodsControlService::class.java.getDeclaredMethod("notificationCard").apply { isAccessible = true }
        val request = AirPodsControlService::class.java.getDeclaredMethod("requestNoiseMode",
            Int::class.javaPrimitiveType, String::class.java).apply { isAccessible = true }

        fun notification(): Notification = build.invoke(service) as Notification
        fun modes(): List<Int> = (capture.invoke(service) as NotificationCardState).modes

        // ① 所有型号共用的那条固定通知：没有 actions，也不许把模式名写上屏。
        fun assertFixedNotice(model: String) {
            val posted = notification()
            assertTrue("$model：通知不许再有按钮（B1a/D-18）", posted.actions.isNullOrEmpty())
            assertNull("$model：通知不许再有自定义内容", posted.contentView)
            assertNull("$model：通知不许再有展开面", posted.bigContentView)
            val title = posted.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
            val text = posted.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
            assertEquals("$model：标题必须是那条固定资源", service.getString(R.string.notification_title), title)
            assertEquals("$model：正文必须是那条固定资源", service.getString(R.string.notification_text), text)
            for (mode in listOf("降噪", "通透", "自适应")) {
                assertFalse("$model：通知不许报模式名（$mode）：$title / $text", (title + text).contains(mode))
            }
        }
        for (model in listOf("A1914", "A3049", "A2084", "A2032", "A2096")) {
            number = model
            assertFixedNotice(model)
        }

        // ② 型号 → 模式目录（这条事实没有随通知变化；App 与注入页仍按它显示）。
        number = "A1914"
        assertEquals("Studio3 is outside the supported AirPods catalogue", emptyList<Int>(), modes())
        // ③ 命令通道：不支持的模式/型号必须被拒，非法值走 ERR_INVALID_ARG。
        assertEquals(AirPodsResult.ERR_UNSUPPORTED, request.invoke(service, 1, "studio3-test"))
        assertEquals(AirPodsResult.ERR_UNSUPPORTED, request.invoke(service, 2, "studio3-test"))
        assertEquals(AirPodsResult.ERR_UNSUPPORTED, request.invoke(service, 3, "studio3-test"))
        assertEquals(AirPodsResult.ERR_INVALID_ARG, request.invoke(service, 4, "studio3-test"))
        number = "A3049"
        assertEquals("Base notifications retain ANC and Adaptive without enhancement activation", listOf(1, 3), modes())
        number = "A2084"
        assertEquals("Pro 1 has ANC but no Adaptive mode", listOf(1), modes())
        assertEquals(AirPodsResult.ERR_UNSUPPORTED, request.invoke(service, 3, "pro1-test"))
        number = "A2032"
        assertEquals("AirPods 2 has no listening-mode controls", emptyList<Int>(), modes())
        assertEquals(AirPodsResult.ERR_UNSUPPORTED, request.invoke(service, 1, "airpods2-test"))
        number = "A2096"
        assertEquals("AirPods Max remains outside the supported catalogue", emptyList<Int>(), modes())
        number = "A1914"
        assertEquals("Invalid modes are rejected even for an unsupported model",
            AirPodsResult.ERR_INVALID_ARG, request.invoke(service, -1, "studio3-test"))
        gate.close()
    }
}
