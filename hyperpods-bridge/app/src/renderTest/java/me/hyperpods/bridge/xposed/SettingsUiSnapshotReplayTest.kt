package me.hyperpods.bridge.xposed

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.preference.CheckBoxPreference
import de.robv.android.xposed.XposedBridge
import me.hyperpods.bridge.IAirPodsCallback
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.ListeningModePresentation
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.R
import me.hyperpods.bridge.ui.IosSegmented
import me.hyperpods.bridge.ui.IosAdaptiveStrengthControl
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.RuntimeEnvironment

/** Exercise the actual Settings consumer and native strength adapter, not their source text. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class SettingsUiSnapshotReplayTest {
    private val controller = Robolectric.buildActivity(Activity::class.java)
    private lateinit var activity: Activity
    private lateinit var host: Host
    private lateinit var services: RecordingBinding
    private val api = Api()
    private val timers = ArrayDeque<Runnable>()
    private val workers = ArrayDeque<Runnable>()
    private val deliveries = ArrayDeque<Runnable>()
    private val reader = NativeUiSnapshotReader({ task, _ -> timers.add(task) },
        { workers.add(it) }, { deliveries.add(it) })
    private class RecordingBinding(base: Context) : ContextWrapper(base) {
        var binds = 0
        var unbinds = 0
        val registrations = java.util.Collections.newSetFromMap(
            java.util.IdentityHashMap<ServiceConnection, Boolean>())
        override fun startForegroundService(intent: Intent): ComponentName? = intent.component
        override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int): Boolean {
            binds++; registrations.add(connection); return true
        }
        override fun unbindService(connection: ServiceConnection) {
            unbinds++; assertTrue("only registered connections are unbound", registrations.remove(connection))
        }
    }
    class Host(val mActivity: Activity, val mAncOff: View = View(mActivity),
        val mAncOn: View? = null, val mAncTransparent: View? = null) {
        val mAddress = "00:11:22:33:44:55"
        val row = if (mAncOff.parent is LinearLayout) mAncOff.parent as LinearLayout
            else LinearLayout(mActivity).apply { addView(mAncOff) }
    }

    private fun set(name: String, value: Any?) = SettingsInjector::class.java.getDeclaredField(name).let {
        it.isAccessible = true; it.set(SettingsInjector, value)
    }
    private fun get(name: String): Any? = SettingsInjector::class.java.getDeclaredField(name).let {
        it.isAccessible = true; it.get(SettingsInjector)
    }
    private fun invoke(name: String) = SettingsInjector::class.java.getDeclaredMethod(name).let {
        it.isAccessible = true; it.invoke(SettingsInjector)
    }
    private fun awaitServiceWork() {
        // Binding posts the initial host report to main; include that job before the barrier.
        shadowOf(Looper.getMainLooper()).idle()
        (get("serviceWorker") as java.util.concurrent.ExecutorService).submit {}.get(5,
            java.util.concurrent.TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
    }
    private fun awaitModeWork() {
        (get("modeWriteExecutor") as java.util.concurrent.ExecutorService).submit {}.get(5,
            java.util.concurrent.TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
    }
    private fun connect(value: Api, await: Boolean = true) {
        (get("connection") as ServiceConnection).onServiceConnected(null, value.asBinder())
        if (await) awaitServiceWork()
    }
    private fun begin() = timers.removeFirst().run()
    private fun work() = Thread(workers.removeFirst(), "settings-snapshot-test").apply {
        start(); join(5_000); check(!isAlive)
    }
    private fun deliver() { while (deliveries.isNotEmpty()) deliveries.removeFirst().run(); shadowOf(Looper.getMainLooper()).idle() }
    private fun cycle() { begin(); work(); deliver() }
    private fun request() = (get("snapshotSubscription") as NativeUiSnapshotReader.Subscription).request()

    @Before fun setUp() {
        activity = controller.setup().get()
        ModuleStrings.resetForTest()
        SystemEnhancementGateFixture.enable(activity)
        SupportLeaseFixture.resetHost()
        // Reset the host-process subscription after SystemEnhancementGate's fixture reset.
        DeviceSupport::class.java.getDeclaredField("installed").apply { isAccessible = true }
            .setBoolean(DeviceSupport, false)
        DeviceSupport::class.java.getDeclaredField("lastActive").apply { isAccessible = true }
            .set(DeviceSupport, null)
        activity.intent = android.content.Intent().putExtra("address", "00:11:22:33:44:55")
        SettingsInjector.trackPageActivity(activity)
        set("snapshotReader", reader)
        services = RecordingBinding(activity.applicationContext)
        call("ensureService", services)
        SupportLeaseFixture.grant("00:11:22:33:44:55", session = 1)
        host = Host(activity)
        activity.setContentView(host.row)
        set("lastControllerRef", java.lang.ref.WeakReference(host))
        connect(api)
        cycle()
    }
    @After fun tearDown() {
        SettingsInjector.releasePageForActivity(activity)
        awaitServiceWork()
        set("snapshotReader", NativeUiSnapshotReader.shared)
        RuntimeEnvironment.setFontScale(1f)
        controller.close()
        ModuleStrings.resetForTest()
        resetActivityHooks()
    }

    private fun call(name: String, vararg args: Any?): Any? =
        SettingsInjector::class.java.declaredMethods.single { it.name == name }.let {
            it.isAccessible = true; it.invoke(SettingsInjector, *args)
        }

    private fun resetActivityHooks() {
        XposedBridge.hooks.clear()
        val registrations = HookRegistration::class.java.getDeclaredField("registrations")
            .apply { isAccessible = true }.get(HookRegistration)
        val installed = SuccessfulRegistration::class.java.getDeclaredField("installed")
            .apply { isAccessible = true }.get(registrations) as MutableSet<*>
        installed.clear()
    }

    private fun pauseThroughInstalledActivityHook() {
        resetActivityHooks()
        call("hookActivityLifecycle", Activity::class.java.classLoader)
        val method = Activity::class.java.getDeclaredMethod("onPause")
        assertTrue("production pause hook is installed", XposedBridge.hooks.containsKey(method))
        XposedBridge.invokeHookedWithOriginal(method, activity, emptyArray()) { _, _ -> null }
    }

    private fun drainSnapshotWork() {
        var cycles = 0
        while (timers.isNotEmpty() || workers.isNotEmpty() || deliveries.isNotEmpty()) {
            check(cycles++ < 20) { "unexpected continuous snapshot loop" }
            while (timers.isNotEmpty()) begin()
            while (workers.isNotEmpty()) work()
            deliver()
        }
    }

    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    private fun clickListener(view: View): View.OnClickListener {
        val info = View::class.java.getDeclaredField("mListenerInfo").apply { isAccessible = true }.get(view)
        return info.javaClass.getDeclaredField("mOnClickListener").apply { isAccessible = true }
            .get(info) as View.OnClickListener
    }

    /** Use the production controller injector, including its original host listeners and shared row. */
    private fun nativePage(onHostClick: () -> Unit = {}): LinearLayout {
        invoke("withdrawAdaptive")
        activity.setTheme(R.style.Theme_HyperPodsBridge)
        val outer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val native = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        fun cell(label: Int) = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(android.widget.ImageView(activity))
            addView(TextView(activity).apply { setText(label) })
            setOnClickListener { onHostClick() }
            native.addView(this, LinearLayout.LayoutParams(0, 80, 1f))
        }
        val off = cell(R.string.mode_off)
        val on = cell(R.string.mode_anc)
        val transparent = cell(R.string.mode_transparency)
        outer.addView(native)
        activity.setContentView(outer)
        host = Host(activity, off, on, transparent)
        set("lastControllerRef", java.lang.ref.WeakReference(host))
        invoke("refreshCurrentPage")
        layoutNative(outer)
        assertNotNull(native.findViewWithTag<View>(get("ADAPTIVE_TAG")))
        assertEquals(1, descendants(outer).filterIsInstance<IosSegmented>().size)
        return outer
    }

    private fun layoutNative(root: View) {
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500))
        root.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        root.layout(0, 0, 400, root.measuredHeight)
    }

    private fun strengthWriter(): java.util.concurrent.ExecutorService =
        IosAdaptiveStrengthControl::class.java.getDeclaredField("WRITER").apply { isAccessible = true }
            .get(null) as java.util.concurrent.ExecutorService

    private fun drag(editor: IosAdaptiveStrengthControl, targetFraction: Float = .85f) {
        assertTrue("real native editor is visible", editor.isShown && editor.width > 0 && editor.height > 0)
        val down = SystemClock.uptimeMillis()
        for ((action, fraction) in listOf(android.view.MotionEvent.ACTION_DOWN to .5f,
            android.view.MotionEvent.ACTION_MOVE to targetFraction, android.view.MotionEvent.ACTION_UP to targetFraction)) {
            val event = android.view.MotionEvent.obtain(down, down + action, action,
                editor.width * fraction, editor.height / 2f, 0)
            try { assertTrue(editor.onTouchEvent(event)) } finally { event.recycle() }
        }
    }

    /**
     * 有界等待：让后台的 mode 写入真正落到 `Api.modeWrites` 里，再做断言。
     *
     * 生产把写入交给单线程 `SettingsInjector.modeWriteExecutor`（SettingsInjector.kt:915-917，
     * 派发点在 `:969`），`onModeClicked` 里只有 `paintFirst` 是同步的，所以点击一返回时
     * 写入通常还在队列里；此前这两处断言紧接着点击执行，读到的是空表。
     *
     * **这是真实时间轮询的启发式栅栏，不是 happens-before 保证**：它只保证在 [timeoutMs]
     * 内观察到至少 [expected] 次写入，不保证写入已全部结束。超时立即 `fail` 并打印现场
     * （waitedMs / modeWrites / selectionSeq / authorized / 最近派发 token），绝不静默跳过。
     * 等待只放在具体用例的断言处，不进 `@Before`，也不改动任何期望值。
     */
    private fun awaitModeWrites(expected: Int, timeoutMs: Long = 2_000) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        var waitedMs = 0L
        while (api.modeWrites.size < expected) {
            if (System.nanoTime() >= deadline) {
                fail(
                    "mode write did not land within ${timeoutMs}ms: waitedMs=$waitedMs, " +
                        "modeWrites=${api.modeWrites}, selectionSeq=${get("selectionSeq")}, " +
                        "authorized=${call("authorized", host)}, " +
                        "lastDispatchedModeToken=${get("lastDispatchedModeToken")}"
                )
            }
            Thread.sleep(MODE_WRITE_POLL_MS)
            waitedMs += MODE_WRITE_POLL_MS
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun clearingSupportRestoresNativeModesAndOldClicksStayInertAfterReactivation() {
        var hostClicks = 0
        val outer = nativePage { hostClicks++ }
        val native = host.row
        val off = host.mAncOff
        val oldClick = clickListener(off)
        val oldAdaptive = native.findViewWithTag<View>(get("ADAPTIVE_TAG"))!!
        val oldRow = descendants(outer).filterIsInstance<IosSegmented>().single()
        val oldWidgetClick = descendants(oldRow).single {
            it.contentDescription?.toString() == activity.getString(R.string.mode_anc)
        }
        setEnhancementPaused(true)
        oldClick.onClick(off)
        assertTrue("revoked native clicks must not reach free transport", api.modeWrites.isEmpty())
        assertEquals(-1, (get("adaptiveStrength") as NativeAdaptiveStrength).write(70))
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(oldAdaptive.parent)
        assertNull(native.findViewWithTag<View>(get("ADAPTIVE_TAG")))
        assertTrue(descendants(outer).none { it is IosSegmented })
        off.performClick()
        assertEquals("original host action is restored", 1, hostClicks)
        call("equalizeWeights", native)
        assertTrue("a late layout cannot remount enhanced UI", descendants(outer).none { it is IosSegmented })
        setEnhancementPaused(false)
        layoutNative(outer)
        assertNotSame(oldAdaptive, native.findViewWithTag<View>(get("ADAPTIVE_TAG")))
        oldClick.onClick(off)
        oldAdaptive.performClick()
        oldWidgetClick.performClick()
        assertTrue("reopening access must not reactivate captured callbacks", api.modeWrites.isEmpty())
        off.performClick()
        awaitModeWrites(expected = 1)
        assertEquals(listOf(NoiseMode.OFF), api.modeWrites)
        assertEquals(1, hostClicks)
    }

    @Test fun nativeDragUsesTheBackgroundTransportAndRevokedQueuedDragNeverReturns() {
        val outer = nativePage()
        val firstEditor = descendants(outer).filterIsInstance<IosAdaptiveStrengthControl>().single()
        drag(firstEditor)
        strengthWriter().submit {}.get(5, java.util.concurrent.TimeUnit.SECONDS)
        assertTrue("actual Settings drag must reach AIDL", api.writes.isNotEmpty())
        assertTrue("drag transport remains off the UI thread", api.strengthWriteOnMain.none { it })
        val written = api.writes.toList()

        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val blocked = strengthWriter().submit {
            entered.countDown()
            check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
        }
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        try {
            // The first release now correctly remains at the upper end. Make a new
            // leftward edit so the revocation fixture owns actual unsent work.
            drag(firstEditor, .15f)
            assertNotNull("the old editor really has unsent work",
                IosAdaptiveStrengthControl::class.java.getDeclaredField("writeLatest")
                    .apply { isAccessible = true }.get(firstEditor))
            // No main queue drain between the two values: the revoke edge must still withdraw.
            setEnhancementPaused(true)
            setEnhancementPaused(false)
            layoutNative(outer)
        } finally {
            release.countDown()
            blocked.get(5, java.util.concurrent.TimeUnit.SECONDS)
        }
        strengthWriter().submit {}.get(5, java.util.concurrent.TimeUnit.SECONDS)
        assertEquals("old pending drag is cancelled permanently", written, api.writes)
        val nextEditor = descendants(outer).filterIsInstance<IosAdaptiveStrengthControl>().single()
        assertNotSame(firstEditor, nextEditor)
        drag(nextEditor)
        strengthWriter().submit {}.get(5, java.util.concurrent.TimeUnit.SECONDS)
        assertTrue("newly opened native controls work", api.writes.size > written.size)
    }

    /** Hold the actual serial mode writer; the real native click must enqueue accepted work. */
    private fun queuedNativeMode(changeOwnership: () -> Unit) {
        nativePage()
        val executor = get("modeWriteExecutor") as java.util.concurrent.ExecutorService
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val blocked = executor.submit {
            entered.countDown()
            check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
        }
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        try {
            val oldToken = get("lastDispatchedModeToken")
            requireNotNull(host.mAncOn).performClick()
            assertNotEquals("the production click actually accepted a queued command",
                oldToken, get("lastDispatchedModeToken"))
            assertTrue(api.modeRequests.isEmpty())
            changeOwnership()
        } finally {
            release.countDown()
            blocked.get(5, java.util.concurrent.TimeUnit.SECONDS)
        }
        awaitModeWork()
        assertTrue("retired work must not even call the scoped Binder write", api.modeRequests.isEmpty())
        assertTrue(api.modeWrites.isEmpty())
    }

    @Test fun closingThePageDropsAnAlreadyQueuedNativeModeBeforeBinder() {
        queuedNativeMode { SettingsInjector.releasePageForActivity(activity) }
    }

    @Test fun pauseAndResumeCannotReviveAnAlreadyQueuedNativeMode() {
        queuedNativeMode {
            pauseThroughInstalledActivityHook()
            SettingsInjector.trackPageActivity(activity)
            drainSnapshotWork()
            nativePage()
        }
        requireNotNull(host.mAncOn).performClick()
        awaitModeWork()
        assertEquals("a freshly authorized click still works", listOf(NoiseMode.NOISE_CANCELLATION), api.modeWrites)
    }

    @Test fun disconnectDropsAnAlreadyQueuedNativeModeBeforeBinder() {
        queuedNativeMode {
            api.liveConnected = false
            api.push(false)
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun changingTheSameAddressSessionDropsAnAlreadyQueuedNativeMode() {
        queuedNativeMode {
            api.state = state(session = 2)
            val now = SystemClock.elapsedRealtime()
            val publisher = requireNotNull(DeviceSupport.lease()).publisher + 1
            // Unlike the direct registry fixture, the signed-channel receiver also notifies page owners.
            activity.sendBroadcast(Intent(me.hyperpods.bridge.protocol.DeviceSupportChannel.ACTION)
                .putExtra("address", "00:11:22:33:44:55").putExtra("model", "A3049")
                .putExtra("session", 2L).putExtra("active", true)
                .putExtra("publisher", publisher).putExtra("sequence", 1L)
                .putExtra("sent", now).putExtra("lease_at", now),
                me.hyperpods.bridge.protocol.DeviceSupportChannel.PERMISSION)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("the production receiver delivered the replacement support lease", 2L,
                DeviceSupport.lease()?.session)
            request(); drainSnapshotWork()
            nativePage()
        }
        requireNotNull(host.mAncOn).performClick()
        awaitModeWork()
        assertEquals(listOf(NoiseMode.NOISE_CANCELLATION), api.modeWrites)
    }

    @Test fun replacingTheBinderDropsTheOldQueuedNativeMode() {
        val replacement = Api()
        queuedNativeMode {
            connect(replacement)
            drainSnapshotWork()
            nativePage()
        }
        assertTrue("an old command cannot migrate to the replacement Binder", replacement.modeRequests.isEmpty())
        requireNotNull(host.mAncOn).performClick()
        awaitModeWork()
        assertEquals(listOf(NoiseMode.NOISE_CANCELLATION), replacement.modeWrites)
    }

    @Test fun aPageClosedDuringTheConnectionGetterStillCannotWrite() {
        nativePage()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        api.connectedEntered = entered
        api.connectedRelease = release
        try {
            requireNotNull(host.mAncOn).performClick()
            assertTrue("the background preflight entered the real Binder getter",
                entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            SettingsInjector.releasePageForActivity(activity)
        } finally {
            release.countDown()
        }
        awaitModeWork()
        assertTrue("ownership is checked again after a blocking getter", api.modeRequests.isEmpty())
    }

    @Test fun onlyConfirmedFalseHidesOffAndAllPaintReadsStayLocalOnMain() {
        for (allowed in listOf(false, true, null)) {
            api.state = state(allowed)
            request(); cycle()
            repeat(100) {
                invoke("syncOffModeAvailability")
                SettingsInjector.currentDisplayNoiseMode()
            }
            assertEquals(if (allowed == false) View.GONE else View.VISIBLE, host.mAncOff.visibility)
        }
        api.state = state(false)
        request(); cycle()
        assertEquals(View.GONE, host.mAncOff.visibility)
        api.push(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("disconnect immediately revokes cached false", View.VISIBLE, host.mAncOff.visibility)
        assertNull(SettingsInjector.currentDisplayNoiseMode())
        assertEquals(0, api.getterReads)
        assertTrue(api.captures > 0)
    }

    @Test fun aSlowSubscriptionLeavesMainResponsiveAndCannotOwnAReleasedSurface() {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val replacement = Api().apply { registrationEntered = entered; registrationRelease = release }
        connect(replacement, await = false)
        try {
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            var responded = false
            Handler(Looper.getMainLooper()).post { responded = true }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(responded)
            SettingsInjector.releasePageForActivity(activity)
        } finally { release.countDown() }
        awaitServiceWork()
        assertNull(replacement.callback)
        assertFalse(get("stateCallbackRegistered") as Boolean)
        assertTrue(replacement.serviceCallsOnMain.isEmpty())
        assertFalse(replacement.surfaceStates.contains(true))
    }

    @Test fun hostReportAcknowledgementCannotAdvanceANewerBindingAndFalseCanRetry() {
        awaitServiceWork()
        set("lastHostWiringReportAt", 0L)
        set("lastHostWiringReportedOk", null)
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        api.reportEntered = entered
        api.reportRelease = release
        api.reportStored = true
        call("reportHostWiringToService", activity, true)
        val replacement = Api()
        try {
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            connect(replacement, await = false)
        } finally { release.countDown() }
        awaitServiceWork()
        assertEquals(0L, get("lastHostWiringReportAt"))
        assertNull(get("lastHostWiringReportedOk"))
        val before = replacement.reports
        call("reportHostWiringToService", activity, true)
        awaitServiceWork()
        assertEquals(before + 1, replacement.reports)
        assertEquals(0L, get("lastHostWiringReportAt"))
        replacement.reportStored = true
        call("reportHostWiringToService", activity, true)
        awaitServiceWork()
        assertTrue((get("lastHostWiringReportAt") as Long) > 0)
        assertTrue(api.serviceCallsOnMain.isEmpty())
        assertTrue(replacement.serviceCallsOnMain.isEmpty())
    }

    @Test fun oldBindingCallbacksCannotInvalidateTheReplacementOrItsMode() {
        val old = api.callback!!
        val replacement = Api().apply { state = state(mode = NoiseMode.NOISE_CANCELLATION) }
        connect(replacement); cycle()
        old.onStateChanged(false, -1, -1, -1, -1, false, false, "old", "old")
        old.onLinkState(2)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(NoiseMode.NOISE_CANCELLATION, SettingsInjector.currentDisplayNoiseMode())
        assertTrue(timers.isEmpty())
    }

    @Test fun terminalServiceBindingEventsUnbindAndRejectCallbacksFromTheRetiredRegistration() {
        val old = get("connection") as ServiceConnection
        old.onBindingDied(null)
        assertNull(get("control"))
        assertNull(SettingsInjector.currentDisplayNoiseMode())
        assertEquals(1, services.unbinds)
        assertTrue(services.registrations.isEmpty())
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500))
        assertEquals(2, services.binds)
        val replacement = Api().apply { state = state(mode = NoiseMode.NOISE_CANCELLATION) }
        connect(replacement)
        drainSnapshotWork()
        old.onServiceConnected(null, api.asBinder())
        old.onBindingDied(null)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(1500))
        assertSame(replacement, get("control"))
        assertEquals(NoiseMode.NOISE_CANCELLATION, SettingsInjector.currentDisplayNoiseMode())
        assertEquals(2, services.binds)
        assertEquals(1, services.unbinds)
    }

    @Test fun nullBindingsHaveABoundedRetryAndLeavingThePageKeepsThemReleased() {
        repeat(3) { index ->
            (get("connection") as ServiceConnection).onNullBinding(null)
            assertNull(get("control"))
            assertTrue(services.registrations.isEmpty())
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500L * (index + 1)))
        }
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(10))
        assertEquals(3, services.binds)
        assertEquals(3, services.unbinds)
        assertTrue(services.registrations.isEmpty())
        SettingsInjector.releasePageForActivity(activity)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(5))
        assertEquals(3, services.binds)
    }

    @Test fun ordinaryFrameworkReconnectKeepsItsRegistrationAndCancelsTheRetry() {
        val registration = get("connection") as ServiceConnection
        registration.onServiceDisconnected(null)
        assertEquals(0, services.unbinds)
        val replacement = Api()
        registration.onServiceConnected(null, replacement.asBinder())
        drainSnapshotWork()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(1500))
        assertSame(replacement, get("control"))
        assertEquals(1, services.binds)
        assertEquals(0, services.unbinds)
    }

    @Test fun ordinaryDisconnectWithoutFrameworkRecoveryUnbindsBeforeRetrying() {
        (get("connection") as ServiceConnection).onServiceDisconnected(null)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500))
        assertEquals(2, services.binds)
        assertEquals(1, services.unbinds)
        assertEquals(1, services.registrations.size)
    }

    @Test fun theActualPauseHookRevokesQueuedCapturesAndResumeReadsTheCurrentMode() {
        request(); begin(); work()
        val beforePause = api.captures
        pauseThroughInstalledActivityHook()
        deliver()
        assertNull("a pre-pause result cannot refill the hidden page", SettingsInjector.currentDisplayNoiseMode())
        api.state = state(mode = NoiseMode.NOISE_CANCELLATION)
        repeat(10) { api.push(true); drainSnapshotWork() }
        assertEquals("hidden callbacks do not initiate complete Binder captures", beforePause, api.captures)
        SettingsInjector.trackPageActivity(activity)
        drainSnapshotWork()
        assertEquals(NoiseMode.NOISE_CANCELLATION, SettingsInjector.currentDisplayNoiseMode())
        assertTrue(api.captures > beforePause)
        assertTrue(api.modeWrites.isEmpty())
    }

    @Test fun pageReplacementRevokesAnInFlightCaptureEvenWithTheSameBinder() {
        request(); begin(); work()
        val next = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            next.get().intent = android.content.Intent().putExtra("address", "00:11:22:33:44:55")
            SettingsInjector.trackPageActivity(next.get())
            deliver()
            assertNull(SettingsInjector.currentDisplayNoiseMode())
            cycle()
            assertEquals(NoiseMode.ADAPTIVE, SettingsInjector.currentDisplayNoiseMode())
            SettingsInjector.releasePageForActivity(next.get())
        } finally { next.close() }
    }

    @Test fun operationRevocationAndModeGraceKeepOptimismUntilFailureOrExpiry() {
        request(); begin(); work()
        val sub = get("snapshotSubscription") as NativeUiSnapshotReader.Subscription
        sub.changed(); sub.request()
        set("pendingNoiseMode", NoiseMode.NOISE_CANCELLATION)
        set("pendingNoiseModeAt", SystemClock.uptimeMillis())
        deliver()
        assertEquals(NoiseMode.NOISE_CANCELLATION, SettingsInjector.currentDisplayNoiseMode())
        api.state = state(mode = NoiseMode.TRANSPARENCY)
        cycle()
        assertEquals(NoiseMode.NOISE_CANCELLATION, SettingsInjector.currentDisplayNoiseMode())
        set("pendingNoiseModeAt", SystemClock.uptimeMillis() - ListeningModePresentation.GRACE_MS)
        invoke("consumeServiceState")
        assertEquals(NoiseMode.TRANSPARENCY, SettingsInjector.currentDisplayNoiseMode())
        set("pendingNoiseMode", NoiseMode.NOISE_CANCELLATION)
        set("pendingNoiseModeAt", SystemClock.uptimeMillis())
        api.state = state(mode = NoiseMode.TRANSPARENCY, status = ListeningModePresentation.SEND_FAILED_STATUS)
        request(); cycle()
        assertNull(get("pendingNoiseMode"))
        assertEquals(NoiseMode.TRANSPARENCY, SettingsInjector.currentDisplayNoiseMode())
        assertEquals(0, api.getterReads)
    }

    @Test fun strengthPassiveReadsNeverUseBinderButWritesValidateLiveTargetAndCapability() {
        var snapshot: ControlUiSnapshot? = api.state
        var before = 0
        var after = 0
        val source = NativeAdaptiveStrength({ api }, { NoiseMode.ADAPTIVE }, { 1L to "00:11:22:33:44:55" },
            { snapshot }, { before++ }, { after++ })
        repeat(100) { assertTrue(source.active()); assertEquals(55, source.value()); source.session() }
        assertEquals(0, api.getterReads)
        snapshot = state().copy(connected = false)
        assertFalse(source.active()); assertEquals(-1, source.value())
        snapshot = api.state
        api.liveAddress = "B"
        assertEquals(-1, source.write(60))
        api.liveAddress = "00:11:22:33:44:55"; api.liveModel = "A2084" // Pro 1: no adaptive audio
        assertEquals(-1, source.write(60))
        api.liveModel = "A3049"; api.liveConnected = false
        assertEquals(-1, source.write(60))
        api.liveConnected = true
        assertEquals(0, source.write(60))
        assertEquals(listOf(60), api.writes)
        assertEquals(1, before); assertEquals(1, after)
        api.writeFailure = true
        assertEquals(-4, source.write(61))
        assertEquals(2, after) // even uncertain writes request fresh state
    }

    @Test fun nativeStrengthCannotWriteAcrossAnUndeliveredSameAddressReconnect() {
        val outer = nativePage()
        val source = get("adaptiveStrength") as NativeAdaptiveStrength
        assertTrue(source.active())
        assertEquals(0, source.write(70))
        assertEquals(listOf(70), api.writes)

        // The service has reconnected, while the host has not received its new support/snapshot.
        // Live isConnected/address/model therefore still pass, as on a same-address reconnect.
        api.state = state(session = 2)
        assertNotEquals(0, source.write(80))
        assertEquals("old page may not mutate the new physical connection", listOf(70), api.writes)
        assertTrue(descendants(outer).filterIsInstance<IosSegmented>().any())
    }

    @Test fun nativeModeClickCannotWriteAcrossAnUndeliveredSameAddressReconnect() {
        nativePage()
        requireNotNull(host.mAncOn).performClick()
        awaitModeWrites(expected = 1)
        assertEquals(listOf(NoiseMode.NOISE_CANCELLATION), api.modeWrites)
        api.state = state(session = 2)
        host.mAncOff.performClick()
        assertEquals("old host snapshot cannot authorize a command for session 2",
            listOf(NoiseMode.NOISE_CANCELLATION), api.modeWrites)
    }

    @Test fun externalModePushRefreshesTheNativeSelectionAfterTheExistingAnimationWindow() {
        me.hyperpods.bridge.service.ModeCrossSurfaceReplayTest.Fixture("00:11:22:33:44:55").use { service ->
            api.modeService = service.binder
            try {
                request(); drainSnapshotWork()
                val outer = nativePage()
                val row = descendants(outer).filterIsInstance<IosSegmented>().single()
                val selected = IosSegmented::class.java.getDeclaredField("activeMode")
                    .apply { isAccessible = true }
                requireNotNull(host.mAncOn).performClick()
                awaitModeWork()
                service.advance(121)
                service.request(NoiseMode.TRANSPARENCY, "external-animation-window")
                request(); drainSnapshotWork()
                assertEquals(NoiseMode.TRANSPARENCY, SettingsInjector.currentDisplayNoiseMode())
                assertNotNull("the original 400ms animation window coalesces this push",
                    get("deferredPageRefresh"))
                service.advance(400)
                assertNull(get("deferredPageRefresh"))
                assertEquals("the scheduled refresh paints the newer request without another push",
                    NoiseMode.TRANSPARENCY, selected.getInt(row))
                assertEquals(NoiseMode.TRANSPARENCY, service.card().pendingMode)
                service.advance(1300)
                service.report(NoiseMode.TRANSPARENCY); service.advance(121)
                request(); drainSnapshotWork()
                assertEquals(NoiseMode.TRANSPARENCY, selected.getInt(row))
                assertNull(service.card().pendingMode)
                assertTrue(descendants(row).filter { it.isSelected }.all {
                    androidx.core.view.ViewCompat.getStateDescription(it) == null
                })
            } finally {
                awaitModeWork()
                api.modeService = null
            }
        }
    }

    private fun withDeferredNativeRefresh(
        block: (me.hyperpods.bridge.service.ModeCrossSurfaceReplayTest.Fixture, LinearLayout) -> Unit
    ) {
        me.hyperpods.bridge.service.ModeCrossSurfaceReplayTest.Fixture("00:11:22:33:44:55").use { service ->
            api.modeService = service.binder
            try {
                request(); drainSnapshotWork()
                val outer = nativePage()
                requireNotNull(host.mAncOn).performClick()
                awaitModeWork()
                service.advance(121)
                service.request(NoiseMode.TRANSPARENCY, "before-withdrawal")
                request(); drainSnapshotWork()
                assertNotNull("fixture owns an actual pending animation refresh", get("deferredPageRefresh"))
                block(service, outer)
            } finally {
                awaitModeWork()
                api.modeService = null
            }
        }
    }

    private fun setEnhancementPaused(paused: Boolean) {
        SystemEnhancementGateFixture.setPaused(paused)
        SystemEnhancementGate::class.java.getDeclaredMethod("changed").apply { isAccessible = true }
            .invoke(SystemEnhancementGate)
    }

    @Test fun restoringAccessCanScheduleFreshStateAfterTheOldAnimationRefreshWasCancelled() {
        withDeferredNativeRefresh { service, outer ->
            setEnhancementPaused(true)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(descendants(outer).none { it is IosSegmented })
            setEnhancementPaused(false)
            shadowOf(Looper.getMainLooper()).idle()
            layoutNative(outer)
            val row = descendants(outer).filterIsInstance<IosSegmented>().single()
            service.request(NoiseMode.NOISE_CANCELLATION, "after-restored-access")
            request(); drainSnapshotWork()
            assertEquals(NoiseMode.NOISE_CANCELLATION, SettingsInjector.currentDisplayNoiseMode())
            service.advance(400)
            val selected = IosSegmented::class.java.getDeclaredField("activeMode").apply { isAccessible = true }
            assertEquals("the latest state paints after the existing window without another event",
                NoiseMode.NOISE_CANCELLATION, selected.getInt(row))
            assertNull(get("deferredPageRefresh"))
            service.advance(1300) // The real scheduler still owns its 1200ms write cooldown.
            assertEquals(listOf("mode:1:1", "mode:1:1"), service.writes)
            service.report(NoiseMode.NOISE_CANCELLATION); service.advance(121)
            request(); drainSnapshotWork()
            assertEquals(NoiseMode.NOISE_CANCELLATION, selected.getInt(row))
            assertNull(service.card().pendingMode)
        }
    }

    @Test fun aReplacementPhysicalSessionRebuildsControlsAfterCancellingTheOldAnimationRefresh() {
        withDeferredNativeRefresh { service, outer ->
            val retiredClick = clickListener(host.mAncOff)
            service.session++
            service.report(NoiseMode.TRANSPARENCY)
            val now = SystemClock.elapsedRealtime()
            val publisher = requireNotNull(DeviceSupport.lease()).publisher + 1
            activity.sendBroadcast(Intent(me.hyperpods.bridge.protocol.DeviceSupportChannel.ACTION)
                .putExtra("address", "00:11:22:33:44:55").putExtra("model", "A3049")
                .putExtra("session", service.session).putExtra("active", true)
                .putExtra("publisher", publisher).putExtra("sequence", 1L)
                .putExtra("sent", now).putExtra("lease_at", now),
                me.hyperpods.bridge.protocol.DeviceSupportChannel.PERMISSION)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(service.session, DeviceSupport.lease()?.session)
            assertTrue("old-session controls are withdrawn before the new read", descendants(outer).none { it is IosSegmented })
            request(); drainSnapshotWork()
            assertEquals(NoiseMode.TRANSPARENCY, SettingsInjector.currentDisplayNoiseMode())
            service.advance(400)
            val rows = descendants(outer).filterIsInstance<IosSegmented>()
            assertEquals("the new session must recover without waiting for another packet", 1, rows.size)
            val selected = IosSegmented::class.java.getDeclaredField("activeMode").apply { isAccessible = true }
            assertEquals(NoiseMode.TRANSPARENCY, selected.getInt(rows.single()))
            val before = service.writes.toList()
            retiredClick.onClick(host.mAncOff); awaitModeWork(); service.advance(121)
            assertEquals("retired controls never regain command authority", before, service.writes)
            host.mAncOff.performClick(); awaitModeWork(); service.advance(121)
            assertEquals("mode:2:0", service.writes.last())
        }
    }

    @Test fun withdrawnControlsStayAbsentAfterTheCancelledAnimationDeadline() {
        withDeferredNativeRefresh { service, outer ->
            setEnhancementPaused(true)
            shadowOf(Looper.getMainLooper()).idle()
            val before = service.writes.toList()
            service.advance(500)
            assertTrue(descendants(outer).none { it is IosSegmented })
            assertEquals(before, service.writes)
        }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun realServiceOperationSupersedesSettingsSelectionAndRendersAcrossEntries() =
        renderPendingOperationAcrossEntries(400, 1f, "mode-shared-transparency")

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en-rUS-w320dp-h900dp-mdpi")
    fun pendingModeStaysReadableInNarrowNativeLargeText() =
        renderPendingOperationAcrossEntries(320, 1.8f, "mode-pending-narrow-large")

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "zh-rCN-w400dp-h900dp-night-mdpi")
    fun pendingModeKeepsNativeDarkLayoutStable() =
        renderPendingOperationAcrossEntries(400, 1f, "mode-pending-night", true)

    private fun renderPendingOperationAcrossEntries(width: Int, font: Float, image: String, dark: Boolean = false) {
        RuntimeEnvironment.setFontScale(font)
        (activity.getSystemService(Context.UI_MODE_SERVICE) as android.app.UiModeManager).setNightMode(
            if (dark) android.app.UiModeManager.MODE_NIGHT_YES else android.app.UiModeManager.MODE_NIGHT_NO)
        assertEquals(dark, NightMode.isNight(activity))
        me.hyperpods.bridge.service.ModeCrossSurfaceReplayTest.Fixture("00:11:22:33:44:55").use { service ->
            api.modeService = service.binder
            try {
                request(); drainSnapshotWork()
                val outer = nativePage()
                requireNotNull(host.mAncOn).performClick()
                service.advance(121)
                // The click's AIDL write rides modeWriteExecutor: drain it so the external
                // request lands strictly after Settings' own click (the real-device ordering).
                awaitModeWork()
                // Skip Settings' own pending delivery; a later entry is now authoritative.
                service.request(NoiseMode.TRANSPARENCY, "external-settings-replacement")
                // A capture already in flight can still deliver the pre-request snapshot;
                // keep pulling until the published replacement is the one consumed.
                var replacementConsumed = false
                for (attempt in 0 until 10) {
                    request(); drainSnapshotWork()
                    val op = me.hyperpods.bridge.backend.SharedModeOperation.from(
                        (get("snapshotSubscription") as NativeUiSnapshotReader.Subscription).snapshot)
                    if (op?.token == "external-settings-replacement") { replacementConsumed = true; break }
                    service.advance(30)
                }
                assertTrue("the service-published replacement must reach the consumed snapshot", replacementConsumed)
                // The push lands inside the click's 400ms settle window, so production
                // coalesces the repaint into the deferred refresh (same contract as the
                // animation-window test above): advance past it before reading the row.
                service.advance(400)
                request(); drainSnapshotWork()
                assertEquals(NoiseMode.TRANSPARENCY, SettingsInjector.currentDisplayNoiseMode())
                val row = descendants(outer).filterIsInstance<IosSegmented>().single()
                val selected = IosSegmented::class.java.getDeclaredField("activeMode").apply { isAccessible = true }
                assertEquals(NoiseMode.TRANSPARENCY, selected.getInt(row))
                assertEquals(NoiseMode.ADAPTIVE, service.card().currentMode)
                assertEquals(NoiseMode.TRANSPARENCY, service.card().pendingMode)

                me.hyperpods.bridge.ui.HpControlBus.attach(service.binder)
                val montage = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(16, 12, 16, 12)
                    setBackgroundColor(if (NightMode.isNight(activity)) 0xFF242424.toInt() else android.graphics.Color.WHITE)
                }
                fun label(text: String) = montage.addView(TextView(activity).apply {
                    this.text = text; textSize = 16f
                    setTextColor(if (NightMode.isNight(activity)) android.graphics.Color.WHITE else android.graphics.Color.BLACK)
                    setPadding(0, 12, 0, 8)
                })
                activity.setContentView(montage)
                label("App · 最新请求：通透")
                val appRow = IosSegmented(activity)
                montage.addView(appRow)
                label("系统设置 · 最新请求：通透")
                (outer.parent as? ViewGroup)?.removeView(outer)
                montage.addView(outer)
                // B1a/D-18：通知栏只剩一行固定运行提示，不再显示「正在切到通透」，三面变两面。
                layoutNative(montage)
                montage.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                montage.layout(0, 0, width, montage.measuredHeight)
                assertEquals(NoiseMode.TRANSPARENCY, selected.getInt(appRow))
                assertEquals(NoiseMode.TRANSPARENCY, selected.getInt(row))
                val pendingText = activity.getString(R.string.notification_card_pending,
                    activity.getString(R.string.mode_transparency))
                fun visiblePending(control: View) = descendants(control).filterIsInstance<TextView>()
                    .any { it.isShown && it.text.toString() == pendingText }
                fun selectedCell(control: View) = descendants(control).single {
                    it.isSelected && it.contentDescription?.toString() == activity.getString(R.string.mode_transparency)
                }
                fun selectedIcon() = descendants(selectedCell(row)).filterIsInstance<android.widget.ImageView>().single()
                // 2026-11-13：在途切换不再写任何小字（选中动画本身就是反馈），
                // 但两面都必须把 pending 状态留在选中格的读屏描述里 —— 这才是新的「可区分」契约。
                assertFalse("App pending no longer writes a transient line", visiblePending(appRow))
                assertFalse("Settings pending stays inside the selected button", visiblePending(row))
                assertEquals("App accepted target still exposes its pending state to accessibility",
                    pendingText, androidx.core.view.ViewCompat.getStateDescription(selectedCell(appRow)))
                assertEquals("pending retains the ordinary selected icon", 255, selectedIcon().imageAlpha)
                assertEquals("mode names stay fully readable", 1f, selectedCell(row).alpha, 0f)
                assertEquals(pendingText, androidx.core.view.ViewCompat.getStateDescription(selectedCell(row)))
                row.refresh(); row.refresh()
                assertEquals("repeated updates keep the ordinary selected icon", 255, selectedIcon().imageAlpha)
                val pendingNativeHeight = row.measuredHeight
                for (control in listOf(appRow)) {
                    // Transient pending copy lives on the selected cell's accessibility state
                    // (the in-row footer is GONE by design); refreshes must be idempotent.
                    val selectedCell = descendants(control).single {
                        it.isSelected && it.contentDescription?.toString() == activity.getString(R.string.mode_transparency)
                    }
                    assertEquals(pendingText, androidx.core.view.ViewCompat.getStateDescription(selectedCell).toString())
                    control.refresh(); control.refresh()
                    assertEquals("unchanged operation keeps the same pending accessibility state",
                        pendingText, androidx.core.view.ViewCompat.getStateDescription(selectedCell).toString())
                }
                System.getenv("HP_RENDER_EVIDENCE_DIR")?.let { directory ->
                    val file = java.io.File(directory, "$image.png")
                    assertFalse(file.exists()); file.parentFile.mkdirs()
                    val bitmap = Bitmap.createBitmap(montage.width, montage.height, Bitmap.Config.ARGB_8888)
                    montage.draw(Canvas(bitmap))
                    file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    bitmap.recycle()
                }
                service.advance(1300)
                service.report(NoiseMode.TRANSPARENCY); service.advance(121)
                request(); drainSnapshotWork()
                assertEquals(NoiseMode.TRANSPARENCY, SettingsInjector.currentDisplayNoiseMode())
                assertEquals(NoiseMode.TRANSPARENCY, service.card().currentMode)
                assertNull(service.card().pendingMode)
                me.hyperpods.bridge.ui.HpControlBus.notifyChanged()
                assertFalse("fresh physical confirmation removes App pending copy", visiblePending(appRow))
                assertFalse("fresh physical confirmation removes Settings pending copy", visiblePending(row))
                montage.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                montage.layout(0, 0, width, montage.measuredHeight)
                assertEquals(255, selectedIcon().imageAlpha)
                assertEquals("native confirmation does not shift the page",
                    pendingNativeHeight, row.measuredHeight)
                for (control in listOf(appRow, row)) {
                    assertTrue("confirmed selections do not retain a pending accessibility state",
                        descendants(control).filter { it.isSelected }.all {
                            androidx.core.view.ViewCompat.getStateDescription(it) == null
                        })
                }

                // Same target, different request: only the external entry's write fails.
                val beforeClick = api.modeRequests.size
                requireNotNull(host.mAncOn).performClick()
                // A click only schedules the Binder call. Complete admission before replacing
                // it, otherwise a late Settings worker becomes the newest operation instead.
                awaitModeWork()
                assertEquals(beforeClick + 1, api.modeRequests.size)
                service.request(NoiseMode.NOISE_CANCELLATION, "external-same-target-failure")
                service.modeWriteResult = me.hyperpods.bridge.AirPodsResult.ERR_PROTOCOL
                org.robolectric.shadows.ShadowToast.reset()
                service.advance(1500)
                request(); drainSnapshotWork()
                val failed = me.hyperpods.bridge.backend.SharedModeOperation.from(
                    (get("snapshotSubscription") as NativeUiSnapshotReader.Subscription).snapshot)
                assertEquals("external-same-target-failure", failed?.token)
                assertEquals("send_failed", failed?.phase)
                assertEquals(NoiseMode.TRANSPARENCY, SettingsInjector.currentDisplayNoiseMode())
                assertEquals("Settings did not submit the failed operation", 0,
                    org.robolectric.shadows.ShadowToast.shownToastCount())
                // Failure copy lives on the selected cell's accessibility state (and the
                // top banner on attached host rows); the in-row footer is GONE by design.
                assertTrue("failed operations still have a visible explanation",
                    descendants(row).filter { it.isSelected }.any {
                        androidx.core.view.ViewCompat.getStateDescription(it)?.toString() ==
                            activity.getString(R.string.mode_change_send_failed)
                    })
                assertEquals(255, selectedIcon().imageAlpha)
            } finally {
                api.modeService = null
                me.hyperpods.bridge.ui.HpControlBus.attach(null)
            }
        }
    }

    @Test fun oldServiceSchemaRejectionShowsAVersionRecoveryWithoutLegacyReplay() {
        nativePage()
        api.scopedUnsupported = true
        requireNotNull(host.mAncOn).performClick()
        awaitModeWork()
        assertTrue(api.modeWrites.isEmpty())
        val text = org.robolectric.shadows.ShadowToast.getTextOfLatestToast().toString()
        assertEquals(activity.getString(R.string.scoped_control_service_unsupported), text)
        assertTrue("recovery names the App and version", text.contains(activity.getString(R.string.app_name)))
    }

    @Test fun nativeStrengthKeepsCurrentSessionWritesAvailableWhileModeReadbackIsPending() {
        val snapshot = state(mode = NoiseMode.NOISE_CANCELLATION)
        api.state = snapshot
        val source = NativeAdaptiveStrength({ api }, { NoiseMode.ADAPTIVE },
            { 1L to snapshot.deviceAddress }, { snapshot })
        assertEquals(0, source.write(75))
        assertEquals(listOf(75), api.writes)
    }

    @Test fun newNativeStrengthRejectsAnOldServiceWithoutLegacyFallback() {
        var legacyWrites = 0
        val old = object : IAirPodsControl.Default() {
            override fun isConnected() = true
            override fun getConnectedDeviceAddress() = "00:11:22:33:44:55"
            override fun getModelNumber() = "A3049"
            override fun setExtendedConfigJson(json: String) = me.hyperpods.bridge.AirPodsResult.ERR_UNSUPPORTED
            override fun setAdaptiveAncStrength(value: Int): Int { legacyWrites++; return 0 }
        }
        val source = NativeAdaptiveStrength({ old }, { NoiseMode.ADAPTIVE },
            { 1L to old.connectedDeviceAddress }, { state() })
        assertEquals(me.hyperpods.bridge.AirPodsResult.ERR_UNSUPPORTED, source.write(75))
        assertEquals(0, legacyWrites)
        assertEquals(55, source.value())
    }

    @Test fun nativeStrengthKeepsInteractiveSliderAvailableBeforeReadbackAndRespectsWrites() {
        var snapshot = state(strength = 50, strengthKnown = false)
        val source = NativeAdaptiveStrength({ api }, { NoiseMode.ADAPTIVE },
            { snapshot.sessionId to snapshot.deviceAddress }, { snapshot })
        assertEquals("the production snapshot retains this compatibility value", 50,
            snapshot.intValues["adaptive_strength"])
        assertTrue("connected adaptive mode keeps slider active with fallback strength", source.active())
        assertEquals(50, source.value())
        assertEquals("passive reads need no live Binder getters", 0, api.getterReads)

        snapshot = snapshot.copy(textValues = snapshot.textValues +
            mapOf("setting_adaptive_strength_state" to "requested", "setting_adaptive_strength_target" to "75"))
        assertTrue(source.active())
        assertEquals("an accepted explicit user choice remains visible without an echo", 75, source.value())
        snapshot = state(strength = 50).copy(textValues = mapOf("model_number" to "A3049",
            "setting_adaptive_strength_state" to "failed", "setting_adaptive_strength_target" to "100",
            "setting_adaptive_strength_confirmed" to "25"))
        assertEquals("a rejected target returns to the observed value, not legacy 50", 25, source.value())
        snapshot = state(session = 2, strength = 50, strengthKnown = false)
        assertTrue("connected replacement session stays interactive with fallback value", source.active())
        assertEquals(50, source.value())
    }

    @Test fun nativeStrengthDisablesSliderWhenDisconnectedOrSessionMissing() {
        var snapshot = state().copy(textValues = mapOf("model_number" to "A3049"))
        val source = NativeAdaptiveStrength({ api }, { NoiseMode.ADAPTIVE },
            { snapshot.sessionId to snapshot.deviceAddress }, { snapshot })
        assertTrue("connected session without readback metadata falls back to interactive strength", source.active())
        assertEquals(55, source.value())
        snapshot = state().copy(sessionId = 0)
        assertFalse(source.active())
        assertEquals(-1, source.value())
        snapshot = state().copy(connected = false)
        assertFalse(source.active())
        assertEquals(-1, source.value())
    }

    @Test fun actualPreferenceValuesAreComparedAndOnlyDocumentedDisplayDefaultsAreApplied() {
        class RecordingPreference : CheckBoxPreference(activity) {
            var checks = 0
            var summaries = 0
            override fun setChecked(value: Boolean) { checks++; super.setChecked(value) }
            override fun setSummary(value: CharSequence?) { summaries++; super.setSummary(value) }
        }
        val row = RecordingPreference()
        repeat(100) {
            NativePreferenceAccess.setIfChanged(row, "Checked", true)
            NativePreferenceAccess.setIfChanged(row, "Summary", "Known")
        }
        assertTrue(row.isChecked)
        assertEquals(1, row.checks); assertEquals(1, row.summaries)
        NativePreferenceAccess.setIfChanged(row, "Summary", StringBuilder("Known"))
        assertEquals(1, row.summaries)
        val values = NativeUiValues(ControlUiSnapshot(1, 0, "", false, 2))
        // Documented write-only defaults support the existing native UI but do not authorize writes.
        assertEquals(75, values.toneVolume)
        assertEquals("documented choice default is display-only", 0, values.getChoice("double_click_interval"))
        assertTrue("display default does not establish current physical permission",
            me.hyperpods.bridge.protocol.SharedSettingPermission.booleanValue(values.snapshot.textValues,
                "allow_off") == null)
    }

    class ContextlessRow {
        var isChecked = false
        var isEnabled = true
        var summary: CharSequence = "Existing localized text"
    }
    class ContextlessScreen(val rows: Map<String, ContextlessRow>) {
        fun findPreference(key: String): ContextlessRow? = rows[key]
    }

    @Test fun missingContextPreservesSummariesButStillUpdatesEveryToggle() {
        val rows = (BOOL_TOGGLE_UI.map { "hyperpods_toggle_${it.id}" } +
            CHOICE_UI.map { "hyperpods_choice_${it.id}" }).associateWith { ContextlessRow() }
        val screen = ContextlessScreen(rows)
        val snapshot = sharedReadbackFixture(ControlUiSnapshot(1, 0, "A", true, 0,
            toggles = BOOL_TOGGLE_UI.associate { it.id to true },
            choices = CHOICE_UI.associate { it.id to 1 }))
        val renderer = NativeFeatureStateRenderer({ NativeUiValues(snapshot) },
            { _, key -> screen.findPreference(key) }, {}, { emptySet() })
        renderer.syncPreferenceStates(screen)
        BOOL_TOGGLE_UI.forEach { item ->
            assertEquals(item.id, item.checkedValue(true), rows.getValue("hyperpods_toggle_${item.id}").isChecked)
            assertTrue(item.id, rows.getValue("hyperpods_toggle_${item.id}").isEnabled)
        }
        rows.forEach { (key, row) -> assertEquals(key, "Existing localized text", row.summary.toString()) }
    }

    @Test fun sharedRowKeepsOffTriStateAndOwnsTheEditorInsideAdaptiveOnly() {
        activity.setTheme(R.style.Theme_HyperPodsBridge)
        var current = me.hyperpods.bridge.ui.ListeningRowState(true, true, true, NoiseMode.TRANSPARENCY)
        var commands = 0
        val row = IosSegmented(activity)
        row.useExternalSource(object : me.hyperpods.bridge.ui.ListeningRowSource {
            override fun state() = current
            override fun select(mode: Int): Boolean { commands++; return true }
            override val strength = object : me.hyperpods.bridge.ui.AdaptiveStrengthSource {
                override fun active() = current.mode == NoiseMode.ADAPTIVE
                override fun value() = 55
                override fun session() = 1L to "A"
                override fun write(value: Int): Int { commands++; return 0 }
            }
        })
        activity.setContentView(row)
        fun descendants(v: View): List<View> = listOf(v) + if (v is ViewGroup)
            (0 until v.childCount).flatMap { descendants(v.getChildAt(it)) } else emptyList()
        fun settle() {
            row.refresh()
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500))
            row.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(220, View.MeasureSpec.EXACTLY))
            row.layout(0, 0, 400, 220)
        }
        for (allowed in listOf(false, true, null)) {
            current = current.copy(offAvailable = me.hyperpods.bridge.ui.offSegmentVisible(allowed))
            settle()
            val off = descendants(row).filterIsInstance<TextView>().any {
                it.text.toString() == activity.getString(R.string.mode_off)
            }
            assertEquals("allow_off=$allowed", allowed != false, off)
        }
        current = current.copy(mode = NoiseMode.ADAPTIVE)
        settle()
        val editor = descendants(row).filterIsInstance<IosAdaptiveStrengthControl>().single()
        assertTrue(editor.isShown)
        assertTrue((editor.parent as View).isSelected)
        val offCell = descendants(row).single {
            it.contentDescription?.toString() == activity.getString(R.string.mode_off)
        }
        assertEquals(0, offCell.width)
        assertFalse(offCell.isClickable)
        current = current.copy(mode = NoiseMode.TRANSPARENCY)
        settle()
        assertFalse(editor.isShown)
        assertTrue(offCell.width > 0)
        assertTrue(offCell.isClickable)
        assertEquals("passive refresh must not issue commands", 0, commands)
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "zh-rCN-w400dp-h800dp-notnight-mdpi")
    fun renderNativeSnapshotLight() = renderSnapshot("zh-light", 400, false, 1f)

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en-w320dp-h640dp-night-mdpi")
    fun renderNativeSnapshotNarrowDarkLargeText() = renderSnapshot("en-narrow-dark-large", 320, true, 1.8f)

    private fun renderSnapshot(name: String, width: Int, dark: Boolean, font: Float) {
        RuntimeEnvironment.setFontScale(font)
        (activity.getSystemService(android.content.Context.UI_MODE_SERVICE) as android.app.UiModeManager).setNightMode(
            if (dark) android.app.UiModeManager.MODE_NIGHT_YES else android.app.UiModeManager.MODE_NIGHT_NO)
        activity.setTheme(R.style.Theme_HyperPodsBridge)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 24, 16, 24)
            minimumHeight = 240
            setBackgroundColor(if (dark) 0xFF181818.toInt() else 0xFFFFFFFF.toInt())
        }
        val native = LinearLayout(activity)
        val nativeCells = mutableMapOf<Int, LinearLayout>()
        for (id in listOf(R.string.mode_off, R.string.mode_transparency, R.string.mode_adaptive, R.string.mode_anc)) {
            // Exercise a missing native adaptive cell and an unrecognized host label.
            if (id == R.string.mode_adaptive && !dark) continue
            val cell = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            cell.addView(android.widget.ImageView(activity))
            cell.addView(TextView(activity).apply {
                if (id == R.string.mode_adaptive) text = "Adaptive audio" else setText(id)
                textSize = 13f
                setTextColor(if (dark) 0xFFCCCCCC.toInt() else 0xFF555555.toInt())
            })
            nativeCells[id] = cell
            native.addView(cell)
        }
        // Native vectors come from renderTest/res. Hidden host images deliberately
        // stay selected so they cannot accidentally satisfy a selection assertion.
        for (cell in nativeCells.values) {
            (cell.getChildAt(0) as android.widget.ImageView).setImageDrawable(
                android.graphics.drawable.ColorDrawable(0xFF0073DD.toInt()))
        }
        root.addView(native)
        val adapter = get("adaptiveStrength") as NativeAdaptiveStrength
        activity.setContentView(root)
        host = Host(activity, nativeCells.getValue(R.string.mode_off))
        set("lastControllerRef", java.lang.ref.WeakReference(host))
        assertTrue(adapter.mount(native) { true })
        fun descendants(v: View): List<View> = listOf(v) + if (v is ViewGroup)
            (0 until v.childCount).flatMap { descendants(v.getChildAt(it)) } else emptyList()
        fun layout() {
            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            root.layout(0, 0, width, root.measuredHeight)
        }
        fun capture(suffix: String) {
            val modeRow = descendants(root).filterIsInstance<IosSegmented>().single()
            val modeNames = listOf(R.string.mode_off, R.string.mode_transparency,
                R.string.mode_adaptive, R.string.mode_anc).map { activity.getString(it) }
            val nativeLabels = descendants(modeRow).filterIsInstance<TextView>()
                .filter { it.isShown && it.width > 0 && it.text.toString() in modeNames }
            assertTrue("visible modes have labels", nativeLabels.size >= 3)
            val referenceSize = (nativeCells.values.first().getChildAt(1) as TextView).textSize
            val labelBounds = mutableListOf<android.graphics.Rect>()
            val cellBounds = mutableListOf<android.graphics.Rect>()
            for (label in nativeLabels) {
                assertEquals("preserve native font size: ${label.text}", referenceSize, label.textSize, .01f)
                val bounds = android.graphics.Rect()
                assertTrue(label.getGlobalVisibleRect(bounds))
                assertEquals("label width stays in its parent: ${label.text}", label.width, bounds.width())
                assertTrue("mode labels must not overlap: ${label.text}",
                    labelBounds.none { android.graphics.Rect.intersects(it, bounds) })
                labelBounds.add(bounds)
                val cell = descendants(modeRow).single { it.contentDescription?.toString() == label.text.toString() }
                val icon = descendants(cell).filterIsInstance<android.widget.ImageView>().single()
                if (name.startsWith("en-")) {
                    assertSame("large text belongs to the icon's click target", cell, label.parent)
                    val group = android.graphics.Rect()
                    val iconBounds = android.graphics.Rect()
                    assertTrue(cell.getGlobalVisibleRect(group))
                    assertTrue(icon.getGlobalVisibleRect(iconBounds))
                    assertTrue("label stays inside its own mode row", group.contains(bounds))
                    assertTrue("full mode groups do not overlap", cellBounds.none { android.graphics.Rect.intersects(it, group) })
                    cellBounds.add(group)
                    assertTrue("icon and label share a row", kotlin.math.abs(iconBounds.centerY() - bounds.centerY()) <= 1)
                    assertTrue("label sits beside its own icon", bounds.left > iconBounds.right)
                    descendants(cell).filterIsInstance<IosAdaptiveStrengthControl>().filter { it.isShown }.forEach { editor ->
                        val editorBounds = android.graphics.Rect()
                        assertTrue(editor.getGlobalVisibleRect(editorBounds))
                        assertTrue("adaptive gesture stays inside its labeled group", group.contains(editorBounds))
                        assertTrue("adaptive gesture has its own full-width row", editorBounds.top > bounds.bottom &&
                            editorBounds.width() == group.width())
                    }
                } else {
                    assertSame("ordinary width keeps the original label row", modeRow.getChildAt(1), label.parent)
                    val position = IntArray(2)
                    cell.getLocationOnScreen(position)
                    assertEquals("label is centered on its icon column", position[0] + cell.width / 2, bounds.centerX())
                }
                if (name.startsWith("en-")) {
                    val text = label.text.toString()
                    val textLayout = label.layout ?: error("No text layout: $text")
                    for (line in 0 until textLayout.lineCount - 1) {
                        val end = textLayout.getLineEnd(line)
                        assertFalse("English mode word split: $text at $end", end in 1 until text.length &&
                            text[end - 1].isLetter() && text[end].isLetter())
                    }
                }
            }
            for (label in descendants(root).filterIsInstance<TextView>().filter { it.isShown && it.width > 0 }) {
                val textLayout = label.layout ?: error("No text layout: ${label.text}")
                assertEquals("full label: ${label.text}", label.text.length,
                    textLayout.getLineEnd(textLayout.lineCount - 1))
                assertTrue("label height: ${label.text}", textLayout.height <= label.height - label.compoundPaddingTop - label.compoundPaddingBottom)
                val bounds = android.graphics.Rect()
                assertTrue("label visible: ${label.text}", label.getGlobalVisibleRect(bounds))
                assertEquals("label not clipped by parent: ${label.text}", label.height, bounds.height())
            }
            val dir = System.getenv("HP_RENDER_EVIDENCE_DIR") ?: return
            val out = java.io.File(dir, "native-snapshot-$name-$suffix.png")
            check(!out.exists()) { "Evidence exists: $out" }; out.parentFile.mkdirs()
            val image = Bitmap.createBitmap(width, root.height, Bitmap.Config.ARGB_8888)
            try { root.draw(Canvas(image)); out.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) } }
            finally { image.recycle() }
        }
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500)); layout()
        val row = descendants(root).filterIsInstance<IosSegmented>().single()
        assertTrue(row.isShown)
        assertTrue(descendants(row).filterIsInstance<IosAdaptiveStrengthControl>().single().isShown)
        capture("known")
        // Connected adaptive sessions keep the interactive slider available using the remembered/default
        // strength even before a fresh headset readback arrives.
        api.state = state(strength = 50, strengthKnown = false)
        request(); cycle(); layout()
        assertTrue("connected adaptive mode keeps the strength editor available with fallback strength",
            descendants(row).filterIsInstance<IosAdaptiveStrengthControl>().single().isShown)
        assertEquals(0, api.getterReads)
        capture("fallback")
        fun assertAdaptiveIcon(resource: Int) {
            val cell = descendants(row).filterIsInstance<android.widget.FrameLayout>().single {
                it.contentDescription?.toString() == activity.getString(R.string.mode_adaptive)
            }
            val icon = descendants(cell).filterIsInstance<android.widget.ImageView>().single()
            assertNull("native art must not inherit App blue tint", icon.imageTintList)
            fun pixels(drawable: android.graphics.drawable.Drawable): IntArray {
                val bitmap = Bitmap.createBitmap(80, 80, Bitmap.Config.ARGB_8888)
                val oldBounds = android.graphics.Rect(drawable.bounds)
                drawable.setBounds(0, 0, 80, 80); drawable.draw(Canvas(bitmap))
                return IntArray(6400).also {
                    bitmap.getPixels(it, 0, 80, 0, 0, 80, 80); bitmap.recycle()
                    drawable.bounds = oldBounds
                }
            }
            assertArrayEquals(pixels(icon.context.getDrawable(resource)!!), pixels(icon.drawable))
        }
        api.state = state(mode = NoiseMode.TRANSPARENCY)
        request(); cycle()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500)); layout()
        assertAdaptiveIcon(R.drawable.ic_mode_adaptive_off)
        assertTrue(descendants(row).filterIsInstance<IosAdaptiveStrengthControl>().none { it.isShown })
        capture("transparency-adaptive-off")
        // Reproduce the reported ANC -> adaptive transition with unchanged hidden images.
        for (mode in listOf(NoiseMode.NOISE_CANCELLATION, NoiseMode.ADAPTIVE, NoiseMode.OFF)) {
            api.state = state(mode = mode)
            request(); cycle()
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500)); layout()
            for ((candidate, label) in mapOf(NoiseMode.OFF to R.string.mode_off,
                NoiseMode.TRANSPARENCY to R.string.mode_transparency,
                NoiseMode.NOISE_CANCELLATION to R.string.mode_anc)) {
                val cell = descendants(row).single { it.contentDescription?.toString() == activity.getString(label) }
                val icon = descendants(cell).filterIsInstance<android.widget.ImageView>().single()
                val image = Bitmap.createBitmap(80, 80, Bitmap.Config.ARGB_8888)
                val drawable = icon.drawable ?: error("Native icon missing: $candidate")
                val oldBounds = android.graphics.Rect(drawable.bounds)
                drawable.setBounds(0, 0, 80, 80); drawable.draw(Canvas(image))
                val hasBlue = (0 until 80).any { x -> (0 until 80).any { y ->
                    val color = image.getPixel(x, y)
                    android.graphics.Color.blue(color) > android.graphics.Color.red(color) + 45 &&
                        android.graphics.Color.alpha(color) > 100
                } }
                image.recycle()
                drawable.bounds = oldBounds
                assertEquals("native artwork mode=$mode candidate=$candidate", mode == candidate, hasBlue)
                assertEquals(mode == candidate, (icon.parent as View).isSelected)
            }
            capture("selected-$mode")
        }
    }

    class Api : IAirPodsControl.Default() {
        var state = state()
        var callback: IAirPodsCallback? = null
        var getterReads = 0
        var captures = 0
        var liveConnected = true
        var liveAddress = "00:11:22:33:44:55"
        var liveModel = "A3049"
        var writeFailure = false
        var scopedUnsupported = false
        var modeService: IAirPodsControl? = null
        val serviceCallsOnMain = java.util.concurrent.CopyOnWriteArrayList<String>()
        val surfaceStates = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        var registrationEntered: java.util.concurrent.CountDownLatch? = null
        var registrationRelease: java.util.concurrent.CountDownLatch? = null
        var reportEntered: java.util.concurrent.CountDownLatch? = null
        var reportRelease: java.util.concurrent.CountDownLatch? = null
        var reportStored = false
        var reports = 0
        var connectedEntered: java.util.concurrent.CountDownLatch? = null
        var connectedRelease: java.util.concurrent.CountDownLatch? = null
        val modeRequests = java.util.concurrent.CopyOnWriteArrayList<String>()
        private fun serviceCall(name: String) {
            if (Looper.myLooper() == Looper.getMainLooper()) serviceCallsOnMain.add(name)
        }
        val writes = mutableListOf<Int>()
        val strengthWriteOnMain = mutableListOf<Boolean>()
        val modeWrites = mutableListOf<Int>()
        private val binder = Binder().apply { attachInterface(this@Api, NativeUiSnapshotTransaction.DESCRIPTOR) }
        override fun asBinder() = binder
        override fun getUiSnapshot(): android.os.Bundle {
            check(Looper.myLooper() != Looper.getMainLooper()) { "remote capture on UI thread" }
            captures++; return modeService?.uiSnapshot ?: ControlUiSnapshotCodec.encode(state)
        }
        override fun isConnected(): Boolean {
            getterReads++
            connectedEntered?.countDown()
            check(connectedRelease?.await(5, java.util.concurrent.TimeUnit.SECONDS) != false)
            return liveConnected
        }
        override fun getConnectedDeviceAddress(): String { getterReads++; return liveAddress }
        override fun getModelNumber(): String { getterReads++; return liveModel }
        override fun getToggle(id: String): Boolean { getterReads++; error("passive legacy read") }
        override fun getNoiseMode(): Int { getterReads++; error("passive legacy read") }
        override fun getAdaptiveAncStrength(): Int { getterReads++; error("passive legacy read") }
        override fun registerCallback(cb: IAirPodsCallback?) {
            serviceCall("register")
            registrationEntered?.countDown()
            check(registrationRelease?.await(5, java.util.concurrent.TimeUnit.SECONDS) != false)
            callback = cb
        }
        override fun unregisterCallback(cb: IAirPodsCallback?) {
            serviceCall("unregister")
            if (callback === cb) callback = null
        }
        override fun notifyUiSurfaceOwned(owner: IAirPodsCallback?, visible: Boolean) {
            serviceCall("surface")
            if (owner === callback) surfaceStates.add(visible)
        }
        override fun reportHostWiring(wired: Boolean, detail: String?): Boolean {
            serviceCall("report")
            reports++
            reportEntered?.countDown()
            check(reportRelease?.await(5, java.util.concurrent.TimeUnit.SECONDS) != false)
            return reportStored
        }
        override fun setAdaptiveAncStrength(value: Int): Int {
            if (writeFailure) error("uncertain write")
            strengthWriteOnMain.add(Looper.myLooper() == Looper.getMainLooper())
            writes.add(value); return 0
        }
        override fun setExtendedConfigJson(json: String): Int {
            val edit = org.json.JSONObject(json)
            if (edit.optString("schema") == "hyperpods.mode.v1") modeRequests.add(json)
            modeService?.let { return it.setExtendedConfigJson(json) }
            if (scopedUnsupported) return me.hyperpods.bridge.AirPodsResult.ERR_UNSUPPORTED
            if (edit.getLong("session") != state.sessionId ||
                edit.getString("address") != state.deviceAddress) return me.hyperpods.bridge.AirPodsResult.ERR_NOT_READY
            return when (edit.getString("schema")) {
                "hyperpods.strength.v1" -> setAdaptiveAncStrength(edit.getInt("target"))
                "hyperpods.mode.v1" -> setNoiseMode(edit.getInt("mode"))
                else -> me.hyperpods.bridge.AirPodsResult.ERR_UNSUPPORTED
            }
        }
        override fun setNoiseMode(mode: Int): Int { modeWrites.add(mode); return 0 }
        fun push(connected: Boolean) = callback!!.onStateChanged(connected, 3, -1, -1, -1, false, false, "AirPods", "ready")
    }
    companion object {
        /** 轮询间隔：够短以免拖慢 27 条定向用例，够长以免空转占满 CPU。 */
        private const val MODE_WRITE_POLL_MS = 10L

        private fun state(allowed: Boolean? = true, session: Long = 1, mode: Int = NoiseMode.ADAPTIVE,
                          strength: Int = 55, status: String = "ready",
                          strengthKnown: Boolean = strength in 0..100) = ControlUiSnapshot(session, 1, "00:11:22:33:44:55", true, 0,
            mapOf("model_number" to "A3049", "status" to status) +
                (if (strengthKnown) mapOf("setting_adaptive_strength_state" to "confirmed",
                    "setting_adaptive_strength_confirmed" to strength.toString())
                else mapOf("setting_adaptive_strength_state" to "unknown")) +
                (allowed?.let { mapOf("setting_allow_off_state" to "confirmed", "setting_allow_off_confirmed" to it.toString()) } ?: emptyMap()), intValues = mapOf("noise_mode" to mode,
                "adaptive_strength" to strength), toggles = allowed?.let { mapOf("allow_off" to it) } ?: emptyMap())
    }
}
