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
import android.os.Looper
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

/** Actual runtime/configuration/capability wiring with a deterministic startup queue. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class ModernWechatHostReplayTest {
    private lateinit var runtime: NativeCommsRuntime
    private lateinit var binder: IHeadCommsHost
    private lateinit var connection: ServiceConnection
    private lateinit var observe: (ModernWechatNativeState) -> Unit
    private val queue = mutableListOf<Pair<Long, Runnable>>()
    private var loads = 0
    private var opens = 0
    private var attempts = 0
    private var closes = 0
    private var loadResult = true
    private var attemptResult = false
    private var pending = true
    private val reply = HeadCommsProtocol.CAP_REPLY or HeadCommsProtocol.CAP_DEDICATED_REPLY
    private val ordinary = HeadCommsProtocol.CAP_CALLS or HeadCommsProtocol.CAP_ORDINARY_CALLS
    private val modern = HeadCommsProtocol.CAP_CALLS or HeadCommsProtocol.CAP_MODERN_CALLS

    @Before fun setup() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = BuildConfig.APPLICATION_ID
            applicationInfo = ApplicationInfo().apply { packageName = BuildConfig.APPLICATION_ID; uid = 12001 }
            signingInfo = SigningInfo().also { shadowOf(it).setSignatures(arrayOf(Signature("00112233"))) }
        })
        ShadowBinder.setCallingUid(12001)
        runtime = NativeCommsRuntime(object : ContextWrapper(app) {
            override fun getPackageName() = "com.tencent.mm"
        }, javaClass.classLoader!!)
        binder = field(runtime, "host")
        connection = field(runtime, "connection")
        val host = ModernWechatHost(runtime,
            { delay, task -> queue += delay to task },
            { ++loads; loadResult },
            { observer ->
                ++opens; observe = observer
                object : ModernWechatStartupLoop.Session {
                    override fun attempt(): Boolean { ++attempts; return attemptResult }
                    override val pending get() = this@ModernWechatHostReplayTest.pending
                    override fun close() { ++closes }
                }
            })
        host.install()
        idle()
    }

    @After fun cleanup() {
        binder.configure(Bundle()); idle()
        runtime.main.removeCallbacksAndMessages(null)
        ShadowBinder.reset()
    }

    private fun configure(enabled: Boolean) {
        binder.configure(Bundle().apply { putBoolean("enabled", enabled); putBoolean("calls", true) })
        idle()
    }
    private fun next() { queue.removeAt(0).second.run(); idle() }
    private fun state(phase: Int, reason: Int = 0) {
        observe(ModernWechatNativeState(phase, reason)); idle()
    }
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    @Suppress("UNCHECKED_CAST") private fun <T> field(receiver: Any, name: String): T =
        receiver.javaClass.getDeclaredField(name).let { it.isAccessible = true; it.get(receiver) as T }

    @Test fun defaultOffNeverLoadsOrGrantsCalls() {
        assertTrue(queue.isEmpty())
        assertEquals(0, loads)
        assertEquals(0, runtime.capabilities)
        assertFalse(runtime.callsRequested)
        assertFalse(runtime.callsEnabled)
        configure(false)
        assertTrue(queue.isEmpty())
    }

    @Test fun modernStartsWithoutOrdinaryCapabilityAndOnlyReadyGrantsIt() {
        runtime.capabilities = reply
        configure(true)
        assertTrue(runtime.callsRequested)
        assertFalse(runtime.callsEnabled)
        next()
        assertEquals(1, loads)
        assertEquals(1, opens)
        assertEquals(reply, runtime.capabilities)
        state(ModernWechatNativeState.READY)
        assertEquals(reply or modern, runtime.capabilities)
        assertTrue(runtime.callsEnabled)
    }

    @Test fun successfulAttemptAloneNeverAdvertisesReadiness() {
        attemptResult = true
        configure(true); next()
        assertTrue(queue.isEmpty())
        assertEquals(1, attempts)
        assertEquals(0, runtime.capabilities)
        assertFalse(runtime.callsEnabled)
    }

    @Test fun disconnectSuspendsRetryAndReenableUsesSameSession() {
        configure(true); next()
        assertEquals(1000L, queue.single().first)
        connection.onServiceDisconnected(ComponentName("com.tencent.mm", "fixture")); idle()
        next()
        assertEquals(1, attempts)
        assertTrue(queue.isEmpty())
        assertFalse(runtime.callsRequested)
        configure(true); next()
        assertEquals(1, loads)
        assertEquals(1, opens)
        assertEquals(2, attempts)
        assertEquals(0, closes)
    }

    @Test fun terminalStateAndLateReadyPreserveOnlyOrdinaryAndReplyCapabilities() {
        runtime.capabilities = reply or ordinary
        configure(true); next()
        state(ModernWechatNativeState.READY)
        assertEquals(reply or ordinary or modern, runtime.capabilities)
        state(ModernWechatNativeState.FAILED, 3)
        assertEquals(reply or ordinary, runtime.capabilities)
        state(ModernWechatNativeState.READY)
        assertEquals(reply or ordinary, runtime.capabilities)
        assertTrue(runtime.callsEnabled)
    }

    @Test fun modernLossRemovesCallCapabilityWhenNoOrdinaryAdapterExists() {
        runtime.capabilities = reply
        configure(true); next()
        state(ModernWechatNativeState.READY)
        state(ModernWechatNativeState.DISABLED, 6)
        assertEquals(reply, runtime.capabilities)
        assertFalse(runtime.callsEnabled)
    }

    @Test fun loadFailureIsTerminalAndNeverOpensSession() {
        runtime.capabilities = reply or ordinary
        loadResult = false
        configure(true); next()
        configure(false); configure(true)
        assertTrue(queue.isEmpty())
        assertEquals(1, loads)
        assertEquals(0, opens)
        assertEquals(reply or ordinary, runtime.capabilities)
    }

    @Test fun readyWhileDisabledCannotEnableCallsAndLaterSettingReusesSession() {
        configure(true); next()
        configure(false)
        state(ModernWechatNativeState.READY)
        assertFalse(runtime.callsEnabled)
        next() // The previous retry was invalidated by setting-off.
        configure(true); attemptResult = true; next()
        assertTrue(runtime.callsEnabled)
        assertEquals(1, loads)
        assertEquals(1, opens)
        assertEquals(0, closes)
    }
}
