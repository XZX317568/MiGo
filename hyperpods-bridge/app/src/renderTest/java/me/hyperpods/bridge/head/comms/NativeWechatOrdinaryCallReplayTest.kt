package me.hyperpods.bridge.head.comms

import android.Manifest
import android.app.Application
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
import android.os.PowerManager
import com.tencent.mm.plugin.voip.model.d3
import com.tencent.mm.plugin.voip.model.g1
import com.tencent.mm.plugin.voip.model.h2
import com.tencent.mm.plugin.voip.model.v2protocal
import com.tencent.mm.plugin.voip.ui.VideoActivity
import com.tencent.mm.replay.OrdinaryCallHost
import com.tencent.mm.replay.WechatHost
import de.robv.android.xposed.XposedBridge
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.embedding.engine.dart.DartExecutor
import io.flutter.embedding.engine.dart.DartMessenger
import io.flutter.embedding.engine.dart.PlatformTaskQueue
import io.flutter.embedding.engine.plugins.FlutterPlugin.FlutterPluginBinding
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import me.hyperpods.bridge.BuildConfig
import miui.security.ISecurityManager
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowBinder
import java.time.Duration

/** Actual adapter, account, runtime and action gate; only the host/engine are synthetic. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    shadows = [HeadSecurityServiceShadow::class])
@LooperMode(LooperMode.Mode.PAUSED)
class NativeWechatOrdinaryCallReplayTest {
    private lateinit var app: Application
    private lateinit var runtime: NativeCommsRuntime
    private lateinit var host: IHeadCommsHost
    private val available = mutableListOf<String>()
    private val removed = mutableListOf<String>()
    private val activities = mutableListOf<ActivityController<VideoActivity>>()
    private var systemPass = true
    private val pkg = "com.tencent.mm"

    private data class Call(
        val plugin: c53.t, val binding: FlutterPluginBinding, val queue: PlatformTaskQueue,
        val engine: FlutterEngine, val page: ActivityController<VideoActivity>,
        val manager: d53.m, val protocol: v2protocal, val session: g1,
        val dispatcher: d3, val service: h2,
        var token: String = ""
    )

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication()
        XposedBridge.hooks.clear(); XposedBridge.logs.clear()
        WechatHost.reset(); OrdinaryCallHost.reset()
        installPackage(BuildConfig.APPLICATION_ID, 12001, true)
        installPackage(pkg, 12002, false)
        ShadowBinder.setCallingUid(12001)
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
        shadowOf(app.getSystemService(PowerManager::class.java)).setIsInteractive(true)
        HeadSecurityServiceShadow.security = Binder()
        ISecurityManager.Stub.expectedBinder = HeadSecurityServiceShadow.security
        ISecurityManager.Stub.service = object : ISecurityManager {
            override fun getApplicationAccessControlEnabled(packageName: String) = true
            override fun checkAccessControlPass(packageName: String, activityIntent: Intent?): Boolean {
                assertEquals(pkg, packageName); assertNull(activityIntent); return systemPass
            }
        }
        runtime = NativeCommsRuntime(object : ContextWrapper(app) {
            override fun getPackageName() = pkg
        }, javaClass.classLoader!!)
        runtime.capabilities = HeadCommsProtocol.CAP_CALLS
        host = field(runtime, "host")
        val connection: ServiceConnection = field(runtime, "connection")
        connection.onServiceConnected(ComponentName(app, HeadCommsBridgeService::class.java),
            object : IHeadCommsBridge.Stub() {
                override fun registerHost(packageName: String, host: IHeadCommsHost) = "ordinary-call-replay"
                override fun available(connection: String, target: String, kind: Int, requiresUnlock: Boolean) {
                    assertEquals(HeadCommsProtocol.CALL, kind); available += target
                }
                override fun removed(connection: String, target: String) { removed += target }
                override fun unregisterHost(connection: String) = Unit
                override fun offerPageReply(connection: String, target: String, recipientLabel: String, simSlot: Int) = false
                override fun modernCallState(connection: String, phase: Int, reason: Int) = Unit
                override fun capabilities(connection: String, installedCapabilities: Int) = Unit
            })
        configure()
        val account = NativeWechatAccount(runtime).also { it.install() }
        NativeWechatOrdinaryCallAdapter(runtime, account).install()
    }

    @After fun tearDown() {
        host.configure(Bundle()); idle()
        activities.forEach { runCatching { it.pause().stop().destroy() } }
        runtime.main.removeCallbacksAndMessages(null)
        XposedBridge.hooks.clear(); XposedBridge.logs.clear()
        WechatHost.reset(); OrdinaryCallHost.reset()
        ShadowBinder.reset(); HeadSecurityServiceShadow.resetSecurity()
    }

    private fun installPackage(name: String, uid: Int, signed: Boolean) {
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = name
            applicationInfo = ApplicationInfo().apply { packageName = name; this.uid = uid }
            HeadCommsProtocol.versions[name]?.let { (version, code) -> versionName = version; setLongVersionCode(code) }
            if (signed) signingInfo = SigningInfo().also { shadowOf(it).setSignatures(arrayOf(Signature("00112233"))) }
        })
    }
    private fun configure(enabled: Boolean = true, calls: Boolean = true) {
        host.configure(Bundle().apply { putBoolean("enabled", enabled); putBoolean("calls", calls) }); idle()
    }
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    @Suppress("UNCHECKED_CAST")
    private fun <T> field(receiver: Any, name: String): T = receiver.javaClass.getDeclaredField(name).let {
        it.isAccessible = true; it.get(receiver) as T
    }
    private fun invoke(type: Class<*>, name: String, receiver: Any?, vararg args: Any?): Any? =
        WechatHost.invoke(type, name, receiver, *args)

    private fun attach(video: Boolean = false, directMessenger: Boolean = false): Call {
        val manager = d53.m().apply { s = video; state = if (video) 256 else 257 }
        val protocol = v2protocal()
        val session = g1(protocol, manager)
        val dispatcher = d3(session)
        val service = h2(dispatcher, manager).also { iu4.v.current = it }
        val queue = PlatformTaskQueue()
        val dart = DartMessenger(queue)
        val messenger = if (directMessenger) dart else DartExecutor.DefaultBinaryMessenger(dart)
        val engine = FlutterEngine(DartExecutor(messenger))
        val page = Robolectric.buildActivity(VideoActivity::class.java).create().start().resume().visible()
        page.windowFocusChanged(true)
        activities += page
        page.get().d = y43.c(engine); manager.R1 = page.get()
        val plugin = c53.t().apply { m = manager }
        val binding = FlutterPluginBinding(messenger)
        invoke(c53.t::class.java, "onAttachedToEngine", plugin, binding)
        invoke(c53.t::class.java, "onAttachedToActivity", plugin, ActivityPluginBinding(page.get()))
        assertTrue("fixture decor attached", page.get().window.decorView.isAttachedToWindow)
        assertTrue("fixture decor visible", page.get().window.decorView.isShown)
        assertTrue("fixture decor focused", page.get().window.decorView.hasWindowFocus())
        return Call(plugin, binding, queue, engine, page, manager, protocol, session, dispatcher, service)
    }
    private fun publish(call: Call): String {
        call.session.a = 3; call.manager.state = if (call.manager.s) 256 else 257
        val before = available.size
        invoke(d3::class.java, "p", call.dispatcher, y85.o87()); idle()
        assertEquals("one target for observed incoming generation", before + 1, available.size)
        call.token = available.last()
        assertTrue(host.isValid(call.token))
        return call.token
    }
    private fun ringing(video: Boolean = false, directMessenger: Boolean = false): Call =
        attach(video, directMessenger).also { publish(it) }
    private fun perform(call: Call, action: Int = HeadCommsProtocol.ACCEPT,
                        token: String = call.token, claim: Boolean = true): MutableList<Int> {
        val outcomes = mutableListOf<Int>()
        host.perform(token, action, null, object : IHeadCommsResult.Stub() {
            override fun completed(outcome: Int) { outcomes += outcome }
        })
        if (claim) idle()
        return outcomes
    }
    private fun drain(call: Call) { call.queue.drainAll(); idle() }
    private fun connected(call: Call) {
        call.manager.state = if (call.manager.s) 260 else 261
        invoke(d53.m::class.java, "q0", call.manager); idle()
    }
    private fun response(scene: ou4.g, errType: Int = 0, errCode: Int = 0) {
        invoke(ou4.e0::class.java, "onGYNetEnd", scene, 99, errType, errCode, "synthetic", null, byteArrayOf())
        assertTrue("original framework callback is not swallowed", scene.originalFrameworkCallbacks > 0)
        idle()
        assertEquals(scene.originalFrameworkCallbacks, scene.originalNativeCallbacks)
    }
    private fun assertUnconfirmedTerminal(outcomes: List<Int>) {
        assertEquals(1, outcomes.size)
        assertNotEquals(HeadCommsProtocol.CONFIRMED, outcomes.single())
    }

    @Test fun attachWithoutObservedIncomingDoesNotOfferAndOriginalQueueIsAlwaysDeferredOnce() {
        val call = attach()
        invoke(c53.t::class.java, "onRendered", call.plugin)
        assertTrue(available.isEmpty())
        publish(call)
        val result = perform(call)
        assertEquals(1, call.queue.dispatches); assertEquals(1, call.queue.size)
        assertTrue(OrdinaryCallHost.entries.isEmpty()); assertTrue(result.isEmpty())
        drain(call)
        assertEquals(1, OrdinaryCallHost.entries.size); assertEquals(1, OrdinaryCallHost.scenes.size)
        assertEquals(1, call.queue.dispatches); assertTrue(result.isEmpty())
    }

    @Test fun cancellationAfterRuntimeClaimBeforeOriginalQueueDrainPreventsNativeEntry() {
        val call = ringing(); val result = perform(call)
        assertEquals(1, call.queue.size)
        host.cancel(call.token) // Binder invalidation happens before posted runtime cleanup.
        call.queue.drainOne(); idle(); advance(8_000)
        assertUnconfirmedTerminal(result)
        assertTrue(OrdinaryCallHost.entries.isEmpty()); assertTrue(OrdinaryCallHost.scenes.isEmpty())
        assertEquals(1, call.queue.dispatches)
    }

    @Test fun repeatedIncomingWithSameObjectsAndRoomInvalidatesQueuedOldGeneration() {
        val call = ringing(); val oldToken = call.token; val old = perform(call)
        publish(call)
        assertNotEquals(oldToken, call.token)
        drain(call); assertUnconfirmedTerminal(old)
        assertTrue(OrdinaryCallHost.entries.isEmpty())
        val current = perform(call); drain(call)
        connected(call); response(OrdinaryCallHost.scenes.single())
        assertEquals(listOf(HeadCommsProtocol.CONFIRMED), current)
        assertEquals(2, call.dispatcher.incomingEntries); assertEquals(1, OrdinaryCallHost.entries.size)
    }

    @Test fun outgoingPublicationInvalidatesQueuedIncomingEvenIfAllMutableFieldsStillMatch() {
        val call = ringing(); val result = perform(call)
        invoke(d3::class.java, "a", call.dispatcher, call.manager.p, call.protocol.q, call.protocol.J)
        drain(call); advance(8_000)
        assertUnconfirmedTerminal(result); assertTrue(OrdinaryCallHost.entries.isEmpty())
        assertEquals(1, call.dispatcher.outgoingEntries)
    }

    @Test fun releaseOfSameUsernameInvalidatesQueuedAction() {
        val call = ringing(); val result = perform(call)
        val username = u21.z1.username
        invoke(ho0.j1::class.java, "s", null)
        assertEquals(username, u21.z1.username)
        drain(call); advance(8_000)
        assertUnconfirmedTerminal(result); assertTrue(OrdinaryCallHost.entries.isEmpty())
    }

    @Test fun engineDetachInvalidatesQueuedActionAndPreservesOriginalDetach() {
        val call = ringing(); val result = perform(call)
        invoke(c53.t::class.java, "onDetachedFromEngine", call.plugin, call.binding)
        drain(call); advance(8_000)
        assertUnconfirmedTerminal(result); assertTrue(OrdinaryCallHost.entries.isEmpty())
        assertEquals(1, call.plugin.originalDetachEntries)
    }

    @Test fun activityDetachInvalidatesQueuedActionEvenIfActivityIsReattachedBeforeDrain() {
        val call = ringing(); val result = perform(call)
        invoke(c53.t::class.java, "onDetachedFromActivityForConfigChanges", call.plugin)
        invoke(c53.t::class.java, "onReattachedToActivityForConfigChanges", call.plugin, ActivityPluginBinding(call.page.get()))
        drain(call); advance(8_000)
        assertUnconfirmedTerminal(result); assertTrue(OrdinaryCallHost.entries.isEmpty())
        assertEquals(1, call.plugin.originalDetachEntries)
    }

    @Test fun exactObjectChainAndRoomFieldsAreRecheckedAtOriginalQueueDrain() {
        val mutations: List<(Call) -> Unit> = listOf(
            { it.protocol.q++ }, { it.protocol.s++ }, { it.protocol.i = "other-peer" },
            { it.protocol.J++ }, { it.manager.p = "other-peer" }, { it.manager.r = true },
            { it.manager.s = true }, { it.manager.R1 = null }, { it.session.a = 4 },
            { it.service.b = d53.m() }, { it.session.z = d53.m() },
            { it.session.x = v2protocal() }, { it.service.a = d3(it.session) },
            { it.plugin.m = d53.m() },
            { it.page.get().d = y43.c(FlutterEngine(DartExecutor(DartMessenger(PlatformTaskQueue())))) }
        )
        for ((index, mutate) in mutations.withIndex()) {
            val call = ringing(); val result = perform(call)
            mutate(call); drain(call); advance(8_000)
            assertUnconfirmedTerminal(result)
            assertTrue("mutation=$index must not enter original action", OrdinaryCallHost.entries.isEmpty())
        }
    }

    @Test fun pausedPageOrScreenOffRejectsAlreadyQueuedAction() {
        for (pause in listOf(true, false)) {
            shadowOf(app.getSystemService(PowerManager::class.java)).setIsInteractive(true)
            val call = ringing(); val result = perform(call)
            if (pause) call.page.pause() else shadowOf(app.getSystemService(PowerManager::class.java)).setIsInteractive(false)
            drain(call); advance(8_000)
            assertUnconfirmedTerminal(result); assertTrue(OrdinaryCallHost.entries.isEmpty())
        }
    }

    @Test fun duplicatePerformIsNotQueuedAndDuplicateConfirmationIsDeliveredOnce() {
        val call = ringing(); val result = perform(call)
        assertEquals(listOf(HeadCommsProtocol.FAILED), perform(call))
        assertEquals(1, call.queue.dispatches)
        drain(call); connected(call)
        val scene = OrdinaryCallHost.scenes.single(); response(scene); response(scene); connected(call); advance(8_000)
        assertEquals(listOf(HeadCommsProtocol.CONFIRMED), result)
        assertEquals(1, OrdinaryCallHost.entries.size)
        assertEquals(2, scene.originalFrameworkCallbacks); assertEquals(2, scene.originalNativeCallbacks)
    }

    @Test fun missingMicrophoneBlocksAcceptButDoesNotPermissionGateReject() {
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
        val acceptCall = ringing(); val accept = perform(acceptCall); drain(acceptCall)
        assertEquals(listOf(HeadCommsProtocol.FAILED), accept); assertTrue(OrdinaryCallHost.entries.isEmpty())
        val rejectCall = ringing(); val reject = perform(rejectCall, HeadCommsProtocol.REJECT); drain(rejectCall)
        response(OrdinaryCallHost.scenes.single())
        assertEquals(listOf(HeadCommsProtocol.CONFIRMED), reject)
        assertEquals(2, OrdinaryCallHost.entries.single().action)
    }

    @Test fun videoRequiresCameraWhileVoiceDoesNotAndAcceptNeverSwitchesVideoToVoice() {
        shadowOf(app).denyPermissions(Manifest.permission.CAMERA)
        val video = ringing(video = true); val denied = perform(video); drain(video)
        assertEquals(listOf(HeadCommsProtocol.FAILED), denied); assertTrue(OrdinaryCallHost.entries.isEmpty())
        val voice = ringing(); perform(voice); drain(voice)
        assertEquals(false, OrdinaryCallHost.entries.single().switchToVoice)
        shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
        val allowedVideo = ringing(video = true); val result = perform(allowedVideo); drain(allowedVideo)
        assertEquals(false, OrdinaryCallHost.entries.last().switchToVoice)
        connected(allowedVideo); response(OrdinaryCallHost.scenes.last())
        assertEquals(listOf(HeadCommsProtocol.CONFIRMED), result)
    }

    @Test fun appLockPassRevokedBeforeDrainBlocksNativeEntry() {
        val call = ringing(); val result = perform(call)
        systemPass = false; drain(call); advance(8_000)
        assertEquals(listOf(HeadCommsProtocol.FAILED), result); assertTrue(OrdinaryCallHost.entries.isEmpty())
    }

    @Test fun originalBooleanTrueAndWaitConnectDoNotConfirmWithoutSceneAndConnectedEvidence() {
        val call = ringing(); val result = perform(call); drain(call)
        assertTrue(OrdinaryCallHost.nativeReturn); assertTrue(result.isEmpty())
        assertEquals(259, call.manager.state)
        response(OrdinaryCallHost.scenes.single()); assertTrue(result.isEmpty())
        advance(6_100)
        assertEquals(listOf(HeadCommsProtocol.SUBMITTED), result)
        assertEquals(1, OrdinaryCallHost.entries.size)
    }

    @Test fun connectedBeforeMatchingSceneResponseWaitsForResponseAndSupportsDirectDartMessenger() {
        val call = ringing(video = true, directMessenger = true)
        val result = perform(call); drain(call); connected(call)
        assertTrue(result.isEmpty())
        response(OrdinaryCallHost.scenes.single())
        assertEquals(listOf(HeadCommsProtocol.CONFIRMED), result)
    }

    @Test fun sceneResponseBeforeConnectedWaitsForActualConnectedTransition() {
        val call = ringing(); val result = perform(call); drain(call)
        response(OrdinaryCallHost.scenes.single()); assertTrue(result.isEmpty())
        connected(call)
        assertEquals(listOf(HeadCommsProtocol.CONFIRMED), result)
    }

    @Test fun equalRoomSceneCreatedOutsideScopedOriginalEntryCannotConfirm() {
        val call = ringing()
        val unrelated = OrdinaryCallHost.makeScene(1, call.protocol.q, call.protocol.s)
        OrdinaryCallHost.createScene = false
        val result = perform(call); drain(call); connected(call); response(unrelated); advance(8_000)
        assertEquals(listOf(HeadCommsProtocol.UNKNOWN), result)
        assertEquals(1, OrdinaryCallHost.entries.size)
    }

    @Test fun wrongActionRoomOrKeyInConstructedSceneIsNeverCaptured() {
        for (mismatch in 0..2) {
            OrdinaryCallHost.sceneActionOverride = null; OrdinaryCallHost.sceneRoomOverride = null; OrdinaryCallHost.sceneKeyOverride = null
            val call = ringing()
            when (mismatch) {
                0 -> OrdinaryCallHost.sceneActionOverride = 2
                1 -> OrdinaryCallHost.sceneRoomOverride = call.protocol.q + 1
                else -> OrdinaryCallHost.sceneKeyOverride = call.protocol.s + 1
            }
            val result = perform(call); drain(call); connected(call); response(OrdinaryCallHost.scenes.last()); advance(8_000)
            assertEquals("mismatch=$mismatch", listOf(HeadCommsProtocol.UNKNOWN), result)
        }
        assertEquals(3, OrdinaryCallHost.entries.size)
    }

    @Test fun responseIdentityBaseResponseAndNetworkErrorsNeverConfirmOrRetry() {
        for (failure in 0..6) {
            val call = ringing(); val result = perform(call); drain(call); connected(call)
            val scene = OrdinaryCallHost.scenes.last()
            when (failure) {
                0 -> scene.response = null
                1 -> scene.response!!.f++
                2 -> scene.response!!.g++
                3 -> scene.response!!.response = null
                4 -> scene.response!!.response!!.d = -1
            }
            response(scene, errType = if (failure == 5) 4 else 0, errCode = if (failure == 6) -2 else 0)
            advance(8_000); assertUnconfirmedTerminal(result)
            assertEquals("no retry for failure=$failure", failure + 1, OrdinaryCallHost.entries.size)
        }
    }

    @Test fun reusedManagerCannotAttributeOldSceneResultToReplacementCall() {
        val call = ringing(); val old = perform(call); drain(call)
        val oldScene = OrdinaryCallHost.scenes.single()
        publish(call); assertUnconfirmedTerminal(old)
        val current = perform(call); drain(call)
        val currentScene = OrdinaryCallHost.scenes.last()
        assertNotSame(oldScene, currentScene)
        connected(call); response(oldScene); assertTrue(current.isEmpty())
        response(currentScene)
        assertEquals(listOf(HeadCommsProtocol.CONFIRMED), current)
        assertEquals(2, OrdinaryCallHost.entries.size)
    }

    @Test fun rejectNeedsMatchingResponseAndScopedLocalEndEvenAfterOriginalRoomCleanup() {
        val call = ringing(); val result = perform(call, HeadCommsProtocol.REJECT); drain(call)
        assertEquals(0, call.protocol.q); assertEquals(0L, call.protocol.s)
        assertEquals(262, call.manager.state); assertEquals(1, call.manager.cleanupEntries)
        assertTrue(result.isEmpty())
        response(OrdinaryCallHost.scenes.single()); advance(400)
        assertEquals(listOf(HeadCommsProtocol.CONFIRMED), result)
        assertEquals(1, OrdinaryCallHost.originalDelayedCleanup)
    }

    @Test fun laterUnscopedLocalEndCannotCompleteRejectWhoseOriginalStackDidNotEnd() {
        OrdinaryCallHost.localEnd = false
        val call = ringing(); val result = perform(call, HeadCommsProtocol.REJECT); drain(call)
        response(OrdinaryCallHost.scenes.single())
        invoke(d53.m::class.java, "F0", call.manager, 4099); idle()
        assertTrue(result.isEmpty()); advance(6_100)
        assertEquals(listOf(HeadCommsProtocol.SUBMITTED), result)
        assertEquals(1, call.manager.cleanupEntries); assertEquals(1, OrdinaryCallHost.originalDelayedCleanup)
    }

    @Test fun replacementAfterRejectCommitDoesNotSuppressOriginalCallbacksOrCleanup() {
        val call = ringing(); val result = perform(call, HeadCommsProtocol.REJECT); drain(call)
        val scene = OrdinaryCallHost.scenes.single()
        call.protocol.q = 401; call.protocol.s = 9001
        publish(call); assertUnconfirmedTerminal(result)
        var nativeCallbackObserved = false
        scene.onNativeCallback = { nativeCallbackObserved = true }
        response(scene); advance(400)
        assertTrue(nativeCallbackObserved)
        assertEquals(1, call.manager.cleanupEntries); assertEquals(1, OrdinaryCallHost.originalDelayedCleanup)
        assertEquals(1, OrdinaryCallHost.entries.size)
    }

    @Test fun originalExceptionFalseReturnAndUnobservedSceneTimeoutAreTerminalWithoutRetry() {
        val thrownCall = ringing(); OrdinaryCallHost.throwInNative = true
        val thrown = perform(thrownCall); drain(thrownCall)
        assertEquals(listOf(HeadCommsProtocol.UNKNOWN), thrown)
        OrdinaryCallHost.throwInNative = false; OrdinaryCallHost.createScene = false; OrdinaryCallHost.nativeReturn = false
        val falseCall = ringing(); val falseResult = perform(falseCall); drain(falseCall)
        assertEquals(listOf(HeadCommsProtocol.FAILED), falseResult)
        OrdinaryCallHost.nativeReturn = true
        val unknownCall = ringing(); val unknown = perform(unknownCall); drain(unknownCall); advance(8_000)
        assertEquals(listOf(HeadCommsProtocol.UNKNOWN), unknown)
        assertEquals(3, OrdinaryCallHost.entries.size)
    }

    @Test fun disablingCallsBeforeOriginalQueueDrainRevokesQueuedAction() {
        val call = ringing(); val result = perform(call)
        host.configure(Bundle()); call.queue.drainAll(); idle(); advance(8_000)
        assertUnconfirmedTerminal(result); assertTrue(OrdinaryCallHost.entries.isEmpty())
    }

    @Test fun disabledCallsAndMissingCapabilityDoNotPublishCallTargets() {
        configure(calls = false)
        val disabled = attach()
        invoke(d3::class.java, "p", disabled.dispatcher, y85.o87()); idle()
        assertTrue(available.isEmpty())
        runtime.capabilities = 0; configure()
        val incapable = attach()
        invoke(d3::class.java, "p", incapable.dispatcher, y85.o87()); idle()
        assertTrue(available.isEmpty()); assertTrue(OrdinaryCallHost.entries.isEmpty())
    }
}
