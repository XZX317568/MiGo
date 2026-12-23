package me.hyperpods.bridge.head.comms

import android.app.Application
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import me.hyperpods.bridge.BuildConfig
import me.hyperpods.bridge.head.HeadInteractionCoordinator
import me.hyperpods.bridge.head.HeadInteractionMachine
import me.hyperpods.bridge.head.HeadReplyAuthorization
import me.hyperpods.bridge.head.HeadReplyOrigin
import me.hyperpods.bridge.head.HeadSettings
import me.hyperpods.bridge.head.voice.HeadVoiceBroker
import me.hyperpods.bridge.head.voice.HeadVoiceProtocol
import me.hyperpods.bridge.head.voice.IHeadVoiceHost
import me.hyperpods.bridge.protocol.HeadTrackingState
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
import org.robolectric.shadows.ShadowTelephony.ShadowSms
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Actual exported Binder, registry, Hub and coordinator; the external SMS/voice ports only record. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class HeadPageAppReplayTest {
    private lateinit var app: Application
    private lateinit var service: HeadCommsBridgeService
    private lateinit var bridge: IHeadCommsBridge
    private val sms = "com.android.mms"
    private val appUid = 12001
    private val smsUid = 12002
    private val all = HeadCommsProtocol.PAGE_REPLY_CAPABILITIES
    private val unsubscribes = mutableListOf<() -> Unit>()
    private val synthetic = mutableListOf<RecordingTarget>()
    private var coordinator: HeadInteractionCoordinator? = null
    private var voiceConnection: String? = null
    private val voice = Voice()
    private var state = HeadTrackingState("00:11:22:33:44:55", 11, true, true, false, false, true, 7)
    private val tracking = mutableListOf<Pair<HeadInteractionMachine.Scope, Boolean>>()
    private val published = mutableListOf<Bundle>()

    private class Host : IHeadCommsHost.Stub() {
        var validations = 0
        var preparations = 0
        var sends = 0
        val cancelled = mutableListOf<String>()
        val configurations = mutableListOf<Bundle>()
        override fun configure(settings: Bundle) { configurations += Bundle(settings) }
        override fun isValid(target: String): Boolean { validations++; return true }
        override fun prepareReply(target: String, result: IHeadCommsAuthorization) { preparations++ }
        override fun perform(target: String, action: Int, text: String?, result: IHeadCommsResult) { sends++ }
        override fun cancel(target: String) { cancelled += target }
    }
    private class Voice : IHeadVoiceHost.Stub() {
        @Volatile var reason: String? = null
        val speech = CopyOnWriteArrayList<String>()
        val firstSpeech = CountDownLatch(1)
        val firstCancellation = CountDownLatch(1)
        @Volatile var listens = 0
        @Volatile var cancellations = 0
        override fun readiness(outputAddress: String): String? = reason
        override fun speak(connection: String, sessionId: String, generation: Long, outputAddress: String, text: String) {
            speech += text
            firstSpeech.countDown()
        }
        override fun listen(connection: String, sessionId: String, generation: Long, outputAddress: String) { listens++ }
        override fun cancel(connection: String, sessionId: String, generation: Long) {
            cancellations++
            firstCancellation.countDown()
        }
    }
    private class RecordingTarget(override val id: String, override val replyOrigin: HeadReplyOrigin) : HeadInteractionTarget {
        override val packageName = "com.android.mms"
        override val sourceLabel = "短信"
        override val title = "测试联系人"
        override val body = ""
        override val kind = HeadTargetKind.MESSAGE
        override val canReply = true
        override val requiresUnlock = true
        override val simSlot = 1
        var cancellations = 0
        var preparations = 0
        var sends = 0
        override fun isValid() = cancellations == 0
        override fun prepareReply(callback: (HeadReplyAuthorization) -> Unit) { preparations++ }
        override fun perform(action: HeadTargetAction, text: String?, callback: (HeadActionOutcome) -> Unit) { sends++ }
        override fun cancelInteraction() { cancellations++ }
    }
    private data class Link(val connection: String, val host: Host)

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication()
        HeadDedicatedComms.clear()
        HeadCommunicationHub.setNotificationMonitoring(false)
        install(BuildConfig.APPLICATION_ID, appUid, signed = true)
        install(sms, smsUid)
        install("com.tencent.mobileqq", smsUid + 1)
        ShadowSms.setDefaultSmsPackage(sms)
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setIsDeviceLocked(false)
        app.getSharedPreferences("head_gestures", Context.MODE_PRIVATE).edit().clear().commit()
        HeadSettings(app).update(Bundle().apply {
            putBoolean("enabled", true); putBoolean("notifications", true); putBoolean("calls", false)
            putStringArrayList("apps", arrayListOf(sms, "com.tencent.mobileqq"))
        })
        service = Robolectric.buildService(HeadCommsBridgeService::class.java).create().get()
        bridge = IHeadCommsBridge.Stub.asInterface(service.onBind(Intent()))
        ShadowBinder.setCallingUid(smsUid)
        idle()
    }

    @After fun tearDown() {
        coordinator?.close()
        voiceConnection?.let { HeadVoiceBroker.disconnect(it, "test finished") }
        unsubscribes.forEach { it() }
        synthetic.forEach { HeadCommunicationHub.remove(it.id) }
        service.onDestroy()
        HeadDedicatedComms.clear()
        HeadCommunicationHub.setNotificationMonitoring(false)
        idle()
        ShadowBinder.reset()
    }
    private fun idle() {
        shadowOf(Looper.getMainLooper()).idle()
        // Keep the observation window for duplicate or unexpected callbacks.
        val until = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(80)
        while (System.nanoTime() < until) {
            Thread.sleep(2)
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
    private fun awaitVoice(event: CountDownLatch, label: String) {
        // Page dispatch is posted to main, then the real broker calls the host on its own worker.
        shadowOf(Looper.getMainLooper()).idle()
        val received = event.await(2, TimeUnit.SECONDS)
        idle()
        assertTrue("Missing $label, tracking=${tracking.map { it.second }}, " +
            "status=${published.lastOrNull()?.getString("interaction_status")}", received)
    }
    private fun install(pkg: String, uid: Int, signed: Boolean = false, versionOffset: Long = 0) {
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = pkg
            applicationInfo = ApplicationInfo().apply { packageName = pkg; this.uid = uid }
            HeadCommsProtocol.versions[pkg]?.let { (name, code) -> versionName = name; setLongVersionCode(code + versionOffset) }
            if (pkg == HeadVoiceProtocol.HOST) { versionName = HeadVoiceProtocol.VERSION; setLongVersionCode(HeadVoiceProtocol.VERSION_CODE) }
            if (signed) signingInfo = SigningInfo().also { shadowOf(it).setSignatures(arrayOf(Signature("00112233"))) }
        })
    }
    private fun connect(bits: Int = all, pkg: String = sms): Link {
        ShadowBinder.setCallingUid(if (pkg == sms) smsUid else smsUid + 1)
        val host = Host()
        val connection = bridge.registerHost(pkg, host)
        bridge.capabilities(connection, bits)
        idle()
        return Link(connection, host)
    }
    private fun collect(): Pair<MutableList<HeadTargetEvent>, () -> Unit> {
        val events = mutableListOf<HeadTargetEvent>()
        // A function reference uses the mutable List receiver's changing hashCode; a lambda
        // keeps stable subscriber identity as events are appended.
        val unsubscribe = HeadCommunicationHub.subscribe { events += it }
        unsubscribes += unsubscribe
        return events to unsubscribe
    }
    private fun offer(link: Link, token: String = "page-a") =
        bridge.offerPageReply(link.connection, token, "测试联系人", 1)
    private fun startCoordinator(): HeadInteractionCoordinator {
        install(HeadVoiceProtocol.HOST, smsUid + 2)
        shadowOf(app).setComponentNameAndServiceForBindService(
            ComponentName(HeadVoiceProtocol.HOST, "com.xiaomi.voiceassistant.VoiceService"), Binder())
        voiceConnection = HeadVoiceBroker.connect(voice)
        return HeadInteractionCoordinator(app, { state }, { scope, enabled ->
            tracking += scope to enabled; true
        }, { published += Bundle(it) }).also { coordinator = it; it.onBackendState(); idle() }
    }
    private fun assertNoActions(host: Host) {
        assertEquals(0, host.preparations); assertEquals(0, host.sends); assertEquals(0, voice.listens)
    }

    @Test fun exportedPageCallRequiresCurrentSmsUidConnectionAndPinnedVersion() {
        val link = connect()
        for (uid in listOf(appUid, smsUid + 1)) {
            ShadowBinder.setCallingUid(uid)
            assertThrows(IllegalArgumentException::class.java) { offer(link) }
        }
        ShadowBinder.setCallingUid(smsUid)
        ShadowSms.setDefaultSmsPackage("com.example.other")
        assertFalse(offer(link))
        ShadowSms.setDefaultSmsPackage(sms)
        install(sms, smsUid, versionOffset = 1)
        assertThrows(IllegalArgumentException::class.java) { offer(link) }
        install(sms, smsUid)
        bridge.unregisterHost(link.connection)
        assertThrows(SecurityException::class.java) { offer(link) }
        assertEquals(0, link.host.validations)
    }

    @Test fun allThreeCapabilitiesMustBelongToTheSameSmsConnection() {
        for (missing in listOf(HeadCommsProtocol.CAP_REPLY, HeadCommsProtocol.CAP_DEDICATED_REPLY, HeadCommsProtocol.CAP_PAGE_REPLY)) {
            val link = connect(all and missing.inv())
            assertFalse(offer(link))
        }
        val first = connect(HeadCommsProtocol.CAP_REPLY or HeadCommsProtocol.CAP_DEDICATED_REPLY)
        val second = connect(HeadCommsProtocol.CAP_PAGE_REPLY)
        assertFalse(offer(first)); assertFalse(offer(second))
        val qq = connect(pkg = "com.tencent.mobileqq")
        assertFalse(offer(qq))
    }

    @Test fun metadataIsValidatedAndAcceptedPageIsDeliveredAfterBinderReturns() {
        val link = connect()
        val (events) = collect()
        for (label in listOf("", "  ", "line\nbreak", "\u200Ename", "a".repeat(257)))
            assertFalse(bridge.offerPageReply(link.connection, "invalid", label, 1))
        for (token in listOf("", "a".repeat(101)))
            assertFalse(bridge.offerPageReply(link.connection, token, "联系人", 1))
        assertFalse(bridge.offerPageReply(link.connection, "invalid", "联系人", -1))
        assertTrue(offer(link)); assertFalse(offer(link))
        assertTrue(events.isEmpty()); assertEquals(0, link.host.validations)
        idle()
        val page = (events.single() as HeadTargetEvent.Available).target
        assertEquals(HeadReplyOrigin.AUTHENTICATED_PAGE, page.replyOrigin)
        assertEquals("测试联系人", page.title); assertEquals("", page.body); assertEquals(1, page.simSlot)
        assertTrue(page.requiresUnlock); assertTrue(page.canReply)
        assertEquals(HeadTargetKind.MESSAGE, page.kind)
        assertNull(HeadDedicatedComms.message(sms, "page-a"))
        assertTrue(link.host.validations > 0); assertNoActions(link.host)
    }

    @Test fun absentConsumerCancelsAcceptedPageAndNeverReplaysIt() {
        val link = connect()
        assertTrue(offer(link)); assertTrue(link.host.cancelled.isEmpty())
        idle()
        assertEquals(listOf("page-a"), link.host.cancelled)
        assertTrue(collect().first.isEmpty())
    }

    @Test fun lastUnsubscribeCancelsQueuedAndDeliveredPagesOnce() {
        val link = connect()
        val (_, firstUnsubscribe) = collect()
        assertTrue(offer(link, "queued"))
        firstUnsubscribe()
        idle()
        val (events, secondUnsubscribe) = collect()
        assertTrue(events.isEmpty())
        assertTrue(offer(link, "delivered")); idle()
        assertEquals(1, events.filterIsInstance<HeadTargetEvent.Available>().size)
        secondUnsubscribe(); idle()
        assertEquals(listOf("queued", "delivered"), link.host.cancelled)
        assertTrue(collect().first.isEmpty())
    }

    @Test fun newSubscriberReplaysOrdinaryInventoryButNotAnExistingPage() {
        val link = connect()
        collect()
        val ordinary = RecordingTarget("ordinary", HeadReplyOrigin.NOTIFICATION).also { synthetic += it }
        HeadCommunicationHub.offer(ordinary)
        assertTrue(offer(link)); idle()
        val (later) = collect()
        assertSame(ordinary, (later.single() as HeadTargetEvent.Available).target)
        assertTrue(link.host.cancelled.isEmpty())
    }

    @Test fun losingOnlyPageCapabilitiesRetiresPageButKeepsOrdinarySms() {
        val link = connect()
        val (events) = collect()
        bridge.available(link.connection, "ordinary", HeadCommsProtocol.MESSAGE, false)
        val ordinary = HeadDedicatedComms.message(sms, "ordinary")!!
        for (missing in listOf(HeadCommsProtocol.CAP_PAGE_REPLY, HeadCommsProtocol.CAP_DEDICATED_REPLY)) {
            val token = "page-$missing"
            assertTrue(offer(link, token)); idle()
            val page = events.filterIsInstance<HeadTargetEvent.Available>().last().target
            bridge.capabilities(link.connection, all and missing.inv()); idle()
            assertFalse(page.isValid()); assertTrue(ordinary.isValid())
            assertSame(ordinary, HeadDedicatedComms.message(sms, "ordinary"))
            assertEquals(1, link.host.cancelled.count { it == token })
            val count = events.filterIsInstance<HeadTargetEvent.Available>().size
            bridge.capabilities(link.connection, all); idle()
            assertEquals(count, events.filterIsInstance<HeadTargetEvent.Available>().size)
        }
        assertNoActions(link.host)
    }

    @Test fun actualSettingsRefreshRevokesQueuedPageAndAllowsFreshOrdinarySms() {
        val link = connect()
        val (events) = collect()
        bridge.available(link.connection, "old-ordinary", HeadCommsProtocol.MESSAGE, false)
        assertTrue(offer(link, "queued"))
        HeadSettings(app).update(Bundle().apply { putBoolean("notifications", false) })
        HeadSettings(app).update(Bundle().apply { putBoolean("notifications", true) })
        idle()
        assertTrue(events.isEmpty())
        assertEquals(1, link.host.cancelled.count { it == "queued" })
        assertNull(HeadDedicatedComms.message(sms, "old-ordinary"))
        bridge.available(link.connection, "fresh-ordinary", HeadCommsProtocol.MESSAGE, false)
        assertTrue(HeadDedicatedComms.message(sms, "fresh-ordinary")!!.isValid())
        assertNoActions(link.host)
    }

    @Test fun realCoordinatorStartsPageWithoutNotificationAccessAndStopsOnCapabilityLoss() {
        startCoordinator()
        assertFalse(HeadGestureNotificationListener.hasAccess(app))
        val link = connect()
        assertTrue(offer(link)); awaitVoice(voice.firstSpeech, "speech")
        assertEquals(1, voice.speech.size)
        assertTrue(voice.speech.single().contains("测试联系人"))
        assertTrue(voice.speech.single().contains("SIM 卡 2"))
        assertEquals(listOf(true), tracking.map { it.second })
        assertNoActions(link.host)
        bridge.capabilities(link.connection, all and HeadCommsProtocol.CAP_PAGE_REPLY.inv())
        awaitVoice(voice.firstCancellation, "cancellation")
        assertEquals(listOf(true, false), tracking.map { it.second })
        assertEquals(1, voice.cancellations)
        assertEquals(listOf("page-a"), link.host.cancelled)
        assertNoActions(link.host)
    }

    @Test fun busyCoordinatorRejectsPageImmediatelyAndKeepsTheTrial() {
        val c = startCoordinator()
        c.trial(appUid, "trial", true)
        assertTrue(published.last().getBoolean("trial"))
        val link = connect()
        assertTrue(offer(link)); idle()
        assertEquals(listOf("page-a"), link.host.cancelled)
        assertTrue(published.last().getBoolean("trial"))
        assertTrue(voice.speech.isEmpty()); assertNoActions(link.host)
    }

    @Test fun lockedCoordinatorDoesNotSpeakPrivateRecipientOrReplayAfterUnlock() {
        val c = startCoordinator()
        val link = connect()
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setIsDeviceLocked(true)
        assertTrue(offer(link)); idle()
        assertEquals(listOf("page-a"), link.host.cancelled); assertTrue(voice.speech.isEmpty())
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setIsDeviceLocked(false)
        c.onBackendState(); idle()
        assertTrue(voice.speech.isEmpty()); assertTrue(tracking.isEmpty())
        assertTrue(bridge.offerPageReply(link.connection, "fresh", "新收件人", 1))
        awaitVoice(voice.firstSpeech, "fresh speech after unlock")
        assertEquals(1, voice.speech.size); assertNoActions(link.host)
        assertTrue(voice.speech.single().contains("新收件人"))
        assertFalse(voice.speech.single().contains("测试联系人"))
        assertEquals(listOf("page-a"), link.host.cancelled)
        assertEquals(listOf(true), tracking.map { it.second })
    }

    @Test fun voiceUnreadyCancelsImmediatelyAndOnlyANewRequestCanStart() {
        val c = startCoordinator()
        val link = connect()
        voice.reason = "test voice unavailable"
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(2_001))
        c.onBackendState(); idle()
        assertTrue(offer(link)); idle()
        assertEquals(listOf("page-a"), link.host.cancelled)
        assertEquals(voice.reason, published.last().getString("interaction_status"))
        assertTrue(voice.speech.isEmpty()); assertEquals(listOf(true, false), tracking.map { it.second })
        voice.reason = null
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(2_001))
        c.onBackendState(); idle()
        assertTrue(voice.speech.isEmpty())
        assertTrue(offer(link, "fresh")); awaitVoice(voice.firstSpeech, "fresh speech after recovery")
        assertEquals(1, voice.speech.size); assertNoActions(link.host)
    }

    @Test fun freshRequestAfterAnIdleCacheExpiryStillReachesTheLiveHost() {
        startCoordinator()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(10))
        val link = connect()
        assertTrue(offer(link)); awaitVoice(voice.firstSpeech, "speech after cache expiry")
        assertEquals(1, voice.speech.size)
        assertTrue(link.host.cancelled.isEmpty())
        assertNoActions(link.host)
    }

    @Test fun headsetUnreadyCancelsWithoutDeferringUntilReconnect() {
        val c = startCoordinator()
        val link = connect()
        state = state.copy(ready = false)
        assertTrue(offer(link)); idle()
        assertEquals(listOf("page-a"), link.host.cancelled)
        state = state.copy(ready = true)
        c.onBackendState(); idle()
        assertTrue(voice.speech.isEmpty()); assertTrue(tracking.isEmpty()); assertNoActions(link.host)
    }

    @Test fun disabledCoordinatorRejectsAnAlreadyDeliveredPagePort() {
        val c = startCoordinator()
        HeadSettings(app).update(Bundle().apply { putBoolean("enabled", false) })
        c.settingsChanged()
        val page = RecordingTarget("already-delivered", HeadReplyOrigin.AUTHENTICATED_PAGE).also { synthetic += it }
        HeadCommunicationHub.offer(page)
        assertEquals(1, page.cancellations)
        assertEquals(0, page.preparations); assertEquals(0, page.sends)
        assertTrue(voice.speech.isEmpty()); assertTrue(tracking.isEmpty())
    }

    @Test fun closingCoordinatorBeforeDeliveryCancelsWithoutACollectorMaskingIt() {
        val c = startCoordinator()
        val link = connect()
        assertTrue(offer(link))
        c.close(); idle()
        assertEquals(listOf("page-a"), link.host.cancelled)
        assertTrue(voice.speech.isEmpty()); assertNoActions(link.host)
        assertTrue(collect().first.isEmpty())
    }

    @Test fun generatedProxyUnknownPageTransactionCancelsOnlyPageAndKeepsOrdinaryContract() {
        val offered = mutableListOf<String>()
        val removed = mutableListOf<String>()
        val remote = object : IHeadCommsBridge.Stub() {
            override fun registerHost(packageName: String, host: IHeadCommsHost) = "old-app"
            override fun available(connection: String, target: String, kind: Int, requiresUnlock: Boolean) { offered += target }
            override fun removed(connection: String, target: String) { removed += target }
            override fun unregisterHost(connection: String) = Unit
            override fun capabilities(connection: String, installedCapabilities: Int) = Unit
            override fun modernCallState(connection: String, phase: Int, reason: Int) = Unit
            override fun offerPageReply(connection: String, target: String, recipientLabel: String, simSlot: Int): Boolean =
                error("old Binder must not dispatch the appended method")
        }
        var unknownTransactions = 0
        val oldBinder = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code == IBinder.FIRST_CALL_TRANSACTION + 6) { unknownTransactions++; return false }
                return remote.asBinder().transact(code, data, reply, flags)
            }
        }
        assertNotSame(remote, IHeadCommsBridge.Stub.asInterface(oldBinder))
        val runtime = NativeCommsRuntime(object : ContextWrapper(app) {
            override fun getPackageName() = sms
        }, javaClass.classLoader!!)
        val host = runtime.javaClass.getDeclaredField("host").let { it.isAccessible = true; it.get(runtime) as IHeadCommsHost }
        val connection = runtime.javaClass.getDeclaredField("connection").let {
            it.isAccessible = true; it.get(runtime) as ServiceConnection
        }
        class Target(page: Boolean) : NativeCommsRuntime.Target(HeadCommsProtocol.MESSAGE, page,
            if (page) NativeCommsRuntime.PageReply("测试联系人", 1) else null) {
            var cancellations = 0
            override fun valid() = true
            override fun perform(action: Int, text: String?, result: (Int) -> Unit) = error("not sending")
            override fun cancelled() { cancellations++ }
        }
        runtime.capabilities = all
        connection.onServiceConnected(ComponentName(app, HeadCommsBridgeService::class.java), oldBinder)
        ShadowBinder.setCallingUid(appUid)
        host.configure(Bundle().apply {
            putBoolean("enabled", true); putBoolean("notifications", true); putBoolean("messages_selected", true)
            putInt(HeadCommsProtocol.PAGE_REPLY_CONTRACT, 1)
        })
        idle()
        try {
            assertNotNull(runtime.pageEpoch())
            val page = Target(true)
            assertFalse(runtime.offerPageReply(page)); idle()
            assertEquals(1, unknownTransactions); assertFalse(runtime.owns(page))
            assertEquals(1, page.cancellations); assertEquals(listOf(page.id), removed)
            val ordinary = Target(false)
            runtime.offer(ordinary)
            assertTrue(runtime.owns(ordinary)); assertEquals(listOf(ordinary.id), offered)
        } finally {
            host.configure(Bundle()); idle()
            connection.onServiceDisconnected(ComponentName(app, HeadCommsBridgeService::class.java))
            idle()
        }
    }
}
