package me.hyperpods.bridge.head.comms

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import me.hyperpods.bridge.BuildConfig
import me.hyperpods.bridge.head.HeadSettings
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowBinder

/** Production runtime, registry, service and generated Binder ABI; installer acceptance is not ready. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class HeadModernCallStatusReplayTest {
    private lateinit var app: Application
    private var service: HeadCommsBridgeService? = null
    private val pkg = "com.tencent.mm"
    private val appUid = 12001
    private val hostUid = 12002
    private val modern = HeadCommsProtocol.CAP_CALLS or HeadCommsProtocol.CAP_MODERN_CALLS

    private class Host : IHeadCommsHost.Stub() {
        override fun configure(settings: Bundle) = Unit
        override fun isValid(target: String) = true
        override fun prepareReply(target: String, result: IHeadCommsAuthorization) = Unit
        override fun perform(target: String, action: Int, text: String?, result: IHeadCommsResult) = Unit
        override fun cancel(target: String) = Unit
    }

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication()
        HeadDedicatedComms.clear()
        install(BuildConfig.APPLICATION_ID, appUid, signed = true)
        install(pkg, hostUid)
        install("com.tencent.mobileqq", hostUid + 1)
        app.getSharedPreferences("head_gestures", Context.MODE_PRIVATE).edit().clear().commit()
        HeadSettings(app).update(Bundle().apply { putBoolean("enabled", true); putBoolean("calls", true) })
        ShadowBinder.setCallingUid(appUid)
        idle()
    }

    @After fun tearDown() {
        service?.onDestroy()
        HeadDedicatedComms.clear()
        idle()
        ShadowBinder.reset()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun install(name: String, uid: Int, offset: Long = 0, signed: Boolean = false) {
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = name
            applicationInfo = ApplicationInfo().apply { packageName = name; this.uid = uid }
            HeadCommsProtocol.versions[name]?.let { (version, code) ->
                versionName = version; setLongVersionCode(code + offset)
            }
            if (signed) signingInfo = SigningInfo().also {
                shadowOf(it).setSignatures(arrayOf(Signature("00112233")))
            }
        })
    }
    private fun connect(bits: Int = 0): String = HeadDedicatedComms.register(app, pkg, Host()).also {
        HeadDedicatedComms.capabilities(it, bits); idle()
    }
    private fun status() = HeadCommunicationReadiness.apps(app).single { it.packageName == pkg }
    private fun report(connection: String, phase: Int, reason: Int = 0) =
        HeadDedicatedComms.modernCallState(connection, phase, reason)

    @Test fun pendingAndPartialReportsNeverAdvertiseModernReady() {
        val connection = connect()
        assertTrue(status().callReason.contains("原生适配未加载"))
        report(connection, HeadModernCallStatus.PENDING)
        assertTrue(status().callReason.contains("等待微信通话组件加载"))
        HeadDedicatedComms.capabilities(connection, modern)
        assertFalse(HeadDedicatedComms.modernCallsReady())
        assertFalse(status().dedicatedAdapterReady)
        HeadDedicatedComms.capabilities(connection, 0)
        report(connection, HeadModernCallStatus.READY)
        assertFalse(HeadDedicatedComms.modernCallsReady())
        assertTrue(status().callReason.contains("等待通话能力上报"))
        HeadDedicatedComms.capabilities(connection, modern)
        assertTrue(HeadDedicatedComms.modernCallsReady())
        assertTrue(status().dedicatedAdapterReady)
        assertTrue(status().callReason.contains("现代语音／视频来电桥接已连接"))
        assertTrue(status().callReason.contains("实际接听／拒绝待验"))
    }

    @Test fun partialConnectionsCannotBeCombinedAndCapabilityLossRemovesReadiness() {
        val capabilityOnly = connect(modern)
        val stateOnly = connect()
        report(stateOnly, HeadModernCallStatus.READY)
        assertFalse(HeadDedicatedComms.modernCallsReady())
        assertFalse(status().dedicatedAdapterReady)
        report(capabilityOnly, HeadModernCallStatus.READY)
        assertTrue(HeadDedicatedComms.modernCallsReady())
        HeadDedicatedComms.capabilities(capabilityOnly, HeadCommsProtocol.CAP_CALLS)
        assertFalse(HeadDedicatedComms.modernCallsReady())
        assertFalse(status().dedicatedAdapterReady)
    }

    @Test fun terminalFailureCannotBeUndoneByLateReadyAndHasConcreteReason() {
        val connection = connect(modern)
        report(connection, HeadModernCallStatus.READY)
        report(connection, HeadModernCallStatus.DISABLED, 7)
        report(connection, HeadModernCallStatus.READY)
        report(connection, HeadModernCallStatus.PENDING)
        assertFalse(HeadDedicatedComms.modernCallsReady())
        assertFalse(status().dedicatedAdapterReady)
        assertTrue(status().callReason.contains("微信通话组件已卸载"))
    }

    @Test fun latePendingDoesNotDowngradeReadyButInvalidReportFailsClosed() {
        val connection = connect(modern)
        report(connection, HeadModernCallStatus.READY)
        report(connection, HeadModernCallStatus.PENDING)
        assertTrue(HeadDedicatedComms.modernCallsReady())
        report(connection, 42, 42)
        assertFalse(HeadDedicatedComms.modernCallsReady())
        assertTrue(status().callReason.contains("无法识别原生适配状态"))
        report(connection, HeadModernCallStatus.READY)
        assertFalse(HeadDedicatedComms.modernCallsReady())
    }

    @Test fun failureReasonOnReadyIsFailureRatherThanSuccess() {
        val connection = connect(modern)
        report(connection, HeadModernCallStatus.READY, 2)
        assertFalse(HeadDedicatedComms.modernCallsReady())
        assertTrue(status().callReason.contains("微信通话组件版本不匹配"))
        assertEquals(HeadModernCallStatus.FAILED, HeadDedicatedComms.modernCallStatus()?.phase)
    }

    @Test fun disconnectedConnectionCannotPolluteReplacementAndReadyNewProcessWins() {
        val old = connect(modern)
        report(old, HeadModernCallStatus.FAILED, 3)
        val current = connect(modern)
        report(current, HeadModernCallStatus.READY)
        assertTrue(HeadDedicatedComms.modernCallsReady())
        assertTrue(HeadDedicatedComms.modernCallStatus()!!.ready)
        HeadDedicatedComms.disconnect(old)
        HeadDedicatedComms.disconnect(current)
        report(current, HeadModernCallStatus.READY)
        val replacement = connect(modern)
        report(old, HeadModernCallStatus.READY)
        assertFalse(HeadDedicatedComms.modernCallsReady())
        assertNull(HeadDedicatedComms.modernCallStatus())
        report(replacement, HeadModernCallStatus.READY)
        assertTrue(HeadDedicatedComms.modernCallsReady())
    }

    @Test fun installedVersionChangeOverridesCachedReady() {
        val connection = connect(modern)
        report(connection, HeadModernCallStatus.READY)
        assertTrue(status().dedicatedAdapterReady)
        install(pkg, hostUid, offset = 1)
        assertFalse(status().dedicatedAdapterReady)
        assertTrue(status().callReason.contains("版本未核实"))
        assertFalse(status().callReason.contains("现代语音／视频来电桥接已连接"))
    }

    private data class Report(val connection: String, val phase: Int, val reason: Int)
    private class Bridge : IHeadCommsBridge.Stub() {
        var nextConnection = "first"
        var rejectDiagnostic = false
        val reports = mutableListOf<Report>()
        val offers = mutableListOf<String>()
        val capabilities = mutableListOf<Int>()
        override fun registerHost(packageName: String, host: IHeadCommsHost) = nextConnection
        override fun available(connection: String, target: String, kind: Int, requiresUnlock: Boolean) { offers += target }
        override fun removed(connection: String, target: String) = Unit
        override fun unregisterHost(connection: String) = Unit
        override fun capabilities(connection: String, installedCapabilities: Int) { capabilities += installedCapabilities }
        override fun offerPageReply(connection: String, target: String, recipientLabel: String, simSlot: Int) = false
        override fun modernCallState(connection: String, phase: Int, reason: Int) {
            if (rejectDiagnostic) throw RemoteException("Unknown appended transaction")
            reports += Report(connection, phase, reason)
        }
    }
    private fun runtime(name: String = pkg) = NativeCommsRuntime(object : ContextWrapper(app) {
        override fun getPackageName() = name
    }, javaClass.classLoader!!)
    private inline fun <reified T> field(runtime: NativeCommsRuntime, name: String): T =
        runtime.javaClass.getDeclaredField(name).let { it.isAccessible = true; it.get(runtime) as T }

    @Test fun runtimeCachesNativeLifecycleAcrossAppReconnectWithFreshConnectionId() {
        val runtime = runtime()
        val bridge = Bridge()
        val connection = field<ServiceConnection>(runtime, "connection")
        val name = ComponentName(app, HeadCommsBridgeService::class.java)
        runtime.reportModernCallState(HeadModernCallStatus.READY, 0)
        assertEquals(0, runtime.capabilities)
        assertTrue(bridge.reports.isEmpty())
        connection.onServiceConnected(name, bridge)
        assertEquals(listOf(Report("first", 1, 0)), bridge.reports)
        connection.onServiceDisconnected(name)
        runtime.reportModernCallState(HeadModernCallStatus.DISABLED, 7)
        runtime.reportModernCallState(HeadModernCallStatus.READY, 0)
        assertEquals(1, bridge.reports.size)
        bridge.nextConnection = "replacement"
        connection.onServiceConnected(name, bridge)
        assertEquals(Report("replacement", 2, 7), bridge.reports.last())
        assertEquals(0, runtime.capabilities)
    }

    @Test fun unavailableDiagnosticTransactionPreservesOrdinaryCallContract() {
        val runtime = runtime()
        val bridge = Bridge().apply { rejectDiagnostic = true }
        runtime.reportModernCallState(HeadModernCallStatus.PENDING, 0)
        runtime.capabilities = HeadCommsProtocol.CAP_CALLS or HeadCommsProtocol.CAP_ORDINARY_CALLS
        field<ServiceConnection>(runtime, "connection").onServiceConnected(
            ComponentName(app, HeadCommsBridgeService::class.java), bridge)
        val host = field<IHeadCommsHost>(runtime, "host")
        host.configure(Bundle().apply { putBoolean("enabled", true); putBoolean("calls", true) })
        idle()
        var performed = 0
        val target = object : NativeCommsRuntime.Target(HeadCommsProtocol.CALL) {
            override fun valid() = true
            override fun perform(action: Int, text: String?, result: (Int) -> Unit) {
                if (runtime.tryCommit(this)) { performed++; result(HeadCommsProtocol.CONFIRMED) }
            }
        }
        runtime.offer(target)
        assertEquals(listOf(target.id), bridge.offers)
        assertTrue(host.isValid(target.id))
        val outcomes = mutableListOf<Int>()
        host.perform(target.id, HeadCommsProtocol.ACCEPT, null, object : IHeadCommsResult.Stub() {
            override fun completed(outcome: Int) { outcomes += outcome }
        })
        idle()
        assertEquals(1, performed)
        assertEquals(listOf(HeadCommsProtocol.CONFIRMED), outcomes)
    }

    @Test fun serviceChecksUidConnectionOwnershipVersionAndWechatPackage() {
        val service = Robolectric.buildService(HeadCommsBridgeService::class.java).create().get().also { this.service = it }
        val bridge = IHeadCommsBridge.Stub.asInterface(service.onBind(Intent()))
        ShadowBinder.setCallingUid(hostUid)
        val connection = bridge.registerHost(pkg, Host())
        bridge.capabilities(connection, modern)
        ShadowBinder.setCallingUid(appUid)
        assertThrows(IllegalArgumentException::class.java) { bridge.modernCallState(connection, 1, 0) }
        assertNull(HeadDedicatedComms.modernCallStatus())
        ShadowBinder.setCallingUid(hostUid + 1)
        assertThrows(IllegalArgumentException::class.java) { bridge.modernCallState(connection, 1, 0) }
        val qq = bridge.registerHost("com.tencent.mobileqq", Host())
        assertThrows(IllegalArgumentException::class.java) { bridge.modernCallState(qq, 1, 0) }
        ShadowBinder.setCallingUid(hostUid)
        bridge.modernCallState(connection, 1, 0)
        assertTrue(HeadDedicatedComms.modernCallsReady())
        install(pkg, hostUid, offset = 1)
        assertThrows(IllegalArgumentException::class.java) { bridge.modernCallState(connection, 1, 0) }
        install(pkg, hostUid)
        bridge.unregisterHost(connection)
        assertThrows(SecurityException::class.java) { bridge.modernCallState(connection, 1, 0) }
        assertFalse(HeadDedicatedComms.modernCallsReady())
    }

    @Test fun nonWechatRuntimeCannotPublishModernState() {
        val runtime = runtime("com.tencent.mobileqq")
        assertThrows(IllegalStateException::class.java) { runtime.reportModernCallState(1, 0) }
    }

    @Test fun generatedBinderKeepsOriginalTransactionNumbersAndAppendsDiagnostics() {
        listOf("registerHost", "available", "removed", "unregisterHost", "capabilities", "modernCallState", "offerPageReply")
            .forEachIndexed { index, method ->
                val transaction = IHeadCommsBridge.Stub::class.java.getDeclaredField("TRANSACTION_$method")
                    .also { it.isAccessible = true }.getInt(null)
                assertEquals(method, IBinder.FIRST_CALL_TRANSACTION + index, transaction)
            }
    }
}
