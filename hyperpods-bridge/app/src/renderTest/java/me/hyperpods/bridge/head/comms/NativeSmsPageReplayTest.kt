package me.hyperpods.bridge.head.comms

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.telephony.SubscriptionManager
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import androidx.lifecycle.Lifecycle
import com.android.mms.replay.SmsPageHost as H
import com.android.mms.transaction.n
import com.android.mms.transaction.SmsReceiverService
import com.android.mms.ui.*
import de.robv.android.xposed.XposedBridge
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowBinder
import org.robolectric.shadows.ShadowSubscriptionManager.SubscriptionInfoBuilder
import org.robolectric.shadows.ShadowTelephony.ShadowSms
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Real production hook chain; native method bodies and SMS delivery are synthetic and local. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    shadows = [HeadSecurityServiceShadow::class])
@LooperMode(LooperMode.Mode.PAUSED)
class NativeSmsPageReplayTest {
    private lateinit var app: Application
    private lateinit var context: Context
    private lateinit var runtime: NativeCommsRuntime
    private lateinit var host: IHeadCommsHost
    private val controllers = mutableListOf<ActivityController<out androidx.fragment.app.FragmentActivity>>()
    private val offers = mutableListOf<Triple<String, String, Int>>()
    private val ordinary = mutableListOf<String>()
    private val sent = mutableListOf<Intent>()
    private var accept = true
    private var pass = true
    private val source = td.a(41, x3.a("5550101"))
    private val uri = Uri.parse("content://sms/701")
    private val pkg = "com.android.mms"

    @Before fun setup() {
        H.reset(); XposedBridge.hooks.clear()
        app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.READ_PHONE_STATE)
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setIsDeviceLocked(false)
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = BuildConfig.APPLICATION_ID
            applicationInfo = ApplicationInfo().apply { packageName = BuildConfig.APPLICATION_ID; uid = 12001 }
            signingInfo = SigningInfo().also { shadowOf(it).setSignatures(arrayOf(Signature("00112233"))) }
        })
        ShadowBinder.setCallingUid(12001)
        HeadSecurityServiceShadow.security = Binder()
        ISecurityManager.Stub.expectedBinder = HeadSecurityServiceShadow.security
        ISecurityManager.Stub.service = object : ISecurityManager {
            override fun getApplicationAccessControlEnabled(packageName: String) = true
            override fun checkAccessControlPass(packageName: String, activityIntent: Intent?) = pass
        }
        context = object : ContextWrapper(app) {
            override fun getPackageName() = pkg
            override fun startService(service: Intent): ComponentName? {
                sent += Intent(service); return service.component
            }
        }
        ShadowSms.setDefaultSmsPackage(pkg)
        subscriptions()
        g5.o0.slotPresent = true; g5.o0.nextUri = uri; SmsReceiverService.rowUpdated = true
        runtime = NativeCommsRuntime(context, javaClass.classLoader!!)
        runtime.capabilities = HeadCommsProtocol.PAGE_REPLY_CAPABILITIES
        host = field(runtime, "host") as IHeadCommsHost
        (field(runtime, "connection") as ServiceConnection).onServiceConnected(ComponentName(app, HeadCommsBridgeService::class.java),
            object : IHeadCommsBridge.Stub() {
                override fun registerHost(packageName: String, host: IHeadCommsHost) = "sms-page"
                override fun available(connection: String, target: String, kind: Int, requiresUnlock: Boolean) { ordinary += target }
                override fun removed(connection: String, target: String) = Unit
                override fun unregisterHost(connection: String) = Unit
                override fun capabilities(connection: String, installedCapabilities: Int) = Unit
                override fun modernCallState(connection: String, phase: Int, reason: Int) = Unit
                override fun offerPageReply(connection: String, target: String, recipientLabel: String, simSlot: Int): Boolean {
                    offers += Triple(target, recipientLabel, simSlot); return accept
                }
            })
        configure()
        runtime.hookNotifications()
        val sender = NativeSmsAdapter(runtime)
        sender.install()
        NativeSmsPageAdapter(runtime, sender).install()
    }
    @After fun teardown() {
        host.configure(Bundle()); idle()
        controllers.asReversed().forEach { controller ->
            if (controller.get().lifecycle.currentState == Lifecycle.State.RESUMED) controller.pause()
            if (controller.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) controller.stop()
            controller.destroy()
        }
        controllers.clear(); H.reset(); XposedBridge.hooks.clear()
        RuntimeEnvironment.setFontScale(1f)
        ShadowBinder.reset(); HeadSecurityServiceShadow.resetSecurity()
    }
    private fun field(value: Any, name: String) = value.javaClass.getDeclaredField(name).let { it.isAccessible = true; it.get(value) }
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun configure(contract: Int = 1) {
        host.configure(Bundle().apply {
            putBoolean("enabled", true); putBoolean("notifications", true); putBoolean("messages_selected", true)
            putInt(HeadCommsProtocol.PAGE_REPLY_CONTRACT, contract)
        }); idle()
    }
    private fun subscriptions(second: Int = 82) {
        shadowOf(app.getSystemService(SubscriptionManager::class.java)).setActiveSubscriptionInfos(
            SubscriptionInfoBuilder.newBuilder().setId(81).setSimSlotIndex(0).buildSubscriptionInfo(),
            SubscriptionInfoBuilder.newBuilder().setId(second).setSimSlotIndex(1).buildSubscriptionInfo())
    }
    private fun publish(): Intent {
        H.call(n::class.java.declaredMethods.single { it.name == "b" }, null,
            context, null, null, "", 0, false, false, "", 0L, "", source, 0, 0, null, null, null)
        return Intent(H.notification!!.contentIntent?.let { shadowOf(it).savedIntent } ?: H.contentIntent!!)
    }
    private fun router(intent: Intent): OnResultRouterActivity {
        val controller = Robolectric.buildActivity(OnResultRouterActivity::class.java, Intent(intent))
        controllers += controller
        controller.create().start().resume().visible()
        return controller.get()
    }
    private fun list(intent: Intent = publish(), result: Int = Activity.RESULT_OK): ActivityController<PrivateConversationListActivity> {
        val router = router(intent)
        router.onActivityResult(100, result, Intent().putExtra("thread_id", 999L))
        val outbound = shadowOf(router).nextStartedActivity
            ?: Intent().setClassName(pkg, PrivateConversationListActivity::class.java.name)
        val controller = Robolectric.buildActivity(PrivateConversationListActivity::class.java, Intent(outbound))
        controllers += controller
        controller.create().start().resume().visible()
        return controller
    }
    private fun open(list: ActivityController<PrivateConversationListActivity>, route: String = "inline",
                     thread: Long = 41, privateThread: Boolean = true, multi: Boolean = false): u2? {
        val fragment = b5.k0()
        list.get().supportFragmentManager.beginTransaction().add(fragment, "list-${controllers.size}-${offers.size}").commitNow()
        val holder = b5.e(View(list.get()), b5.k0.e(fragment), b5.BugleConversation(thread, privateThread), route)
        holder.u = multi
        H.call(H.method(b5.e::class.java, "onClick", View::class.java), holder, holder.itemView)
        if (route == "inline") { idle(); return H.navigatorPage }
        if (route == "factory-only") { list.pause(); return null }
        val outbound = shadowOf(list.get()).nextStartedActivity ?: return null
        list.pause() // Only an actual matched outbound start may survive this lifecycle event.
        val controller = Robolectric.buildActivity(PrivateSingleRecipientConversationActivity::class.java, Intent(outbound))
        controllers += controller
        controller.create().start().resume().visible(); idle()
        return controller.get().page
    }
    private fun button(page: u2): Button? {
        val container = page.T ?: return null
        return (0 until container.childCount).map(container::getChildAt).filterIsInstance<Button>().singleOrNull()
    }
    private fun begin(route: String = "inline"): Pair<u2, String> {
        val page = requireNotNull(open(list(), route))
        val button = requireNotNull(button(page))
        assertTrue(page.requireView().isAttachedToWindow); assertTrue(page.requireView().isShown); assertTrue(page.isResumed)
        button.performClick()
        assertFalse(button.isEnabled)
        return page to offers.last().first
    }
    private fun queue(token: String): MutableList<Int> {
        val authorization = mutableListOf<Int>()
        host.prepareReply(token, object : IHeadCommsAuthorization.Stub() {
            override fun completed(authorizationValue: Int) { authorization += authorizationValue }
        })
        idle(); assertEquals(listOf(HeadCommsProtocol.AUTH_ALLOWED), authorization)
        val result = mutableListOf<Int>()
        host.perform(token, HeadCommsProtocol.REPLY, "synthetic reply", object : IHeadCommsResult.Stub() {
            override fun completed(outcome: Int) { result += outcome }
        })
        idle(); assertEquals(1, sent.size)
        return result
    }
    private fun enter(service: NoConfirmationSendService, intent: Intent = sent.last()) =
        H.call(H.method(NoConfirmationSendService::class.java, "onHandleIntent", Intent::class.java), service, intent)

    @Test fun actualPublishedContentAuthenticatesAndBindsBothNativeNavigationBranches() {
        for (route in listOf("inline", "activity", "fragment")) {
            val (page, token) = begin(route)
            assertTrue(host.isValid(token))
            assertEquals(offers.size, offers.map { it.first }.distinct().size)
            assertEquals(0, offers.last().third)
            assertTrue(offers.last().second.endsWith("0101"))
            assertNull(H.notification!!.extras.getString(HeadCommsProtocol.TOKEN))
            assertTrue(H.actionIntents.none { it.hasExtra("me.hyperpods.head.sms_source") })
            assertTrue(ordinary.isEmpty()); assertTrue(sent.isEmpty())
            host.cancel(token); idle()
            assertNull(button(page))
        }
    }
    @Test fun buttonPreservesNativeWeightedMessageComposerAndAttachmentAndDoesNotDuplicate() {
        val page = requireNotNull(open(list()))
        val original = page.originalGroup!!
        val params = original.layoutParams
        val button = requireNotNull(button(page))
        assertSame(button, page.T!!.getChildAt(0))
        assertSame(original, page.T!!.getChildAt(1))
        assertSame(page.attachment, page.T!!.getChildAt(2))
        assertEquals("untouched native draft", page.composer!!.text.toString())
        assertEquals(1f, (params as LinearLayout.LayoutParams).weight)
        H.call(H.method(u2::class.java, "V0", View::class.java), page, page.requireView())
        assertSame(button, button(page)); assertSame(params, original.layoutParams)
        assertTrue(button.minimumHeight >= (48 * page.resources.displayMetrics.density).toInt())
        assertFalse(button.contentDescription.isNullOrBlank())
    }
    @Test fun delayedNativeThreadInitializationWaitsForActualU0() {
        H.threadAtView = false
        H.initializeAtActivityCreated = false
        val page = requireNotNull(open(list()))
        assertNull(button(page))
        H.call(H.method(u2::class.java, "U0", Bundle::class.java), page, null)
        assertNotNull(button(page))
    }
    @Test fun initialNativeThreadLoadCanLandButBoundPageReplacementCannotCarryAuthorization() {
        val (page, token) = begin()
        queue(token)
        H.thread = x3.h(41, x3.a("5550101"))
        H.call(H.method(c0::class.java, "l3", H.longType), page, 41L)
        assertSame(H.thread, page.A0)
        assertFalse(host.isValid(token)); assertNull(button(page))
        val service = NoConfirmationSendService(); enter(service)
        assertEquals(0, service.entries)
    }
    @Test fun fourParameterContentOrFailedPublicationCannotGrantPageReply() {
        H.contentOverload = 4
        assertNull(button(requireNotNull(open(list()))))
        H.contentOverload = 5
        H.publication = { manager, id, note ->
            XposedBridge.invokeHookedWithOriginal(H.method(NotificationManager::class.java, "notify",
                String::class.java, H.intType, Notification::class.java), manager, arrayOf(null, id, note)) { _, _ ->
                throw SecurityException("synthetic failed publication")
            }
        }
        assertThrows(SecurityException::class.java) { publish() }
        H.publication = null
        assertNull(button(requireNotNull(open(list(Intent(H.contentIntent!!))))))
    }
    @Test fun successfulOrdinaryReplacementRetiresOldPrivateProvenanceButCancellationDoesNotAuthorizeAnything() {
        val old = publish()
        H.call(H.method(NotificationManager::class.java, "notify", String::class.java, H.intType, Notification::class.java),
            context.getSystemService(NotificationManager::class.java), null, 42, Notification.Builder(context, "replay").build())
        assertNull(button(requireNotNull(open(list(old)))))
        val fresh = publish()
        H.call(H.method(NotificationManager::class.java, "cancel", String::class.java, H.intType),
            context.getSystemService(NotificationManager::class.java), null, 42)
        assertTrue(offers.isEmpty())
        val page = requireNotNull(open(list(fresh)))
        requireNotNull(button(page)).performClick()
        assertEquals(1, offers.size)
    }
    @Test fun updatedPendingIntentRejectsSavedOldDeliveryAndAcceptsOnlyFreshGeneration() {
        val old = publish()
        H.messageId++
        val fresh = publish()
        assertNotEquals(old.getStringExtra("me.hyperpods.head.sms_source"), fresh.getStringExtra("me.hyperpods.head.sms_source"))
        assertNull(button(requireNotNull(open(list(old)))))
        assertNotNull(button(requireNotNull(open(list(fresh)))))
    }
    @Test fun mismatchedRealPublicationFieldsCannotEarnSourceAndNextConstructionStillWorks() {
        for (scenario in 0..3) {
            H.publishSlot = if (scenario == 0) 1 else null
            H.publishThread = if (scenario == 1) td.a(41, x3.a("5550101")) else null
            H.messageId = if (scenario == 2) 0 else 91
            H.beforePublish = if (scenario == 3) ({ it.contentIntent = null }) else null
            val delivered = publish()
            assertNull("scenario=$scenario", button(requireNotNull(open(list(delivered)))))
        }
        H.publishSlot = null; H.publishThread = null; H.messageId = 92; H.beforePublish = null
        assertNotNull(button(requireNotNull(open(list()))))
    }
    @Test fun missingWrongOrDifferentOverloadAuthenticationNeverGrantsPageEntry() {
        for (scenario in 0..4) {
            H.authRequest = scenario != 0
            H.authOverload = if (scenario == 1) 3 else 2
            H.authRequestCode = if (scenario == 2) 101 else 100
            H.authIntent = { if (scenario == 3) it.action = "wrong.action" }
            assertNull("scenario=$scenario", button(requireNotNull(open(list(result =
                if (scenario == 4) Activity.RESULT_CANCELED else Activity.RESULT_OK)))))
        }
        assertTrue(offers.isEmpty())
    }
    @Test fun wrongRowMultiSelectionWrongActualTargetAndForeignLayoutCannotCreateButton() {
        assertNull(button(requireNotNull(open(list(), thread = 99))))
        assertNull(button(requireNotNull(open(list(), privateThread = false))))
        assertNull(button(requireNotNull(open(list(), multi = true))))
        H.thread = x3.h(99, x3.a("5550101"))
        assertNull(button(requireNotNull(open(list()))))
        H.thread = x3.h(41, x3.a("5550101")); H.foreignLayout = true
        assertNull(button(requireNotNull(open(list()))))
        assertTrue(offers.isEmpty())
    }
    @Test fun factoryCreationDoesNotSurviveListPauseAndResumeCannotResurrect() {
        val list = list()
        open(list, "factory-only")
        list.resume()
        val controller = Robolectric.buildActivity(PrivateSingleRecipientConversationActivity::class.java, Intent(H.lastNavigation!!))
        controllers += controller
        controller.create().start().resume().visible(); idle()
        assertNull(button(controller.get().page))
    }
    @Test fun clickUsesCurrentNativeSimAndSubsequentSimWriteRetiresTheReply() {
        val page = requireNotNull(open(list()))
        H.call(H.method(c1::class.java, "y", H.intType, H.intType), page, 1, 0)
        requireNotNull(button(page)).performClick()
        assertEquals(1, offers.single().third)
        val token = offers.single().first
        queue(token)
        assertEquals(1, sent.single().getIntExtra(g5.o0.a, -1))
        H.nativeSlot = 0
        H.call(H.method(c1.o::class.java, "onClick", View::class.java), c1.o(page), null)
        val service = NoConfirmationSendService(); enter(service)
        assertEquals(0, service.entries); assertFalse(host.isValid(token))
    }
    @Test fun earlyReturnSimSelectionDoesNotInventAChangeButAsyncWriteDoes() {
        val (page, token) = begin()
        H.yReturnsEarly = true
        H.call(H.method(c1::class.java, "y", H.intType, H.intType), page, 1, 0)
        assertTrue(host.isValid(token)); assertEquals(0, page.f1)
        H.call(H.method(u4.h0::class.java, "f", Any::class.java), u4.h0(1, page, intArrayOf()), Any())
        assertTrue(host.isValid(token))
        H.call(H.method(u4.h0::class.java, "f", Any::class.java), u4.h0(0, page, intArrayOf()), Any())
        assertFalse(host.isValid(token)); assertNull(button(page))
    }
    @Test fun allNativeSimWritersRetireAConsumedPageWhileUnrelatedPageDoesNot() {
        for (writer in listOf("A1", "Q2", "p", "q")) {
            val (page, token) = begin()
            H.nativeSlot = 1
            when (writer) {
                "A1", "Q2" -> H.call(H.method(c1::class.java, writer), page)
                "p" -> H.call(H.method(c1.p::class.java, "onClick", View::class.java), c1.p(page), null)
                else -> H.call(H.method(c1.q::class.java, "onClick", View::class.java), c1.q(page), null)
            }
            assertFalse(writer, host.isValid(token)); assertNull(button(page))
        }
        val (_, token) = begin()
        H.call(H.method(u4.h0::class.java, "f", Any::class.java), u4.h0(0, c0(), intArrayOf()), Any())
        assertTrue(host.isValid(token))
    }
    @Test fun latePermissionSubscriptionDefaultAppAndLockChangesBlockTheActualService() {
        for (change in 0..3) {
            sent.clear()
            shadowOf(app).grantPermissions(Manifest.permission.READ_PHONE_STATE)
            subscriptions()
            ShadowSms.setDefaultSmsPackage(pkg)
            shadowOf(app.getSystemService(KeyguardManager::class.java)).setIsDeviceLocked(false)
            H.initialSlot = 1
            val (_, token) = begin()
            queue(token)
            when (change) {
                0 -> shadowOf(app).denyPermissions(Manifest.permission.READ_PHONE_STATE)
                1 -> subscriptions(83)
                2 -> ShadowSms.setDefaultSmsPackage("other.sms")
                else -> shadowOf(app.getSystemService(KeyguardManager::class.java)).setIsDeviceLocked(true)
            }
            val service = NoConfirmationSendService(); enter(service); idle()
            assertEquals("change=$change", 0, service.entries)
        }
    }
    @Test fun sameFieldsNewRecipientObjectAndRealViewDetachInvalidateBeforeServiceEntry() {
        val (page, token) = begin()
        queue(token)
        page.A0!!.c[0] = x3.a("5550101")
        val service = NoConfirmationSendService(); enter(service)
        assertEquals(0, service.entries)
        assertFalse(host.isValid(token))
        (page.requireView().parent as android.view.ViewGroup).removeView(page.requireView())
        assertFalse(page.requireView().isAttachedToWindow); assertNull(button(page))
    }
    @Test fun pagePauseStopsQueuedSendAndResumeDoesNotRestoreEntry() {
        val (page, token) = begin()
        queue(token)
        val controller = controllers.last()
        controller.pause()
        val service = NoConfirmationSendService(); enter(service)
        assertEquals(0, service.entries); assertFalse(host.isValid(token))
        controller.resume(); idle(); assertNull(button(page))
        enter(service, Intent("manual-send")); assertEquals(1, service.entries)
    }
    @Test fun unreadyPeerRejectedOfferAndConfigurationChangeLeaveNoRetryableButton() {
        accept = false
        val page = requireNotNull(open(list()))
        requireNotNull(button(page)).performClick()
        assertNull(button(page)); assertFalse(host.isValid(offers.single().first)); assertTrue(sent.isEmpty())
        accept = true
        val (fresh, token) = begin()
        runtime.capabilities = HeadCommsProtocol.CAP_REPLY or HeadCommsProtocol.CAP_DEDICATED_REPLY
        assertFalse(host.isValid(token)); assertNull(button(fresh))
        runtime.capabilities = HeadCommsProtocol.PAGE_REPLY_CAPABILITIES
        configure(0)
        assertNull(button(requireNotNull(open(list()))))
    }
    @Test fun pageSendKeepsOnlyExactPostCommitResultObserverAndNeverResends() {
        val (_, token) = begin()
        val result = queue(token)
        val service = NoConfirmationSendService().apply {
            body = java.util.function.Consumer {
                H.call(H.method(NoConfirmationSendService::class.java, "b", String::class.java, H.intType,
                    String::class.java, Boolean::class.javaPrimitiveType!!), this, "5550101", 0, "synthetic reply", false)
                H.call(g5.o0::class.java.declaredMethods.single { it.name == "b" }, null,
                    context, uri, "5550101", "synthetic reply", 123L, false, 41L, 81L)
            }
        }
        enter(service); assertEquals(1, service.entries)
        host.cancel(token); idle(); assertTrue(result.isEmpty())
        H.call(H.method(SmsReceiverService::class.java, "h", Context::class.java, Uri::class.java, H.intType),
            null, context, uri, 0)
        idle(); assertEquals(listOf(HeadCommsProtocol.CONFIRMED), result)
        enter(service); advance(7_000)
        assertEquals(1, service.entries); assertEquals(1, sent.size); assertEquals(1, result.size)
    }
    @Test fun workerTimeoutCannotCommitWhenMainTaskArrivesLate() {
        val (_, token) = begin()
        val result = queue(token)
        val service = NoConfirmationSendService()
        val failure = AtomicReference<Throwable?>()
        val finished = CountDownLatch(1)
        Thread {
            try { enter(service) } catch (error: Throwable) { failure.set(error) }
            finally { finished.countDown() }
        }.start()
        assertTrue(finished.await(3, TimeUnit.SECONDS))
        assertNull(failure.get()); assertEquals(0, service.entries)
        idle()
        assertEquals(0, service.entries); assertEquals(listOf(HeadCommsProtocol.FAILED), result)
        enter(service); assertEquals(0, service.entries)
    }
    @Test fun binderCancellationBeforeWorkerMainDecisionWinsEvenWhenItsCleanupIsQueuedLater() {
        val (_, token) = begin()
        val result = queue(token)
        val queued = CountDownLatch(1)
        val observingMain = object : Handler(Looper.getMainLooper()) {
            override fun sendMessageAtTime(message: Message, uptimeMillis: Long): Boolean {
                val accepted = super.sendMessageAtTime(message, uptimeMillis)
                if (Looper.myLooper() != Looper.getMainLooper()) queued.countDown()
                return accepted
            }
        }
        runtime.javaClass.getDeclaredField("main").apply { isAccessible = true }.set(runtime, observingMain)
        val service = NoConfirmationSendService()
        val failure = AtomicReference<Throwable?>()
        val done = CountDownLatch(1)
        Thread {
            try { enter(service) } catch (error: Throwable) { failure.set(error) }
            finally { done.countDown() }
        }.start()
        assertTrue(queued.await(2, TimeUnit.SECONDS))
        host.cancel(token)
        idle()
        assertTrue(done.await(2, TimeUnit.SECONDS)); idle()
        assertNull(failure.get())
        assertEquals(0, service.entries)
        assertEquals(listOf(HeadCommsProtocol.FAILED), result)
    }
    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(qualifiers = "zh-rCN-w393dp-h750dp-notnight-mdpi")
    fun chinesePageButtonRender() = render("zh-light", 393, 1f)
    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(qualifiers = "en-rUS-w393dp-h750dp-night-mdpi")
    fun englishPageButtonRender() = render("en-dark", 393, 1f)
    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(qualifiers = "zh-rCN-w320dp-h640dp-night-mdpi")
    fun chineseNarrowLargePageButtonRender() = render("zh-narrow-large-dark", 320, 1.8f)
    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(qualifiers = "en-rUS-w320dp-h640dp-notnight-mdpi")
    fun englishNarrowLargePageButtonRender() = render("en-narrow-large-light", 320, 1.8f)
    private fun render(name: String, width: Int, scale: Float) {
        RuntimeEnvironment.setFontScale(scale)
        val page = requireNotNull(open(list()))
        val root = page.requireView()
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, width, 600)
        val button = requireNotNull(button(page))
        assertTrue(button.height >= 48)
        assertTrue(button.right <= width)
        val layout = requireNotNull(button.layout)
        assertTrue(layout.height <= button.height - button.compoundPaddingTop - button.compoundPaddingBottom)
        repeat(layout.lineCount) { line -> assertTrue(layout.getLineMax(line) <= layout.width + 1) }
        val expected = if (name.startsWith("zh")) "点头口述回复" else "Dictate a reply"
        assertEquals(expected, button.text.toString())
        val evidence = System.getenv("HP_RENDER_EVIDENCE_DIR")
        val directory = evidence ?: "build/render-evidence/NativeSmsPageReplayTest"
        val file = java.io.File(directory, "sms-page-$name.png")
        if (evidence != null) assertFalse("Do not replace render evidence", file.exists())
        file.parentFile.mkdirs()
        val bitmap = android.graphics.Bitmap.createBitmap(width, 600, android.graphics.Bitmap.Config.ARGB_8888)
        try {
            val color = android.util.TypedValue()
            page.requireContext().theme.resolveAttribute(android.R.attr.colorBackground, color, true)
            val canvas = android.graphics.Canvas(bitmap)
            canvas.drawColor(color.data); root.draw(canvas)
            file.outputStream().use { assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
        assertTrue(button.performClick())
        assertEquals(1, offers.size); assertTrue(sent.isEmpty())
    }
}
