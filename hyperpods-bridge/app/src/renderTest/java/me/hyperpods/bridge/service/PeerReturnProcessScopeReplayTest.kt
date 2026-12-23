package me.hyperpods.bridge.service

import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import java.lang.reflect.Proxy
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.IAirPodsControl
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

/** The actual island publisher, immutable capability and private command relay. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class PeerReturnProcessScopeReplayTest {
    @Test fun islandCapabilityCapturesPublisherInItsPayloadAndPendingIntentIdentity() {
        val action = publish()
        assertTrue(shadowOf(action).isImmutable)
        assertTrue(shadowOf(action).isForegroundService)
        val intent = shadowOf(action).savedIntent
        assertEquals(NotificationCommandScope.publisher,
            intent.getStringExtra(NotificationCommandScope.EXTRA_PUBLISHER))
        assertTrue(intent.data!!.pathSegments.contains(NotificationCommandScope.publisher))
        assertEquals(ADDRESS, intent.getStringExtra("address"))
        assertEquals(1L, intent.getLongExtra("session", -1))
        assertEquals(7L, intent.getLongExtra("generation", -1))
    }

    @Test fun retiredOrLegacyIslandCannotActivateControlWhenNumericScopeRepeats() {
        val current = shadowOf(publish()).savedIntent
        for (publisher in listOf("retired-process", null)) {
            val old = Intent(current)
            if (publisher == null) old.removeExtra(NotificationCommandScope.EXTRA_PUBLISHER)
            else old.putExtra(NotificationCommandScope.EXTRA_PUBLISHER, publisher)
            val calls = submit(old)
            assertTrue("old capability must be rejected before readiness or returnAudio: $calls", calls.isEmpty())
        }
    }

    @Test fun currentIslandStillSubmitsItsExactTargetOnce() {
        assertEquals(listOf("ready", "return:$ADDRESS:1:7"),
            submit(shadowOf(publish()).savedIntent))
    }

    @Test fun unrelatedPrivateCommandsKeepTheirExistingContract() {
        val app = RuntimeEnvironment.getApplication()
        val command = Intent(app, InternalControlService::class.java).putExtra("request_connect", true)
        assertEquals(listOf("ready", "connect"), submit(command))
    }

    private fun publish(): PendingIntent {
        me.hyperpods.bridge.SystemHostFixture.install(RuntimeEnvironment.getApplication(), PeerIslandPublisher.NOTIFICATION_HOST)
        val app = RuntimeEnvironment.getApplication()
        val sender = object : ContextWrapper(app) {
            val sent = mutableListOf<Intent>()
            override fun sendBroadcast(intent: Intent) { sent += Intent(intent) }
        }
        val token = DeviceSupportChannel.Token(ADDRESS, 101, 1)
        val publisher = PeerIslandPublisher(sender, { token }) {}
        publisher.update(ControlUiSnapshot(1, SystemClock.elapsedRealtime(), ADDRESS, true, 0,
            mapOf("model_number" to "A3049", "device_name" to "AirPods",
                "peer_generation" to "7", "peer_occupancy" to "remote_media", "peer_phase" to "idle"),
            booleanValues = mapOf("peer_visible" to true, "peer_can_return" to true)))
        shadowOf(Looper.getMainLooper()).idle()
        @Suppress("DEPRECATION")
        val result = sender.sent.last().getParcelableExtra<PendingIntent>("return")
        assertNotNull(result)
        publisher.stop()
        shadowOf(Looper.getMainLooper()).idle()
        return result!!
    }

    private fun submit(intent: Intent): List<String> {
        val calls = mutableListOf<String>()
        val api = Proxy.newProxyInstance(IAirPodsControl::class.java.classLoader,
            arrayOf(IAirPodsControl::class.java)) { _, method, args ->
            when (method.name) {
                "isServiceReady" -> { calls += "ready"; true }
                "returnAudio" -> {
                    calls += "return:${args!![0]}:${args[1]}:${args[2]}"
                    AirPodsResult.ERR_NOT_READY
                }
                "requestConnect" -> { calls += "connect"; AirPodsResult.OK }
                else -> error("unexpected control call ${method.name}")
            }
        } as IAirPodsControl
        val service = Robolectric.buildService(InternalControlService::class.java).get()
        InternalControlService::class.java.getDeclaredField("api").apply {
            isAccessible = true; set(service, api)
        }
        try { service.onStartCommand(intent, 0, 1) }
        finally { service.onDestroy() }
        return calls
    }

    companion object { private const val ADDRESS = "02:11:22:33:44:55" }
}
