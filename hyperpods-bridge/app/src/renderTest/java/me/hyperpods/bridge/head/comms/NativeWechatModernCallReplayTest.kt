package me.hyperpods.bridge.head.comms

import android.app.Application
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import com.tencent.mm.plugin.voipmp.platform.FakeApi
import com.tencent.mm.plugin.voipmp.platform.c0
import com.tencent.mm.replay.WechatHost
import de.robv.android.xposed.XposedBridge
import me.hyperpods.bridge.BuildConfig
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
import java.util.concurrent.Executor

/** Real adapter/account/runtime/Binder gate; original WeChat JNI is a recorded endpoint. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeWechatModernCallReplayTest {
    private lateinit var app: Application
    private lateinit var runtime: NativeCommsRuntime
    private lateinit var host: IHeadCommsHost
    private lateinit var connection: ServiceConnection
    private lateinit var adapter: ModernWechatAdapter
    private lateinit var engine: RecordedEngine
    private lateinit var bridge: IBinder
    private val available = mutableListOf<String>()
    private val outcomes = mutableListOf<Int>()
    private var nativeCallback: Any? = null
    private var originalActions = 0
    private val pkg = "com.tencent.mm"

    private class RecordedEngine : ModernWechatNativeEngine {
        lateinit var receiver: ModernWechatNativeReceiver
        val live = mutableSetOf<Long>()
        val cancelled = mutableListOf<Long>()
        var begins = 0
        var early = 0
        override fun install(identity: ModernWechatInstallIdentity, receiver: ModernWechatNativeReceiver): Boolean {
            this.receiver = receiver
            receiver.onState(ModernWechatNativeState.READY, 0)
            return true
        }
        override fun isLive(handle: Long) = handle in live
        override fun begin(handle: Long, action: Int): Boolean {
            begins++
            return receiver.dispatch(handle, action, false, true)
        }
        override fun cancel(handle: Long) { live.remove(handle); cancelled += handle }
        override fun drainCancellation() = Unit
        override fun enterDispatch(handle: Long, nativeHandler: Long, action: Int, callback: Any) =
            handle in live && nativeHandler == 90L && action == HeadCommsProtocol.ACCEPT && callback is c0
        override fun exitDispatch(handle: Long) = Unit
        override fun earlyCompletion(handle: Long) { early++ }
        override fun close() { live.clear() }
    }

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication()
        XposedBridge.hooks.clear(); XposedBridge.logs.clear(); WechatHost.reset()
        installPackage(BuildConfig.APPLICATION_ID, 12001, true)
        installPackage(pkg, 12002, false)
        ShadowBinder.setCallingUid(12001)
        runtime = NativeCommsRuntime(object : ContextWrapper(app) {
            override fun getPackageName() = pkg
        }, javaClass.classLoader!!)
        runtime.capabilities = HeadCommsProtocol.CAP_CALLS or HeadCommsProtocol.CAP_ORDINARY_CALLS or HeadCommsProtocol.CAP_MODERN_CALLS
        host = field(runtime, "host")
        connection = field(runtime, "connection")
        bridge = object : IHeadCommsBridge.Stub() {
            override fun registerHost(packageName: String, host: IHeadCommsHost) = "modern-runtime-replay"
            override fun available(connection: String, target: String, kind: Int, requiresUnlock: Boolean) {
                assertEquals(HeadCommsProtocol.CALL, kind); available += target
            }
            override fun removed(connection: String, target: String) = Unit
            override fun unregisterHost(connection: String) = Unit
            override fun offerPageReply(connection: String, target: String, recipientLabel: String, simSlot: Int) = false
            override fun modernCallState(connection: String, phase: Int, reason: Int) = Unit
            override fun capabilities(connection: String, installedCapabilities: Int) = Unit
        }
        reconnect()
        engine = RecordedEngine()
        adapter = ModernWechatAdapter(runtime, NativeWechatAccount(runtime).also { it.install() },
            javaClass.classLoader!!, engine, Executor { it.run() })
        assertTrue(adapter.install(ModernWechatInstallIdentity(pkg, pkg, "8.0.77", 3160)))
        FakeApi.onAction = { action, sub, second, callback ->
            assertEquals(HeadCommsProtocol.ACCEPT, action); assertFalse(sub); assertTrue(second)
            originalActions++; nativeCallback = callback
        }
        idle()
    }

    @After fun tearDown() {
        adapter.close(); host.configure(Bundle()); idle()
        runtime.main.removeCallbacksAndMessages(null)
        FakeApi.onAction = { _, _, _, _ -> }
        XposedBridge.hooks.clear(); XposedBridge.logs.clear(); WechatHost.reset(); ShadowBinder.reset()
    }

    private fun installPackage(name: String, uid: Int, signed: Boolean) {
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = name
            applicationInfo = ApplicationInfo().apply { packageName = name; this.uid = uid }
            HeadCommsProtocol.versions[name]?.let { (version, code) -> versionName = version; setLongVersionCode(code) }
            if (signed) signingInfo = SigningInfo().also { shadowOf(it).setSignatures(arrayOf(Signature("00112233"))) }
        })
    }

    private fun reconnect() {
        connection.onServiceConnected(ComponentName(app, HeadCommsBridgeService::class.java), bridge)
        host.configure(Bundle().apply { putBoolean("enabled", true); putBoolean("calls", true) })
        idle()
    }

    private fun incoming(handle: Long = 1L): String {
        engine.live += handle
        val account = engine.receiver.accountSnapshot()!!
        engine.receiver.onIncoming(handle, account.generation, account.username)
        idle()
        return available.last()
    }

    private fun perform(target: String) {
        host.perform(target, HeadCommsProtocol.ACCEPT, null, object : IHeadCommsResult.Stub() {
            override fun completed(outcome: Int) { outcomes += outcome }
        })
        idle()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    @Suppress("UNCHECKED_CAST") private fun <T> field(receiver: Any, name: String): T =
        receiver.javaClass.getDeclaredField(name).let { it.isAccessible = true; it.get(receiver) as T }

    @Test fun actualRuntimeClaimsOnceAndEarlyCompletionDoesNotConfirm() {
        val target = incoming()
        perform(target)
        assertEquals(1, originalActions)
        (nativeCallback as c0).complete()
        assertEquals(1, engine.early)
        assertTrue(outcomes.isEmpty())
        assertTrue(adapter.probe(1L, true)); assertFalse(adapter.probe(1L, true))
        adapter.onResult(1L, HeadCommsProtocol.SUBMITTED); idle()
        assertTrue(outcomes.isEmpty())
        adapter.onResult(1L, HeadCommsProtocol.CONFIRMED); idle()
        assertEquals(listOf(HeadCommsProtocol.CONFIRMED), outcomes)
        perform(target)
        assertEquals(listOf(HeadCommsProtocol.CONFIRMED, HeadCommsProtocol.FAILED), outcomes)
        assertEquals(1, engine.begins)
    }

    @Test fun binderCancelRevokesBeforeMainCleanupAndBeforeFirstNativeSideEffect() {
        val target = incoming(); perform(target)
        host.cancel(target)
        assertFalse(adapter.probe(1L, true))
        adapter.onResult(1L, HeadCommsProtocol.CONFIRMED); idle()
        assertEquals(listOf(HeadCommsProtocol.UNKNOWN), outcomes)
        assertTrue(1L in engine.cancelled)
        assertEquals(1, originalActions)
    }

    @Test fun cancellationAfterCommitStillDeniesAuthorizationContinuation() {
        val target = incoming(); perform(target)
        assertTrue(adapter.probe(1L, true))
        host.cancel(target)
        assertFalse(adapter.probe(1L, false))
        idle()
        // Cancellation settles the owned action immediately; a late native result
        // or the runtime deadline cannot publish a second outcome.
        assertEquals(listOf(HeadCommsProtocol.UNKNOWN), outcomes)
        adapter.onResult(1L, HeadCommsProtocol.CONFIRMED); idle()
        assertEquals(listOf(HeadCommsProtocol.UNKNOWN), outcomes)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(7001))
        assertEquals(listOf(HeadCommsProtocol.UNKNOWN), outcomes)
        assertEquals(1, originalActions)
    }

    @Test fun disconnectedSessionIsRetiredAndReconnectDoesNotReplayIt() {
        incoming(); perform(available.single())
        connection.onServiceDisconnected(ComponentName(app, HeadCommsBridgeService::class.java))
        assertFalse(adapter.probe(1L, false)); idle()
        assertEquals(listOf(HeadCommsProtocol.UNKNOWN), outcomes)
        reconnect()
        assertEquals(1, available.size)
        adapter.onResult(1L, HeadCommsProtocol.CONFIRMED); idle()
        assertEquals(listOf(HeadCommsProtocol.UNKNOWN), outcomes)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(7001))
        assertEquals(listOf(HeadCommsProtocol.UNKNOWN), outcomes)
        incoming(2L)
        assertEquals(2, available.size)
        assertEquals(1, engine.begins)
    }

    @Test fun timeoutIsUnknownAndLateCompletionNeverRetries() {
        incoming(); perform(available.single())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(7001))
        assertEquals(listOf(HeadCommsProtocol.UNKNOWN), outcomes)
        assertFalse(adapter.probe(1L, false))
        adapter.onResult(1L, HeadCommsProtocol.CONFIRMED); idle()
        assertEquals(listOf(HeadCommsProtocol.UNKNOWN), outcomes)
        assertEquals(1, originalActions); assertEquals(1, engine.begins)
    }
}
