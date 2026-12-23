package me.hyperpods.bridge.service

import android.app.Notification
import android.content.Intent
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.ui.MainActivity
import me.hyperpods.bridge.ui.QuickSettingsActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * B1a / D-18：常驻通知只剩「固定标题 + 固定正文」一条运行提示。
 *
 * 这里断言的是**真实 Notification 对象**上的内容（而不是读源码字符串）：电量、模式名、
 * 按钮、展开面一旦回到通知里，这组用例就会红 —— 这是 [me.hyperpods.bridge.NotificationSurfaceTest]
 * 源码级断言之外的第二层网。
 *
 * 旧版本这个文件渲染的是自定义卡片（14 种状态 × 折叠/展开）并逐张存 PNG。自定义 View 与
 * 展开面整体删除后，能被「渲染」的只剩系统模板里那两句话，逐张截图不再有信息量，故移出。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = android.app.Application::class,
    qualifiers = "zh-rCN-w400dp-h800dp-mdpi")
class NotificationCardRenderTest {

    private fun card(number: String = "A3049") = NotificationCardState.from(ControlUiSnapshot(
        7, 1000, "AA:BB:CC:DD:EE:FF", true, 0,
        mapOf("device_name" to "AirPods Pro", "model_number" to number),
        mapOf("notification_battery_fresh" to true, "battery_right_charging" to true),
        mapOf("battery_left" to 0, "battery_right" to 72, "battery_case" to -1,
            "confirmed_noise_mode" to 1, "runtime_native_hub_state" to 1)), NotificationPhase.IDLE, null)

    @Test
    fun theRunningNoticeIsOnlyAFixedTitleAndBody() {
        val context = RuntimeEnvironment.getApplication()
        // 故意把卡片堆满「旧通知会显示的东西」：设备名、左右电量、自适应模式与强度。
        val noisy = card().copy(
            name = "Alex 的 AirPods Pro — a very long device name",
            currentMode = NoiseMode.ADAPTIVE, adaptiveStrength = 75,
            batteries = listOf(
                NotificationCardState.Battery(NotificationCardState.Part.LEFT, 81, false),
                NotificationCardState.Battery(NotificationCardState.Part.RIGHT, 72, true)))
        val notification = NotificationCardRenderer(context).build(noisy, "test")
        val title = notification.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = notification.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        assertEquals(context.getString(R.string.notification_title), title)
        assertEquals(context.getString(R.string.notification_text), text)
        assertTrue("不许有按钮（重连/接管按 D-12/D-16 取消）", notification.actions.isNullOrEmpty())
        assertNull("不许有自定义内容", notification.contentView)
        assertNull("不许有展开面", notification.bigContentView)
        assertNotNull("小图标不能丢", notification.smallIcon)
        assertTrue("常驻", notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertTrue("不重复响铃", notification.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertNotNull("点开必须有落点", notification.contentIntent)
        // 新网：可见文本不得报电量、不得报模式名（中英资源都在源码级断言里查，这里查真实产物）。
        val visible = title + "\n" + text
        assertFalse("通知不许报电量：$visible", visible.contains("%"))
        for (mode in listOf("降噪", "通透", "自适应")) {
            assertFalse("通知不许报模式名（$mode）：$visible", visible.contains(mode))
        }
    }

    @Test
    fun tappingTheNotificationStillBringsTheUserBackToTheHeadphones() {
        val context = RuntimeEnvironment.getApplication()
        val renderer = NotificationCardRenderer(context)
        val native = shadowOf(renderer.contentIntent(card())).savedIntent
        assertEquals(QuickSettingsActivity::class.java.name, native.component?.className)
        assertEquals(card().address, native.getStringExtra(QuickSettingsActivity.EXTRA_EXPECTED_ADDRESS))
        val standby = shadowOf(renderer.contentIntent(NotificationCardState(systemConnected = true,
            nativeCardAvailable = true, phase = NotificationPhase.SYSTEM_ONLY))).savedIntent
        assertEquals(QuickSettingsActivity::class.java.name, standby.component?.className)
        assertFalse(standby.hasExtra(QuickSettingsActivity.EXTRA_EXPECTED_ADDRESS))
        val offline = shadowOf(renderer.contentIntent(NotificationCardState())).savedIntent
        assertEquals(MainActivity::class.java.name, offline.component?.className)
    }

    /** B1a/D-18 第 3 条：重发判据不得再依赖电量。电量/名字/模式变化 → 同一签名；落点变化 → 新签名。 */
    @Test
    fun theRepaintSignatureIgnoresBatteryAndFollowsTheClickTarget() {
        val context = RuntimeEnvironment.getApplication()
        val renderer = NotificationCardRenderer(context)
        val base = card()
        assertTrue("正文那两句必须在签名里（语言切换要能重画）",
            renderer.repaintSignature(base).contains(context.getString(R.string.notification_text)))
        assertEquals("电量、设备名、模式、历史读数的变化不许触发重画",
            renderer.repaintSignature(base), renderer.repaintSignature(base.copy(
                name = "另一个名字", currentMode = NoiseMode.ADAPTIVE, adaptiveStrength = 75,
                batteries = listOf(NotificationCardState.Battery(NotificationCardState.Part.LEFT, 5, false)),
                batteryObservedAtElapsedMs = 123_456L, caseHistorical = true)))
        assertNotEquals("换会话要重画",
            renderer.repaintSignature(base), renderer.repaintSignature(base.copy(sessionId = 8)))
        assertNotEquals("换设备要重画",
            renderer.repaintSignature(base), renderer.repaintSignature(base.copy(address = "11:22:33:44:55:66")))
        assertNotEquals("能不能开原生卡要重画",
            renderer.repaintSignature(base), renderer.repaintSignature(base.copy(nativeCardAvailable = false)))
    }

    /**
     * 通知不再有按钮，但 InternalControlService 仍是同 UID 的命令通道（44 号一次性命令通知也在用）：
     * 失败要看得见、作用域要留住。这里手工构造与旧 modeIntent 等价的意图，不依赖渲染器。
     */
    @Test
    fun rejectedNotificationCommandShowsFeedbackAndKeepsItsScope() {
        val context = RuntimeEnvironment.getApplication()
        var submittedToken = ""
        val api = java.lang.reflect.Proxy.newProxyInstance(me.hyperpods.bridge.IAirPodsControl::class.java.classLoader,
            arrayOf(me.hyperpods.bridge.IAirPodsControl::class.java)) { _, method, args -> when (method.name) {
                "isServiceReady" -> true
                "setNoiseModeIntent" -> {
                    submittedToken = args!![1] as String
                    me.hyperpods.bridge.AirPodsResult.ERR_NOT_READY
                }
                else -> throw AssertionError("unexpected control call: ${method.name}")
            } } as me.hyperpods.bridge.IAirPodsControl
        val service = Robolectric.buildService(InternalControlService::class.java).get()
        InternalControlService::class.java.getDeclaredField("api").apply { isAccessible = true; set(service, api) }
        val intent = Intent(context, InternalControlService::class.java)
            .putExtra("noise", NoiseMode.ADAPTIVE)
            .putExtra(NotificationCommandScope.EXTRA_SESSION, 7L)
            .putExtra(NotificationCommandScope.EXTRA_PUBLISHER, NotificationCommandScope.publisher)
            .putExtra(NotificationCommandScope.EXTRA_ADDRESS, card().address)
        service.onStartCommand(intent, 0, 1)
        assertTrue("命令必须带着通知作用域交给控制服务",
            NotificationCommandScope.matches(submittedToken, 7, card().address))
        assertEquals(context.getString(R.string.notification_card_command_failed),
            org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
    }
}
