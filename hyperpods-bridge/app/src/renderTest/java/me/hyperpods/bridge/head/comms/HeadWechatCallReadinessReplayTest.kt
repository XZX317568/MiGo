package me.hyperpods.bridge.head.comms

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Bundle
import android.os.Looper
import me.hyperpods.bridge.head.HeadSettings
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

/** Real registry and readiness output; a connected ordinary route must not imply full WeChat support. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class HeadWechatCallReadinessReplayTest {
    private lateinit var app: Application
    private val pkg = "com.tencent.mm"
    private val ordinary = HeadCommsProtocol.CAP_CALLS or HeadCommsProtocol.CAP_ORDINARY_CALLS
    private val offered = mutableListOf<HeadInteractionTarget>()
    private lateinit var unsubscribe: () -> Unit

    private class Host : IHeadCommsHost.Stub() {
        var settings = Bundle()
        override fun configure(settings: Bundle) { this.settings = Bundle(settings) }
        override fun isValid(target: String) = true
        override fun prepareReply(target: String, result: IHeadCommsAuthorization) = Unit
        override fun perform(target: String, action: Int, text: String?, result: IHeadCommsResult) = Unit
        override fun cancel(target: String) = Unit
    }

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication()
        HeadDedicatedComms.clear()
        app.getSharedPreferences("head_gestures", Context.MODE_PRIVATE).edit().clear().commit()
        HeadSettings(app).update(Bundle().apply { putBoolean("enabled", true); putBoolean("calls", true) })
        install()
        unsubscribe = HeadCommunicationHub.subscribe { if (it is HeadTargetEvent.Available) offered += it.target }
        idle()
    }

    @After fun tearDown() {
        unsubscribe()
        HeadDedicatedComms.clear()
        idle()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun install(codeOffset: Long = 0) {
        val expected = requireNotNull(HeadCommsProtocol.versions[pkg])
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = pkg
            applicationInfo = ApplicationInfo().apply { packageName = pkg; uid = 12002 }
            versionName = expected.first; setLongVersionCode(expected.second + codeOffset)
        })
    }
    private fun connect(capabilities: Int): Pair<String, Host> {
        val host = Host()
        val connection = HeadDedicatedComms.register(app, pkg, host)
        HeadDedicatedComms.capabilities(connection, capabilities); idle()
        return connection to host
    }
    private fun status() = HeadCommunicationReadiness.apps(app).single { it.packageName == pkg }
    private fun assertNotLoaded() {
        val status = status()
        assertTrue(status.callReason, status.callReason.contains("普通来电适配未加载"))
        assertTrue(status.callReason, status.callReason.contains("现代通话路径未就绪"))
        assertFalse(status.callReason, status.callReason.contains("普通语音／视频来电桥接已连接"))
    }

    @Test fun registryRetainsOrdinaryDiagnosticBitAndFiltersUnknownBitsWithoutLosingCalls() {
        val unknownBit = 1 shl 20
        val (connection, host) = connect(ordinary or unknownBit)
        assertTrue(HeadDedicatedComms.connected(pkg))
        assertTrue(HeadDedicatedComms.hasCapability(pkg, HeadCommsProtocol.CAP_CALLS))
        assertTrue(HeadDedicatedComms.hasCapability(pkg, HeadCommsProtocol.CAP_ORDINARY_CALLS))
        assertTrue(HeadDedicatedComms.hasCapability(pkg, ordinary))
        assertFalse(HeadDedicatedComms.hasCapability(pkg, unknownBit))
        assertTrue(host.settings.getBoolean("calls"))
        HeadDedicatedComms.available(connection, "ordinary-call", HeadCommsProtocol.CALL, false)
        assertEquals(1, offered.size)
        assertEquals(HeadTargetKind.CALL, offered.single().kind)
        assertTrue(offered.single().isValid())
    }

    @Test fun ordinaryStatusRequiresBothBitsOnTheSameLiveConnection() {
        val (scopeOnly, _) = connect(HeadCommsProtocol.CAP_ORDINARY_CALLS)
        assertNotLoaded()
        HeadDedicatedComms.available(scopeOnly, "scope-only", HeadCommsProtocol.CALL, false)
        assertTrue(offered.isEmpty())
        connect(HeadCommsProtocol.CAP_CALLS)
        // Two incomplete reports cannot be combined into a capability no single host installed.
        assertFalse(HeadDedicatedComms.hasCapability(pkg, ordinary))
        assertNotLoaded()
    }

    @Test fun ordinaryReadinessNamesOriginalPageModernGapAndPendingPhysicalAcceptance() {
        connect(ordinary)
        val status = status()
        assertEquals("8.0.77", status.installedVersion)
        assertEquals(3160L, status.versionCode)
        assertTrue(status.dedicatedAdapterReady)
        assertTrue(status.callReason, status.callReason.contains("普通语音／视频来电桥接已连接"))
        assertTrue(status.callReason, status.callReason.contains("原来电页面可操作"))
        assertTrue(status.callReason, status.callReason.contains("实际接听／拒绝待验"))
        assertTrue(status.callReason, status.callReason.contains("现代通话路径未就绪"))
        assertFalse(status.replyReason.contains("普通消息回复桥接已连接"))
    }

    @Test fun staleConnectedCapabilityCannotBypassVersionPauseOrPublishNewTargets() {
        val (connection, _) = connect(ordinary)
        HeadDedicatedComms.available(connection, "before-update", HeadCommsProtocol.CALL, false)
        val old = offered.single()
        install(codeOffset = 1)
        HeadDedicatedComms.refresh(); idle()
        val status = status()
        assertTrue(HeadDedicatedComms.connected(pkg))
        assertTrue(status.callReason, status.callReason.contains("版本未核实"))
        assertTrue(status.callReason, status.callReason.contains("专用适配已暂停"))
        assertFalse(status.dedicatedAdapterReady)
        assertFalse(old.isValid())
        HeadDedicatedComms.available(connection, "after-update", HeadCommsProtocol.CALL, false)
        assertEquals(1, offered.size)
    }

    @Test fun absentOrDisconnectedOrdinaryAdapterReportsUnloaded() {
        assertNotLoaded()
        val (connection, _) = connect(ordinary)
        assertTrue(status().callReason.contains("普通语音／视频来电桥接已连接"))
        HeadDedicatedComms.disconnect(connection); idle()
        assertFalse(HeadDedicatedComms.connected(pkg))
        assertFalse(HeadDedicatedComms.hasCapability(pkg, ordinary))
        assertFalse(status().dedicatedAdapterReady)
        assertNotLoaded()
    }
}
