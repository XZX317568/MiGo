package me.hyperpods.bridge.head.comms

import android.app.Application
import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.os.Binder
import android.os.Bundle
import android.os.Looper
import me.hyperpods.bridge.BuildConfig
import me.hyperpods.bridge.head.HeadReplyAuthorization
import me.hyperpods.bridge.head.HeadSettings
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Pauses actual registry admissions; only original application actions are fixture callbacks. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    shadows = [HeadSecurityServiceShadow::class])
@LooperMode(LooperMode.Mode.PAUSED)
class HeadCapabilityAdmissionReplayTest {
    private lateinit var app: Application
    private val qq = "com.tencent.mobileqq"
    private val appUid = 12001
    private val hostUid = 12002
    private val both = HeadCommsProtocol.CAP_CALLS or HeadCommsProtocol.CAP_REPLY
    private val pauses = mutableListOf<AdmissionPause>()
    private val workers = mutableListOf<CheckedWorker>()

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication()
        install(BuildConfig.APPLICATION_ID, appUid, signed = true)
        install(qq, hostUid)
        HeadDedicatedComms.clear()
        HeadCommunicationHub.setNotificationMonitoring(false)
        app.getSharedPreferences("head_gestures", Context.MODE_PRIVATE).edit().clear().commit()
        HeadSettings(app).update(settings())
        ShadowBinder.setCallingUid(appUid)
        HeadSecurityServiceShadow.security = Binder()
        ISecurityManager.Stub.expectedBinder = HeadSecurityServiceShadow.security
        ISecurityManager.Stub.service = object : ISecurityManager {
            override fun getApplicationAccessControlEnabled(packageName: String) = false
            override fun checkAccessControlPass(packageName: String, activityIntent: Intent?) = true
        }
        idle()
    }

    @After fun tearDown() {
        // An assertion failure must not leave an admission holding a production monitor.
        pauses.forEach { it.release.countDown() }
        var workerFailure: Throwable? = null
        workers.forEach { worker ->
            try { worker.joinChecked() } catch (failure: Throwable) {
                if (workerFailure == null) workerFailure = failure
            }
        }
        HeadDedicatedComms.clear()
        HeadCommunicationHub.setNotificationMonitoring(false)
        idle()
        ShadowBinder.reset()
        HeadSecurityServiceShadow.resetSecurity()
        workerFailure?.let { throw it }
    }

    private fun settings() = Bundle().apply {
        putBoolean("enabled", true); putBoolean("calls", true); putBoolean("notifications", true)
        putBoolean("messages_selected", true); putStringArrayList("apps", arrayListOf(qq))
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

    private class AdmissionPause {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        private val once = AtomicBoolean(false)
        fun stopOnce() {
            if (!once.compareAndSet(false, true)) return
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS)) { "Timed out releasing registry admission" }
        }
        fun awaitEntry() {
            assertTrue("Admission never reached the controlled boundary", entered.await(5, TimeUnit.SECONDS))
        }
    }

    private class CheckedWorker(name: String, action: () -> Unit) {
        val done = CountDownLatch(1)
        private val failure = AtomicReference<Throwable?>()
        val thread = Thread({
            try { action() } catch (error: Throwable) { failure.set(error) }
            finally { done.countDown() }
        }, name).apply { isDaemon = true; start() }
        fun joinChecked() {
            thread.join(5_000)
            assertFalse("Worker ${thread.name} remained alive", thread.isAlive)
            failure.get()?.let { throw AssertionError("Worker ${thread.name} failed", it) }
        }
    }

    private fun worker(name: String, action: () -> Unit) = CheckedWorker(name, action).also { workers += it }
    private fun pause() = AdmissionPause().also { pauses += it }

    /** Old code completes the transition; fixed host code blocks on the admission monitor. */
    private fun awaitBlockedOrFinished(worker: CheckedWorker) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (worker.done.count != 0L && worker.thread.state != Thread.State.BLOCKED && System.nanoTime() < deadline) {
            Thread.sleep(1)
        }
        assertTrue("Capability transition neither completed nor reached a held monitor",
            worker.done.count == 0L || worker.thread.state == Thread.State.BLOCKED)
    }

    private class PausedTargetMap(private val targetId: String, private val pause: AdmissionPause) :
        ConcurrentHashMap<String, NativeCommsRuntime.Target>() {
        override fun put(key: String, value: NativeCommsRuntime.Target): NativeCommsRuntime.Target? {
            if (key == targetId) pause.stopOnce()
            return super.put(key, value)
        }
        override fun putIfAbsent(key: String, value: NativeCommsRuntime.Target): NativeCommsRuntime.Target? {
            if (key == targetId) pause.stopOnce()
            return super.putIfAbsent(key, value)
        }
    }

    private class ActionTarget(kind: Int) : NativeCommsRuntime.Target(kind) {
        var operations = 0
        override fun valid() = true
        override fun perform(action: Int, text: String?, result: (Int) -> Unit) {
            operations++; result(HeadCommsProtocol.SUBMITTED)
        }
    }

    private data class RuntimeFixture(val runtime: NativeCommsRuntime, val host: IHeadCommsHost,
                                      val connection: ServiceConnection)

    private fun runtime(): RuntimeFixture {
        val context = object : ContextWrapper(app) { override fun getPackageName() = qq }
        val runtime = NativeCommsRuntime(context, javaClass.classLoader!!)
        runtime.capabilities = both
        val host = runtime.javaClass.getDeclaredField("host").let {
            it.isAccessible = true; it.get(runtime) as IHeadCommsHost
        }
        val connection = runtime.javaClass.getDeclaredField("connection").let {
            it.isAccessible = true; it.get(runtime) as ServiceConnection
        }
        val bridge = object : IHeadCommsBridge.Stub() {
            override fun registerHost(packageName: String, host: IHeadCommsHost) = "admission-connection"
            override fun available(connection: String, target: String, kind: Int, requiresUnlock: Boolean) = Unit
            override fun removed(connection: String, target: String) = Unit
            override fun unregisterHost(connection: String) = Unit
            override fun offerPageReply(connection: String, target: String, recipientLabel: String, simSlot: Int) = false
            override fun modernCallState(connection: String, phase: Int, reason: Int) = Unit
            override fun capabilities(connection: String, installedCapabilities: Int) = Unit
        }
        connection.onServiceConnected(ComponentName(app, HeadCommsBridgeService::class.java), bridge)
        host.configure(settings())
        idle()
        return RuntimeFixture(runtime, host, connection)
    }

    private fun perform(fixture: RuntimeFixture, target: ActionTarget): List<Int> {
        if (target.kind == HeadCommsProtocol.MESSAGE) {
            fixture.host.prepareReply(target.id, object : IHeadCommsAuthorization.Stub() {
                override fun completed(authorization: Int) = Unit
            })
            idle()
        }
        val results = mutableListOf<Int>()
        fixture.host.perform(target.id,
            if (target.kind == HeadCommsProtocol.CALL) HeadCommsProtocol.ACCEPT else HeadCommsProtocol.REPLY,
            if (target.kind == HeadCommsProtocol.MESSAGE) "fixture reply" else null,
            object : IHeadCommsResult.Stub() {
                override fun completed(outcome: Int) { results += outcome }
            })
        idle()
        return results
    }

    private fun assertHostAdmissionIsRetiredByCapabilityLoss(capture: Boolean) {
        val fixture = runtime()
        val stale = ActionTarget(if (capture) HeadCommsProtocol.MESSAGE else HeadCommsProtocol.CALL)
        val pause = pause()
        fixture.runtime.javaClass.getDeclaredField("targets").apply { isAccessible = true }
            .set(fixture.runtime, PausedTargetMap(stale.id, pause))
        val notification = Notification.Builder(app, "test").setContentText("fixture").build()
        val admission = worker(if (capture) "capture-admission" else "offer-admission") {
            if (capture) fixture.runtime.capture(notification, stale) else fixture.runtime.offer(stale)
        }
        pause.awaitEntry()
        val transition = worker("host-capability-loss-and-restore") {
            fixture.runtime.capabilities = 0
            fixture.runtime.capabilities = both
        }
        try { awaitBlockedOrFinished(transition) } finally { pause.release.countDown() }
        admission.joinChecked(); transition.joinChecked(); idle()

        assertFalse("An admission checked before capability loss must stay retired after restoration", fixture.runtime.owns(stale))
        assertEquals(listOf(HeadCommsProtocol.FAILED), perform(fixture, stale))
        assertEquals(0, stale.operations)

        val fresh = ActionTarget(stale.kind)
        if (capture) fixture.runtime.capture(Notification.Builder(app, "test").build(), fresh)
        else fixture.runtime.offer(fresh)
        assertTrue("Fresh post-restoration work must be accepted", fixture.runtime.owns(fresh))
        assertEquals(listOf(HeadCommsProtocol.SUBMITTED), perform(fixture, fresh))
        assertEquals(1, fresh.operations)
    }

    @Test fun offerOverlappingCapabilityLossCannotBecomeLiveWhenCapabilityReturns() {
        assertHostAdmissionIsRetiredByCapabilityLoss(capture = false)
    }

    @Test fun captureOverlappingCapabilityLossCannotAuthorizeOrSendAfterRestoration() {
        assertHostAdmissionIsRetiredByCapabilityLoss(capture = true)
    }

    @Test fun queuedConfigurationCannotReenableAdmissionsAfterConnectionDeath() {
        val fixture = runtime()
        fixture.host.configure(settings()) // Settings application remains queued on host main.
        fixture.connection.onServiceDisconnected(ComponentName(app, HeadCommsBridgeService::class.java))
        idle()
        assertFalse(fixture.runtime.callsEnabled)
        assertFalse(fixture.runtime.messagesEnabled)
        val stale = ActionTarget(HeadCommsProtocol.CALL)
        fixture.runtime.offer(stale)
        assertFalse("A queued old connection configuration must not reopen admission", fixture.runtime.owns(stale))
        assertEquals(listOf(HeadCommsProtocol.FAILED), perform(fixture, stale))
        assertEquals(0, stale.operations)
    }

    private class RemoteHost : IHeadCommsHost.Stub() {
        var sends = 0
        override fun configure(settings: Bundle) = Unit
        override fun isValid(target: String) = true
        override fun cancel(target: String) = Unit
        override fun prepareReply(target: String, result: IHeadCommsAuthorization) {
            result.completed(HeadCommsProtocol.AUTH_ALLOWED)
        }
        override fun perform(target: String, action: Int, text: String?, result: IHeadCommsResult) {
            sends++; result.completed(HeadCommsProtocol.SUBMITTED)
        }
    }

    /** The old endpoint checked its capability before reading apps; the fixed registry rechecks generation. */
    private class PausedSettingsContext(base: Context, private val pause: AdmissionPause) : ContextWrapper(base) {
        val armed = AtomicBoolean(false)
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val actual = super.getSharedPreferences(name, mode)
            if (name != "head_gestures") return actual
            return object : SharedPreferences by actual {
                override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? {
                    val result = actual.getStringSet(key, defValues)
                    if (key == "apps" && armed.compareAndSet(true, false)) pause.stopOnce()
                    return result
                }
            }
        }
    }

    @Test fun availableOverlappingCapabilityLossRejectsItsOldGenerationAndAcceptsAFreshTarget() {
        val pause = pause()
        val context = PausedSettingsContext(app, pause)
        val host = RemoteHost()
        val connection = HeadDedicatedComms.register(context, qq, host)
        HeadDedicatedComms.capabilities(connection, HeadCommsProtocol.CAP_REPLY)
        idle()
        context.armed.set(true)
        val admission = worker("app-available-admission") {
            HeadDedicatedComms.available(connection, "old-admission", HeadCommsProtocol.MESSAGE, false)
        }
        pause.awaitEntry()
        val transition = worker("app-capability-loss-and-restore") {
            HeadDedicatedComms.capabilities(connection, 0)
            HeadDedicatedComms.capabilities(connection, HeadCommsProtocol.CAP_REPLY)
        }
        try { awaitBlockedOrFinished(transition) } finally { pause.release.countDown() }
        admission.joinChecked(); transition.joinChecked(); idle()

        assertNull("An endpoint checked before capability loss must not reappear after restoration",
            HeadDedicatedComms.message(qq, "old-admission"))
        assertEquals(0, host.sends)
        HeadDedicatedComms.available(connection, "fresh-admission", HeadCommsProtocol.MESSAGE, false)
        val fresh = HeadDedicatedComms.message(qq, "fresh-admission")
        assertNotNull("A genuinely fresh endpoint must still be admitted", fresh)
        ShadowBinder.setCallingUid(hostUid)
        val authorizations = mutableListOf<HeadReplyAuthorization>()
        fresh!!.prepareReply(authorizations::add)
        idle()
        assertEquals(listOf(HeadReplyAuthorization.ALLOWED), authorizations)
        val outcomes = mutableListOf<HeadActionOutcome>()
        fresh.perform(HeadTargetAction.REPLY, "fixture reply", outcomes::add)
        idle()
        assertEquals(listOf(HeadActionOutcome.SUBMITTED), outcomes)
        assertEquals(1, host.sends)
    }

    @Test fun availableCheckedOnADisconnectedConnectionCannotEnterTheRegistry() {
        val pause = pause()
        val context = PausedSettingsContext(app, pause)
        val host = RemoteHost()
        val oldConnection = HeadDedicatedComms.register(context, qq, host)
        HeadDedicatedComms.capabilities(oldConnection, HeadCommsProtocol.CAP_REPLY)
        idle()
        context.armed.set(true)
        val admission = worker("app-disconnected-admission") {
            HeadDedicatedComms.available(oldConnection, "old-connection-target", HeadCommsProtocol.MESSAGE, false)
        }
        pause.awaitEntry()
        // The paused external settings read holds no registry lock in the production repair.
        HeadDedicatedComms.disconnect(oldConnection)
        pause.release.countDown()
        admission.joinChecked(); idle()
        assertNull("A disconnected connection must not leave a ghost reply endpoint",
            HeadDedicatedComms.message(qq, "old-connection-target"))
        assertEquals(0, host.sends)

        val replacement = HeadDedicatedComms.register(context, qq, RemoteHost())
        HeadDedicatedComms.capabilities(replacement, HeadCommsProtocol.CAP_REPLY)
        HeadDedicatedComms.available(replacement, "new-connection-target", HeadCommsProtocol.MESSAGE, false)
        val fresh = HeadDedicatedComms.message(qq, "new-connection-target")
        assertNotNull(fresh)
        assertTrue(fresh!!.isValid())
    }
}
