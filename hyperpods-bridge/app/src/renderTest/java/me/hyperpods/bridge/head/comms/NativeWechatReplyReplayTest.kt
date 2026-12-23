package me.hyperpods.bridge.head.comms

import android.app.Application
import android.app.Notification
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.os.Binder
import android.os.Bundle
import android.os.Looper
import com.tencent.mm.autogen.events.SendMsgFailEvent
import com.tencent.mm.autogen.events.SendMsgSuccessEvent
import com.tencent.mm.booter.notification.e0
import com.tencent.mm.booter.notification.m0
import com.tencent.mm.replay.WechatHost
import com.tencent.mm.sdk.event.IEvent
import com.tencent.mm.storage.e9
import de.robv.android.xposed.XposedBridge
import me.hyperpods.bridge.BuildConfig
import miui.security.ISecurityManager
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowBinder
import java.time.Duration

/** Actual WeChat adapter/account/runtime; synthetic host methods perform no network or message I/O. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    shadows = [HeadSecurityServiceShadow::class])
@LooperMode(LooperMode.Mode.PAUSED)
class NativeWechatReplyReplayTest {
    private lateinit var app: Application
    private lateinit var runtime: NativeCommsRuntime
    private lateinit var host: IHeadCommsHost
    private var systemPass = true
    private val pkg = "com.tencent.mm"
    private val peer = "synthetic-peer"
    private val text = "synthetic dictated reply"

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication()
        XposedBridge.hooks.clear(); XposedBridge.logs.clear(); WechatHost.reset()
        installPackage(BuildConfig.APPLICATION_ID, 12001, true)
        installPackage(pkg, 12002, false)
        ShadowBinder.setCallingUid(12001)
        HeadSecurityServiceShadow.security = Binder()
        ISecurityManager.Stub.expectedBinder = HeadSecurityServiceShadow.security
        ISecurityManager.Stub.service = object : ISecurityManager {
            override fun getApplicationAccessControlEnabled(packageName: String) = true
            override fun checkAccessControlPass(packageName: String, activityIntent: Intent?): Boolean {
                assertEquals(pkg, packageName); assertNull(activityIntent); return systemPass
            }
        }
        val context = object : ContextWrapper(app) { override fun getPackageName() = pkg }
        runtime = NativeCommsRuntime(context, javaClass.classLoader!!)
        runtime.capabilities = HeadCommsProtocol.CAP_REPLY or HeadCommsProtocol.CAP_DEDICATED_REPLY
        host = field(runtime, "host")
        val connection: ServiceConnection = field(runtime, "connection")
        connection.onServiceConnected(ComponentName(app, HeadCommsBridgeService::class.java),
            object : IHeadCommsBridge.Stub() {
                override fun registerHost(packageName: String, host: IHeadCommsHost) = "wechat-replay"
                override fun available(connection: String, target: String, kind: Int, requiresUnlock: Boolean) = Unit
                override fun removed(connection: String, target: String) = Unit
                override fun unregisterHost(connection: String) = Unit
                override fun offerPageReply(connection: String, target: String, recipientLabel: String, simSlot: Int) = false
                override fun modernCallState(connection: String, phase: Int, reason: Int) = Unit
                override fun capabilities(connection: String, installedCapabilities: Int) = Unit
            })
        host.configure(Bundle().apply {
            putBoolean("enabled", true); putBoolean("notifications", true); putBoolean("messages_selected", true)
        })
        idle()
        val account = NativeWechatAccount(runtime).also { it.install() }
        NativeWechatReplyAdapter(runtime, account).install()
    }

    @After fun tearDown() {
        host.configure(Bundle()); idle()
        runtime.main.removeCallbacksAndMessages(null)
        XposedBridge.hooks.clear(); XposedBridge.logs.clear(); WechatHost.reset()
        ShadowBinder.reset(); HeadSecurityServiceShadow.resetSecurity()
    }

    private fun installPackage(name: String, id: Int, signed: Boolean) {
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = name
            applicationInfo = ApplicationInfo().apply { packageName = name; uid = id }
            HeadCommsProtocol.versions[name]?.let { (version, code) -> versionName = version; setLongVersionCode(code) }
            if (signed) signingInfo = SigningInfo().also { shadowOf(it).setSignatures(arrayOf(Signature("00112233"))) }
        })
    }
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    @Suppress("UNCHECKED_CAST")
    private fun <T> field(receiver: Any, name: String): T = receiver.javaClass.getDeclaredField(name).let {
        it.isAccessible = true; it.get(receiver) as T
    }
    private fun notification() = Notification.Builder(app, "test")
        .setContentTitle("synthetic display name").setContentText("synthetic incoming text").build()
    private fun capture(message: e9? = e9(peer, 91), serverId: Long = 91,
                        talker: String = peer, revoked: Boolean = false): String? {
        WechatHost.nextNotification = notification()
        WechatHost.invoke(m0::class.java, "a", m0(), message, serverId, false, false,
            "synthetic incoming text", 1, talker, "", Intent(), revoked)
        return requireNotNull(WechatHost.built).extras.getString(HeadCommsProtocol.TOKEN)
    }
    private fun prepare(token: String): List<Int> {
        val result = mutableListOf<Int>()
        host.prepareReply(token, object : IHeadCommsAuthorization.Stub() {
            override fun completed(authorization: Int) { result += authorization }
        })
        idle(); return result
    }
    private fun readyToken(message: e9 = e9(peer, 91)): String = requireNotNull(capture(message)).also {
        assertEquals(listOf(HeadCommsProtocol.AUTH_ALLOWED), prepare(it))
    }
    private fun perform(token: String, drain: Boolean = true): MutableList<Int> {
        val result = mutableListOf<Int>()
        host.perform(token, HeadCommsProtocol.REPLY, text, object : IHeadCommsResult.Stub() {
            override fun completed(outcome: Int) { result += outcome }
        })
        if (drain) idle()
        return result
    }
    private fun event(id: Long = 701, to: String = peer, success: Boolean = true) {
        val message = e9(to, 0, id)
        val event = if (success) SendMsgSuccessEvent(message) else SendMsgFailEvent(message)
        WechatHost.invoke(IEvent::class.java, "e", event)
        idle()
    }
    private fun callback(value: Any?, callback: b56.l = WechatHost.callbacks.single()) {
        WechatHost.invoke(to5.`v5$$c`::class.java, "invoke", callback, value); idle()
    }

    @Test fun captureRequiresOriginalMessagePeerServerIdAndAccountScope() {
        assertNotNull(capture())
        assertFalse(requireNotNull(WechatHost.built).extras.getBoolean(HeadCommsProtocol.CAR_REPLY_READY))
        assertNull(capture(message = null))
        assertNull(capture(serverId = 0))
        assertNull(capture(message = e9("different-peer", 91)))
        assertNull(capture(message = e9(peer, 92)))
        assertNull(capture(revoked = true))
        WechatHost.notificationPeer = "different-builder-peer"; assertNull(capture())
        WechatHost.notificationPeer = null
        ho0.j1.ready = false; assertNull(capture()); ho0.j1.ready = true
        u21.z1.username = ""; assertNull(capture()); u21.z1.username = "synthetic-account"
        WechatHost.nextNotification = notification()
        val outside = WechatHost.invoke(e0::class.java, "b", e0(), tm.a(peer)) as Notification
        assertNull(outside.extras.getString(HeadCommsProtocol.TOKEN))
        lq1.a.carReady = true; assertNotNull(capture())
        assertTrue(requireNotNull(WechatHost.built).extras.getBoolean(HeadCommsProtocol.CAR_REPLY_READY))
        assertTrue(WechatHost.sends.isEmpty())
    }

    @Test fun changingMessageAccountOrReleasingSameUsernameInvalidatesPreparedTarget() {
        for (change in 0..5) {
            u21.z1.username = "synthetic-account"; ho0.j1.ready = true
            val message = e9(peer, 91)
            val token = readyToken(message)
            when (change) {
                0 -> message.peer = "other-peer"
                1 -> message.serverId = 92
                2 -> u21.z1.username = "other-account"
                3 -> ho0.j1.ready = false
                4 -> WechatHost.invoke(ho0.j1::class.java, "s", null)
                else -> WechatHost.invoke(ho0.m::class.java, "y", ho0.m())
            }
            assertEquals("change=$change", listOf(HeadCommsProtocol.FAILED), perform(token))
        }
        assertTrue(WechatHost.sends.isEmpty())
    }

    @Test fun finalNativeEntryUsesCapturedPeerAndOnlyExactResultConfirmsOnce() {
        val token = readyToken(); val result = perform(token)
        assertEquals(listOf(WechatHost.Send(peer, text, 1, 0)), WechatHost.sends)
        assertEquals(1, WechatHost.requestEntries); assertTrue(result.isEmpty())
        assertEquals(listOf(HeadCommsProtocol.FAILED), perform(token))
        event(id = 702); event(to = "other-peer"); assertTrue(result.isEmpty())
        event(); event(); advance(8_000)
        assertEquals(listOf(HeadCommsProtocol.CONFIRMED), result)
        assertEquals(1, WechatHost.sends.size); assertEquals(1, WechatHost.requestEntries)
    }

    @Test fun binderCancellationBeforeQueuedPerformPreventsNativeEntry() {
        val token = readyToken(); val result = perform(token, drain = false)
        host.cancel(token) // Cancel invalidates immediately, before either main runnable executes.
        assertTrue(result.isEmpty()); assertTrue(WechatHost.sends.isEmpty())
        idle(); advance(8_000)
        assertEquals(listOf(HeadCommsProtocol.FAILED), result)
        assertTrue(WechatHost.sends.isEmpty())
    }

    @Test fun cancellationAndPassRevocationAtFinalLookupPreventCommitBeforeMainCleanup() {
        for (revokePass in listOf(false, true)) {
            systemPass = true
            val token = readyToken()
            WechatHost.beforeType = {
                if (revokePass) systemPass = false else host.cancel(token)
                assertTrue(WechatHost.sends.isEmpty())
                // No idle here: the real adapter must reject before entering fj.
            }
            assertEquals(listOf(HeadCommsProtocol.FAILED), perform(token))
        }
        advance(8_000); assertTrue(WechatHost.sends.isEmpty())
    }

    @Test fun submissionUnknownAndExceptionsRemainDistinctWithoutRetry() {
        val submitted = perform(readyToken()); advance(5_500)
        assertEquals(listOf(HeadCommsProtocol.SUBMITTED), submitted)
        WechatHost.path = WechatHost.Path.NONE
        val unknown = perform(readyToken()); advance(5_500)
        assertEquals(listOf(HeadCommsProtocol.UNKNOWN), unknown)
        WechatHost.path = WechatHost.Path.THROW
        val thrown = perform(readyToken())
        assertEquals(listOf(HeadCommsProtocol.UNKNOWN), thrown)
        advance(8_000)
        assertEquals(3, WechatHost.sends.size)
        assertEquals(1, submitted.size); assertEquals(1, unknown.size); assertEquals(1, thrown.size)
    }

    @Test fun wrongBuilderCannotBindMessageAndOriginalRequestFailureIsTerminal() {
        WechatHost.builderPeer = "other-peer"
        val unknown = perform(readyToken()); event(); advance(5_500)
        assertEquals(listOf(HeadCommsProtocol.UNKNOWN), unknown)
        WechatHost.builderPeer = null; WechatHost.submit = false
        val failed = perform(readyToken()); event(); advance(8_000)
        assertEquals(listOf(HeadCommsProtocol.FAILED), failed)
        assertEquals(2, WechatHost.sends.size)
    }

    @Test fun accountChangeRejectsOldConfirmationAndPostCommitCancelKeepsBoundObservation() {
        val old = perform(readyToken())
        u21.z1.username = "other-account"; event(); advance(5_500)
        assertEquals(listOf(HeadCommsProtocol.SUBMITTED), old)
        u21.z1.username = "synthetic-account"
        val token = readyToken(); val current = perform(token)
        host.cancel(token); idle(); assertTrue(current.isEmpty())
        event(success = false); event(); advance(8_000)
        assertEquals(listOf(HeadCommsProtocol.FAILED), current)
        assertEquals(2, WechatHost.sends.size)
    }

    @Test fun ppcCallbackMustBeCapturedByThisInvocationAndAccountBeforeBindingId() {
        WechatHost.path = WechatHost.Path.PPC
        val result = perform(readyToken())
        callback(701L, to5.`v5$$c`(peer)); event(); assertTrue(result.isEmpty())
        callback(701L); event(id = 702); assertTrue(result.isEmpty())
        event(); callback(701L); advance(8_000)
        assertEquals(listOf(HeadCommsProtocol.CONFIRMED), result)
        WechatHost.callbacks.clear()
        val expired = perform(readyToken())
        u21.z1.username = "other-account"; callback(701L); event(); advance(8_000)
        assertEquals(listOf(HeadCommsProtocol.UNKNOWN), expired)
        assertEquals(2, WechatHost.sends.size)
    }
}
