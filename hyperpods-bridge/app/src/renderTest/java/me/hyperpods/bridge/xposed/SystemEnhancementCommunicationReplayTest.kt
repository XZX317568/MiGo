package me.hyperpods.bridge.xposed

import android.app.Application
import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import me.hyperpods.bridge.ModuleContract
import me.hyperpods.bridge.service.SystemEnhancementPreferences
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
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowSystemClock

/** Exercise the actual worker, registered receiver, ContentObserver and Provider reply boundary. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class SystemEnhancementCommunicationReplayTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val uri get() = Uri.parse(
        "content://${ModuleContract.VENDOR_AUTHORITY}/${ModuleContract.ENHANCEMENTS_PAUSED_KEY}")
    private val worker: ExecutorService get() = SystemEnhancementGate::class.java
        .getDeclaredField("worker").apply { isAccessible = true }.get(null) as ExecutorService
    private val releases = mutableListOf<CountDownLatch>()

    private fun settle() {
        // A completed read can queue exactly one coalesced follow-up; fence both sides of main.
        repeat(3) {
            worker.submit {}.get(5, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Before fun reset() {
        settle()
        val type = SystemEnhancementGate::class.java
        fun field(name: String, value: Any?) {
            type.declaredFields.firstOrNull { it.name == name }?.apply {
                isAccessible = true
                set(null, value)
            }
        }
        field("app", null)
        field("lastRead", -1L)
        field("reading", false)
        field("readAgain", false)
        field("receiverRegistered", false)
        field("observerRegistered", false)
        @Suppress("UNCHECKED_CAST")
        (type.getDeclaredField("listeners").apply { isAccessible = true }.get(null)
            as MutableCollection<() -> Unit>).clear()
        val state = type.getDeclaredField("state").apply { isAccessible = true }.get(null) as EnhancementGateState
        state.acceptUserState(true)
        state.acceptRead(state.beginRead(), null)
        app.getSharedPreferences("hyperpods_session", 0).edit().clear().commit()
    }

    @After fun finish() {
        releases.forEach(CountDownLatch::countDown)
        settle()
    }

    data class Registration(val receiver: BroadcastReceiver, val permission: String?, val scheduler: Handler?)

    class ChannelContext(base: Context, failures: Int = 0) : ContextWrapper(base) {
        val registrations = CopyOnWriteArrayList<Registration>()
        val attempts = AtomicInteger()
        private val remainingFailures = AtomicInteger(failures)
        override fun getApplicationContext(): Context = this
        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter, permission: String?,
            scheduler: Handler?, flags: Int): Intent? {
            attempts.incrementAndGet()
            if (remainingFailures.getAndDecrement() > 0) throw SecurityException("temporary receiver failure")
            registrations += Registration(requireNotNull(receiver), permission, scheduler)
            return null
        }
        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter, permission: String?,
            scheduler: Handler?): Intent? = registerReceiver(receiver, filter, permission, scheduler, 0)
    }

    class ReplyProvider(@Volatile var paused: Boolean?) : ContentProvider() {
        val reads = AtomicInteger()
        @Volatile var beforeReturn: (Int) -> Unit = {}
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
            args: Array<out String>?, order: String?): Cursor? {
            val captured = paused
            beforeReturn(reads.incrementAndGet())
            return captured?.let { MatrixCursor(arrayOf("value")).apply { addRow(arrayOf(it.toString())) } }
        }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = error("read-only")
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = error("read-only")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) =
            error("read-only")
    }

    private fun install(provider: ReplyProvider): ReplyProvider {
        provider.attachInfo(app, ProviderInfo().apply { authority = ModuleContract.VENDOR_AUTHORITY })
        ShadowContentResolver.registerProviderInternal(ModuleContract.VENDOR_AUTHORITY, provider)
        return provider
    }

    private fun blockFirstRead(provider: ReplyProvider): Pair<CountDownLatch, CountDownLatch> {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1).also(releases::add)
        provider.beforeReturn = { index ->
            if (index == 1) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS)) { "read was not released" }
            }
        }
        return entered to release
    }

    @Test fun contentNotificationInvalidatesAnOlderColdReadBeforeAnyBroadcastArrives() {
        val provider = install(ReplyProvider(false))
        val (entered, release) = blockFirstRead(provider)
        val context = ChannelContext(app)
        val changes = mutableListOf<Boolean>()
        SystemEnhancementGate.onChanged { changes += SystemEnhancementGate.enabled() }
        SystemEnhancementGate.install(context)
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        assertFalse(SystemEnhancementGate.enabled())
        // The real preference writer notifies the real observer. The captured receiver is
        // deliberately not delivered, matching the Provider fallback's missed-broadcast case.
        provider.paused = true
        assertTrue(SystemEnhancementPreferences.setPaused(app, true))
        shadowOf(Looper.getMainLooper()).idle()
        release.countDown()
        settle()
        assertTrue("the change must produce a fresh read", provider.reads.get() >= 2)
        assertFalse("an already-obsolete unpaused reply must never open host controls", changes.contains(true))
        assertFalse(SystemEnhancementGate.enabled())
    }

    @Test fun failedReceiverRegistrationKeepsProviderFallbackAndRecoversFromTheHotPath() {
        val provider = install(ReplyProvider(false))
        val context = ChannelContext(app, failures = 1)
        SystemEnhancementGate.install(context)
        settle()
        assertTrue("known Provider state must survive a missing broadcast channel", SystemEnhancementGate.enabled())
        assertEquals(1, provider.reads.get())
        assertEquals(1, context.attempts.get())
        assertTrue(context.registrations.isEmpty())
        repeat(5) { assertTrue(SystemEnhancementGate.enabled()) }
        settle()
        assertEquals("recovery is bounded, not a registration loop", 1, context.attempts.get())
        provider.paused = true
        ShadowSystemClock.advanceBy(Duration.ofMillis(60_000))
        SystemEnhancementGate.enabled()
        settle()
        assertFalse(SystemEnhancementGate.enabled())
        assertEquals(2, context.attempts.get())
        val registration = context.registrations.single()
        assertEquals(ModuleContract.A2DP_CONTROL_PERMISSION, registration.permission)
        assertSame(Looper.getMainLooper(), registration.scheduler?.looper)
        registration.receiver.onReceive(context, Intent(ModuleContract.ENHANCEMENTS_ACTION)
            .putExtra(ModuleContract.EXTRA_PAUSED, false))
        assertTrue(SystemEnhancementGate.enabled())
    }

    @Test fun signedPauseStillWinsOverAnOlderColdProviderReply() {
        val provider = install(ReplyProvider(false))
        val (entered, release) = blockFirstRead(provider)
        val context = ChannelContext(app)
        val changes = mutableListOf<Boolean>()
        SystemEnhancementGate.onChanged { changes += SystemEnhancementGate.enabled() }
        SystemEnhancementGate.install(context)
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        context.registrations.single().receiver.onReceive(context,
            Intent(ModuleContract.ENHANCEMENTS_ACTION).putExtra(ModuleContract.EXTRA_PAUSED, true))
        release.countDown()
        settle()
        assertFalse(SystemEnhancementGate.enabled())
        assertFalse(changes.contains(true))
    }

    @Test fun malformedBroadcastCannotPauseOrResumeAndEachRealEdgeIsObserved() {
        install(ReplyProvider(false))
        val context = ChannelContext(app)
        SystemEnhancementGate.install(context)
        settle()
        val receiver = context.registrations.single().receiver
        val changes = mutableListOf<Boolean>()
        SystemEnhancementGate.onChanged { changes += SystemEnhancementGate.enabled() }
        for (intent in listOf(Intent(ModuleContract.ENHANCEMENTS_ACTION),
            Intent(ModuleContract.ENHANCEMENTS_ACTION).putExtra(ModuleContract.EXTRA_PAUSED, "true"),
            Intent("another.action").putExtra(ModuleContract.EXTRA_PAUSED, true))) {
            receiver.onReceive(context, intent)
        }
        assertTrue(changes.isEmpty())
        assertTrue(SystemEnhancementGate.enabled())
        receiver.onReceive(context, Intent(ModuleContract.ENHANCEMENTS_ACTION)
            .putExtra(ModuleContract.EXTRA_PAUSED, true))
        receiver.onReceive(context, Intent(ModuleContract.ENHANCEMENTS_ACTION)
            .putExtra(ModuleContract.EXTRA_PAUSED, false))
        assertEquals(listOf(false, true), changes)
    }

    @Test fun currentReadFailureRevokesAndNextSuccessfulReadRecoversWithoutAHostRestart() {
        val provider = install(ReplyProvider(false))
        val context = ChannelContext(app)
        SystemEnhancementGate.install(context)
        settle()
        assertTrue(SystemEnhancementGate.enabled())
        provider.paused = null
        ShadowSystemClock.advanceBy(Duration.ofMillis(60_000))
        SystemEnhancementGate.enabled()
        settle()
        assertFalse(SystemEnhancementGate.enabled())
        provider.paused = false
        ShadowSystemClock.advanceBy(Duration.ofMillis(59_999))
        SystemEnhancementGate.enabled()
        settle()
        assertEquals(2, provider.reads.get())
        ShadowSystemClock.advanceBy(Duration.ofMillis(1))
        SystemEnhancementGate.enabled()
        settle()
        assertTrue(SystemEnhancementGate.enabled())
        assertEquals(3, provider.reads.get())
        assertEquals(1, context.attempts.get())
    }
}
