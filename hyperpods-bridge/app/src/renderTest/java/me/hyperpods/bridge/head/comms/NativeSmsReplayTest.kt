package me.hyperpods.bridge.head.comms

import android.Manifest
import android.app.Application
import android.app.Notification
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
import android.os.Looper
import android.telephony.SubscriptionManager
import com.android.mms.transaction.SmsReceiverService
import com.android.mms.transaction.n as SmsNotificationFactory
import com.android.mms.ui.NoConfirmationSendService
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
import org.robolectric.shadows.ShadowSubscriptionManager.SubscriptionInfoBuilder
import org.robolectric.shadows.ShadowTelephony.ShadowSms
import java.time.Duration

/** Real NativeSmsAdapter/runtime hooks; test-only host bodies never send SMS or read user data. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    shadows = [HeadSecurityServiceShadow::class])
@LooperMode(LooperMode.Mode.PAUSED)
class NativeSmsReplayTest {
    private lateinit var app: Application
    private lateinit var runtime: NativeCommsRuntime
    private lateinit var host: IHeadCommsHost
    private lateinit var smsContext: Context
    private val sentIntents = mutableListOf<Intent>()
    private var pass = true
    private val pkg = "com.android.mms"
    private val appUid = 12001
    private val messageUri = Uri.parse("content://sms/701")
    private val source = td.b(41, x3.a("5550101"))

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.READ_PHONE_STATE)
        XposedBridge.hooks.clear()
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = BuildConfig.APPLICATION_ID
            applicationInfo = ApplicationInfo().apply { packageName = BuildConfig.APPLICATION_ID; uid = appUid }
            signingInfo = SigningInfo().also { shadowOf(it).setSignatures(arrayOf(Signature("00112233"))) }
        })
        ShadowBinder.setCallingUid(appUid)
        HeadSecurityServiceShadow.security = Binder()
        ISecurityManager.Stub.expectedBinder = HeadSecurityServiceShadow.security
        ISecurityManager.Stub.service = object : ISecurityManager {
            override fun getApplicationAccessControlEnabled(packageName: String) = true
            override fun checkAccessControlPass(packageName: String, activityIntent: Intent?): Boolean {
                assertEquals(pkg, packageName); assertNull(activityIntent); return pass
            }
        }
        smsContext = object : ContextWrapper(app) {
            override fun getPackageName() = pkg
            override fun startService(service: Intent): ComponentName? {
                sentIntents += Intent(service)
                return service.component
            }
        }
        ShadowSms.setDefaultSmsPackage(pkg)
        setSubscription(81)
        g5.o0.slotPresent = true; g5.o0.nextUri = messageUri
        SmsReceiverService.rowUpdated = true
        runtime = NativeCommsRuntime(smsContext, javaClass.classLoader!!)
        runtime.capabilities = HeadCommsProtocol.CAP_REPLY or HeadCommsProtocol.CAP_DEDICATED_REPLY
        host = field(runtime, "host") as IHeadCommsHost
        val connection = field(runtime, "connection") as ServiceConnection
        connection.onServiceConnected(ComponentName(app, HeadCommsBridgeService::class.java),
            object : IHeadCommsBridge.Stub() {
                override fun registerHost(packageName: String, host: IHeadCommsHost) = "sms-replay"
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
        NativeSmsAdapter(runtime).install()
    }

    @After fun tearDown() {
        host.configure(Bundle()); idle()
        XposedBridge.hooks.clear()
        ShadowBinder.reset(); HeadSecurityServiceShadow.resetSecurity()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun field(receiver: Any, name: String): Any? = receiver.javaClass.getDeclaredField(name).let {
        it.isAccessible = true; it.get(receiver)
    }
    private fun setSubscription(id: Int) {
        shadowOf(app.getSystemService(SubscriptionManager::class.java)).setActiveSubscriptionInfos(
            SubscriptionInfoBuilder.newBuilder().setId(id).setSimSlotIndex(0).buildSubscriptionInfo())
    }
    private fun invoke(type: Class<*>, name: String, receiver: Any?, vararg args: Any?): Any? {
        val method = type.declaredMethods.single { it.name == name }
        method.isAccessible = true
        return XposedBridge.invokeHooked(method, receiver, *args)
    }
    private fun capture(thread: td.b = source, id: Long = 91): String? {
        val notification = Notification.Builder(app, "test").setContentTitle("synthetic recipient")
            .setContentText("synthetic incoming text").build()
        invoke(SmsNotificationFactory::class.java, "y", null, 42, notification, 0, thread, id)
        return notification.extras.getString(HeadCommsProtocol.TOKEN)
    }
    private fun prepare(token: String): List<Int> {
        val results = mutableListOf<Int>()
        host.prepareReply(token, object : IHeadCommsAuthorization.Stub() {
            override fun completed(authorization: Int) { results += authorization }
        })
        idle(); return results
    }
    private fun queue(token: String): MutableList<Int> {
        assertEquals(listOf(HeadCommsProtocol.AUTH_ALLOWED), prepare(token))
        val results = mutableListOf<Int>()
        host.perform(token, HeadCommsProtocol.REPLY, "synthetic dictated reply", object : IHeadCommsResult.Stub() {
            override fun completed(outcome: Int) { results += outcome }
        })
        idle(); return results
    }
    private fun enter(service: NoConfirmationSendService, intent: Intent = sentIntents.last()) {
        invoke(NoConfirmationSendService::class.java, "onHandleIntent", service, intent)
    }
    private fun insert(address: String = "5550101", method: String = "b"): Uri? =
        invoke(g5.o0::class.java, method, null, smsContext, Uri.parse("content://sms/queued"),
            address, "synthetic dictated reply", 123L, false, 41L, 81L) as? Uri
    private fun uriService(address: String = "5550101", method: String = "b") = NoConfirmationSendService().apply {
        body = java.util.function.Consumer {
            invoke(NoConfirmationSendService::class.java, "b", this, address, 0, "synthetic dictated reply", false)
            insert(address, method)
        }
    }
    private fun confirm(uri: Uri = messageUri) {
        invoke(SmsReceiverService::class.java, "h", null, smsContext, uri, 0); idle()
    }

    @Test fun capturesOnlyOriginalPublicThreadWithCurrentDefaultAndSim() {
        assertNotNull(capture())
        source.e = true; assertNull(capture()); source.e = false
        assertNull(capture(id = 0))
        source.b.c = "5550101;5550102"; assertNull(capture()); source.b.c = "5550101"
        g5.o0.slotPresent = false; assertNull(capture()); g5.o0.slotPresent = true
        ShadowSms.setDefaultSmsPackage("com.example.newsms"); assertNull(capture())
        assertTrue(sentIntents.isEmpty())
    }

    @Test fun smsHostPhonePermissionIsRequiredAtCaptureAndAgainAtWorkerEntry() {
        shadowOf(app).denyPermissions(Manifest.permission.READ_PHONE_STATE)
        assertNull(capture())
        assertTrue(sentIntents.isEmpty())
        shadowOf(app).grantPermissions(Manifest.permission.READ_PHONE_STATE)
        val token = capture()!!; val result = queue(token)
        shadowOf(app).denyPermissions(Manifest.permission.READ_PHONE_STATE)
        val service = NoConfirmationSendService(); enter(service); idle()
        assertEquals(0, service.entries)
        assertEquals(listOf(HeadCommsProtocol.FAILED), result)
        assertEquals(1, sentIntents.size)
        advance(7_000); assertEquals(1, result.size)
    }

    @Test fun nativeServiceReceivesExactOriginalTargetAndMatchingUriConfirmationOnlyOnce() {
        val token = capture()!!; val result = queue(token)
        val intent = sentIntents.single()
        assertEquals(ComponentName(pkg, NoConfirmationSendService::class.java.name), intent.component)
        assertEquals("com.android.mms.intent.action.SENDTO_NO_CONFIRMATION", intent.action)
        assertEquals("smsto:5550101", intent.data.toString())
        assertEquals(0, intent.getIntExtra(g5.o0.a, -1))
        assertEquals("synthetic dictated reply", intent.getStringExtra(Intent.EXTRA_TEXT))
        assertTrue(result.isEmpty()) // startService is not an application send confirmation.
        val service = uriService(); enter(service); enter(service)
        assertEquals(1, service.entries)
        confirm(Uri.parse("content://sms/702")); assertTrue(result.isEmpty())
        SmsReceiverService.rowUpdated = false; confirm(); assertTrue(result.isEmpty())
        SmsReceiverService.rowUpdated = true; confirm(); confirm()
        assertEquals(listOf(HeadCommsProtocol.CONFIRMED), result)
        advance(7_000); assertEquals(1, result.size); assertEquals(1, sentIntents.size)
    }

    @Test fun binderCancelBeforeWorkerEntryRevokesImmediatelyAndLeavesOrdinaryIntentUsable() {
        val token = capture()!!; val result = queue(token)
        host.cancel(token) // Main cleanup deliberately has not run.
        val service = NoConfirmationSendService(); enter(service)
        assertEquals(0, service.entries)
        idle(); assertEquals(listOf(HeadCommsProtocol.FAILED), result)
        enter(service); assertEquals(0, service.entries)
        enter(service, Intent("ordinary-app-send")); assertEquals(1, service.entries)
        advance(7_000); assertEquals(1, result.size); assertEquals(1, sentIntents.size)
    }

    @Test fun revokeConfigOrSystemPassBeforeWorkerEntryCannotCommit() {
        for (configChange in listOf(false, true)) {
            if (configChange) pass = true
            val token = capture()!!; val result = queue(token)
            if (configChange) host.configure(Bundle()) else pass = false
            val service = NoConfirmationSendService(); enter(service); idle()
            assertEquals(0, service.entries)
            assertEquals(listOf(HeadCommsProtocol.FAILED), result)
        }
    }

    @Test fun changedSimDefaultThreadOrContactExpiresBeforeNativeServiceBody() {
        for (change in 0..5) {
            source.a = 41; source.b = x3.a("5550101"); source.e = false
            setSubscription(81); ShadowSms.setDefaultSmsPackage(pkg)
            val token = capture()!!; val result = queue(token)
            when (change) {
                0 -> setSubscription(82)
                1 -> ShadowSms.setDefaultSmsPackage("com.example.newsms")
                2 -> source.a = 99
                3 -> source.b = x3.a("5550101") // Same display/address does not preserve original contact identity.
                4 -> source.e = true
                else -> source.b.c = "5550102"
            }
            val service = NoConfirmationSendService(); enter(service); idle()
            assertEquals("change=$change", 0, service.entries)
            assertEquals("change=$change", listOf(HeadCommsProtocol.FAILED), result)
        }
    }

    @Test fun postCommitCancellationPreservesExactResultObservationAndDoesNotResend() {
        val token = capture()!!; val result = queue(token)
        val service = uriService(method = "c"); enter(service)
        host.cancel(token); idle()
        assertTrue(result.isEmpty()); assertEquals(1, service.entries)
        confirm(); enter(service); advance(7_000)
        assertEquals(listOf(HeadCommsProtocol.CONFIRMED), result)
        assertEquals(1, service.entries); assertEquals(1, sentIntents.size)
    }

    @Test fun absentWorkerResultIsUnknownAndLateOwnedIntentStaysCancelled() {
        val token = capture()!!; val result = queue(token)
        advance(6_500)
        assertEquals(listOf(HeadCommsProtocol.UNKNOWN), result)
        val service = uriService(); enter(service); confirm(); advance(7_000)
        assertEquals(0, service.entries)
        assertEquals(listOf(HeadCommsProtocol.UNKNOWN), result); assertEquals(1, sentIntents.size)
    }

    @Test fun serviceAcceptanceWithoutExactUriIsSubmittedAndUnrelatedInsertionCannotConfirm() {
        val token = capture()!!; val result = queue(token)
        insert() // Outside our service invocation: cannot establish this operation's message identity.
        val service = NoConfirmationSendService(); enter(service); idle(); confirm()
        assertEquals(listOf(HeadCommsProtocol.SUBMITTED), result)
        assertEquals(1, service.entries); assertEquals(1, sentIntents.size)
    }

    @Test fun exactUriTimeoutStaysSubmittedAndNativeExceptionStaysUnknownWithoutRetry() {
        val first = queue(capture()!!)
        enter(uriService()); advance(5_000)
        assertEquals(listOf(HeadCommsProtocol.SUBMITTED), first)
        val second = queue(capture()!!)
        val service = NoConfirmationSendService().apply { body = java.util.function.Consumer { throw IllegalStateException("fixture failure") } }
        assertThrows(IllegalStateException::class.java) { enter(service) }; idle()
        assertEquals(listOf(HeadCommsProtocol.UNKNOWN), second)
        advance(7_000); assertEquals(1, second.size); assertEquals(2, sentIntents.size)
    }
}
