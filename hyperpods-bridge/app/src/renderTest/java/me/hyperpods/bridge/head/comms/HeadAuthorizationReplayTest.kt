package me.hyperpods.bridge.head.comms

import android.app.Application
import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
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
import android.os.Looper
import android.os.Process
import android.service.notification.StatusBarNotification
import me.hyperpods.bridge.BuildConfig
import me.hyperpods.bridge.head.HeadReplyAuthorization
import me.hyperpods.bridge.head.HeadSettings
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowBinder
import java.time.Duration

/** Actual Binder stubs, runtime/endpoint registries, NLS and PendingIntent paths, with no phone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    shadows = [HeadSecurityServiceShadow::class])
@LooperMode(LooperMode.Mode.PAUSED)
class HeadAuthorizationReplayTest {
    private lateinit var app: Application
    private val qq = "com.tencent.mobileqq"
    private val chat = "com.example.messages"
    private val appUid = 12001
    private val hostUid = 12002
    private var pass = true
    private var protectionEnabled = true
    private var passQueries = 0
    private var configurationQueries = 0
    private val queriedPackages = mutableListOf<String>()
    private var listener: HeadGestureNotificationListener? = null
    private var unsubscribe: (() -> Unit)? = null
    private val offered = mutableListOf<HeadInteractionTarget>()

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication()
        install(BuildConfig.APPLICATION_ID, appUid, signed = true)
        install(qq, hostUid)
        install(chat, hostUid + 1)
        HeadDedicatedComms.clear()
        HeadCommunicationHub.setNotificationMonitoring(false)
        app.getSharedPreferences("head_gestures", Context.MODE_PRIVATE).edit().clear().commit()
        HeadSettings(app).update(Bundle().apply {
            putBoolean("enabled", true); putBoolean("notifications", true)
            putStringArrayList("apps", arrayListOf(qq, chat))
        })
        ShadowBinder.setCallingUid(appUid)
        HeadSecurityServiceShadow.security = Binder()
        ISecurityManager.Stub.expectedBinder = HeadSecurityServiceShadow.security
        ISecurityManager.Stub.service = object : ISecurityManager {
            override fun getApplicationAccessControlEnabled(packageName: String): Boolean {
                configurationQueries++; return protectionEnabled
            }
            override fun checkAccessControlPass(packageName: String, activityIntent: Intent?): Boolean {
                assertNull("reply must not borrow an Activity exemption", activityIntent)
                passQueries++; queriedPackages += packageName; return pass
            }
        }
        idle()
    }

    @After fun tearDown() {
        unsubscribe?.invoke()
        listener?.onListenerDisconnected()
        HeadDedicatedComms.clear()
        HeadCommunicationHub.setNotificationMonitoring(false)
        idle()
        ShadowBinder.reset()
        HeadSecurityServiceShadow.resetSecurity()
    }

    private fun idle() { shadowOf(Looper.getMainLooper()).idle() }
    private fun install(pkg: String, uid: Int, signed: Boolean = false) {
        val info = PackageInfo().apply {
            packageName = pkg
            applicationInfo = ApplicationInfo().apply { packageName = pkg; this.uid = uid }
            HeadCommsProtocol.versions[pkg]?.let { (name, code) -> versionName = name; setLongVersionCode(code) }
            if (signed) signingInfo = SigningInfo().also {
                shadowOf(it).setSignatures(arrayOf(Signature("00112233")))
            }
        }
        shadowOf(app.packageManager).installPackage(info)
    }

    private class HeldTarget(page: Boolean = false) : NativeCommsRuntime.Target(HeadCommsProtocol.MESSAGE,
        requiresUnlock = page, pageReply = if (page) NativeCommsRuntime.PageReply("recipient", 0) else null) {
        var live = true
        var preparations = 0
        var operations = 0
        var cancellations = 0
        var ready: ((Int) -> Unit)? = null
        override fun valid() = live
        override fun prepareReply(callback: (Int) -> Unit) { preparations++; ready = callback }
        override fun perform(action: Int, text: String?, result: (Int) -> Unit) {
            operations++; result(HeadCommsProtocol.SUBMITTED)
        }
        override fun cancelled() { cancellations++ }
    }

    private data class RuntimeFixture(val runtime: NativeCommsRuntime, val host: IHeadCommsHost,
                                      val target: HeldTarget, val connection: ServiceConnection,
                                      val reports: MutableList<Int>, val remote: IHeadCommsBridge)
    private fun runtime(onAvailable: (String, String) -> Unit = { _, _ -> },
        onRemoved: (String, String) -> Unit = { _, _ -> },
        onPageReply: (String, String) -> Boolean = { _, _ -> false },
        capabilities: Int = HeadCommsProtocol.CAP_REPLY): RuntimeFixture {
        val context = object : ContextWrapper(app) { override fun getPackageName() = qq }
        val runtime = NativeCommsRuntime(context, javaClass.classLoader!!)
        runtime.capabilities = capabilities
        val host = runtime.javaClass.getDeclaredField("host").let { it.isAccessible = true; it.get(runtime) as IHeadCommsHost }
        val connection = runtime.javaClass.getDeclaredField("connection").let {
            it.isAccessible = true; it.get(runtime) as ServiceConnection
        }
        val reports = mutableListOf<Int>()
        val remote = object : IHeadCommsBridge.Stub() {
            override fun registerHost(packageName: String, host: IHeadCommsHost) = "connection-a"
            override fun available(connection: String, target: String, kind: Int, requiresUnlock: Boolean) = onAvailable(connection, target)
            override fun removed(connection: String, target: String) = onRemoved(connection, target)
            override fun unregisterHost(connection: String) = Unit
            override fun offerPageReply(connection: String, target: String, recipientLabel: String, simSlot: Int) = onPageReply(connection, target)
            override fun modernCallState(connection: String, phase: Int, reason: Int) = Unit
            override fun capabilities(connection: String, installedCapabilities: Int) { reports += installedCapabilities }
        }
        connection.onServiceConnected(ComponentName(app, HeadCommsBridgeService::class.java), remote)
        host.configure(messageConfiguration())
        idle()
        val target = HeldTarget()
        runtime.offer(target)
        return RuntimeFixture(runtime, host, target, connection, reports, remote)
    }

    private fun messageConfiguration() = Bundle().apply {
        putBoolean("enabled", true); putBoolean("notifications", true); putBoolean("messages_selected", true)
        putInt(HeadCommsProtocol.PAGE_REPLY_CONTRACT, 1)
    }

    private class ReplacementBridge(private val token: String) : IHeadCommsBridge.Stub() {
        val targets = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val removals = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String>>()
        val registrations = java.util.concurrent.atomic.AtomicInteger()
        val unregistrations = java.util.concurrent.CopyOnWriteArrayList<String>()
        var beforeRegister: () -> Unit = {}
        var beforeCapabilities: () -> Unit = {}
        override fun registerHost(packageName: String, host: IHeadCommsHost): String {
            beforeRegister(); registrations.incrementAndGet(); return token
        }
        override fun available(connection: String, target: String, kind: Int, requiresUnlock: Boolean) {
            assertEquals(token, connection); targets += target
        }
        override fun offerPageReply(connection: String, target: String, recipientLabel: String, simSlot: Int): Boolean {
            assertEquals(token, connection); targets += target; return true
        }
        override fun removed(connection: String, target: String) {
            assertEquals(token, connection); removals += connection to target; targets.remove(target)
        }
        override fun unregisterHost(connection: String) { unregistrations += connection }
        override fun capabilities(connection: String, installedCapabilities: Int) {
            assertEquals(token, connection); beforeCapabilities()
        }
        override fun modernCallState(connection: String, phase: Int, reason: Int) { assertEquals(token, connection) }
    }

    private fun reconnect(f: RuntimeFixture, remote: IHeadCommsBridge) {
        f.connection.onServiceConnected(ComponentName(app, HeadCommsBridgeService::class.java), remote.asBinder())
        f.host.configure(messageConfiguration())
        idle()
    }

    private fun authorization(results: MutableList<Int>) = object : IHeadCommsAuthorization.Stub() {
        override fun completed(authorization: Int) { results += authorization }
    }
    private fun outcome(results: MutableList<Int>) = object : IHeadCommsResult.Stub() {
        override fun completed(outcome: Int) { results += outcome }
    }

    @Test fun lateAvailableAfterConcurrentRemovalIsCompensatedOnTheCapturedBridge() {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val finished = java.util.concurrent.CountDownLatch(1)
        val armed = java.util.concurrent.atomic.AtomicBoolean()
        val remoteTargets = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val removals = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String>>()
        val f = runtime(onAvailable = { _, target ->
            if (armed.get()) {
                entered.countDown()
                check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
            }
            remoteTargets += target // a real delayed Binder ingress registers only on return
        }, onRemoved = { connection, target ->
            removals += connection to target
            remoteTargets.remove(target)
        })
        val delayed = HeldTarget()
        armed.set(true)
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val worker = Thread {
            try { f.runtime.offer(delayed) } catch (t: Throwable) { failure.set(t) }
            finally { finished.countDown() }
        }
        worker.start()
        try {
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
            // Must complete while available is still held: removal cannot depend on its return.
            f.runtime.remove(delayed.id)
            assertFalse(f.runtime.owns(delayed))
            assertFalse(remoteTargets.contains(delayed.id))
            assertEquals(1, delayed.cancellations)
            release.countDown()
            assertTrue(finished.await(2, java.util.concurrent.TimeUnit.SECONDS))
            failure.get()?.let { throw AssertionError("offer worker failed", it) }
            assertFalse(delayed.published)
            assertFalse(remoteTargets.contains(delayed.id))
            assertEquals(2, removals.count { it == ("connection-a" to delayed.id) })
            assertTrue("other current targets are untouched", remoteTargets.contains(f.target.id))
        } finally { release.countDown(); worker.join(2_000); f.runtime.remove(f.target.id) }
    }

    @Test fun lateAvailableAfterReplacementCannotRemoveTheReplacementTarget() {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val armed = java.util.concurrent.atomic.AtomicBoolean()
        val oldTargets = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val oldRemovals = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String>>()
        val f = runtime(onAvailable = { _, target ->
            if (armed.get()) {
                entered.countDown(); check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
            }
            oldTargets += target
        }, onRemoved = { connection, target -> oldRemovals += connection to target; oldTargets.remove(target) })
        val delayed = HeldTarget()
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        armed.set(true)
        val worker = Thread { runCatching { f.runtime.offer(delayed) }.onFailure(failure::set) }
        worker.start()
        val replacement = ReplacementBridge("connection-b")
        var current: HeldTarget? = null
        try {
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
            f.runtime.remove(delayed.id)
            reconnect(f, replacement)
            val replacementTarget = HeldTarget().also { current = it; f.runtime.offer(it) }
            assertTrue(f.runtime.owns(replacementTarget)); assertTrue(replacementTarget.published)
            release.countDown(); worker.join(2_000)
            assertFalse("old available returned", worker.isAlive)
            failure.get()?.let { throw AssertionError("old publication failed", it) }
            assertFalse(delayed.published); assertFalse(f.runtime.owns(delayed))
            assertEquals(1, delayed.cancellations)
            assertFalse(oldTargets.contains(delayed.id))
            assertEquals(2, oldRemovals.count { it == ("connection-a" to delayed.id) })
            assertEquals(setOf(replacementTarget.id), replacement.targets)
            assertTrue("no old target removal is sent to the replacement", replacement.removals.isEmpty())
        } finally { release.countDown(); worker.join(2_000); current?.let { f.runtime.remove(it.id) } }
    }

    @Test fun latePageReplyAcceptedAfterRemovalAndReplacementIsRevokedOnlyOnItsOriginalBridge() {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val oldTargets = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val oldRemovals = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String>>()
        val f = runtime(onRemoved = { connection, target -> oldRemovals += connection to target; oldTargets.remove(target) },
            onPageReply = { _, target ->
                entered.countDown(); check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                oldTargets += target; true
            }, capabilities = HeadCommsProtocol.PAGE_REPLY_CAPABILITIES)
        val delayed = HeldTarget(page = true)
        val accepted = java.util.concurrent.atomic.AtomicReference<Boolean?>()
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val worker = Thread {
            runCatching { f.runtime.offerPageReply(delayed) }.onSuccess(accepted::set).onFailure(failure::set)
        }
        worker.start()
        val replacement = ReplacementBridge("connection-b")
        var current: HeldTarget? = null
        try {
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
            f.runtime.remove(delayed.id)
            reconnect(f, replacement)
            val replacementTarget = HeldTarget(page = true).also { current = it }
            assertTrue(f.runtime.offerPageReply(replacementTarget))
            release.countDown(); worker.join(2_000)
            assertFalse("old page offer returned", worker.isAlive)
            failure.get()?.let { throw AssertionError("old page offer failed", it) }
            assertEquals(false, accepted.get())
            assertFalse(delayed.published); assertFalse(f.runtime.owns(delayed))
            assertEquals(1, delayed.cancellations); assertFalse(oldTargets.contains(delayed.id))
            assertEquals(2, oldRemovals.count { it == ("connection-a" to delayed.id) })
            assertTrue(f.runtime.owns(replacementTarget)); assertTrue(replacementTarget.published)
            assertEquals(setOf(replacementTarget.id), replacement.targets)
            assertTrue(replacement.removals.isEmpty())
        } finally { release.countDown(); worker.join(2_000); current?.let { f.runtime.remove(it.id) } }
    }

    @Test fun anOldCapabilityFailureCannotDisconnectTheReplacement() {
        val f = runtime()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val old = ReplacementBridge("connection-b")
        reconnect(f, old)
        old.beforeCapabilities = {
            entered.countDown(); check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
            throw android.os.DeadObjectException()
        }
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val worker = Thread {
            runCatching {
                f.runtime.javaClass.getDeclaredMethod("publishCapabilities").apply { isAccessible = true }.invoke(f.runtime)
            }.onFailure(failure::set)
        }
        worker.start()
        var current: HeldTarget? = null
        try {
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
            val replacement = ReplacementBridge("connection-c")
            reconnect(f, replacement)
            val target = HeldTarget().also { current = it; f.runtime.offer(it) }
            release.countDown(); worker.join(2_000)
            assertFalse(worker.isAlive); idle()
            failure.get()?.let { throw AssertionError("old capabilities worker failed", it) }
            assertTrue(f.runtime.owns(target)); assertTrue(target.published)
            assertEquals(setOf(target.id), replacement.targets)
            assertTrue(replacement.removals.isEmpty())
            assertEquals(0, target.cancellations)
        } finally { release.countDown(); worker.join(2_000); current?.let { f.runtime.remove(it.id) } }
    }

    @Test fun aLateRegistrationCannotOverwriteANewerConnectionPair() {
        val f = runtime()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val old = ReplacementBridge("connection-b").apply {
            beforeRegister = { entered.countDown(); check(release.await(5, java.util.concurrent.TimeUnit.SECONDS)) }
        }
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val worker = Thread {
            runCatching {
                f.connection.onServiceConnected(ComponentName(app, HeadCommsBridgeService::class.java), old.asBinder())
            }.onFailure(failure::set)
        }
        worker.start()
        var current: HeldTarget? = null
        try {
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
            val replacement = ReplacementBridge("connection-c")
            reconnect(f, replacement)
            val target = HeldTarget().also { current = it; f.runtime.offer(it) }
            release.countDown(); worker.join(2_000)
            assertFalse(worker.isAlive); idle()
            failure.get()?.let { throw AssertionError("old registration worker failed", it) }
            assertEquals(listOf("connection-b"), old.unregistrations)
            assertTrue(f.runtime.owns(target)); assertTrue(target.published)
            f.runtime.remove(target.id)
            assertEquals(listOf("connection-c" to target.id), replacement.removals)
            assertTrue(old.targets.isEmpty()); assertTrue(old.removals.isEmpty())
        } finally { release.countDown(); worker.join(2_000); current?.let { f.runtime.remove(it.id) } }
    }

    @Test fun runtimeRejectsCallerBeforeLookupOrSecurityQuery() {
        val f = runtime(); val results = mutableListOf<Int>()
        ShadowBinder.setCallingUid(hostUid + 100)
        assertThrows(IllegalArgumentException::class.java) { f.host.prepareReply(f.target.id, authorization(results)) }
        assertThrows(IllegalArgumentException::class.java) { f.host.cancel(f.target.id) }
        idle()
        assertEquals(0, passQueries); assertEquals(0, f.target.preparations)
        assertTrue(results.isEmpty()); assertTrue(f.runtime.owns(f.target))
    }

    @Test fun runtimeWaitsOnceAndRechecksOriginalPassBeforeFinalSend() {
        val f = runtime(); val prepared = mutableListOf<Int>()
        f.host.prepareReply(f.target.id, authorization(prepared)); idle()
        assertEquals(1, passQueries); assertEquals(1, f.target.preparations); assertTrue(prepared.isEmpty())
        val duplicate = mutableListOf<Int>()
        f.host.prepareReply(f.target.id, authorization(duplicate)); idle()
        assertEquals(listOf(HeadCommsProtocol.AUTH_EXPIRED), duplicate)
        assertEquals(1, f.target.preparations); assertEquals(1, passQueries)
        f.target.ready!!(HeadCommsProtocol.AUTH_ALLOWED)
        f.target.ready!!(HeadCommsProtocol.AUTH_ALLOWED)
        assertEquals(listOf(HeadCommsProtocol.AUTH_ALLOWED), prepared)
        repeat(4) { assertTrue(f.host.isValid(f.target.id)); f.runtime.prune() }
        assertEquals(1, passQueries)
        pass = false // Original application locks again while readback is being spoken.
        val sent = mutableListOf<Int>()
        f.host.perform(f.target.id, HeadCommsProtocol.REPLY, "test reply", outcome(sent)); idle()
        assertEquals(listOf(HeadCommsProtocol.FAILED), sent)
        assertEquals(2, passQueries); assertEquals(0, f.target.operations)
        assertEquals(listOf(qq, qq), queriedPackages)
    }

    @Test fun binderCancellationRevokesPendingPreparationBeforeMainRemovalRuns() {
        val f = runtime(); val results = mutableListOf<Int>()
        f.host.prepareReply(f.target.id, authorization(results)); idle()
        f.host.cancel(f.target.id)
        assertFalse(f.target.preparation.authorized())
        f.target.ready!!(HeadCommsProtocol.AUTH_ALLOWED) // main removal is deliberately still queued
        assertTrue(results.isEmpty())
        idle()
        assertEquals(1, f.target.cancellations); assertFalse(f.runtime.owns(f.target))
        assertNull(f.target.preparationTimeout)
    }

    @Test fun settingChangeRevokesPreparationAtBinderArrivalAndSuccessfulSendRemainsOneShot() {
        val first = runtime(); val old = mutableListOf<Int>()
        first.host.prepareReply(first.target.id, authorization(old)); idle()
        first.host.configure(Bundle())
        first.target.ready!!(HeadCommsProtocol.AUTH_ALLOWED)
        assertTrue(old.isEmpty()); idle()
        assertEquals(1, first.target.cancellations)

        val second = runtime(); val prepared = mutableListOf<Int>(); val sent = mutableListOf<Int>()
        second.host.perform(second.target.id, HeadCommsProtocol.REPLY, "test reply", outcome(sent)); idle()
        assertEquals(listOf(HeadCommsProtocol.FAILED), sent); assertEquals(0, second.target.operations)
        second.host.prepareReply(second.target.id, authorization(prepared)); idle()
        second.target.ready!!(HeadCommsProtocol.AUTH_ALLOWED)
        second.host.perform(second.target.id, HeadCommsProtocol.REPLY, "test reply", outcome(sent)); idle()
        second.host.perform(second.target.id, HeadCommsProtocol.REPLY, "test reply", outcome(sent)); idle()
        assertEquals(listOf(HeadCommsProtocol.FAILED, HeadCommsProtocol.SUBMITTED, HeadCommsProtocol.FAILED), sent)
        assertEquals(1, second.target.operations); assertFalse(second.runtime.owns(second.target))
    }

    @Test fun denialPreservesReasonWhenNativeTargetHasAlreadyBecomeInvalid() {
        val f = runtime(); val results = mutableListOf<Int>()
        f.host.prepareReply(f.target.id, authorization(results)); idle()
        f.target.live = false
        f.target.ready!!(HeadCommsProtocol.AUTH_QQ_UNLOCK_REQUIRED)
        assertEquals(listOf(HeadCommsProtocol.AUTH_QQ_UNLOCK_REQUIRED), results)
        assertEquals(1, f.target.cancellations); assertNull(f.target.preparationTimeout)
    }

    @Test fun runtimeTimeoutAndConnectionDeathRetireLateNativeCallbacks() {
        val first = runtime(); val timed = mutableListOf<Int>()
        first.host.prepareReply(first.target.id, authorization(timed)); idle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(7))
        first.target.ready!!(HeadCommsProtocol.AUTH_ALLOWED)
        assertEquals(listOf(HeadCommsProtocol.AUTH_TIMEOUT), timed)
        assertEquals(1, first.target.cancellations)
        val second = runtime(); val dead = mutableListOf<Int>()
        second.host.prepareReply(second.target.id, authorization(dead)); idle()
        second.connection.onServiceDisconnected(ComponentName(app, HeadCommsBridgeService::class.java))
        second.target.ready!!(HeadCommsProtocol.AUTH_ALLOWED)
        assertTrue(dead.isEmpty()); assertFalse(second.runtime.owns(second.target))
        assertNull(second.target.preparationTimeout)
    }

    @Test fun absentSystemServiceAndDeniedPassNeverEnterNativePreparation() {
        for (missing in listOf(false, true)) {
            pass = false
            if (missing) HeadSecurityServiceShadow.security = null
            val f = runtime(); val results = mutableListOf<Int>()
            f.host.prepareReply(f.target.id, authorization(results)); idle()
            assertEquals(listOf(if (missing) HeadCommsProtocol.AUTH_UNAVAILABLE else HeadCommsProtocol.AUTH_APP_UNLOCK_REQUIRED), results)
            assertEquals(0, f.target.preparations); assertEquals(1, f.target.cancellations)
        }
    }

    private class RemoteHost : IHeadCommsHost.Stub() {
        var live = true
        var authorization: IHeadCommsAuthorization? = null
        val cancelled = mutableListOf<String>()
        var sends = 0
        var configurations = 0
        override fun configure(settings: Bundle) { configurations++ }
        override fun isValid(target: String) = live
        override fun prepareReply(target: String, result: IHeadCommsAuthorization) { authorization = result }
        override fun perform(target: String, action: Int, text: String?, result: IHeadCommsResult) {
            sends++; result.completed(HeadCommsProtocol.SUBMITTED)
        }
        override fun cancel(target: String) { cancelled += target }
    }
    private data class EndpointFixture(val connection: String, val token: String, val host: RemoteHost,
                                       val endpoint: HeadInteractionTarget)
    private fun endpoint(token: String = "target-a"): EndpointFixture {
        val host = RemoteHost()
        val connection = HeadDedicatedComms.register(app, qq, host)
        HeadDedicatedComms.capabilities(connection, HeadCommsProtocol.CAP_REPLY)
        HeadDedicatedComms.available(connection, token, HeadCommsProtocol.MESSAGE, false)
        return EndpointFixture(connection, token, host, HeadDedicatedComms.message(qq, token)!!)
    }

    @Test fun endpointChecksHostUidAndDeliversDenialBeforeRetiringExactTarget() {
        val f = endpoint(); val results = mutableListOf<HeadReplyAuthorization>()
        f.endpoint.prepareReply(results::add)
        ShadowBinder.setCallingUid(appUid)
        assertThrows(IllegalArgumentException::class.java) { f.host.authorization!!.completed(HeadCommsProtocol.AUTH_ALLOWED) }
        assertTrue(results.isEmpty())
        ShadowBinder.setCallingUid(hostUid)
        f.host.live = false
        f.host.authorization!!.completed(HeadCommsProtocol.AUTH_QQ_UNLOCK_REQUIRED)
        assertEquals(listOf(HeadReplyAuthorization.QQ_UNLOCK_REQUIRED), results)
        assertEquals(listOf(f.token), f.host.cancelled)
        assertNull(HeadDedicatedComms.message(qq, f.token))
    }

    @Test fun oldEndpointCallbackCannotAuthorizeReplacementOrSurviveDisconnect() {
        val first = endpoint(); val old = mutableListOf<HeadReplyAuthorization>()
        first.endpoint.prepareReply(old::add)
        HeadDedicatedComms.remove(first.connection, first.token)
        val replacement = endpoint("target-b")
        val current = mutableListOf<HeadReplyAuthorization>()
        replacement.endpoint.prepareReply(current::add)
        ShadowBinder.setCallingUid(hostUid)
        first.host.authorization!!.completed(HeadCommsProtocol.AUTH_ALLOWED)
        assertTrue(old.isEmpty()); assertTrue(current.isEmpty()); assertTrue(replacement.endpoint.isValid())
        HeadDedicatedComms.disconnect(replacement.connection)
        replacement.host.authorization!!.completed(HeadCommsProtocol.AUTH_ALLOWED)
        assertTrue(current.isEmpty()); assertFalse(replacement.endpoint.isValid())
    }

    @Test fun endpointTimeoutCancelsOnceAndNoUnpreparedSendIsForwarded() {
        val f = endpoint(); val sent = mutableListOf<HeadActionOutcome>()
        f.endpoint.perform(HeadTargetAction.REPLY, "test reply", sent::add)
        assertEquals(listOf(HeadActionOutcome.FAILED), sent); assertEquals(0, f.host.sends)
        val results = mutableListOf<HeadReplyAuthorization>()
        f.endpoint.prepareReply(results::add)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(8))
        ShadowBinder.setCallingUid(hostUid)
        f.host.authorization!!.completed(HeadCommsProtocol.AUTH_ALLOWED)
        f.endpoint.cancelInteraction()
        assertEquals(listOf(HeadReplyAuthorization.TIMEOUT), results)
        assertEquals(listOf(f.token), f.host.cancelled)
    }

    private fun notificationService(): HeadGestureNotificationListener {
        val service = Robolectric.buildService(HeadGestureNotificationListener::class.java).create().get()
        listener = service
        service.onListenerConnected()
        HeadCommunicationHub.setNotificationMonitoring(true)
        unsubscribe = HeadCommunicationHub.subscribe { if (it is HeadTargetEvent.Available) offered += it.target }
        return service
    }
    private fun replyIntent(request: Int = 1): PendingIntent = PendingIntent.getBroadcast(app, request,
        Intent("test.reply.$request").setPackage(chat), PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT).also {
        shadowOf(it).setCreatorPackage(chat); shadowOf(it).setCreatorUid(hostUid + 1)
    }
    @Suppress("DEPRECATION")
    private fun notification(intent: PendingIntent = replyIntent(), uid: Int = hostUid + 1,
                             body: String = "message", time: Long = 100, auth: Boolean = false): StatusBarNotification {
        val action = Notification.Action.Builder(null, "Reply", intent)
            .addRemoteInput(RemoteInput.Builder("reply").build())
            .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY).setAuthenticationRequired(auth).build()
        val notification = Notification.Builder(app, "test").setContentTitle("recipient").setContentText(body)
            .setCategory(Notification.CATEGORY_MESSAGE).addAction(action).build()
        return StatusBarNotification(chat, chat, 42, "message", uid, 0, 0, notification, Process.myUserHandle(), time)
    }
    private fun post(service: HeadGestureNotificationListener, sbn: StatusBarNotification): HeadInteractionTarget {
        // Android keeps one active revision per key; the shadow's add API only appends.
        service.cancelNotification(sbn.key)
        shadowOf(service).addActiveNotification(sbn)
        service.onNotificationPosted(sbn)
        return offered.last()
    }
    private fun replaceActive(service: HeadGestureNotificationListener, before: StatusBarNotification, after: StatusBarNotification) {
        // Replace the shadow's active revision before delivering the queued NLS callback.
        service.cancelNotification(before.key)
        shadowOf(service).addActiveNotification(after)
    }

    @Test fun actualRemoteInputPreparesWithoutDedicatedAuthAndSubmitsOnceKeepingNotification() {
        val service = notificationService(); val sbn = notification(); val target = post(service, sbn)
        pass = false; HeadSecurityServiceShadow.security = null
        val prepared = mutableListOf<HeadReplyAuthorization>()
        target.prepareReply(prepared::add)
        assertEquals(listOf(HeadReplyAuthorization.ALLOWED), prepared)
        assertEquals(0, passQueries); assertEquals(0, configurationQueries)
        val sent = mutableListOf<HeadActionOutcome>()
        target.perform(HeadTargetAction.REPLY, "test reply", sent::add)
        target.perform(HeadTargetAction.REPLY, "test reply", sent::add)
        assertEquals(listOf(HeadActionOutcome.SUBMITTED, HeadActionOutcome.FAILED), sent)
        val intents = shadowOf(app).broadcastIntents.filter { it.action == "test.reply.1" }
        assertEquals(1, intents.size)
        assertEquals("test reply", RemoteInput.getResultsFromIntent(intents.single())!!.getCharSequence("reply"))
        assertEquals(sbn.key, service.activeNotifications.single().key)
    }

    @Test fun revisionUidBodyAndOfferedActionChangesRejectBeforeStartingDictation() {
        val service = notificationService()
        for (change in 0..3) {
            val sbn = notification(); val target = post(service, sbn)
            val updated = when (change) {
                0 -> notification(uid = hostUid + 2)
                1 -> notification(body = "replacement")
                2 -> notification(intent = replyIntent(2))
                else -> notification(auth = true)
            }
            replaceActive(service, sbn, updated)
            val prepared = mutableListOf<HeadReplyAuthorization>()
            target.prepareReply(prepared::add)
            assertEquals("change=$change", listOf(HeadReplyAuthorization.EXPIRED), prepared)
        }
        assertEquals(0, passQueries)
    }

    @Test fun actualRemoteInputFinalSendRechecksRevisionAndOriginalAuthentication() {
        val service = notificationService()
        val sbn = notification(); val target = post(service, sbn)
        val prepared = mutableListOf<HeadReplyAuthorization>(); target.prepareReply(prepared::add)
        replaceActive(service, sbn, notification(uid = hostUid + 2))
        val sent = mutableListOf<HeadActionOutcome>()
        target.perform(HeadTargetAction.REPLY, "test reply", sent::add)
        assertEquals(listOf(HeadActionOutcome.FAILED), sent)
        assertTrue(shadowOf(app).broadcastIntents.none { it.action == "test.reply.1" })
        val locked = notification(auth = true, time = 200)
        val lockedTarget = post(service, locked)
        val keyguard = app.getSystemService(android.app.KeyguardManager::class.java)
        shadowOf(keyguard).setIsDeviceLocked(true)
        assertTrue(lockedTarget.requiresUnlock)
        lockedTarget.perform(HeadTargetAction.REPLY, "test reply", sent::add)
        assertEquals(listOf(HeadActionOutcome.FAILED, HeadActionOutcome.FAILED), sent)
        assertTrue(shadowOf(app).broadcastIntents.none { it.action == "test.reply.1" })
    }

    @Suppress("DEPRECATION")
    private fun dedicatedNotification(token: String, time: Long = 100): StatusBarNotification {
        val notification = Notification.Builder(app, "test").setContentTitle("recipient").setContentText("message")
            .setCategory(Notification.CATEGORY_MESSAGE).build().apply {
                extras.putString(HeadCommsProtocol.TOKEN, token)
            }
        return StatusBarNotification(qq, qq, 42, "message", hostUid, 0, 0, notification, Process.myUserHandle(), time)
    }

    @Test fun dedicatedNotificationAuthorizationChecksExactTokenAfterAsyncHostCallback() {
        val service = notificationService(); val remote = endpoint()
        val sbn = dedicatedNotification(remote.token); val target = post(service, sbn)
        assertTrue(target.canReply)
        val prepared = mutableListOf<HeadReplyAuthorization>()
        target.prepareReply(prepared::add)
        assertTrue(prepared.isEmpty()); assertNotNull(remote.host.authorization)
        // The NLS callback for a replacement has not arrived yet. Read the actual active revision.
        replaceActive(service, sbn, dedicatedNotification("different-token"))
        ShadowBinder.setCallingUid(hostUid)
        remote.host.authorization!!.completed(HeadCommsProtocol.AUTH_ALLOWED)
        assertEquals(listOf(HeadReplyAuthorization.EXPIRED), prepared)
        val sent = mutableListOf<HeadActionOutcome>()
        target.perform(HeadTargetAction.REPLY, "test reply", sent::add)
        assertEquals(listOf(HeadActionOutcome.FAILED), sent); assertEquals(0, remote.host.sends)
        assertEquals(0, passQueries) // NLS only queried configured protection; host owns action auth.
    }

    @Test fun dedicatedRemovalSuppressesLateHostAuthorizationWithoutRemovingSystemNotification() {
        val service = notificationService(); val remote = endpoint()
        val sbn = dedicatedNotification(remote.token); val target = post(service, sbn)
        val prepared = mutableListOf<HeadReplyAuthorization>()
        target.prepareReply(prepared::add)
        HeadDedicatedComms.remove(remote.connection, remote.token)
        ShadowBinder.setCallingUid(hostUid)
        remote.host.authorization!!.completed(HeadCommsProtocol.AUTH_ALLOWED)
        assertTrue(prepared.isEmpty()); assertFalse(target.isValid())
        assertEquals(listOf(remote.token), remote.host.cancelled)
        assertEquals(sbn.key, service.activeNotifications.single().key)
    }

    @Test fun dedicatedFinalSendRejectsNewNativeReplyActionOrGuardOnlyRevision() {
        val service = notificationService()
        for (guardOnly in listOf(false, true)) {
            val remote = endpoint(if (guardOnly) "guard-only" else "native-reply")
            val sbn = dedicatedNotification(remote.token)
            val target = post(service, sbn)
            val prepared = mutableListOf<HeadReplyAuthorization>()
            target.prepareReply(prepared::add)
            ShadowBinder.setCallingUid(hostUid)
            remote.host.authorization!!.completed(HeadCommsProtocol.AUTH_ALLOWED)
            assertEquals(listOf(HeadReplyAuthorization.ALLOWED), prepared)
            val changed = dedicatedNotification(remote.token)
            if (guardOnly) changed.notification.extras.putBoolean(HeadCommsProtocol.REPLY_GUARD_ONLY, true)
            else {
                val intent = replyIntent(27).also {
                    shadowOf(it).setCreatorPackage(qq); shadowOf(it).setCreatorUid(hostUid)
                }
                changed.notification.actions = arrayOf(Notification.Action.Builder(null, "Reply", intent)
                    .addRemoteInput(RemoteInput.Builder("reply").build())
                    .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
                    .setAuthenticationRequired(true).build())
            }
            // Notification replacement is active, but its NLS callback is still queued.
            replaceActive(service, sbn, changed)
            val sent = mutableListOf<HeadActionOutcome>()
            target.perform(HeadTargetAction.REPLY, "test reply", sent::add)
            assertEquals(listOf(HeadActionOutcome.FAILED), sent)
            assertEquals(0, remote.host.sends)
            target.cancelInteraction()
        }
    }

    @Test fun passiveProtectionReadsDoNotRefreshPassAndDifferentUserNeverQueries() {
        repeat(4) { assertTrue(HeadSystemAppLock.read(qq).canPrepareReply) }
        assertEquals(4, configurationQueries); assertEquals(0, passQueries)
        val otherUser = Process.myUid() + 100_000
        assertEquals(HeadReplyAuthorization.DIFFERENT_USER, HeadSystemAppLock.authorizeReply(qq, otherUser))
        assertFalse(HeadSystemAppLock.read(qq, otherUser).canPrepareReply)
        assertEquals(HeadDedicatedReplyPolicy.Protection.UNKNOWN, HeadSystemAppLock.read(qq, -1))
        assertEquals(HeadReplyAuthorization.UNAVAILABLE, HeadSystemAppLock.authorizeReply(qq, -1))
        assertEquals(4, configurationQueries); assertEquals(0, passQueries)
        assertEquals(HeadReplyAuthorization.ALLOWED, HeadSystemAppLock.authorizeReply(qq))
        pass = false
        assertEquals(HeadReplyAuthorization.APP_UNLOCK_REQUIRED, HeadSystemAppLock.authorizeReply(qq))
        assertEquals(2, passQueries)
    }

    @Test fun guardOnlyCapabilityRetainsQuickReplyValidationWithoutClaimingDedicatedSender() {
        val f = endpoint()
        HeadDedicatedComms.capabilities(f.connection, HeadCommsProtocol.CAP_REPLY or (1 shl 20))
        assertTrue(f.endpoint.isValid()) // Existing RemoteInput guards still use message targets.
        assertTrue(HeadDedicatedComms.hasCapability(qq, HeadCommsProtocol.CAP_REPLY))
        assertFalse(HeadDedicatedComms.hasCapability(qq, 1 shl 20))
        assertFalse(HeadDedicatedComms.hasCapability(qq, HeadCommsProtocol.CAP_DEDICATED_REPLY))
        val status = HeadCommunicationReadiness.apps(app).single { it.packageName == qq }
        assertFalse(status.dedicatedAdapterReady)
        assertTrue(status.replyReason.contains("快捷回复校验已连接"))
        assertTrue(status.replyReason.contains("专用文本回复接口未就绪"))
        assertEquals(0, passQueries); assertEquals(0, configurationQueries)
    }

    @Test fun dedicatedReadinessUsesConfiguredProtectionAndLosesReadinessOnDisconnectOrVersionChange() {
        val f = endpoint()
        HeadDedicatedComms.capabilities(f.connection, HeadCommsProtocol.CAP_REPLY or HeadCommsProtocol.CAP_DEDICATED_REPLY)
        protectionEnabled = false
        val ready = HeadCommunicationReadiness.apps(app).single { it.packageName == qq }
        assertTrue(ready.dedicatedAdapterReady)
        assertTrue(ready.replyReason.contains("QQ 专用文本回复已连接"))
        protectionEnabled = true; pass = false
        val protected = HeadCommunicationReadiness.apps(app).single { it.packageName == qq }
        assertTrue(protected.dedicatedAdapterReady)
        assertEquals(HeadDedicatedReplyPolicy.Protection.PROTECTED.reason + "；通知实际提供的快捷回复仍沿用应用原有验证", protected.replyReason)
        assertEquals(0, passQueries)

        val changed = app.packageManager.getPackageInfo(qq, 0).apply { versionName = "new-unverified-version" }
        shadowOf(app.packageManager).installPackage(changed)
        val unsupported = HeadCommunicationReadiness.apps(app).single { it.packageName == qq }
        assertFalse(unsupported.dedicatedAdapterReady)
        assertTrue(unsupported.replyReason.contains("版本未核实"))
        install(qq, hostUid)
        HeadDedicatedComms.disconnect(f.connection)
        val disconnected = HeadCommunicationReadiness.apps(app).single { it.packageName == qq }
        assertFalse(disconnected.dedicatedAdapterReady)
        assertTrue(disconnected.replyReason.contains("快捷回复校验未就绪"))
        assertEquals(0, passQueries)
    }

    @Test fun dedicatedBitAloneCannotAdvertiseWorkingReplyOrCreateMessageTargets() {
        val host = RemoteHost()
        val connection = HeadDedicatedComms.register(app, qq, host)
        HeadDedicatedComms.capabilities(connection, HeadCommsProtocol.CAP_DEDICATED_REPLY)
        HeadDedicatedComms.available(connection, "no-reply-guard", HeadCommsProtocol.MESSAGE, false)
        assertNull(HeadDedicatedComms.message(qq, "no-reply-guard"))
        val guardConnection = HeadDedicatedComms.register(app, qq, RemoteHost())
        HeadDedicatedComms.capabilities(guardConnection, HeadCommsProtocol.CAP_REPLY)
        val status = HeadCommunicationReadiness.apps(app).single { it.packageName == qq }
        assertFalse(status.dedicatedAdapterReady)
        assertTrue(status.replyReason.contains("专用文本回复接口未就绪"))
        assertFalse(HeadDedicatedComms.hasCapability(qq, HeadCommsProtocol.CAP_REPLY or HeadCommsProtocol.CAP_DEDICATED_REPLY))
        assertEquals(0, passQueries); assertEquals(0, configurationQueries)
    }

    @Test fun lateCapabilityReportPreservesAnAuthorizedHostReplyAndIgnoresSameValue() {
        val f = runtime(); val results = mutableListOf<Int>()
        f.host.prepareReply(f.target.id, authorization(results)); idle()
        f.target.ready!!(HeadCommsProtocol.AUTH_ALLOWED)
        val expanded = HeadCommsProtocol.CAP_REPLY or HeadCommsProtocol.CAP_CALLS
        f.runtime.capabilities = expanded
        f.runtime.capabilities = expanded
        idle()
        assertEquals(listOf(HeadCommsProtocol.CAP_REPLY, expanded), f.reports)
        assertTrue(f.runtime.owns(f.target)); assertTrue(f.target.preparation.authorized())
        assertEquals(0, f.target.cancellations)
        f.host.perform(f.target.id, HeadCommsProtocol.REPLY, "draft", outcome(mutableListOf())); idle()
        assertEquals(1, f.target.operations)
    }

    @Test fun hostCapabilityLossRevokesBeforeBusyMainDrainsAndNeverRevivesTheOldTarget() {
        val f = runtime()
        Thread { f.runtime.capabilities = 0 }.apply { start(); join() }
        assertTrue(f.target.gate.revoked()); assertFalse(f.runtime.owns(f.target))
        assertEquals(0, f.target.cancellations)
        // Capability can return before main handles the loss. The old interaction stays revoked.
        f.runtime.capabilities = HeadCommsProtocol.CAP_REPLY
        idle()
        assertEquals(1, f.target.cancellations); assertFalse(f.runtime.owns(f.target))
        assertEquals(HeadCommsProtocol.CAP_REPLY, f.reports.last())
    }

    @Test fun disconnectedCapabilityChangeIsReportedOnTheNextConnection() {
        val f = runtime()
        val name = ComponentName(app, HeadCommsBridgeService::class.java)
        f.connection.onServiceDisconnected(name)
        val count = f.reports.size
        f.runtime.capabilities = HeadCommsProtocol.CAP_REPLY or HeadCommsProtocol.CAP_CALLS
        idle()
        assertEquals(count, f.reports.size)
        f.connection.onServiceConnected(name, f.remote.asBinder())
        assertEquals(count + 1, f.reports.size)
        assertEquals(f.runtime.capabilities, f.reports.last())
        assertFalse(f.runtime.owns(f.target))
    }

    @Test fun requestedCallsCanStartBeforeAnyAdapterHasEarnedCallCapability() {
        val f = runtime()
        assertFalse(f.runtime.callsRequested)
        f.host.configure(Bundle().apply { putBoolean("enabled", true); putBoolean("calls", true) })
        idle()
        assertTrue(f.runtime.callsRequested); assertFalse(f.runtime.callsEnabled)
        f.runtime.capabilities = f.runtime.capabilities or HeadCommsProtocol.CAP_CALLS
        assertTrue(f.runtime.callsEnabled)
        f.host.configure(Bundle())
        assertFalse(f.runtime.callsRequested); assertFalse(f.runtime.callsEnabled)
        idle()
    }

    @Test fun disconnectRevokesImmediatelyAndNotifiesStartupObserversOnMain() {
        val f = runtime()
        f.host.configure(Bundle().apply { putBoolean("enabled", true); putBoolean("calls", true) })
        idle()
        val requested = mutableListOf<Boolean>()
        f.runtime.configured += {
            assertEquals(Looper.getMainLooper(), Looper.myLooper())
            requested += f.runtime.callsRequested
        }
        Thread { f.connection.onServiceDisconnected(ComponentName(app, HeadCommsBridgeService::class.java)) }
            .apply { start(); join() }
        assertFalse(f.runtime.callsRequested); assertTrue(requested.isEmpty())
        idle()
        assertEquals(listOf(false), requested)
    }

    @Test fun queuedDisconnectCannotNotifyAfterNewConfigurationSupersedesIt() {
        val f = runtime()
        val requested = mutableListOf<Boolean>()
        f.runtime.configured += { requested += f.runtime.callsRequested }
        val name = ComponentName(app, HeadCommsBridgeService::class.java)
        Thread { f.connection.onServiceDisconnected(name) }.apply { start(); join() }
        f.connection.onServiceConnected(name, f.remote.asBinder())
        f.host.configure(Bundle().apply { putBoolean("enabled", true); putBoolean("calls", true) })
        idle()
        assertEquals(listOf(true), requested)
        assertTrue(f.runtime.callsRequested)
    }

    @Test fun mainThreadReplacementDefersLossAndOnlyNotifiesTheNewConfiguration() {
        val f = runtime()
        val requested = mutableListOf<Boolean>()
        val onMain = mutableListOf<Boolean>()
        var invalidations = 0
        f.runtime.configured += {
            requested += f.runtime.callsRequested
            onMain += (Looper.myLooper() == Looper.getMainLooper())
        }
        f.runtime.pageInvalidated += { invalidations++ }
        val replacement = ReplacementBridge("main-replacement")
        f.connection.onServiceConnected(ComponentName(app, HeadCommsBridgeService::class.java), replacement)
        assertTrue("replacement synchronously revokes the old target", f.target.gate.revoked())
        assertFalse(f.runtime.owns(f.target))
        assertTrue("a main-thread replacement also defers loss observers", requested.isEmpty())
        assertEquals(0, invalidations)
        f.host.configure(messageConfiguration().apply { putBoolean("calls", true) })
        idle()
        assertEquals(listOf(true), requested)
        assertEquals(listOf(true), onMain)
        assertEquals("only the new configure invalidates the page", 1, invalidations)
        assertTrue(f.runtime.callsRequested)
        val current = HeldTarget()
        f.runtime.offer(current)
        assertTrue(f.runtime.owns(current)); assertTrue(current.published)
        assertTrue(replacement.targets.contains(current.id))
        idle()
        assertEquals(listOf(true), requested)
        assertTrue(f.runtime.owns(current))
        f.runtime.remove(current.id)
    }

    @Test fun mainThreadDisconnectWithoutANewConfigurationNotifiesExactlyOnce() {
        val f = runtime()
        f.host.configure(messageConfiguration().apply { putBoolean("calls", true) })
        idle()
        val current = HeldTarget()
        f.runtime.offer(current)
        assertTrue(f.runtime.callsRequested); assertTrue(f.runtime.owns(current))
        val requested = mutableListOf<Boolean>()
        val onMain = mutableListOf<Boolean>()
        var invalidations = 0
        f.runtime.configured += {
            requested += f.runtime.callsRequested
            onMain += (Looper.myLooper() == Looper.getMainLooper())
        }
        f.runtime.pageInvalidated += { invalidations++ }
        f.connection.onServiceDisconnected(ComponentName(app, HeadCommsBridgeService::class.java))
        assertFalse(f.runtime.callsRequested)
        assertTrue("a deferred observer must not defer target revocation", current.gate.revoked())
        assertFalse(f.runtime.owns(current))
        assertEquals(1, current.cancellations)
        assertTrue(requested.isEmpty()); assertEquals(0, invalidations)
        idle()
        assertEquals(listOf(false), requested)
        assertEquals(listOf(true), onMain)
        assertEquals(1, invalidations)
        idle()
        assertEquals("an unsuperseded disconnect is not lost or duplicated", listOf(false), requested)
        assertEquals(1, invalidations)
        assertFalse(f.runtime.owns(current))
    }

    @Test fun appCapabilityRefreshConfiguresOnceAndPreservesPendingReplyAuthorization() {
        val f = endpoint(); val results = mutableListOf<HeadReplyAuthorization>()
        f.endpoint.prepareReply(results::add)
        HeadDedicatedComms.capabilities(f.connection, HeadCommsProtocol.CAP_REPLY or HeadCommsProtocol.CAP_CALLS)
        HeadDedicatedComms.capabilities(f.connection, HeadCommsProtocol.CAP_REPLY or HeadCommsProtocol.CAP_CALLS)
        idle()
        assertEquals(1, f.host.configurations); assertTrue(f.endpoint.isValid())
        assertTrue(f.host.cancelled.isEmpty())
        ShadowBinder.setCallingUid(hostUid)
        f.host.authorization!!.completed(HeadCommsProtocol.AUTH_ALLOWED); idle()
        assertEquals(listOf(HeadReplyAuthorization.ALLOWED), results)
    }

    @Test fun appCapabilityLossCancelsOnlyAffectedConnectionAndRestoreCannotReviveTarget() {
        val lost = endpoint("lost"); val retained = endpoint("retained")
        HeadDedicatedComms.capabilities(lost.connection, 0); idle()
        assertFalse(lost.endpoint.isValid()); assertNull(HeadDedicatedComms.message(qq, "lost"))
        assertEquals(listOf("lost"), lost.host.cancelled)
        assertTrue(retained.endpoint.isValid()); assertTrue(retained.host.cancelled.isEmpty())
        HeadDedicatedComms.capabilities(lost.connection, HeadCommsProtocol.CAP_REPLY); idle()
        assertNull(HeadDedicatedComms.message(qq, "lost")); assertFalse(lost.endpoint.isValid())
        assertEquals(1, lost.host.configurations); assertEquals(listOf("lost"), lost.host.cancelled)
        HeadDedicatedComms.refresh(); idle()
        assertEquals(2, retained.host.configurations) // Explicit setting refresh still reaches hosts.
    }

    @Test fun appCapabilityLossAndRestoreBeforeMainDrainsStillRetiresTheOldEndpoint() {
        val f = endpoint()
        Thread {
            HeadDedicatedComms.capabilities(f.connection, 0)
            HeadDedicatedComms.capabilities(f.connection, HeadCommsProtocol.CAP_REPLY)
        }.apply { start(); join() }
        assertFalse(f.endpoint.isValid()); assertNull(HeadDedicatedComms.message(qq, f.token))
        assertTrue(f.host.cancelled.isEmpty()) // Native cancellation is marshalled to main.
        idle()
        assertEquals(listOf(f.token), f.host.cancelled)
        assertEquals(1, f.host.configurations)
        assertFalse(f.endpoint.isValid()); assertNull(HeadDedicatedComms.message(qq, f.token))
    }
}
