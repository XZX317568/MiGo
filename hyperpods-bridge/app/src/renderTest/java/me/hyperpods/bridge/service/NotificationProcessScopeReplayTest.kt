package me.hyperpods.bridge.service

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Intent
import java.lang.reflect.Proxy
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.backend.AirPodsBackend
import me.hyperpods.bridge.backend.ControlUiSnapshot
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/**
 * 服务侧的命令作用域闸门：会话 + 设备地址 + 进程 publisher 三件必须同时对上，
 * 否则一条被系统保留的旧意图就能跨进程/跨会话落到当前耳机上。[NotificationCommandScope.publisher]
 * 是每个进程重新生成的 UUID —— 会话计数器会重启，保留的 PendingIntent 不该跟着复活。
 *
 * 2026-11-13 B1a/D-18：通知不再有模式/强度按钮，这两种意图**不再由通知构造**。闸门本身仍然活着
 * （磁贴、超级岛返回动作、以及系统可能保留的旧 PendingIntent 走的都是这把锁），所以这里手工构造
 * 与旧通知等价的意图继续守着它，而不是把手一摊把测试删掉。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class NotificationProcessScopeReplayTest {
    private val address = "AA:BB:CC:DD:EE:FF"
    private val publisherExtra = NotificationCommandScope.EXTRA_PUBLISHER
    private fun snapshot() = ControlUiSnapshot(1, 1000, address, true, 0,
        mapOf("model_number" to "A3049"), intValues = mapOf("confirmed_noise_mode" to 1))
    private fun card() = NotificationCardState.from(snapshot(), NotificationPhase.IDLE, null)

    /**
     * 旧通知的「切模式」动作：无 action（只有带 action 的才是超级岛返回命令）+ noise extra
     * + 三件作用域。手工等价构造 —— 通知里已经没有这个按钮了。
     */
    private fun modeIntent(mode: Int) = Intent()
        .putExtra("noise", mode)
        .putExtra(NotificationCommandScope.EXTRA_SESSION, card().sessionId)
        .putExtra(publisherExtra, NotificationCommandScope.publisher)
        .putExtra(NotificationCommandScope.EXTRA_ADDRESS, address)

    /** 旧通知的「自适应强度」动作：包内广播 + 数值 + 三件作用域。 */
    private fun strengthIntent(value: Int) = Intent(NotificationStrengthCommand.ACTION)
        .setPackage(RuntimeEnvironment.getApplication().packageName)
        .putExtra(NotificationStrengthCommand.EXTRA_VALUE, value)
        .putExtra(NotificationCommandScope.EXTRA_SESSION, card().sessionId)
        .putExtra(publisherExtra, NotificationCommandScope.publisher)
        .putExtra(NotificationCommandScope.EXTRA_ADDRESS, address)

    @Test fun modeRelayPreservesOldPublisherAndTheExecutionGateRejectsIt() {
        val original = modeIntent(3)
        for (publisher in listOf("retired-process", null)) {
            val old = Intent(original)
            if (publisher == null) old.removeExtra(publisherExtra) else old.putExtra(publisherExtra, publisher)
            val token = submitMode(old)
            assertFalse("same address and repeated session 1 do not renew an old action",
                NotificationCommandScope.matches(token, 1, address))
            val service = Robolectric.buildService(AirPodsControlService::class.java).get()
            val gate = AirPodsControlService::class.java.getDeclaredMethod("notificationScopeMatches",
                AirPodsBackend::class.java, String::class.java).apply { isAccessible = true }
            assertEquals(false, gate.invoke(service, backend(), token))
        }
    }

    @Test fun currentModeAndLegacyOrdinaryControlKeepTheirContracts() {
        val intent = modeIntent(3)
        assertTrue(NotificationCommandScope.matches(submitMode(intent), 1, address))
        assertTrue(NotificationCommandScope.matches("ordinary-client-token", 1, address))
        assertFalse("old notification format has no process ownership",
            NotificationCommandScope.matches("notification/1/$address/old-nonce", 1, address))
    }

    @Test fun strengthReceiverRejectsOldOrMissingPublisherEvenWhenSessionIsReused() {
        for (publisher in listOf("retired-process", null)) {
            withStrengthReceiver { receiver, service ->
                val intent = Intent(strengthIntent(75))
                if (publisher == null) intent.removeExtra(publisherExtra) else intent.putExtra(publisherExtra, publisher)
                // A write throws WriterReached. Rejection must return before crossing that boundary.
                receiver.onReceive(service, intent)
            }
        }
    }

    @Test fun strengthFromCurrentPublisherReachesTheScopedWriter() {
        withStrengthReceiver { receiver, service ->
            val intent = strengthIntent(75)
            try {
                receiver.onReceive(service, intent)
                fail("a current publisher must still reach the scoped writer")
            } catch (_: WriterReached) {
                // Stop at the actual backend write boundary, before unrelated notification refresh.
            }
        }
    }

    private fun submitMode(intent: Intent): String {
        var submitted = ""
        val api = Proxy.newProxyInstance(IAirPodsControl::class.java.classLoader,
            arrayOf(IAirPodsControl::class.java)) { _, method, args ->
            when (method.name) {
                "isServiceReady" -> true
                "setNoiseModeIntent" -> {
                    submitted = args!![1] as String
                    AirPodsResult.ERR_NOT_READY
                }
                else -> error("unexpected control call ${method.name}")
            }
        } as IAirPodsControl
        val service = Robolectric.buildService(InternalControlService::class.java).get()
        InternalControlService::class.java.getDeclaredField("api").apply {
            isAccessible = true; set(service, api)
        }
        service.onStartCommand(intent, 0, 1)
        assertTrue("the relay must retain a notification-scoped token", submitted.startsWith("notification/"))
        service.onDestroy()
        return submitted
    }

    private fun backend(): AirPodsBackend = Proxy.newProxyInstance(AirPodsBackend::class.java.classLoader,
        arrayOf(AirPodsBackend::class.java)) { _, method, args ->
        when (method.name) {
            "uiSnapshot" -> snapshot()
            "setAdaptiveAncStrengthScoped" -> {
                assertEquals(listOf(75, 1L, address), args!!.toList())
                throw WriterReached()
            }
            else -> error("unexpected backend call ${method.name}")
        }
    } as AirPodsBackend

    private fun withStrengthReceiver(block: (BroadcastReceiver, AirPodsControlService) -> Unit) {
        val service = Robolectric.buildService(AirPodsControlService::class.java).get()
        val gate = BackendLifecycleGate(create = { backend() }, start = {}, stop = {})
        gate.acquire().close()
        AirPodsControlService::class.java.getDeclaredField("backendHolder").apply {
            isAccessible = true; set(service, gate)
        }
        AirPodsControlService::class.java.getDeclaredMethod("registerNotificationStrengthReceiver").apply {
            isAccessible = true
        }.invoke(service)
        val receiver = AirPodsControlService::class.java.getDeclaredField("notificationStrengthReceiver").apply {
            isAccessible = true
        }.get(service) as BroadcastReceiver
        try { block(receiver, service) } finally {
            service.unregisterReceiver(receiver)
            gate.close()
        }
    }

    private class WriterReached : RuntimeException()
}
