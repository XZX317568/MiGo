package me.hyperpods.bridge.xposed

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Binder
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import me.hyperpods.bridge.IAirPodsControl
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.WeakHashMap

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class SettingsBatteryUnknownReplayTest {
    private val owner = Robolectric.buildActivity(BatteryActivity::class.java)
    private lateinit var activity: BatteryActivity
    private lateinit var root: FrameLayout
    private lateinit var values: List<TextView>
    private lateinit var host: Host
    private lateinit var icons: List<ImageView>
    private val api = Api()
    private var originalWindowsMarkedVisible: String? = null
    private var windowsMarkedVisibleCaptured = false

    class ChargingContext {
        @JvmField var mIsLeftCharging = "false"
        @JvmField var mIsRightCharging = "false"
        @JvmField var mIsBoxCharging = "false"
        fun getChargingState() = listOf(mIsLeftCharging, mIsRightCharging, mIsBoxCharging)
    }
    class BatteryActivity : Activity() {
        val charging = ChargingContext()
        fun getAirPodsHeadsetStateContext() = charging
    }

    // The captured MiuiHeadsetBatteryAirPods uses plain percentages and INVALID_BATTERY=255.
    // Its asynchronous updateUi leaves out-of-range values other than that sentinel untouched.
    class Host(val mAddress: String, private val activity: BatteryActivity, root: View,
        private val values: List<TextView>, private val icons: List<ImageView>) {
        @JvmField val mContext = WeakReference(activity)
        @JvmField val mRootView = WeakReference(root)
        @JvmField val INVALID_BATTERY = 255
        @JvmField var mLeftBattery = 255
        @JvmField var mRightBattery = 255
        @JvmField var mBoxBattery = 255
        var renders = 0
        var afterRender: (() -> Unit)? = null
        fun updateUi() {
            renders++
            listOf(mLeftBattery, mRightBattery, mBoxBattery).forEachIndexed { index, level ->
                if (level == INVALID_BATTERY) values[index].text = "-"
                else if (level in 0..100) values[index].text = "$level%"
            }
            activity.charging.getChargingState().forEachIndexed { index, charging ->
                icons[index].setImageResource(if (charging == "true")
                    android.R.drawable.ic_lock_idle_charging else android.R.drawable.ic_lock_idle_low_battery)
            }
            afterRender?.also { afterRender = null; it() }
        }
    }

    private fun set(name: String, value: Any?) = BatteryUiInjector::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.set(BatteryUiInjector, value)
    private fun apply(withController: Boolean = false, force: Boolean = false) {
        println("HP_M15_APPLY force=$force controller=$withController ${windowState()}")
        BatteryUiInjector::class.java.getDeclaredMethod("applyPreciseBattery", Any::class.java,
            View::class.java, Context::class.java, Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(BatteryUiInjector, host.takeIf { withController }, root, activity, force)
        settle()
    }
    private fun display() = values.map { it.text.toString() }
    private fun expectedText(view: TextView): String? =
        (BatteryUiInjector::class.java.getDeclaredField("expectedBatteryText").apply { isAccessible = true }
            .get(BatteryUiInjector) as WeakHashMap<*, *>)[view] as String?
    private fun watcherCount(): Int =
        (BatteryUiInjector::class.java.getDeclaredField("watchers").apply { isAccessible = true }
            .get(BatteryUiInjector) as WeakHashMap<*, *>).size
    private fun hostRepairPending(): Boolean =
        BatteryUiInjector::class.java.getDeclaredField("hostTextRepairPending").apply { isAccessible = true }
            .get(BatteryUiInjector) != null
    private fun reader(): ExecutorService = BatteryUiInjector::class.java
        .getDeclaredField("pollReader").apply { isAccessible = true }
        .get(BatteryUiInjector) as ExecutorService
    private fun inFlight(): Boolean = BatteryUiInjector::class.java
        .getDeclaredField("pollReadInFlight").apply { isAccessible = true }
        .getBoolean(BatteryUiInjector)
    private fun skipReason(): String? = BatteryUiInjector::class.java
        .getDeclaredField("lastSkipReason").apply { isAccessible = true }
        .get(BatteryUiInjector) as String?
    private fun windowState(view: View? = if (::root.isInitialized) root else null): String {
        val appVisible = runCatching {
            if (view == null) return@runCatching null
            val info = org.robolectric.util.ReflectionHelpers.getField<Any?>(view, "mAttachInfo")
            val viewRoot = info?.let {
                org.robolectric.util.ReflectionHelpers.getField<Any>(it, "mViewRootImpl")
            }
            viewRoot?.let { org.robolectric.util.ReflectionHelpers.getField<Boolean>(it, "mAppVisible") }
        }.getOrNull()
        val generation = BatteryUiInjector::class.java.getDeclaredField("pageGeneration")
            .apply { isAccessible = true }.getLong(BatteryUiInjector)
        val window = view?.let {
            "attached=${it.isAttachedToWindow}, shown=${it.isShown}, window=${it.windowVisibility}"
        } ?: "root=not-initialized"
        return "$window, appVisible=${appVisible ?: "unavailable"}, generation=$generation, " +
            "reads=${api.snapshotReads}, inFlight=${inFlight()}, skip=${skipReason()}"
    }
    private fun assertVisibleWindow(stage: String, view: View = root) {
        val state = windowState(view)
        assertTrue("$stage must be attached ($state)", view.isAttachedToWindow)
        assertTrue("$stage must be shown ($state)", view.isShown)
        assertEquals("$stage must have a visible window ($state)", View.VISIBLE, view.windowVisibility)
    }
    private fun serviceSnapshot(snapshot: ControlUiSnapshot, source: IAirPodsControl = api) {
        BatteryUiInjector::class.java.declaredMethods.single {
            it.name.startsWith("onServiceSnapshot") && !it.name.contains("lambda") &&
                it.parameterTypes.contentEquals(
                arrayOf(IAirPodsControl::class.java, ControlUiSnapshot::class.java))
        }
            .apply { isAccessible = true }.invoke(BatteryUiInjector, source, snapshot)
    }

    private fun snapshot(levels: List<Int>, sequence: Long = 9L) = ControlUiSnapshot(
        api.session, SystemClock.elapsedRealtime(), ADDRESS, connected = true, linkState = 0,
        textValues = mapOf("model_number" to "A3049", "battery_sequence" to "$sequence",
            "battery_reading_at" to SystemClock.elapsedRealtime().coerceAtLeast(1L).toString()),
        booleanValues = mapOf("notification_battery_fresh" to true),
        intValues = mapOf("battery_left" to levels[0], "battery_right" to levels[1],
            "battery_case" to levels[2])
    )

    /**
     * The reader barrier only covers work queued before it. Its main-thread completion can
     * start another read (visibility wake, overlay or forced retry), so repeat both queues
     * until the real in-flight bit is clear. idle() never advances the future safety poll.
     */
    private fun settle(afterFirstRound: (() -> Unit)? = null): Int {
        // One wall-clock deadline for every round: the paused looper owns SystemClock.
        val startedNs = System.nanoTime()
        val timeoutNs = TimeUnit.MILLISECONDS.toNanos(SETTLE_TIMEOUT_MS)
        val sliceNs = TimeUnit.MILLISECONDS.toNanos(2)
        val main = shadowOf(Looper.getMainLooper())
        var roundObserver = afterFirstRound
        var rounds = 0
        var lastCheckNs = startedNs
        var longestGapNs = 0L
        fun remainingNs(stage: String, barrier: CountDownLatch?): Long {
            val now = System.nanoTime()
            longestGapNs = maxOf(longestGapNs, now - lastCheckNs)
            lastCheckNs = now
            val elapsedNs = now - startedNs
            if (elapsedNs >= timeoutNs) {
                fail("poll read did not come back within ${SETTLE_TIMEOUT_MS}ms " +
                    "(rounds=$rounds, waitedMs=${elapsedNs / 1_000_000}, stage=$stage, " +
                    "barrierCount=${barrier?.count}, longestGapMs=${longestGapNs / 1_000_000}, ${windowState()})")
            }
            return timeoutNs - elapsedNs
        }
        fun drainMain(stage: String, barrier: CountDownLatch? = null) {
            main.idle()
            rounds++
            remainingNs(stage, barrier)
        }
        do {
            drainMain("before-barrier")
            val done = CountDownLatch(1)
            reader().execute { done.countDown() }
            // Give the reader CPU time, still pumping main if the reader needs a callback.
            while (true) {
                val waitNs = minOf(sliceNs, remainingNs("before-await", done))
                val reached = done.await(waitNs, TimeUnit.NANOSECONDS)
                remainingNs("after-await", done)
                if (reached) break
                drainMain("awaiting-barrier", done)
            }
            drainMain("after-barrier", done)
            // A one-shot test seam after this helper's own barrier and main drain, before
            // checking real quiescence. Ordinary callers do not schedule anything here.
            roundObserver?.also {
                roundObserver = null
                it()
                remainingNs("after-observer", done)
            }
        } while (inFlight())
        println("HP_M15_SETTLE rounds=$rounds waitedMs=${(System.nanoTime() - startedNs) / 1_000_000} ${windowState()}")
        return rounds
    }

    @Before fun setup() {
        // Set WindowSession's public fixture switch before Activity setup attaches any window.
        originalWindowsMarkedVisible = System.getProperty(WINDOWS_MARKED_VISIBLE_PROPERTY)
        windowsMarkedVisibleCaptured = true
        System.setProperty(WINDOWS_MARKED_VISIBLE_PROPERTY, "true")
        BatteryUiInjector.releasePage()
        SupportLeaseFixture.resetHost()
        DeviceSupport::class.java.getDeclaredField("installed").apply { isAccessible = true }.setBoolean(DeviceSupport, false)
        activity = owner.setup().visible().get()
        SystemEnhancementGateFixture.enable(activity)
        DeviceSupport.install(activity)
        SupportLeaseFixture.grant(ADDRESS, 7)
        root = FrameLayout(activity)
        values = listOf("左耳", "右耳", "充电盒").mapIndexed { index, label ->
            val column = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            val text = TextView(activity).apply { this.text = "-"; textSize = 20f }
            column.addView(TextView(activity).apply { this.text = label; textSize = 20f },
                LinearLayout.LayoutParams(150, 50))
            column.addView(text, LinearLayout.LayoutParams(150, 50))
            root.addView(column, FrameLayout.LayoutParams(150, 100).apply { leftMargin = 20 + index * 190 })
            text
        }
        icons = List(3) { index -> ImageView(activity).apply {
            setImageResource(android.R.drawable.ic_lock_idle_low_battery)
            root.addView(this, FrameLayout.LayoutParams(20, 20).apply {
                leftMargin = 20 + index * 190; topMargin = 120
            })
        } }
        activity.setContentView(root)
        shadowOf(Looper.getMainLooper()).idle()
        root.measure(View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(150, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 600, 150)
        assertVisibleWindow("the initial battery fixture")
        host = Host(ADDRESS, activity, root, values, icons)
        set("control", api)
        set("bound", true)
        BatteryUiInjector::class.java.getDeclaredMethod("rememberController", Any::class.java)
            .apply { isAccessible = true }.invoke(BatteryUiInjector, host)
        assertTrue(root.isAttachedToWindow)
        assertTrue(root.isShown)
    }

    private fun releaseAndDrain(closeOwner: Boolean = false) {
        try {
            // Revoke the owner and cancel producers before consuming any late completion.
            BatteryUiInjector.releasePage()
        } finally {
            api.readEntered = null
            api.readRelease?.countDown()
            api.readRelease = null
            try {
                if (closeOwner) owner.close()
            } finally {
                // Robolectric resets its queue after @After. Include close()'s return trip,
                // while only a real completion is permitted to clear the singleton's bit.
                settle()
            }
        }
    }

    @After fun cleanup() {
        try {
            releaseAndDrain(closeOwner = true)
        } finally {
            if (windowsMarkedVisibleCaptured) {
                val previous = originalWindowsMarkedVisible
                if (previous == null) System.clearProperty(WINDOWS_MARKED_VISIBLE_PROPERTY)
                else System.setProperty(WINDOWS_MARKED_VISIBLE_PROPERTY, previous)
                windowsMarkedVisibleCaptured = false
            }
        }
    }

    @Test fun settleRepeatsWhenAMainEntryStartsAReadAfterItsOwnBarrier() {
        api.levels = listOf(77, 82, 50)
        apply(withController = true, force = true)
        assertEquals(listOf("77%", "82%", "50%"), display())
        api.levels = listOf(11, 22, 33)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        api.readEntered = entered
        api.readRelease = release
        var observedBusyAfterRelease = false
        try {
            settle(afterFirstRound = {
                assertFalse("the helper's own first barrier and main drain have completed", inFlight())
                val previousReads = api.snapshotReads
                android.os.Handler(Looper.getMainLooper()).post {
                    BatteryUiInjector::class.java.getDeclaredMethod("applyPreciseBattery", Any::class.java,
                        View::class.java, Context::class.java, Boolean::class.javaPrimitiveType)
                        .apply { isAccessible = true }.invoke(BatteryUiInjector, null, root, activity, true)
                }
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue("the post-barrier main entry must reach the real Binder fixture",
                    entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
                assertTrue(api.snapshotReads > previousReads)
                assertTrue("the post-barrier main entry leaves a genuine blocked read", inFlight())
                assertEquals("the held read has not painted yet", listOf("77%", "82%", "50%"), display())
                release.countDown()
                // Do not pump main here: even if Binder returns immediately, only a later
                // helper round can consume its completion. A single-round helper returns busy.
                observedBusyAfterRelease = inFlight()
                assertTrue(observedBusyAfterRelease)
            })
            assertTrue("the one-shot seam must exercise the post-barrier busy state", observedBusyAfterRelease)
            assertFalse("another real round must consume the second completion", inFlight())
            assertEquals(listOf("11%", "22%", "33%"), display())
            assertTrue(api.mainReads.isEmpty())
        } finally {
            release.countDown()
        }
    }

    @Test fun teardownDrainsABlockedRealReadBeforeAnotherBindingStarts() {
        api.levels = listOf(77, 82, 50)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        api.readEntered = entered
        api.readRelease = release
        BatteryUiInjector::class.java.getDeclaredMethod("applyPreciseBattery", Any::class.java,
            View::class.java, Context::class.java, Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(BatteryUiInjector, host, root, activity, true)
        try {
            assertTrue("the teardown fixture must enter Binder (${windowState()})",
                entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(inFlight())
            releaseAndDrain()
            assertEquals("teardown must release the real blocked fixture read", 0L, release.count)
            assertFalse("only the real completion may clear the in-flight bit", inFlight())
            assertNull(paintedOwner())
            assertEquals(0, host.renders)
            assertEquals(listOf("-", "-", "-"), display())

            val nextPage = SettingsBatteryUnknownReplayTest()
            try {
                nextPage.setup()
                nextPage.api.levels = listOf(11, 22, 33)
                nextPage.apply(withController = true, force = true)
                assertTrue("the next page must not inherit a busy reader", nextPage.api.snapshotReads > 0)
                assertFalse(inFlight())
                assertEquals(listOf("11%", "22%", "33%"), nextPage.display())
                assertEquals("the old page never receives the late paint", listOf("-", "-", "-"), display())
                assertTrue(nextPage.api.mainReads.isEmpty())
            } finally {
                nextPage.cleanup()
            }
            assertFalse("the second page's full cleanup also consumes close() callbacks", inFlight())
            assertTrue(api.mainReads.isEmpty())
        } finally {
            release.countDown()
        }
    }

    @Test fun anAllUnknownReportWithdrawsEveryPreviousPercentageOnTheNextPoll() {
        api.levels = listOf(77, 82, 50)
        apply(force = true)
        assertEquals(listOf("77%", "82%", "50%"), display())
        api.levels = listOf(-1, -1, -1)
        apply()
        assertEquals(listOf("-", "-", "-"), display())
    }

    @Test fun aPartialUnknownReportKeepsZeroAndFullBatteryDistinctFromUnknown() {
        api.levels = listOf(77, 82, 50)
        apply(force = true)
        api.levels = listOf(0, -1, 100)
        apply()
        assertEquals(listOf("0%", "-", "100%"), display())
        api.levels = listOf(-1, 0, -1)
        apply()
        assertEquals(listOf("-", "0%", "-"), display())
    }

    @Test fun theControllerReceivesItsOwnUnknownSentinelAndCannotResurrectOldValues() {
        api.levels = listOf(77, 82, 50)
        apply(withController = true, force = true)
        assertEquals(listOf(77, 82, 50), listOf(host.mLeftBattery, host.mRightBattery, host.mBoxBattery))
        api.levels = listOf(-1, 0, -1)
        val renders = host.renders
        apply()
        assertEquals("polling updates fields without invoking another native repaint", renders, host.renders)
        assertEquals(listOf(255, 0, 255), listOf(host.mLeftBattery, host.mRightBattery, host.mBoxBattery))
        host.updateUi()
        assertEquals(listOf("-", "0%", "-"), display())
        // A later native event can reset its fields even though our current snapshot is unchanged.
        host.mLeftBattery = 77
        host.mBoxBattery = 50
        host.updateUi()
        apply(withController = true, force = true)
        assertEquals(listOf(255, 0, 255), listOf(host.mLeftBattery, host.mRightBattery, host.mBoxBattery))
        assertEquals(listOf("-", "0%", "-"), display())
    }

    @Test fun anUnknownReportCanBeFollowedByAnotherRealReadingWithoutAHostRepaint() {
        api.levels = listOf(77, 82, 50)
        apply(force = true)
        api.levels = listOf(-1, -1, -1)
        apply()
        api.levels = listOf(0, 100, 1)
        apply()
        assertEquals(listOf("0%", "100%", "1%"), display())
    }

    @Test fun aSharedServiceSnapshotPaintsNewBatteryDataWithoutAnotherBinderRead() {
        api.levels = listOf(-1, -1, -1)
        apply(force = true) // Establish the live root and target lease before the Settings push.
        api.levels = listOf(11, 22, 33)
        val snapshot = ControlUiSnapshot(
            api.session, SystemClock.elapsedRealtime(), ADDRESS, connected = true, linkState = 0,
            textValues = mapOf("model_number" to "A3049", "battery_sequence" to "9",
                "battery_reading_at" to SystemClock.elapsedRealtime().coerceAtLeast(1L).toString()),
            booleanValues = mapOf("notification_battery_fresh" to true),
            intValues = mapOf("battery_left" to 11, "battery_right" to 22, "battery_case" to 33)
        )
        val readsBefore = api.snapshotReads
        serviceSnapshot(snapshot)
        assertEquals(listOf("11%", "22%", "33%"), display())
        assertEquals("the event snapshot is reused, not read from Binder again", readsBefore, api.snapshotReads)
    }

    @Test fun anExpiredServiceBatterySnapshotClearsOldPercentages() {
        api.levels = listOf(77, 82, 50)
        apply(force = true)
        assertEquals(listOf("77%", "82%", "50%"), display())
        serviceSnapshot(ControlUiSnapshot(
            api.session, SystemClock.elapsedRealtime(), ADDRESS, connected = true, linkState = 0,
            textValues = mapOf("model_number" to "A3049", "battery_sequence" to "10",
                "battery_reading_at" to "1"),
            booleanValues = mapOf("notification_battery_fresh" to false,
                "battery_left_charging" to true),
            intValues = mapOf("battery_left" to 77, "battery_right" to 82, "battery_case" to 50)
        ))
        assertEquals(listOf("-", "-", "-"), display())
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun anAsynchronousHostRewriteIsRepairedBeforeTheNextFallbackTick() {
        api.levels = listOf(77, 82, 50)
        apply(force = true)
        assertEquals(View.VISIBLE, root.windowVisibility)
        assertEquals(listOf("77%", "82%", "50%"), display())
        assertEquals("82%", expectedText(values[1]))
        assertEquals(3, watcherCount())
        val readsBefore = api.snapshotReads
        values[1].text = "10%" // HyperOS 4's stale quantized value, not just "-".
        assertTrue("a native value rewrite must enqueue one repair", hostRepairPending())
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("the coalesced repair task should run", hostRepairPending())
        settle()
        assertEquals(listOf("77%", "82%", "50%"), display())
        assertEquals("the cached authoritative snapshot repairs the host write without another Binder read",
            readsBefore, api.snapshotReads)
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun simultaneousHostRewritesRepairEverySlotWithoutReadingOrRepaintingTheHost() {
        api.levels = listOf(77, 82, 50)
        apply(force = true)
        val reads = api.snapshotReads
        val renders = host.renders
        values.forEach { it.text = "10%" }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("77%", "82%", "50%"), display())
        assertFalse(hostRepairPending())
        assertEquals(reads, api.snapshotReads)
        assertEquals(renders, host.renders)
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun pendingHostRepairCannotRestoreValuesFromBeforeANewerServicePush() {
        api.levels = listOf(77, 82, 50)
        apply(force = true)
        values.forEach { it.text = "10%" }
        serviceSnapshot(snapshot(listOf(11, 22, 33)))
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(32))
        assertEquals(listOf("11%", "22%", "33%"), display())
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun hidingThePageCancelsPendingTextRepairsAndReleasesTheirQueue() {
        api.fixedSnapshot = chargingSnapshot()
        apply(force = true)
        assertCharging("100")
        values.forEach { it.text = "10%" }
        assertTrue(hostRepairPending())
        BatteryUiInjector.onPagePaused()
        // Pause clears the real charging fields/icons through a synchronous host render.
        // Only work after that required cleanup is forbidden, not the cleanup render itself.
        assertNativeCharging("000")
        assertEquals("pause withdraws presentation without inventing failed evidence", "100", chargingBits())
        assertNull(paintedOwner())
        assertFalse(hostRepairPending())
        val afterPause = display()
        val reads = api.snapshotReads
        val renders = host.renders
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(32))
        assertEquals("a cancelled repair cannot change the post-cleanup baseline", afterPause, display())
        assertEquals("a hidden page must not start another read", reads, api.snapshotReads)
        assertEquals("a cancelled repair must not render again", renders, host.renders)
        assertNativeCharging("000")
        assertFalse(hostRepairPending())
        assertTrue(api.mainReads.isEmpty())
    }

    @Test fun separatelyBoundProxiesOfTheSameServiceShareBatteryEvents() {
        api.levels = listOf(77, 82, 50)
        apply(force = true)
        val otherProxy = object : IAirPodsControl.Default() {
            override fun asBinder() = api.asBinder()
        }
        val reads = api.snapshotReads
        serviceSnapshot(snapshot(listOf(11, 22, 33)), otherProxy)
        assertEquals(listOf("11%", "22%", "33%"), display())
        assertEquals(reads, api.snapshotReads)
    }

    @Test fun aDifferentServiceBinderCannotPaintThroughTheSharedEventPath() {
        api.levels = listOf(77, 82, 50)
        apply(force = true)
        serviceSnapshot(snapshot(listOf(11, 22, 33)), Api())
        assertEquals(listOf("77%", "82%", "50%"), display())
    }

    @Test fun aServicePushMakesAPreviouslyStartedPeriodicReadObsolete() {
        val oldLevels = listOf(77, 82, 50)
        val oldText = oldLevels.map { "$it%" }
        api.levels = oldLevels
        apply(force = true)
        assertEquals("the initial poll must paint the old values", oldText, display())
        val initialReads = api.snapshotReads
        assertTrue(initialReads > 0)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        api.readEntered = entered
        api.readRelease = release
        val writes = mutableListOf<String>()
        val stopObserving = recordBatteryTextChanges(writes)
        try {
            try {
                BatteryUiInjector::class.java.getDeclaredMethod("applyPreciseBattery", Any::class.java,
                    View::class.java, Context::class.java, Boolean::class.javaPrimitiveType)
                    .apply { isAccessible = true }.invoke(BatteryUiInjector, null, root, activity, false)
                assertTrue("the old poll must enter the fixture", entered.await(5, TimeUnit.SECONDS))
                assertEquals(initialReads + 1, api.snapshotReads)
                assertTrue("the old poll must still be in flight", inFlight())
                serviceSnapshot(snapshot(listOf(11, 22, 33)))
                assertEquals(listOf("11%", "22%", "33%"), display())
                assertNull("the push paints while the old poll is blocked", api.returnedBlockedSnapshot)
                assertEquals("the push must reuse its snapshot", initialReads + 1, api.snapshotReads)
            } finally { release.countDown() }
            settle()
            assertEquals(listOf("11%", "22%", "33%"), display())
            assertEquals("no extra poll may mask the late completion", initialReads + 1, api.snapshotReads)
            val returned = ControlUiSnapshotCodec.decode(requireNotNull(api.returnedBlockedSnapshot) {
                "the blocked poll must return its snapshot successfully after release"
            })
            assertEquals((initialReads + 1).toString(), returned.textValues["battery_sequence"])
            assertEquals(oldLevels, listOf("battery_left", "battery_right", "battery_case").map { returned.intValues[it] })
            assertFalse("old percentages must never flash back: $writes", writes.any { it in oldText })
            assertTrue("unexpected main-thread reads: ${api.mainReads}", api.mainReads.isEmpty())
        } finally { stopObserving() }
    }

    @Test fun exactIdValuesAlsoWithdrawUnknownInsteadOfLeavingTheLastNumber() {
        // The exact-id renderer is only reachable through a poll that actually painted, so
        // forbid the vacuous form: if the pump below never repaints, this test fails first.
        api.levels = listOf(77, 82, 50)
        apply(withController = true, force = true)
        assertEquals("the async tick must repaint the host once", 1, host.renders)
        val text = values[2].apply { id = android.R.id.text1; this.text = "63%" }
        val render = BatteryUiInjector::class.java.getDeclaredMethod("setBatteryText",
            Map::class.java, String::class.java, Int::class.javaPrimitiveType).apply { isAccessible = true }
        render.invoke(BatteryUiInjector, mapOf("text1" to text), "text1", -1)
        assertEquals("-", text.text.toString())
        render.invoke(BatteryUiInjector, mapOf("text1" to text), "text1", 0)
        assertEquals("0%", text.text.toString())
    }

    @Test fun unchangedValuesKeepTheCheapPathAndReleaseRestoresTheNativeFields() {
        api.levels = listOf(0, 82, 50)
        apply(withController = true, force = true)
        assertEquals("the first tick must repaint the host once", 1, host.renders)
        val renders = host.renders
        apply(withController = true)
        assertEquals(renders, host.renders)
        BatteryUiInjector.releasePage()
        assertEquals(listOf(255, 255, 255), listOf(host.mLeftBattery, host.mRightBattery, host.mBoxBattery))
        assertEquals(listOf("-", "-", "-"), display())
    }

    @Test fun aSnapshotForAnotherSessionCannotOverwriteTheCurrentPage() {
        api.levels = listOf(0, 82, 50)
        apply(force = true)
        api.session = 8
        api.levels = listOf(-1, -1, -1)
        apply(force = true)
        assertEquals(listOf("0%", "82%", "50%"), display())
    }

    @Test fun aHundredBatteryPaintsKeepEveryRemoteReadOffMainAndRepairHostResets() {
        api.levels = listOf(77, 82, 50)
        repeat(100) {
            if (it % 10 == 0) values[1].text = "-"
            apply(withController = true)
            assertEquals(listOf("77%", "82%", "50%"), display())
        }
        assertTrue("remote calls on main: ${api.mainReads}", api.mainReads.isEmpty())
    }

    @Test fun aNativeRebuildWithTheSameSlotCountIsRepairedWithinTheSamePaint() {
        api.levels = listOf(77, 82, 50)
        val oldValues = values
        val childCount = root.childCount
        host.afterRender = {
            values = values.map { old ->
                val column = old.parent as LinearLayout
                val index = column.indexOfChild(old)
                val replacement = TextView(activity).apply { text = "10%"; textSize = 20f }
                val params = old.layoutParams
                column.removeView(old)
                column.addView(replacement, index, params)
                replacement
            }
            root.measure(View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(150, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, 600, 150)
        }
        apply(withController = true, force = true)
        assertEquals(childCount, root.childCount)
        assertTrue(oldValues.none { it.isAttachedToWindow })
        assertEquals("paint repairs rebuilt slots without a second safety poll",
            listOf("77%", "82%", "50%"), display())
        assertEquals(1, host.renders)
        assertTrue(api.mainReads.isEmpty())
    }

    @Test fun aDetachedRootImmediatelyLosesItsLocalPaintAuthority() {
        api.levels = listOf(77, 82, 50)
        apply(withController = true, force = true)
        activity.setContentView(FrameLayout(activity))
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(root.isAttachedToWindow)
        BatteryUiInjector::class.java.getDeclaredMethod("pushBatteryLevels", Any::class.java,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(BatteryUiInjector, host, 11, 22, 33)
        assertEquals(listOf(77, 82, 50), listOf(host.mLeftBattery, host.mRightBattery, host.mBoxBattery))
        assertTrue(api.mainReads.isEmpty())
    }

    @Test fun anUnlaidOutNativeRebuildCannotPrimeAnEmptyCacheForTheNextPoll() {
        api.levels = listOf(77, 82, 50)
        host.afterRender = {
            values = values.map { old ->
                val column = old.parent as LinearLayout
                val index = column.indexOfChild(old)
                val replacement = TextView(activity).apply { text = "-"; textSize = 20f }
                val params = old.layoutParams
                column.removeView(old)
                column.addView(replacement, index, params)
                replacement
            }
        }
        apply(withController = true, force = true)
        val tick = BatteryUiInjector::class.java.getDeclaredField("tick")
            .apply { isAccessible = true }.get(BatteryUiInjector) as BatteryTickCache
        assertEquals("unlaid-out slots keep the next traversal eligible",
            BatteryTickCache.Pass.FULL, tick.decide(emptyList(), emptyList(), false))
        root.measure(View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(150, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 600, 150)
        apply()
        assertEquals("the next poll after layout repairs anonymous slots", listOf("77%", "82%", "50%"), display())
        assertTrue(api.mainReads.isEmpty())
    }

    @Test fun aSlowReadCannotPaintAfterPauseAndResumeOrReplaceANewBinding() {
        api.levels = listOf(77, 82, 50)
        assertVisibleWindow("the slow-read fixture")
        val startedAt = SystemClock.uptimeMillis()
        val oldEntered = CountDownLatch(1)
        val oldRelease = CountDownLatch(1)
        api.readEntered = oldEntered
        api.readRelease = oldRelease
        val replacement = Api().apply { levels = listOf(11, 22, 33) }
        val newEntered = CountDownLatch(1)
        val newRelease = CountDownLatch(1)
        replacement.readEntered = newEntered
        replacement.readRelease = newRelease
        val observedTexts = mutableListOf<String>()
        val removeWatcher = recordBatteryTextChanges(observedTexts)
        try {
            BatteryUiInjector::class.java.getDeclaredMethod("applyPreciseBattery", Any::class.java,
                View::class.java, Context::class.java, Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(BatteryUiInjector, host, root, activity, true)
            assertTrue("the old read must actually enter Binder (${windowState()})",
                oldEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            var responsive = false
            android.os.Handler(Looper.getMainLooper()).post { responsive = true }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("main remains responsive while old Binder read blocks", responsive)
            BatteryUiInjector.onPagePaused()
            BatteryUiInjector.onPageResumed()
            set("control", replacement)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("resume merged a forced read behind the old in-flight read", 1, api.snapshotReads)
            assertTrue("old read remains genuinely blocked", inFlight())
            oldRelease.countDown()
            reader().submit(Runnable {}).get(5, java.util.concurrent.TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("the stale completion must launch a real replacement read",
                newEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(1, replacement.snapshotReads)
            assertEquals("old value never flashes while the new read is blocked",
                listOf("-", "-", "-"), display())
            assertEquals("the discarded old read never reaches the controller renderer", 0, host.renders)
            assertFalse("no intermediate stale percentages may be written",
                observedTexts.any { it.contains("77%") || it.contains("82%") || it.contains("50%") })
            newRelease.countDown()
            settle()
            assertEquals("the current binding paints as soon as its own read completes",
                listOf("11%", "22%", "33%"), display())
            assertTrue("recovery does not wait for the five-second safety poll",
                SystemClock.uptimeMillis() - startedAt < 32L)
            assertTrue(api.mainReads.isEmpty())
            assertTrue(replacement.mainReads.isEmpty())
        } finally {
            oldRelease.countDown()
            newRelease.countDown()
            removeWatcher()
        }
    }

    @Test fun aLateReadCannotPaintAcrossASameAddressReconnect() {
        api.levels = listOf(77, 82, 50)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        api.readEntered = entered
        api.readRelease = release
        BatteryUiInjector::class.java.getDeclaredMethod("applyPreciseBattery", Any::class.java,
            View::class.java, Context::class.java, Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(BatteryUiInjector, host, root, activity, true)
        try {
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            SupportLeaseFixture.grant(ADDRESS, 8)
        } finally { release.countDown() }
        settle()
        assertEquals(listOf("-", "-", "-"), display())
        assertEquals(0, host.renders)
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun anAttachedBatteryPageRecoversAfterVisibilityChangesWithoutFocusOrHostRepaint() {
        api.levels = listOf(77, 82, 50)
        BatteryUiInjector::class.java.getDeclaredMethod("schedulePreciseOverlay", Any::class.java,
            View::class.java, Context::class.java).apply { isAccessible = true }
            .invoke(BatteryUiInjector, host, root, activity)
        shadowOf(Looper.getMainLooper()).idle()
        settle()
        assertEquals(listOf("77%", "82%", "50%"), display())
        assertEquals(View.VISIBLE, root.windowVisibility)
        root.visibility = View.GONE
        root.viewTreeObserver.dispatchOnGlobalLayout()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1))
        settle()
        val reads = api.snapshotReads
        assertNull(pollTask())
        api.levels = listOf(11, 22, 33)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
        settle()
        assertEquals("hidden pages perform no periodic reads", reads, api.snapshotReads)
        root.visibility = View.VISIBLE
        root.viewTreeObserver.dispatchOnGlobalLayout()
        shadowOf(Looper.getMainLooper()).idle()
        settle()
        assertEquals("a fresh capture is painted without another native repaint", listOf("11%", "22%", "33%"), display())
        assertNotNull("the low-frequency visible safety poll resumes", pollTask())
        val resumed = api.snapshotReads
        repeat(20) { root.viewTreeObserver.dispatchOnGlobalLayout() }
        shadowOf(Looper.getMainLooper()).idle()
        settle()
        assertEquals("layout churn must not create Binder reads", resumed, api.snapshotReads)
        assertTrue(api.mainReads.isEmpty())
        System.getenv("HP_RENDER_EVIDENCE_DIR")?.let { directory ->
            root.measure(View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(150, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, 600, 150)
            val image = android.graphics.Bitmap.createBitmap(root.width, root.height,
                android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(image)
            canvas.drawColor(android.graphics.Color.WHITE)
            root.draw(canvas)
            val file = java.io.File(directory, "battery-visible-after-hidden.png")
            file.parentFile.mkdirs()
            file.outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            image.recycle()
        }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aReadStartedBeforeHideCannotPaintAfterTheSameRootReturns() {
        api.levels = listOf(77, 82, 50)
        val oldEntered = CountDownLatch(1)
        val oldRelease = CountDownLatch(1)
        val newEntered = CountDownLatch(1)
        val newRelease = CountDownLatch(1)
        api.readEntered = oldEntered
        api.readRelease = oldRelease
        val observedTexts = mutableListOf<String>()
        val removeWatcher = recordBatteryTextChanges(observedTexts)
        val readsBefore = api.snapshotReads
        val startedAt = SystemClock.uptimeMillis()
        try {
            BatteryUiInjector::class.java.getDeclaredMethod("applyPreciseBattery", Any::class.java,
                View::class.java, Context::class.java, Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(BatteryUiInjector, host, root, activity, true)
            assertTrue("old real read must enter Binder", oldEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idle()
            root.visibility = View.GONE
            root.viewTreeObserver.dispatchOnGlobalLayout()
            api.levels = listOf(11, 22, 33)
            api.readEntered = newEntered
            api.readRelease = newRelease
            root.visibility = View.VISIBLE
            root.viewTreeObserver.dispatchOnGlobalLayout()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("visible wake merges its read while the old one is held", readsBefore + 1, api.snapshotReads)
            assertTrue(inFlight())
            oldRelease.countDown()
            reader().submit(Runnable {}).get(5, java.util.concurrent.TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("discarding the old generation must immediately start a real fresh read",
                newEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(readsBefore + 2, api.snapshotReads)
            assertEquals("no stale result paints while the new read is blocked", listOf("-", "-", "-"), display())
            assertEquals("a stale same-root capture cannot invoke the controller", 0, host.renders)
            assertFalse("the old percentages never flash",
                observedTexts.any { it.contains("77%") || it.contains("82%") || it.contains("50%") })
            newRelease.countDown()
            settle()
            assertEquals("the fresh capture recovers without waiting for a safety poll",
                listOf("11%", "22%", "33%"), display())
            assertTrue("same-root recovery stays inside the original 32ms window",
                SystemClock.uptimeMillis() - startedAt < 32L)
            assertTrue(api.mainReads.isEmpty())
        } finally {
            oldRelease.countDown()
            newRelease.countDown()
            removeWatcher()
            api.readEntered = null
            api.readRelease = null
        }
    }

    private fun setWindowVisibility(visibility: Int) {
        // Mirror ViewRootImpl's shared AttachInfo change, then dispatch the real window callback.
        val info = org.robolectric.util.ReflectionHelpers.getField<Any>(root, "mAttachInfo")
        org.robolectric.util.ReflectionHelpers.setField(info, "mWindowVisibility", visibility)
        activity.window.decorView.dispatchWindowVisibilityChanged(visibility)
    }

    private fun fullReadRequested(): Boolean = BatteryUiInjector::class.java.getDeclaredField("forceFullRequested")
        .apply { isAccessible = true }.getBoolean(BatteryUiInjector)

    @Test fun aWindowHiddenWhileAForcedReadIsBlockedDoesNotSpinOrStartAnotherRead() {
        api.levels = listOf(77, 82, 50)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val retryEntered = CountDownLatch(1)
        val retryRelease = CountDownLatch(1)
        api.readEntered = entered
        api.readRelease = release
        val read = BatteryUiInjector::class.java.getDeclaredMethod("applyPreciseBattery", Any::class.java,
            View::class.java, Context::class.java, Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }
        read.invoke(BatteryUiInjector, host, root, activity, true)
        try {
            assertTrue("the forced read is genuinely in flight", entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            setWindowVisibility(View.INVISIBLE)
            assertTrue("window hiding must not be replaced by a View.GONE fixture", root.isShown)
            assertEquals(View.INVISIBLE, root.windowVisibility)
            assertFalse(BatteryUiInjector::class.java.getDeclaredField("pagePaused")
                .apply { isAccessible = true }.getBoolean(BatteryUiInjector))
            assertTrue("the hidden/pause observer has not consumed the pending forced read", fullReadRequested())
            val generation = BatteryUiInjector::class.java.getDeclaredField("pageGeneration")
                .apply { isAccessible = true }
            val beforeCompletion = generation.getLong(BatteryUiInjector)
            // If the stale result starts a retry, hold that second call so a regression fails
            // finitely instead of making the paused main looper chase an unbounded producer.
            api.readEntered = retryEntered
            api.readRelease = retryRelease
            release.countDown()
            reader().submit(Runnable {}).get(5, java.util.concurrent.TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("a later hidden observer must not make this a vacuous retry test", beforeCompletion,
                generation.getLong(BatteryUiInjector))
            assertFalse("an invisible window cannot force-retry its discarded result",
                retryEntered.await(250, java.util.concurrent.TimeUnit.MILLISECONDS))
            assertEquals("only the pre-hide in-flight read is permitted", 1, api.snapshotReads)
            assertFalse(inFlight())
            assertFalse(fullReadRequested())
            assertNull(paintedOwner())
            repeat(3) { read.invoke(BatteryUiInjector, host, root, activity, true) }
            assertFalse("new forced requests also obey the same hidden-window gate",
                retryEntered.await(250, java.util.concurrent.TimeUnit.MILLISECONDS))
            assertEquals(1, api.snapshotReads)
            assertFalse(inFlight())
            assertFalse(fullReadRequested())
            assertEquals(listOf("-", "-", "-"), display())
        } finally {
            setWindowVisibility(View.VISIBLE)
            api.readEntered = null
            api.readRelease = null
            release.countDown()
            retryRelease.countDown()
            shadowOf(Looper.getMainLooper()).idle()
            settle()
        }
        api.levels = listOf(11, 22, 33)
        apply(force = true)
        assertEquals("a visible explicit event can read and paint again", listOf("11%", "22%", "33%"), display())
        assertTrue(api.mainReads.isEmpty())
    }

    private fun chargingBits(): String = BatteryUiInjector::class.java.getDeclaredMethod("chgBits")
        .apply { isAccessible = true }.invoke(BatteryUiInjector) as String

    private fun assertCharging(expected: String) {
        assertEquals("charging presentation (${windowState()})", expected, chargingBits())
        assertNativeCharging(expected)
    }

    private fun assertNativeCharging(expected: String) {
        val native = activity.charging.getChargingState()
        val state = windowState()
        expected.forEachIndexed { index, bit ->
            assertEquals("native charging field slot=$index ($state)", (bit == '1').toString(), native[index])
            assertEquals("controller-painted icon slot=$index ($state)", if (bit == '1')
                android.R.drawable.ic_lock_idle_charging else android.R.drawable.ic_lock_idle_low_battery,
                shadowOf(requireNotNull(icons[index].drawable)).createdFromResId)
        }
    }

    private fun paintedOwner(): Any? = BatteryUiInjector::class.java.getDeclaredField("paintedOwner")
        .apply { isAccessible = true }.get(BatteryUiInjector)

    /** Observe every intermediate write, not just the final text after a stale completion. */
    private fun recordBatteryTextChanges(changes: MutableList<String>): () -> Unit {
        val observed = values.map { view ->
            val watcher = object : TextWatcher {
                override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(text: Editable?) { changes.add(text.toString()) }
            }
            view.addTextChangedListener(watcher)
            view to watcher
        }
        return { observed.forEach { (view, watcher) -> view.removeTextChangedListener(watcher) } }
    }

    private fun overlayTask() = BatteryUiInjector::class.java.getDeclaredField("overlayPending")
        .apply { isAccessible = true }.get(BatteryUiInjector)

    private fun lastOverlayAt(): Long = BatteryUiInjector::class.java.getDeclaredField("lastApplyAt")
        .apply { isAccessible = true }.get(BatteryUiInjector) as Long

    private fun dispatchWindowFocus() {
        root.viewTreeObserver.javaClass.getDeclaredMethod("dispatchOnWindowFocusChange",
            java.lang.Boolean.TYPE).apply { isAccessible = true }.invoke(root.viewTreeObserver, true)
    }

    private fun visibilityWakeTask(): Any? {
        val wake = BatteryUiInjector::class.java.getDeclaredField("visibilityWake")
            .apply { isAccessible = true }.get(BatteryUiInjector)
        return PageVisibilityWake::class.java.getDeclaredField("pending")
            .apply { isAccessible = true }.get(wake)
    }

    private fun chargingSnapshot(sequence: Long = 9L) = snapshot(listOf(77, 82, 50), sequence).let {
        it.copy(booleanValues = it.booleanValues + ("battery_left_charging" to true))
    }

    private fun chargingBroadcast(frame: ControlUiSnapshot, sent: Long = SystemClock.elapsedRealtime()): android.content.Intent {
        val support = requireNotNull(DeviceSupport.enhancedLease(ADDRESS))
        return android.content.Intent(me.hyperpods.bridge.service.AirPodsControlService.ACTION_CHARGING_STATE)
            .putExtra("support_publisher", support.publisher).putExtra("support_session", frame.sessionId)
            .putExtra(me.hyperpods.bridge.service.AirPodsControlService.EXTRA_DEVICE_ADDRESS, ADDRESS)
            .putExtra(me.hyperpods.bridge.service.AirPodsControlService.EXTRA_MODEL_NUMBER, "A3049")
            .putExtra(me.hyperpods.bridge.service.AirPodsControlService.EXTRA_BATTERY_SEQUENCE,
                frame.textValues.getValue("battery_sequence").toLong())
            .putExtra(me.hyperpods.bridge.service.AirPodsControlService.EXTRA_CHARGING_READING_AT,
                frame.textValues.getValue("battery_reading_at").toLong())
            .putExtra(me.hyperpods.bridge.service.AirPodsControlService.EXTRA_CHARGING_PUBLISHED_AT, sent)
            .putExtra(me.hyperpods.bridge.service.AirPodsControlService.EXTRA_CHARGING_LEFT, true)
    }

    private fun advanceWithLease(seconds: Int) {
        val publisher = requireNotNull(DeviceSupport.enhancedLease(ADDRESS)).publisher
        repeat(seconds / 5) {
            SupportLeaseFixture.grant(ADDRESS, api.session, publisher = publisher)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(5))
            settle()
        }
    }

    @Test fun repeatedSnapshotReadsDoNotRefreshChargingAndNewObservationRestoresIt() {
        val frame = chargingSnapshot()
        api.fixedSnapshot = frame
        apply(force = true)
        serviceSnapshot(frame)
        assertCharging("100")
        repeat(8) {
            advanceWithLease(5)
            apply()
            serviceSnapshot(frame) // even a callback carrying the identical observation is not a keepalive
        }
        assertCharging("000")
        api.fixedSnapshot = chargingSnapshot(10)
        apply()
        assertCharging("100")
    }

    @Test fun stableThirtySecondPublicationsKeepChargingVisibleButMissingPushExpires() {
        val frame = chargingSnapshot()
        api.fixedSnapshot = frame
        apply(force = true)
        repeat(3) {
            advanceWithLease(30)
            assertCharging("100")
            BatteryUiInjector.onChargingState(chargingBroadcast(frame))
            assertCharging("100")
        }
        advanceWithLease(40)
        assertCharging("000")
        apply()
        assertEquals("a stale poll cannot keep the icon alive", "000", chargingBits())
    }

    @Test fun failedPollWithdrawsChargingAndCachedSnapshotCannotReviveIt() {
        val frame = chargingSnapshot()
        api.fixedSnapshot = frame
        apply(force = true)
        assertCharging("100")
        advanceWithLease(5)
        api.failRead = true
        apply()
        assertCharging("000")
        api.failRead = false
        apply()
        serviceSnapshot(frame)
        assertCharging("000")
        advanceWithLease(5)
        BatteryUiInjector.onChargingState(chargingBroadcast(frame))
        assertCharging("100") // A new authenticated publication restores the real host and icons.
    }

    @Test fun pauseRevokesNativeChargingBeforeExpiryAndAFailedResumeCannotResurrectIt() {
        api.fixedSnapshot = chargingSnapshot()
        apply(force = true)
        assertCharging("100")
        BatteryUiInjector.onPagePaused()
        assertNativeCharging("000")
        assertEquals("hide clears presentation without inventing a failed observation", "100", chargingBits())
        assertNull("clearing a display must not retain read authority", paintedOwner())
        val reads = api.snapshotReads
        api.failRead = true
        advanceWithLease(40)
        assertNotNull("lease expiry must not mask paused cleanup", DeviceSupport.enhancedLease(ADDRESS))
        assertEquals("paused page performs no periodic read", reads, api.snapshotReads)
        assertCharging("000")
        assertVisibleWindow("the failed-resume fixture")
        BatteryUiInjector.onPageResumed()
        shadowOf(Looper.getMainLooper()).idle()
        settle()
        assertVisibleWindow("the failed-resume completion")
        assertTrue("resume actually attempted its first read (${windowState()})", api.snapshotReads > reads)
        assertNull("a failed resume must not grant paint authority", paintedOwner())
        assertCharging("000")
        api.failRead = false
        api.fixedSnapshot = chargingSnapshot(10)
        apply(force = true)
        assertCharging("100")
        assertTrue(api.mainReads.isEmpty())
    }

    @Test fun aHiddenWindowPushPreservesCleanupOwnershipUntilPauseAndANewVisibleRead() {
        api.fixedSnapshot = chargingSnapshot()
        apply(force = true)
        assertCharging("100")
        val painted = paintedOwner()
        assertNotNull("a real visible paint must establish cleanup ownership", painted)
        val reads = api.snapshotReads
        val previousOverlayAt = lastOverlayAt()
        try {
            setWindowVisibility(View.INVISIBLE)
            assertTrue("the attached view remains shown while its window is hidden", root.isShown)
            assertEquals(View.INVISIBLE, root.windowVisibility)
            assertFalse("neither layout nor pause has observed the hidden window yet",
                BatteryUiInjector::class.java.getDeclaredField("pagePaused")
                    .apply { isAccessible = true }.getBoolean(BatteryUiInjector))
            serviceSnapshot(chargingSnapshot(10).let {
                it.copy(booleanValues = it.booleanValues + ("battery_left_charging" to false))
            })
            assertSame("a rejected hidden push cannot consume the identity needed to clear native state",
                painted, paintedOwner())
            assertEquals("a hidden push cannot start another Binder read", reads, api.snapshotReads)
            assertCharging("100")
            BatteryUiInjector.onPagePaused()
            assertNativeCharging("000")
            assertNull("pause revocation must not preserve paint authority", paintedOwner())
            api.fixedSnapshot = chargingSnapshot(11)
            setWindowVisibility(View.VISIBLE)
            assertVisibleWindow("the hidden-push resume fixture")
            assertTrue("fixture reaches resume within the real 32ms throttle window",
                SystemClock.uptimeMillis() - previousOverlayAt < 32L)
            BatteryUiInjector.onPageResumed()
            shadowOf(Looper.getMainLooper()).idle()
            settle()
            assertVisibleWindow("the hidden-push resume completion")
            assertTrue("the resumed read itself completes before the old 32ms threshold",
                SystemClock.uptimeMillis() - previousOverlayAt < 32L)
            assertTrue("resume completed a genuinely new visible read (${windowState()})", api.snapshotReads > reads)
            assertCharging("100")
            assertTrue(api.mainReads.isEmpty())
        } finally {
            setWindowVisibility(View.VISIBLE)
        }
    }

    @Test fun aHiddenDisconnectAndFailedFirstRebindReadLeaveNativeChargingCleared() {
        api.fixedSnapshot = chargingSnapshot()
        apply(force = true)
        assertCharging("100")
        root.visibility = View.GONE
        root.viewTreeObserver.dispatchOnGlobalLayout()
        assertNativeCharging("000")
        assertNull(paintedOwner())
        val connection = BatteryUiInjector::class.java.getDeclaredField("connection")
            .apply { isAccessible = true }.get(BatteryUiInjector) as android.content.ServiceConnection
        val component = android.content.ComponentName(activity,
            me.hyperpods.bridge.service.AirPodsControlService::class.java)
        connection.onServiceDisconnected(component)
        val reads = api.snapshotReads
        advanceWithLease(40)
        assertNotNull("lease expiry must not mask hidden cleanup", DeviceSupport.enhancedLease(ADDRESS))
        assertEquals("hidden disconnect does not start fallback reads", reads, api.snapshotReads)
        assertCharging("000")
        api.failRead = true
        set("boundContext", activity.applicationContext)
        connection.onServiceConnected(component, api.asBinder())
        root.visibility = View.VISIBLE
        root.viewTreeObserver.dispatchOnGlobalLayout()
        assertVisibleWindow("the failed-rebind fixture")
        shadowOf(Looper.getMainLooper()).idle()
        settle()
        assertVisibleWindow("the failed-rebind completion")
        assertTrue("the visible rebound page attempted its first read (${windowState()})", api.snapshotReads > reads)
        assertNull(paintedOwner())
        assertCharging("000")
        api.failRead = false
        api.fixedSnapshot = chargingSnapshot(10)
        apply(force = true)
        assertCharging("100")
        assertTrue(api.mainReads.isEmpty())
    }

    @Test fun anOldPaintCannotClearAReplacementRootWhoseFirstReadFailed() {
        api.fixedSnapshot = chargingSnapshot()
        apply(force = true)
        assertCharging("100")
        val replacementRoot = FrameLayout(activity)
        val replacementIcons = List(3) { ImageView(activity).apply {
            setImageResource(android.R.drawable.ic_lock_idle_charging)
            replacementRoot.addView(this, FrameLayout.LayoutParams(20, 20))
        } }
        activity.addContentView(replacementRoot, android.view.ViewGroup.LayoutParams(600, 150))
        assertVisibleWindow("the replacement fixture", replacementRoot)
        val replacement = Host(ADDRESS, activity, replacementRoot,
            List(3) { TextView(activity) }, replacementIcons)
        BatteryUiInjector::class.java.getDeclaredMethod("rememberController", Any::class.java)
            .apply { isAccessible = true }.invoke(BatteryUiInjector, replacement)
        activity.charging.mIsRightCharging = "true" // The replacement owns native state now.
        val nativeBefore = activity.charging.getChargingState()
        val renders = host.renders
        val reads = api.snapshotReads
        api.failRead = true
        BatteryUiInjector::class.java.getDeclaredMethod("applyPreciseBattery", Any::class.java,
            View::class.java, Context::class.java, Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(BatteryUiInjector, replacement, replacementRoot, activity, true)
        settle()
        assertVisibleWindow("the failed replacement completion", replacementRoot)
        assertTrue("the replacement really attempted its failing read (${windowState(replacementRoot)})",
            api.snapshotReads > reads)
        assertNull(paintedOwner())
        BatteryUiInjector.onPagePaused()
        advanceWithLease(40)
        assertNotNull("the replacement keeps a live support lease", DeviceSupport.enhancedLease(ADDRESS))
        assertEquals("the old painted identity cannot touch a new root's context", nativeBefore,
            activity.charging.getChargingState())
        assertEquals("old controller must not render into its replacement", renders, host.renders)
        assertEquals(0, replacement.renders)
        replacementIcons.forEach { assertEquals(android.R.drawable.ic_lock_idle_charging,
            shadowOf(requireNotNull(it.drawable)).createdFromResId) }
        assertTrue(api.mainReads.isEmpty())
    }

    @Test fun aSynchronousRootSwapDuringHiddenCleanupCannotRenderTheNextControllerOrItsMovedIcons() {
        api.fixedSnapshot = chargingSnapshot()
        apply(force = true)
        assertCharging("100")
        val second = Host(ADDRESS, activity, root, values, icons)
        BatteryUiInjector::class.java.getDeclaredMethod("rememberController", Any::class.java)
            .apply { isAccessible = true }.invoke(BatteryUiInjector, second)
        BatteryUiInjector::class.java.getDeclaredMethod("syncNativeCharging", Any::class.java)
            .apply { isAccessible = true }.invoke(BatteryUiInjector, second)
        val replacementRoot = FrameLayout(activity)
        val replacement = Host(ADDRESS, activity, replacementRoot,
            List(3) { TextView(activity) }, icons)
        val renders = host.renders
        var swapped = false
        host.afterRender = {
            // The second old controller still holds these same icon objects. Moving them
            // makes any erroneous second render a real write into the new page's icons.
            icons.forEach { icon ->
                root.removeView(icon)
                replacementRoot.addView(icon, FrameLayout.LayoutParams(20, 20))
                icon.setImageResource(android.R.drawable.ic_lock_idle_charging)
            }
            activity.addContentView(replacementRoot, android.view.ViewGroup.LayoutParams(600, 150))
            BatteryUiInjector::class.java.getDeclaredMethod("rememberController", Any::class.java)
                .apply { isAccessible = true }.invoke(BatteryUiInjector, replacement)
            BatteryUiInjector::class.java.getDeclaredMethod("rememberRoot", View::class.java)
                .apply { isAccessible = true }.invoke(BatteryUiInjector, replacementRoot)
            activity.charging.mIsLeftCharging = "true"
            activity.charging.mIsRightCharging = "true"
            activity.charging.mIsBoxCharging = "true"
            swapped = true
        }
        BatteryUiInjector.onPagePaused()
        assertTrue("cleanup actually entered the first native render and synchronously swapped roots", swapped)
        assertEquals(renders + 1, host.renders)
        assertEquals("cleanup must stop before its next captured controller", 0, second.renders)
        assertEquals(0, replacement.renders)
        assertEquals(listOf("true", "true", "true"), activity.charging.getChargingState())
        icons.forEach { icon ->
            assertSame(replacementRoot, icon.parent)
            assertEquals("old cleanup cannot rewrite an icon now owned by the replacement",
                android.R.drawable.ic_lock_idle_charging, shadowOf(requireNotNull(icon.drawable)).createdFromResId)
        }
        assertNull("a root swap during revocation grants no paint authority", paintedOwner())
        assertTrue(api.mainReads.isEmpty())
    }

    @Test fun disconnectAndLateOldSessionCannotAlterCurrentCharging() {
        val frame = chargingSnapshot()
        api.fixedSnapshot = frame
        apply(force = true)
        assertCharging("100")
        serviceSnapshot(frame.copy(connected = false, sessionId = api.session - 1))
        assertCharging("100")
        val old = chargingBroadcast(frame.copy(sessionId = api.session - 1))
            .putExtra(me.hyperpods.bridge.service.AirPodsControlService.EXTRA_CHARGING_LEFT, false)
        BatteryUiInjector.onChargingState(old)
        assertCharging("100")
        serviceSnapshot(frame.copy(connected = false))
        assertCharging("000")
        serviceSnapshot(frame)
        assertCharging("000")
    }

    @Test fun theRealServiceChargingBroadcastRenewsTheReceiverWithoutRestampingItsReading() {
        val context = activity.application
        me.hyperpods.bridge.SystemHostFixture.install(context, "com.android.settings")
        SupportLeaseFixture.resetPublisher(context)
        me.hyperpods.bridge.protocol.DeviceSupportChannel.publish(context, ADDRESS, "A3049", api.session, true)
        val token = requireNotNull(me.hyperpods.bridge.protocol.DeviceSupportChannel.token(ADDRESS))
        BatteryUiInjector.releasePage()
        SupportLeaseFixture.grant(ADDRESS, api.session, publisher = token.publisher)
        set("control", api)
        set("bound", true)
        BatteryUiInjector::class.java.getDeclaredMethod("rememberController", Any::class.java)
            .apply { isAccessible = true }.invoke(BatteryUiInjector, host)
        val frame = chargingSnapshot()
        api.fixedSnapshot = frame
        apply(force = true)
        assertCharging("100")
        val service = Robolectric.buildService(me.hyperpods.bridge.service.AirPodsControlService::class.java).get()
        val publish = service.javaClass.getDeclaredMethod("publishChargingState", ControlUiSnapshot::class.java)
            .apply { isAccessible = true }
        advanceWithLease(30)
        me.hyperpods.bridge.protocol.DeviceSupportChannel.publish(context, ADDRESS, "A3049", api.session, true)
        publish.invoke(service, frame)
        val broadcast = shadowOf(context).broadcastIntents.last {
            it.action == me.hyperpods.bridge.service.AirPodsControlService.ACTION_CHARGING_STATE
        }
        BatteryUiInjector.onChargingState(broadcast)
        advanceWithLease(10)
        assertCharging("100") // The initial poll is already older than the 35-second signal TTL.
        advanceWithLease(30)
        assertCharging("000")
        BatteryUiInjector.onChargingState(broadcast) // The original stamped dispatch cannot be replayed.
        assertCharging("000")
    }

    @Test fun aChargingTransitionFromASharedSnapshotUpdatesNativeFieldsAndIconsWithoutAnotherRead() {
        api.levels = listOf(77, 82, 50)
        apply(force = true)
        assertCharging("000")
        val reads = api.snapshotReads
        val frame = chargingSnapshot(100)
        serviceSnapshot(frame)
        assertCharging("100")
        serviceSnapshot(frame.copy(textValues = frame.textValues + ("battery_sequence" to "101"),
            booleanValues = frame.booleanValues + ("battery_left_charging" to false)))
        assertCharging("000")
        assertEquals(reads, api.snapshotReads)
    }

    @Test fun invalidOrOutOfOrderChargingBroadcastsCannotAlterTheNativePresentation() {
        val frame = chargingSnapshot()
        api.fixedSnapshot = frame
        apply(force = true)
        assertCharging("100")
        advanceWithLease(5)
        val service = me.hyperpods.bridge.service.AirPodsControlService
        val malformed = listOf(
            chargingBroadcast(frame).apply { removeExtra(service.EXTRA_CHARGING_READING_AT) },
            chargingBroadcast(frame).apply { removeExtra(service.EXTRA_CHARGING_PUBLISHED_AT) },
            chargingBroadcast(frame).apply { removeExtra(service.EXTRA_BATTERY_SEQUENCE) },
            chargingBroadcast(frame).putExtra(service.EXTRA_CHARGING_PUBLISHED_AT, SystemClock.elapsedRealtime() + 1),
            chargingBroadcast(frame).putExtra(service.EXTRA_CHARGING_READING_AT, SystemClock.elapsedRealtime() + 1),
            chargingBroadcast(frame).putExtra(service.EXTRA_BATTERY_SEQUENCE, 8L),
            chargingBroadcast(frame).putExtra("support_publisher", -1L),
            chargingBroadcast(frame).putExtra("support_session", api.session - 1)
        )
        malformed.forEach { intent ->
            BatteryUiInjector.onChargingState(intent.putExtra(service.EXTRA_CHARGING_LEFT, false))
            assertCharging("100")
        }
        val newer = chargingSnapshot(10)
        BatteryUiInjector.onChargingState(chargingBroadcast(newer).putExtra(service.EXTRA_CHARGING_LEFT, false))
        assertCharging("000")
        // The newer real observation is distinguishable even in the same millisecond.
        BatteryUiInjector.onChargingState(chargingBroadcast(newer.copy(
            textValues = newer.textValues + ("battery_sequence" to "11"))))
        assertCharging("100")
        BatteryUiInjector.onChargingState(chargingBroadcast(newer).putExtra(service.EXTRA_CHARGING_LEFT, false))
        assertCharging("100")
    }

    @Test fun theOriginalBatteryDeadlineClearsNativeChargingEvenAfterARecentKeepalive() {
        advanceWithLease(1_200)
        val now = SystemClock.elapsedRealtime()
        val frame = chargingSnapshot().let { it.copy(textValues = it.textValues +
            ("battery_reading_at" to (now - me.hyperpods.bridge.protocol.BatteryFreshness.STALE_AFTER_MS + 1_000).toString())) }
        api.fixedSnapshot = frame
        apply(force = true)
        BatteryUiInjector.onChargingState(chargingBroadcast(frame))
        assertCharging("100")
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(1_001))
        assertCharging("000")
    }

    @Test fun aReplacementServiceBindingWithdrawsNativeChargingBeforeItsFirstRead() {
        val frame = chargingSnapshot()
        api.fixedSnapshot = frame
        apply(force = true)
        assertCharging("100")
        val oldPublication = chargingBroadcast(frame)
        advanceWithLease(5)
        val replacement = Api().apply { fixedSnapshot = frame }
        val connection = BatteryUiInjector::class.java.getDeclaredField("connection")
            .apply { isAccessible = true }.get(BatteryUiInjector) as android.content.ServiceConnection
        set("boundContext", activity.applicationContext)
        connection.onServiceConnected(android.content.ComponentName(activity,
            me.hyperpods.bridge.service.AirPodsControlService::class.java), replacement.asBinder())
        assertCharging("000") // Assert the replacement boundary before its queued first read.
        shadowOf(Looper.getMainLooper()).idle()
        settle()
        assertTrue("the replacement's queued first read really completed", replacement.snapshotReads > 0)
        assertCharging("000") // The replacement's identical cached report cannot revive the old charge.
        serviceSnapshot(frame) // The prior Binder cannot publish into the replacement page.
        serviceSnapshot(frame, replacement)
        BatteryUiInjector.onChargingState(oldPublication)
        assertCharging("000")
        advanceWithLease(5)
        replacement.fixedSnapshot = chargingSnapshot(10)
        apply(force = true)
        assertCharging("100")
        assertTrue(api.mainReads.isEmpty())
        assertTrue(replacement.mainReads.isEmpty())
    }

    private fun pollTask() = BatteryUiInjector::class.java.getDeclaredField("pollRunnable")
        .apply { isAccessible = true }.get(BatteryUiInjector)

    @Test fun aRapidHiddenVisibleEdgeStartsAFreshReadWithoutAnActivityPause() {
        api.levels = listOf(77, 82, 50)
        apply(withController = true, force = true)
        assertEquals(listOf("77%", "82%", "50%"), display())
        assertNull("the initial visible overlay has completed", overlayTask())
        val overlayAt = lastOverlayAt()
        val readsBeforeHide = api.snapshotReads
        root.visibility = View.GONE
        root.viewTreeObserver.dispatchOnGlobalLayout()
        assertNull("hiding cancels the visible safety poll", pollTask())
        assertNull("hiding revokes the paint owner", paintedOwner())
        assertFalse("this is a visibility edge, not an Activity pause",
            BatteryUiInjector::class.java.getDeclaredField("pagePaused")
                .apply { isAccessible = true }.getBoolean(BatteryUiInjector))
        api.levels = listOf(11, 22, 33)
        root.visibility = View.VISIBLE
        root.viewTreeObserver.dispatchOnGlobalLayout()
        assertVisibleWindow("the fast visible edge")
        shadowOf(Looper.getMainLooper()).idle()
        settle()
        assertTrue("the entire real hide/show read completes inside the previous overlay's 32ms gap",
            SystemClock.uptimeMillis() - overlayAt < 32L)
        assertEquals("the visibility edge starts exactly one new real read", readsBeforeHide + 1, api.snapshotReads)
        assertEquals(listOf("11%", "22%", "33%"), display())
        assertNotNull(paintedOwner())
        assertNotNull(pollTask())
        assertTrue(api.mainReads.isEmpty())
    }

    @Test fun repeatedFocusRepaintsRemainThrottledAfterTheOverlayHasCompleted() {
        api.levels = listOf(77, 82, 50)
        apply(withController = true, force = true)
        val overlayAt = lastOverlayAt()
        val readsAfterOverlay = api.snapshotReads
        assertNull("pending de-duplication cannot explain this control group", overlayTask())
        assertFalse(inFlight())
        api.levels = listOf(11, 22, 33)
        repeat(20) {
            // Each real observer callback is consumed separately, after pending is already clear.
            dispatchWindowFocus()
            assertNotNull("the real focus observer must actually enqueue its wake", visibilityWakeTask())
            shadowOf(Looper.getMainLooper()).idle()
            settle()
            assertNull(visibilityWakeTask())
            assertNull(overlayTask())
            assertFalse(inFlight())
            assertEquals("ordinary focus repaint inside 32ms must not issue Binder reads",
                readsAfterOverlay, api.snapshotReads)
        }
        assertTrue("the control group never crosses the regular throttle interval",
            SystemClock.uptimeMillis() - overlayAt < 32L)
        assertEquals("ordinary throttled repaints cannot update from an unread fixture value",
            listOf("77%", "82%", "50%"), display())
        assertTrue(api.mainReads.isEmpty())
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aVisibleMinuteUsesTwelveSafetyReadsAndAHiddenMinuteUsesNone() {
        api.levels = listOf(77, 82, 50)
        BatteryUiInjector::class.java.getDeclaredMethod("schedulePreciseOverlay", Any::class.java,
            View::class.java, Context::class.java).apply { isAccessible = true }
            .invoke(BatteryUiInjector, host, root, activity)
        shadowOf(Looper.getMainLooper()).idle()
        settle()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(200))
        settle()
        val visibleStart = api.snapshotReads
        val publisher = requireNotNull(DeviceSupport.enhancedLease(ADDRESS)).publisher
        repeat(12) { step ->
            // Keep the real 30-second presentation lease alive as the connected service does.
            // Renew the same publisher/session; changing publisher would replace the card owner.
            if (step % 4 == 0) SupportLeaseFixture.grant(ADDRESS, api.session, publisher = publisher)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(5))
            settle()
        }
        assertEquals("steady visible page uses one fallback read per five seconds",
            12, api.snapshotReads - visibleStart)
        assertEquals(listOf("77%", "82%", "50%"), display())
        BatteryUiInjector.onPagePaused()
        val hiddenStart = api.snapshotReads
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMinutes(1))
        settle()
        assertEquals(hiddenStart, api.snapshotReads)
        assertNull(pollTask())
        assertTrue(api.mainReads.isEmpty())
        println("HP_POWER2 visible_reads_per_minute=${api.snapshotReads - visibleStart} hidden_reads_per_minute=0")
    }

    // COEXIST-TEST-20261208: local real-name hosts, never a private paint/scheduling entry.
    private data class HookCard(
        val root: FrameLayout,
        val values: List<TextView>,
        val icons: List<ImageView>,
        val handler: android.os.Handler,
        val controller: plugin.settings.java.tws.MiuiHeadsetBatteryAirPods,
    )

    private data class HookWrite(val slot: Int, val text: String, val fields: List<Int>,
        val currentRoot: View?, val renders: Int, val icons: List<Int>)

    private fun hookFields(card: HookCard) = listOf(card.controller.mLeftBattery,
        card.controller.mRightBattery, card.controller.mBoxBattery)

    private fun hookRoot(): View? = (BatteryUiInjector::class.java.getDeclaredField("lastRoot")
        .apply { isAccessible = true }.get(BatteryUiInjector) as WeakReference<*>?)?.get() as? View

    private fun hookIcons(card: HookCard) = card.icons.map {
        shadowOf(requireNotNull(it.drawable)).createdFromResId
    }

    private fun hookDisplay(card: HookCard) = card.values.map { it.text.toString() }

    private fun assertHookPaint(card: HookCard, writes: List<HookWrite>, levels: List<Int>, label: String,
        nativeRenderExpected: Boolean = true) {
        val expectedText = levels.map { "$it%" }
        val expectedIcons = List(3) { android.R.drawable.ic_lock_idle_low_battery }
        assertTrue("$label must include real text writes", writes.isNotEmpty())
        writes.forEach { write ->
            assertTrue("$label write slot is a real card value", write.slot in expectedText.indices)
            assertEquals("$label slot ${write.slot} never flashes another value", expectedText[write.slot], write.text)
            assertEquals("$label writes occur after the complete native field update", levels, write.fields)
            assertSame("$label write belongs to the production current root", card.root, write.currentRoot)
            assertEquals("$label write observes the correct per-root icon state", expectedIcons, write.icons)
            if (nativeRenderExpected) {
                // The native original records render-request, its real production after hook
                // returns, and only then does paintSnapshot write this precise text. Therefore
                // this currentRoot/fields observation is post-renderWithSystem reentry, not
                // merely the earlier onBatteryChanged entry callback's root observation.
                assertTrue("$label precise write follows native render and its real after callback", write.renders > 0)
            } else assertEquals("$label ctrl-null handoff must not fabricate native renders", 0, write.renders)
        }
        val renderRequests = card.controller.replayEvents.filter { it.stage == "render-request" }
        val renderEvents = card.controller.replayEvents.filter {
            it.stage == "render-request" || it.stage == "render-apply"
        }
        assertTrue("$label all native render observations stay with their host root and fields",
            renderEvents.all { it.root === card.root && it.fields == levels })
        if (nativeRenderExpected) {
            assertTrue("$label has an observed native render request", renderRequests.isNotEmpty())
            assertTrue("$label render request pairs with post-after writes on the same root and fields",
                renderRequests.all { it.root === card.root && it.fields == levels })
        } else assertTrue("$label ctrl-null handoff has no native render request", renderRequests.isEmpty())
    }

    private fun makeHookCard(reuseInitial: Boolean): HookCard {
        val cardRoot = if (reuseInitial) root else FrameLayout(activity)
        val cardValues = if (reuseInitial) values else listOf("左耳", "右耳", "充电盒").mapIndexed { index, label ->
            val column = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            val text = TextView(activity).apply { this.text = "-"; textSize = 20f }
            column.addView(TextView(activity).apply { this.text = label; textSize = 20f },
                LinearLayout.LayoutParams(150, 50))
            column.addView(text, LinearLayout.LayoutParams(150, 50))
            cardRoot.addView(column, FrameLayout.LayoutParams(150, 100).apply { leftMargin = 20 + index * 190 })
            text
        }
        val cardIcons = if (reuseInitial) icons else List(3) { index -> ImageView(activity).apply {
            setImageResource(android.R.drawable.ic_lock_idle_low_battery)
            cardRoot.addView(this, FrameLayout.LayoutParams(20, 20).apply {
                leftMargin = 20 + index * 190; topMargin = 120
            })
        } }
        val device = requireNotNull(android.bluetooth.BluetoothAdapter.getDefaultAdapter())
            .getRemoteDevice(ADDRESS)
        val handler = android.os.Handler(Looper.getMainLooper())
        val controller = plugin.settings.java.tws.MiuiHeadsetBatteryAirPods(device, activity,
            cardRoot, handler).apply {
            replayValues = cardValues
            replayIcons = cardIcons
            replayCharging = { activity.charging.getChargingState() }
        }
        assertEquals("the production target resolver must use the native BluetoothDevice", ADDRESS,
            DeviceSupport.target(controller))
        return HookCard(cardRoot, cardValues, cardIcons, handler, controller)
    }

    private fun attachHookCard(card: HookCard) {
        activity.addContentView(card.root, FrameLayout.LayoutParams(600, 150).apply { topMargin = 180 })
        val parent = card.root.parent as android.view.ViewGroup
        parent.measure(View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(450, View.MeasureSpec.EXACTLY))
        parent.layout(0, 0, 600, 450)
        root.layout(0, 0, 600, 150)
        card.root.measure(View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(150, View.MeasureSpec.EXACTLY))
        card.root.layout(0, 180, 600, 330)
        assertHookCardVisible(card)
    }

    private fun assertHookCardVisible(card: HookCard) {
        assertVisibleWindow("the real-name hook card", card.root)
        assertNotNull("a visible card must have a real window token", card.root.windowToken)
        assertTrue("the root must have nonzero measured bounds", card.root.width > 0 && card.root.height > 0)
        card.values.forEach { assertTrue("every visible value has real layout bounds",
            it.isShown && it.width > 0 && it.height > 0) }
    }

    private fun assertCoexistingCards(old: HookCard, next: HookCard) {
        assertHookCardVisible(old)
        assertHookCardVisible(next)
        assertSame("both cards coexist in the same real window", old.root.windowToken, next.root.windowToken)
        val oldBounds = android.graphics.Rect()
        val nextBounds = android.graphics.Rect()
        assertTrue(old.values[0].getGlobalVisibleRect(oldBounds))
        assertTrue(next.values[0].getGlobalVisibleRect(nextBounds))
        assertFalse("the visible value slots must not occlude each other",
            android.graphics.Rect.intersects(oldBounds, nextBounds))
    }

    private fun recordHookWrites(card: HookCard, writes: MutableList<HookWrite>): () -> Unit {
        val observers = card.values.mapIndexed { index, view ->
            val watcher = object : TextWatcher {
                override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(text: Editable?) {
                    writes.add(HookWrite(index, text.toString(), hookFields(card), hookRoot(),
                        card.controller.replayEvents.count { it.stage == "render-request" }, hookIcons(card)))
                }
            }
            view.addTextChangedListener(watcher)
            view to watcher
        }
        return { observers.forEach { (view, watcher) -> view.removeTextChangedListener(watcher) } }
    }

    /** No simulated-time advance; a queued reader barrier plus main consumption proves quiescence. */
    private fun pumpHookUntil(stage: String, condition: () -> Boolean) {
        val started = System.nanoTime()
        val main = shadowOf(Looper.getMainLooper())
        while (!condition()) {
            main.idle()
            if ((System.nanoTime() - started) / 1_000_000 >= SETTLE_TIMEOUT_MS)
                fail("$stage exceeded the unchanged ${SETTLE_TIMEOUT_MS}ms budget (${windowState()})")
            Thread.yield()
        }
        main.idle()
    }

    @Suppress("UNCHECKED_CAST")
    private fun installBatteryReplayHooks(): () -> Unit {
        val types = listOf(plugin.settings.java.tws.MiuiHeadsetBattery::class.java,
            plugin.settings.java.tws.MiuiHeadsetBatteryAirPods::class.java)
        val loader = requireNotNull(types.last().classLoader)
        val members = types.flatMap { it.declaredMethods.toList() }.filter {
            !it.isSynthetic && !it.isBridge && !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                it.name !in listOf("toString", "hashCode", "equals")
        }.toSet()
        assertTrue("the genuine native entry is among production's eligible members",
            members.any { it.name == "onBatteryChanged" && it.parameterTypes.size == 3 })
        for (absent in listOf(HostAnchors.TWS_AIRPODS_SINGLE, HostAnchors.HEADSET_STATE,
            HostAnchors.JAVA_ACTIVITY, HostAnchors.AIRPODS_FRAGMENT, HostAnchors.ANC_CONTROLLER, HostAnchors.WEAR_CTRL))
            assertNull("this local fixture must not activate unrelated native hook families",
                XposedHelpers.findClassIfExists(absent, loader))
        val registrations = HookRegistration::class.java.getDeclaredField("registrations")
            .apply { isAccessible = true }.get(HookRegistration)
        val installed = SuccessfulRegistration::class.java.getDeclaredField("installed")
            .apply { isAccessible = true }.get(registrations) as MutableSet<Pair<String, java.lang.reflect.Member>>
        val classKeys = BatteryUiInjector::class.java.getDeclaredField("hookedClasses")
            .apply { isAccessible = true }.get(BatteryUiInjector) as MutableSet<String>
        val missing = BatteryUiInjector::class.java.getDeclaredField("reportedMissing")
            .apply { isAccessible = true }.get(BatteryUiInjector) as MutableSet<String>
        val pluginField = BatteryUiInjector::class.java.getDeclaredField("pluginCl").apply { isAccessible = true }
        val previousPlugin = pluginField.get(BatteryUiInjector)
        assertTrue("an unrelated live plugin loader cannot be replaced by a test",
            previousPlugin == null || previousPlugin === loader)
        val originalHooks = LinkedHashMap(XposedBridge.hooks)
        val originalInstalled = installed.toSet()
        val originalClassKeys = classKeys.toSet()
        val originalMissing = missing.toSet()
        val ownedClassKeys = types.map { "${it.name}@${System.identityHashCode(loader)}" }.toSet()
        val ownedMissing = setOf(HostAnchors.TWS_AIRPODS_SINGLE,
            "${HostAnchors.HEADSET_STATE}#getChargingState@${System.identityHashCode(loader)}")
        assertTrue("all eligible members must be free of every existing owner",
            installed.none { registration -> members.any { it == registration.second } })
        assertTrue("no fixture callback may predate this installation", members.none { originalHooks.containsKey(it) })
        assertTrue("an orphan class-key must not silently skip real installation",
            ownedClassKeys.none { it in originalClassKeys })
        val callbacks = linkedMapOf<java.lang.reflect.Member, XC_MethodHook>()
        var closed = false
        val close: () -> Unit = {
            if (!closed) {
                var cleanupFailure: Throwable? = null
                fun attempt(action: () -> Unit) {
                    try { action() } catch (failure: Throwable) {
                        val first = cleanupFailure
                        if (first == null) cleanupFailure = failure
                        else if (first !== failure) first.addSuppressed(failure)
                    }
                }
                // Continue every precise cleanup even if one identity/conservation check fails.
                members.forEach { member ->
                    val registration = "BatteryUiInjector" to member
                    val captured = callbacks[member]
                    if (captured != null) {
                        val current = XposedBridge.hooks[member]
                        attempt {
                            check(current === captured) {
                                "another callback replaced this local owner's hook for $member"
                            }
                        }
                        // Exact Unhook removes only this callback, never an unknown replacement.
                        attempt { XC_MethodHook.Unhook(member, captured).unhook() }
                    } else {
                        // A partial onPluginClassLoader failure may precede callback capture. Only
                        // attribute it when this invocation added the exact owner/member entry and
                        // no other owner claims that member; otherwise preserve the unknown hook.
                        val newlyRegistered = registration !in originalInstalled && registration in installed
                        val otherOwner = installed.any { it.second == member && it != registration }
                        if (newlyRegistered && !otherOwner) {
                            val current = XposedBridge.hooks[member]
                            if (current != null) {
                                attempt { XC_MethodHook.Unhook(member, current).unhook() }
                            }
                        } else if (XposedBridge.hooks.containsKey(member)) {
                            attempt { error("cannot attribute uncaptured callback for $member; preserving it") }
                        }
                    }
                    if (registration !in originalInstalled) attempt { installed.remove(registration) }
                }
                ownedClassKeys.forEach { key ->
                    if (key !in originalClassKeys) attempt { classKeys.remove(key) }
                }
                ownedMissing.forEach { key ->
                    if (key !in originalMissing) attempt { missing.remove(key) }
                }
                attempt {
                    if (previousPlugin == null) {
                        val currentPlugin = pluginField.get(BatteryUiInjector)
                        if (currentPlugin === loader) pluginField.set(BatteryUiInjector, null)
                        else check(currentPlugin == null) {
                            "pluginCl changed to an unrelated loader; preserving it"
                        }
                    } else check(pluginField.get(BatteryUiInjector) === previousPlugin) {
                        "pre-existing pluginCl identity changed during local cleanup"
                    }
                }
                attempt {
                    check(originalHooks == XposedBridge.hooks) {
                        "unrelated callbacks or hook identities changed during local cleanup"
                    }
                }
                attempt { check(originalInstalled == installed.toSet()) { "owner/member registration delta survived cleanup" } }
                attempt { check(originalClassKeys == classKeys.toSet()) { "class-key delta survived cleanup" } }
                attempt { check(originalMissing == missing.toSet()) { "missing-anchor delta survived cleanup" } }
                closed = true // Every attributable operation above was attempted, even on failure.
                cleanupFailure?.let { throw it }
            }
        }
        try {
            BatteryUiInjector.onPluginClassLoader(loader)
            members.forEach { member ->
                callbacks[member] = requireNotNull(XposedBridge.hooks[member]) {
                    "production did not register eligible fixture member $member"
                }
            }
            assertEquals(originalInstalled + members.map { "BatteryUiInjector" to it }, installed.toSet())
            assertEquals(originalClassKeys + ownedClassKeys, classKeys.toSet())
            assertEquals(originalHooks.keys + members, XposedBridge.hooks.keys)
            return close
        } catch (failure: Throwable) {
            try { close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    private fun dispatchNativeBatteryChanged(card: HookCard) {
        val method = card.controller.javaClass.getDeclaredMethod("onBatteryChanged",
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        assertTrue("the actual production callback is installed",
            XposedBridge.hooks.containsKey(method))
        val before = hookFields(card)
        val entries = card.controller.replayEvents.count { it.stage == "battery-entry" }
        XposedBridge.invokeHooked(method, card.controller,
            before[0], before[1], before[2])
        assertEquals("the dispatcher executes the native original exactly once", entries + 1,
            card.controller.replayEvents.count { it.stage == "battery-entry" })
        assertEquals("the unchanged native branch must not fabricate service values", before,
            card.controller.replayEvents.last { it.stage == "battery-return" }.fields)
        assertSame("the native entry's real after callback remembers this root", card.root, hookRoot())
    }

    private fun closeHookReplay(cards: List<HookCard>, stopObservers: List<() -> Unit>,
        closeHooks: () -> Unit, releases: List<CountDownLatch> = emptyList()) {
        var cleanupFailure: Throwable? = null
        fun attempt(action: () -> Unit) {
            try { action() } catch (failure: Throwable) {
                val first = cleanupFailure
                if (first == null) cleanupFailure = failure
                else if (first !== failure) first.addSuppressed(failure)
            }
        }
        // Never let one teardown failure skip latch release, callback cancellation, drain, or hooks.
        attempt { BatteryUiInjector.releasePage() }
        releases.forEach { latch -> attempt { latch.countDown() } }
        cards.forEach { card -> card.controller.replayPending.forEach { task ->
            attempt { card.controller.mHandler.get()?.removeCallbacks(task) }
        } }
        attempt { releaseAndDrain() }
        stopObservers.asReversed().forEach { stop -> attempt { stop() } }
        attempt { closeHooks() }
        cleanupFailure?.let { throw it }
    }

    @Test fun aCoexistingVisibleRootGetsItsFirstReadThroughTheInstalledHostHook() {
        val closeHooks = installBatteryReplayHooks()
        val cards = mutableListOf<HookCard>()
        val observers = mutableListOf<() -> Unit>()
        try {
            val old = makeHookCard(reuseInitial = true).also { cards.add(it) }
            val next = makeHookCard(reuseInitial = false).also { cards.add(it) }
            val oldWrites = mutableListOf<HookWrite>()
            val nextWrites = mutableListOf<HookWrite>()
            observers.add(recordHookWrites(old, oldWrites))
            observers.add(recordHookWrites(next, nextWrites))
            api.levels = listOf(77, 82, 50)
            dispatchNativeBatteryChanged(old)
            settle()
            assertEquals(listOf("77%", "82%", "50%"), hookDisplay(old))
            assertEquals(listOf(77, 82, 50), hookFields(old))
            assertHookPaint(old, oldWrites, listOf(77, 82, 50), "initial old-root paint")
            assertTrue("the captured 10ms native renderer has not supplied this first frame",
                old.controller.replayEvents.none { it.stage == "render-apply" })
            assertNull(overlayTask())
            assertFalse(inFlight())
            val overlayAt = lastOverlayAt()
            val reads = api.snapshotReads
            val oldFields = hookFields(old)
            val oldIcons = hookIcons(old)
            val oldRenders = old.controller.replayEvents.size
            oldWrites.clear()
            attachHookCard(next)
            assertCoexistingCards(old, next)
            api.levels = listOf(11, 22, 33)
            dispatchNativeBatteryChanged(next)
            settle()
            assertTrue("a new root's first real read finishes inside the prior 32ms window",
                SystemClock.uptimeMillis() - overlayAt < 32L)
            assertEquals("the installed new-host callback must not lose its first read", reads + 1, api.snapshotReads)
            assertEquals(listOf("11%", "22%", "33%"), hookDisplay(next))
            assertEquals(listOf(11, 22, 33), hookFields(next))
            assertEquals(List(3) { android.R.drawable.ic_lock_idle_low_battery }, hookIcons(next))
            assertSame(next.root, hookRoot())
            assertHookPaint(next, nextWrites, listOf(11, 22, 33), "first new-root paint")
            assertTrue("the handoff must not write the old visible card", oldWrites.isEmpty())
            assertEquals(oldFields, hookFields(old))
            assertEquals(oldIcons, hookIcons(old))
            assertEquals(oldRenders, old.controller.replayEvents.size)
            assertTrue(next.controller.replayEvents.none { it.stage == "render-apply" })
            assertTrue(api.mainReads.isEmpty())
        } finally {
            closeHookReplay(cards, observers, closeHooks)
        }
    }

    @Test fun anOldBlockedHookReadCannotPaintEitherRootAfterAVisibleRootHandoff() {
        val closeHooks = installBatteryReplayHooks()
        val cards = mutableListOf<HookCard>()
        val observers = mutableListOf<() -> Unit>()
        val oldEntered = CountDownLatch(1)
        val oldRelease = CountDownLatch(1)
        val nextEntered = CountDownLatch(1)
        val nextRelease = CountDownLatch(1)
        try {
            val old = makeHookCard(reuseInitial = true).also { cards.add(it) }
            val next = makeHookCard(reuseInitial = false).also { cards.add(it) }
            val oldWrites = mutableListOf<HookWrite>()
            val nextWrites = mutableListOf<HookWrite>()
            observers.add(recordHookWrites(old, oldWrites))
            observers.add(recordHookWrites(next, nextWrites))
            api.levels = listOf(77, 82, 50)
            dispatchNativeBatteryChanged(old)
            settle()
            assertEquals(listOf("77%", "82%", "50%"), hookDisplay(old))
            assertHookPaint(old, oldWrites, listOf(77, 82, 50), "initial old-root paint")
            // Establish an ordinarily eligible old read. This is before the handoff window.
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(32))
            settle()
            api.readEntered = oldEntered
            api.readRelease = oldRelease
            val reads = api.snapshotReads
            dispatchNativeBatteryChanged(old)
            pumpHookUntil("old host callback reaches its real background read") { oldEntered.count == 0L }
            assertEquals(reads + 1, api.snapshotReads)
            assertTrue(inFlight())
            val overlayAt = lastOverlayAt()
            assertHookPaint(old, oldWrites, listOf(77, 82, 50), "old-root writes before blocked-read handoff")
            oldWrites.clear()
            val oldFields = hookFields(old)
            val oldIcons = hookIcons(old)
            val oldEvents = old.controller.replayEvents.size
            attachHookCard(next)
            assertCoexistingCards(old, next)
            dispatchNativeBatteryChanged(next)
            // Api captured the old Bundle and both old latches before signalling oldEntered.
            api.levels = listOf(11, 22, 33)
            api.readEntered = nextEntered
            api.readRelease = nextRelease
            val oldBarrier = CountDownLatch(1)
            reader().execute { oldBarrier.countDown() }
            oldRelease.countDown()
            pumpHookUntil("the old worker and its main completion are consumed") {
                oldBarrier.count == 0L && (nextEntered.count == 0L || !inFlight())
            }
            assertEquals("the replacement read must really enter, not wait for a safety poll", 0L, nextEntered.count)
            assertEquals("exactly the old and new real reads occurred", reads + 2, api.snapshotReads)
            assertTrue("the replacement read remains genuinely blocked", inFlight())
            assertTrue("handoff and old completion stay within the old ordinary throttle window",
                SystemClock.uptimeMillis() - overlayAt < 32L)
            assertSame(next.root, hookRoot())
            assertEquals(listOf("-", "-", "-"), hookDisplay(next))
            assertEquals(listOf(255, 255, 255), hookFields(next))
            assertTrue("no transient old snapshot may flash into the replacement", nextWrites.isEmpty())
            assertTrue("the stale completion may not repaint its still-visible old root", oldWrites.isEmpty())
            assertEquals(oldFields, hookFields(old))
            assertEquals(oldIcons, hookIcons(old))
            assertEquals(oldEvents, old.controller.replayEvents.size)
            nextRelease.countDown()
            settle()
            assertTrue(SystemClock.uptimeMillis() - overlayAt < 32L)
            assertEquals(listOf("11%", "22%", "33%"), hookDisplay(next))
            assertEquals(listOf(11, 22, 33), hookFields(next))
            assertEquals(List(3) { android.R.drawable.ic_lock_idle_low_battery }, hookIcons(next))
            assertHookPaint(next, nextWrites, listOf(11, 22, 33), "unblocked replacement-root paint",
                nativeRenderExpected = false)
            assertTrue(oldWrites.isEmpty())
            assertEquals(oldFields, hookFields(old))
            assertEquals(oldIcons, hookIcons(old))
            assertEquals(oldEvents, old.controller.replayEvents.size)
            assertTrue(next.controller.replayEvents.none { it.stage == "render-apply" })
            assertTrue(api.mainReads.isEmpty())
        } finally {
            closeHookReplay(cards, observers, closeHooks, listOf(oldRelease, nextRelease))
        }
    }

    @Test fun detachingTheOldRootBeforeTheSameHookHandoffRestoresTheFirstRead() {
        val closeHooks = installBatteryReplayHooks()
        val cards = mutableListOf<HookCard>()
        val observers = mutableListOf<() -> Unit>()
        try {
            val old = makeHookCard(reuseInitial = true).also { cards.add(it) }
            val next = makeHookCard(reuseInitial = false).also { cards.add(it) }
            val oldWrites = mutableListOf<HookWrite>()
            val nextWrites = mutableListOf<HookWrite>()
            observers.add(recordHookWrites(old, oldWrites))
            observers.add(recordHookWrites(next, nextWrites))
            api.levels = listOf(77, 82, 50)
            dispatchNativeBatteryChanged(old)
            settle()
            assertEquals(listOf("77%", "82%", "50%"), hookDisplay(old))
            assertHookPaint(old, oldWrites, listOf(77, 82, 50), "initial old-root paint")
            assertSame(old.root, hookRoot())
            assertNull(overlayTask())
            val overlayAt = lastOverlayAt()
            val reads = api.snapshotReads
            (old.root.parent as android.view.ViewGroup).removeView(old.root)
            assertFalse("detach reaches the current observer before it is replaced", old.root.isAttachedToWindow)
            assertNull("real hidden cleanup revokes the previous paint", paintedOwner())
            assertNull("real hidden cleanup cancels the old safety poll", pollTask())
            val oldFields = hookFields(old)
            val oldIcons = hookIcons(old)
            val oldEvents = old.controller.replayEvents.size
            oldWrites.clear()
            attachHookCard(next)
            api.levels = listOf(11, 22, 33)
            dispatchNativeBatteryChanged(next)
            settle()
            assertTrue("the detach control uses the identical fast handoff window",
                SystemClock.uptimeMillis() - overlayAt < 32L)
            assertEquals("detach must not require the five-second fallback", reads + 1, api.snapshotReads)
            assertEquals(listOf("11%", "22%", "33%"), hookDisplay(next))
            assertEquals(listOf(11, 22, 33), hookFields(next))
            assertEquals(List(3) { android.R.drawable.ic_lock_idle_low_battery }, hookIcons(next))
            assertSame(next.root, hookRoot())
            assertHookPaint(next, nextWrites, listOf(11, 22, 33), "detach-control new-root paint")
            assertTrue("no post-detach write may target the old root", oldWrites.isEmpty())
            assertEquals(oldFields, hookFields(old))
            assertEquals(oldIcons, hookIcons(old))
            assertEquals(oldEvents, old.controller.replayEvents.size)
            assertTrue(next.controller.replayEvents.none { it.stage == "render-apply" })
            assertTrue(api.mainReads.isEmpty())
        } finally {
            closeHookReplay(cards, observers, closeHooks)
        }
    }

    private class Api : IAirPodsControl.Default() {
        var session = 7L
        var levels = listOf(-1, -1, -1)
        var snapshotReads = 0
        var fixedSnapshot: ControlUiSnapshot? = null
        var failRead = false
        val mainReads = java.util.concurrent.CopyOnWriteArrayList<String>()
        var readEntered: CountDownLatch? = null
        var readRelease: CountDownLatch? = null
        @Volatile var returnedBlockedSnapshot: android.os.Bundle? = null
            private set
        private fun read(name: String) { if (Looper.myLooper() == Looper.getMainLooper()) mainReads.add(name) }
        private val binder = Binder().apply { attachInterface(this@Api, NativeUiSnapshotTransaction.DESCRIPTOR) }
        override fun asBinder() = binder
        override fun isConnected(): Boolean { read("connected"); return true }
        override fun getConnectedDeviceAddress(): String { read("address"); return ADDRESS }
        override fun getModelNumber(): String { read("model"); return "A3049" }
        override fun getUiSnapshot(): android.os.Bundle {
            snapshotReads++
            read("snapshot")
            check(!failRead) { "synthetic Binder failure" }
            fixedSnapshot?.let { return ControlUiSnapshotCodec.encode(it) }
            val state = ControlUiSnapshotCodec.encode(ControlUiSnapshot(session,
            SystemClock.elapsedRealtime(), ADDRESS, true, 0,
            mapOf("model_number" to "A3049", "battery_sequence" to "$snapshotReads",
                "battery_reading_at" to SystemClock.elapsedRealtime().coerceAtLeast(1L).toString()),
            booleanValues = mapOf("notification_battery_fresh" to true),
            intValues = mapOf("battery_left" to levels[0], "battery_right" to levels[1], "battery_case" to levels[2])))
            val entered = readEntered
            val release = readRelease
            entered?.countDown()
            if (release != null) {
                check(release.await(5, TimeUnit.SECONDS))
                // A timeout is caught by the snapshot reader and must never count as a return.
                returnedBlockedSnapshot = state
            }
            return state
        }
    }
    companion object {
        private const val ADDRESS = "00:11:22:33:44:55"
        private const val SETTLE_TIMEOUT_MS = 5_000L
        private const val WINDOWS_MARKED_VISIBLE_PROPERTY = "robolectric.areWindowsMarkedVisible"
    }
}
