package me.hyperpods.bridge.protocol

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Looper
import java.time.Duration
import org.junit.Assert.*
import org.junit.Test
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class DeviceSupportChannelReplayTest {
    private val address = "AA:BB:CC:DD:EE:FF"
    private class Recorder(base: Context) : ContextWrapper(base) {
        val sent = mutableListOf<Intent>()
        override fun getApplicationContext(): Context = this
        override fun sendBroadcast(intent: Intent) { sent += Intent(intent) }
    }
    private fun context() = Recorder(RuntimeEnvironment.getApplication())

    @Before fun resetSender() {
        me.hyperpods.bridge.SystemHostFixture.installBatteryHosts(RuntimeEnvironment.getApplication())
        SecurityCenterBatteryFeed.clear(context(), address)
        me.hyperpods.bridge.xposed.SupportLeaseFixture.resetPublisher(RuntimeEnvironment.getApplication())
        FastConnectBattery.forget()
    }

    @Test fun activeTokenExpiresReplayCannotRenewAndInactiveRevokesImmediately() {
        val ctx = context()
        DeviceSupportChannel.publish(ctx, address, "A3049", 1, true)
        val token = requireNotNull(DeviceSupportChannel.token(address))
        assertEquals(30_000L, DeviceSupportChannel.remainingLeaseMs(token))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(29_999))
        DeviceSupportChannel.replay(ctx)
        assertEquals(token, DeviceSupportChannel.token(address))
        assertEquals(1L, DeviceSupportChannel.remainingLeaseMs(token))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
        assertNull(DeviceSupportChannel.token(address))
        assertEquals(0L, DeviceSupportChannel.remainingLeaseMs(token))
        DeviceSupportChannel.publish(ctx, address, "A3049", 1, true)
        assertEquals(token, DeviceSupportChannel.token(address))
        DeviceSupportChannel.publish(ctx, address, "A3049", 1, false)
        assertNull(DeviceSupportChannel.token(address))
    }
    @Test fun oldPayloadCannotAcquireNewSessionAndSameLevelsPublishForNewSession() {
        val ctx = context()
        DeviceSupportChannel.publish(ctx, address, "A3049", 1, true)
        val old = requireNotNull(DeviceSupportChannel.token(address))
        fun send(token: DeviceSupportChannel.Token?) = FastConnectBattery.publish(ctx, address,
            50, 60, 70, false, false, false, modelNumber = "A3049", support = token)
        assertEquals(BatteryPublishDecision.INVALID, send(null))
        assertEquals(BatteryPublishDecision.SENT, send(old))
        DeviceSupportChannel.publish(ctx, address, "A3049", 2, true)
        assertEquals(BatteryPublishDecision.INVALID, send(old))
        val current = requireNotNull(DeviceSupportChannel.token(address))
        assertEquals(BatteryPublishDecision.SENT, send(current))
        val payload = ctx.sent.last { it.action == FastConnectBattery.ACTION }
        assertEquals(current.publisher, payload.getLongExtra("support_publisher", -1))
        assertEquals(2L, payload.getLongExtra("support_session", -1))
        DeviceSupportChannel.invalidate(ctx, address)
        assertEquals(BatteryPublishDecision.INVALID, send(current))
        DeviceSupportChannel.publish(ctx, address, "A3049", 2, true)
        assertNull(DeviceSupportChannel.token(address))
        DeviceSupportChannel.publish(ctx, address, "A3049", 3, true)
        assertNotNull(DeviceSupportChannel.token(address))
    }
    @Test fun delayedClearRetainsOriginalPublicationToken() {
        val ctx = context()
        DeviceSupportChannel.publish(ctx, address, "A3049", 1, true)
        val old = requireNotNull(DeviceSupportChannel.token(address))
        SecurityCenterBatteryFeed.publish(ctx, address, 50, 60, 70, support = old)
        DeviceSupportChannel.publish(ctx, address, "A3049", 2, true)
        val before = ctx.sent.size
        SecurityCenterBatteryFeed.publish(ctx, address, 80, 90, 100, support = old)
        assertEquals(before, ctx.sent.size)
        SecurityCenterBatteryFeed.clear(ctx, address)
        val clear = ctx.sent.last()
        assertTrue(clear.getBooleanExtra(BatteryFeedContract.EXTRA_CLEAR, false))
        assertEquals(1L, clear.getLongExtra("support_session", -1))
    }
}
