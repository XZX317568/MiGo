package me.hyperpods.bridge.xposed

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.GradientDrawable
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.miui.circulateplus.world.headset.HeadSetsDetail
import de.robv.android.xposed.XposedBridge
import java.io.File
import java.time.Duration
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.IAirPodsControl
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "zh-rCN-w360dp-h640dp-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HubRecoveryReplayTest {
    private val tag = "hyperpods_hub_noise_row"
    private val labels = listOf("通透", "自适应", "降噪")
    private val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
    private val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private var live = 3
    private val address = "00:11:22:33:44:55"
    private class Properties(private val address: String) {
        fun getString(key: String, default: String): String = if (key == "bluetooth_mac") address else default
    }
    private class Device(@JvmField val deviceProperties: Properties)
    private class Headset(@JvmField val mac: String?)
    private var modelNumber = "A3049"
    private var result = AirPodsResult.OK
    private val commands = mutableListOf<Int>()
    private var peerPhase: String? = null
    private var peerOccupancy = "remote_media"
    private var physicalSession = 7L
    private var reconnectAtCommand = false
    private val snapshotReads = java.util.concurrent.atomic.AtomicInteger()
    private val mainSnapshotReads = java.util.concurrent.atomic.AtomicInteger()
    private var afterSnapshot: (() -> Unit)? = null
    private var duringWiringReport: (() -> Unit)? = null
    private var originalDispatch: ((Runnable) -> Boolean)? = null

    init {
        resetRecordedHubHooks()
        ModuleStrings.resetForTest()
        activity.setContentView(root)
        SystemEnhancementGateFixture.enable(activity)
        SupportLeaseFixture.resetHost()
        // resetForTest clears the entitlement listeners; recreate this host process's subscription.
        DeviceSupport::class.java.getDeclaredField("installed").apply { isAccessible = true }
            .setBoolean(DeviceSupport, false)
        DeviceSupport::class.java.getDeclaredField("lastActive").apply { isAccessible = true }
            .set(DeviceSupport, null)
        SupportLeaseFixture.grant(address)
        class Api : IAirPodsControl.Default() {
            private val binder: android.os.IBinder by lazy { android.os.Binder().apply {
                attachInterface(this@Api, NativeUiSnapshotTransaction.DESCRIPTOR)
            } }
            override fun asBinder(): android.os.IBinder = binder
            override fun getNoiseMode() = live
            override fun getModelNumber(): String = this@HubRecoveryReplayTest.modelNumber
            override fun getConnectedDeviceAddress() = address
            override fun isConnected() = true
            override fun reportHostWiring(wired: Boolean, detail: String?): Boolean {
                duringWiringReport?.also { duringWiringReport = null }?.invoke()
                return false
            }
            override fun getUiSnapshot(): android.os.Bundle {
                snapshotReads.incrementAndGet()
                if (Looper.myLooper() == Looper.getMainLooper()) mainSnapshotReads.incrementAndGet()
                return me.hyperpods.bridge.backend.ControlUiSnapshotCodec.encode(
                me.hyperpods.bridge.backend.ControlUiSnapshot(physicalSession, android.os.SystemClock.elapsedRealtime(),
                    address, true, 0, textValues = mapOf("model_number" to this@HubRecoveryReplayTest.modelNumber) +
                        peerPhase?.let { mapOf("peer_phase" to it, "peer_occupancy" to peerOccupancy,
                            "peer_generation" to "9") }.orEmpty(),
                    booleanValues = mapOf("enhancement_entitled" to true, "enhancements_paused" to false,
                        "peer_can_return" to (peerPhase == "idle" || peerPhase == "failed")),
                    intValues = mapOf("noise_mode" to live))).also {
                    afterSnapshot?.also { afterSnapshot = null }?.invoke()
                }
            }
            override fun setNoiseModeIntent(mode: Int, token: String?, retry: Boolean): Int {
                if (reconnectAtCommand) { physicalSession++; reconnectAtCommand = false }
                commands += mode; return result
            }
            override fun setExtendedConfigJson(json: String): Int {
                if (reconnectAtCommand) { physicalSession++; reconnectAtCommand = false }
                val edit = org.json.JSONObject(json)
                if (edit.getString("schema") != "hyperpods.mode.v1") return AirPodsResult.ERR_UNSUPPORTED
                if (edit.getLong("session") != physicalSession || edit.getString("address") != address)
                    return AirPodsResult.ERR_NOT_READY
                return setNoiseModeIntent(edit.getInt("mode"), edit.getString("token"), edit.getBoolean("retry"))
            }
        }
        originalDispatch = field("binderDispatch").get(null) as (Runnable) -> Boolean
        field("binderDispatch").set(null, { task: Runnable ->
            android.os.Handler(Looper.getMainLooper()).post {
                Thread(task, "replay-hub-binder").apply { start(); join(5_000); check(!isAlive) }
            }; true
        })
        field("peerSnapshotReader").set(null, ReplaySnapshotReader.create())
        field("control").set(null, Api())
        field("lastKnownMode").setInt(null, 3)
        idle(1600)
    }

    @After fun reset() {
        @Suppress("UNCHECKED_CAST")
        val recoveries = field("watchedRoots").get(null) as MutableMap<View, HubRowRecovery>
        recoveries.toMap().forEach { (view, recovery) -> recovery.onViewDetachedFromWindow(view) }
        recoveries.clear()
        @Suppress("UNCHECKED_CAST")
        val owned = field("ownedRoots").get(null) as Map<View, DeviceSupportRegistry.Lease>
        owned.keys.toList().forEach { call("withdraw", it) }
        (field("removeSupportListener").get(null) as? (() -> Unit))?.invoke()
        field("removeSupportListener").set(null, null)
        activity.setContentView(View(activity))
        activity.finish()
        field("control").set(null, null)
        field("peerSnapshotReader").set(null, NativeUiSnapshotReader.shared)
        field("binderDispatch").set(null, originalDispatch)
        resetRecordedHubHooks()
        ModuleStrings.resetForTest()
    }

    private fun resetRecordedHubHooks() {
        val registrations = HookRegistration::class.java.getDeclaredField("registrations")
            .apply { isAccessible = true }.get(HookRegistration)
        @Suppress("UNCHECKED_CAST")
        val installed = SuccessfulRegistration::class.java.getDeclaredField("installed")
            .apply { isAccessible = true }.get(registrations) as MutableSet<Pair<String, java.lang.reflect.Member>>
        installed.filter { it.first == "HyperPods/HubArt" }.forEach { key ->
            XposedBridge.hooks.remove(key.second)
            installed.remove(key)
        }
        val listener = NativeHubArt::class.java.getDeclaredField("supportListener").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (listener.get(NativeHubArt) as? (() -> Unit))?.invoke()
        listener.set(NativeHubArt, null)
        val handler = NativeHubArt::class.java.getDeclaredField("handler").apply { isAccessible = true }
            .get(NativeHubArt) as android.os.Handler
        @Suppress("UNCHECKED_CAST")
        val ticks = NativeHubArt::class.java.getDeclaredField("ticks").apply { isAccessible = true }
            .get(NativeHubArt) as MutableMap<View, Runnable>
        ticks.values.forEach(handler::removeCallbacks)
        ticks.clear()
        (NativeHubArt::class.java.getDeclaredField("targets").apply { isAccessible = true }
            .get(NativeHubArt) as MutableMap<*, *>).clear()
    }

    private fun field(name: String) = CirculateInjector::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun call(name: String, vararg args: Any?) {
        val m = CirculateInjector::class.java.declaredMethods.single { it.name == name }
        m.isAccessible = true
        m.invoke(CirculateInjector, *args)
    }
    private fun settled(name: String, vararg args: Any?) { call(name, *args); idle(80) }
    private val owners = mutableListOf<Any>()
    private fun bindTarget(view: View) {
        val owner = xe.t(view, Device(Properties(address)))
        owners += owner
        NativeHubArt.refresh(view, owner, field("control").get(null) as IAirPodsControl)
    }
    private fun watch(view: View = root) { bindTarget(view); call("ensureWatcher", view, activity as Context, "replay"); idle(200) }
    private fun attach(view: View = root) { bindTarget(view); settled("attachTo", view, activity as Context, "replay") }
    private fun idle(ms: Long = 0) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun volume(card: LinearLayout) = TextView(activity).apply {
        text = "音量"; textSize = 12f; setTextColor(0x99FFFFFF.toInt()); card.addView(this)
    }
    private fun more(card: LinearLayout): View = TextView(activity).apply {
        text = "更多设置"; isClickable = true; textSize = 16f; gravity = 17
        setTextColor(-1)
        background = GradientDrawable().apply { cornerRadius = 28f; setColor(0xFF383838.toInt()) }
        card.addView(this, LinearLayout.LayoutParams(-1, 70))
    }
    private fun fallback(card: View = root) = card.findViewWithTag<ViewGroup>(tag)
    private fun cells(card: View = root) = HubNoiseRow.modeCells(fallback(card)!!)
    private fun layout() = root.viewTreeObserver.dispatchOnGlobalLayout()
    private fun host(card: LinearLayout, modes: List<String> = labels): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        addView(TextView(activity).apply { text = "噪声控制" })
        val bar = LinearLayout(activity)
        modes.forEach { label -> bar.addView(TextView(activity).apply { text = label; isClickable = true }) }
        addView(bar)
        card.addView(this, 0)
    }

    /** The real detail card is a separate window from the previously bound device chooser. */
    private fun detail(deviceAddress: String? = address): Pair<HeadSetsDetail, LinearLayout> {
        bindTarget(root)
        NativeHubArt.install(activity.classLoader, { field("control").get(null) as? IAirPodsControl }, {})
        val view = XposedBridge.constructHooked(HeadSetsDetail::class.java.getConstructor(Context::class.java),
            activity) as HeadSetsDetail
        // Actual ROM: the attached device has no bluetooth_mac; only the headset owns mac.
        view.deviceForTest = Device(Properties(""))
        view.headsetForTest = deviceAddress?.let { Headset(it) }
        val card = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        view.addView(card, ViewGroup.LayoutParams(-1, -2))
        volume(card); more(card)
        host(card, listOf("通透", "降噪", "关闭"))
        activity.setContentView(view)
        // Deliberately do not use watch()/attach(): those helpers pre-bind a synthetic xe.t.
        call("ensureWatcher", view, activity as Context, "window")
        idle(200)
        return view to card
    }

    private fun touch(cell: View) {
        val now = android.os.SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 10f, 10f, 0)
        val up = MotionEvent.obtain(now, now + 20, MotionEvent.ACTION_UP, 10f, 10f, 0)
        try {
            assertTrue(cell.dispatchTouchEvent(down))
            assertTrue(cell.dispatchTouchEvent(up))
            idle(200)
        } finally { down.recycle(); up.recycle() }
    }

    @Test fun actualDetailWindowUsesItsOwnIdentityAndTouchSendsAllThreeModes() {
        val (view, card) = detail()
        assertEquals(address, NativeHubArt.targetAddress(view))
        val actual = HubNoiseRow.modeCells(card)
        assertEquals(labels, actual.map { it.first })
        assertNull(fallback(view))
        view.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 360, 640)
        actual.forEach { (_, cell) -> touch(cell) }
        assertEquals(listOf(2, 3, 1), commands)
        live = 1
        idle(3000)
        settled("mirrorAllRoots")
        assertTrue(actual.last().second.isSelected)
        assertFalse(actual.first().second.isSelected)
    }

    @Test fun actualDetailLateIdentityRecoversAndNeverBorrowsTheChooserDevice() {
        val (view, card) = detail(null)
        assertNull(NativeHubArt.targetAddress(view))
        assertEquals(listOf("通透", "降噪", "关闭"), HubNoiseRow.modeCells(card).map { it.first })
        HubNoiseRow.modeCells(card).first().second.performClick().also { idle(200) }
        assertTrue(commands.isEmpty())
        view.headsetForTest = Headset(address)
        idle(5000)
        assertEquals(labels, HubNoiseRow.modeCells(card).map { it.first })
        val cell = HubNoiseRow.modeCells(card).first().second
        val oldClick = clickListener(cell)
        view.headsetForTest = Headset("66:77:88:99:AA:BB")
        assertEquals("66:77:88:99:AA:BB", NativeHubArt.targetAddress(view))
        oldClick.onClick(cell)
        assertTrue(commands.isEmpty())
        view.headsetForTest = null
        assertNull(NativeHubArt.targetAddress(view))
        oldClick.onClick(cell)
        idle(5000)
        assertTrue(commands.isEmpty())
        assertEquals(listOf("通透", "降噪", "关闭"), HubNoiseRow.modeCells(card).map { it.first })
    }

    @Test fun actualDetailNeverFallsBackToAttachedDeviceForMissingOrMalformedHeadsetMac() {
        val (view, card) = detail(null)
        view.deviceForTest = Device(Properties(address))
        for (mac in listOf(null, "", "not-a-mac", "001122334455")) {
            view.headsetForTest = Headset(mac)
            assertNull(NativeHubArt.targetAddress(view))
            idle(5000)
            assertEquals(listOf("通透", "降噪", "关闭"), HubNoiseRow.modeCells(card).map { it.first })
            HubNoiseRow.modeCells(card).first().second.performClick().also { idle(200) }
            assertTrue(commands.isEmpty())
        }
    }

    @Test fun actualDetailDetachInvalidatesOldClicksAndReattachRecoversSameView() {
        val (view, card) = detail()
        val cell = HubNoiseRow.modeCells(card).first().second
        assertEquals(labels, HubNoiseRow.modeCells(card).map { it.first })
        val oldClick = clickListener(cell)
        activity.setContentView(View(activity))
        oldClick.onClick(cell)
        assertTrue(commands.isEmpty())
        activity.setContentView(view)
        idle(5000)
        oldClick.onClick(cell)
        assertTrue(commands.isEmpty())
        cell.performClick().also { idle(200) }
        assertEquals(listOf(2), commands)
    }

    @Test fun actualDetailRetainsSessionAndEntitlementChecksBeforeSending() {
        val (view, card) = detail()
        assertEquals(address, NativeHubArt.targetAddress(view))
        val cell = HubNoiseRow.modeCells(card).first().second
        physicalSession++
        cell.performClick().also { idle(200) }
        assertTrue("a matching address cannot renew an expired physical session", commands.isEmpty())
        physicalSession--
        setEnhancementPaused(true)
        cell.performClick().also { idle(200) }
        assertTrue("paused enhancements never send commands", commands.isEmpty())
    }

    @Test fun excludedBeatsModelNeverReceivesAnAirPodsFallbackOrControl() {
        modelNumber = "A1914"
        volume(root); more(root); attach()
        assertNull(fallback())
        assertTrue(commands.isEmpty())
        modelNumber = "A3049"; attach()
        assertEquals(labels, cells().map { it.first })
    }

    @Test fun reconnectAfterLiveSnapshotCannotRenewAHubClickIntoTheNewSession() {
        volume(root); more(root); attach()
        reconnectAtCommand = true
        cells().first().second.performClick().also { idle(200) }
        assertTrue("last snapshot check is not the service's physical admission lock", commands.isEmpty())
        SupportLeaseFixture.grant(address, session = physicalSession)
        idle()
        attach()
        cells().last().second.performClick().also { idle(200) }
        assertEquals(listOf(1), commands)
    }

    @Test fun oldServiceSchemaRejectionShowsAVersionRecoveryAndDoesNotRetry() {
        volume(root); more(root); attach()
        result = AirPodsResult.ERR_UNSUPPORTED
        cells().first().second.performClick().also { idle(200) }
        idle(5000)
        assertEquals(listOf(2), commands)
        assertEquals(activity.getString(me.hyperpods.bridge.R.string.scoped_control_service_unsupported),
            org.robolectric.shadows.ShadowToast.getTextOfLatestToast().toString())
    }

    @Test fun realServiceOperationReplacesHubTapBeforeGraceAndDoesNotReportAnotherEntrysFailure() {
        me.hyperpods.bridge.service.ModeCrossSurfaceReplayTest.Fixture(address).use { service ->
            val original = field("control").get(null)
            try {
                field("control").set(null, service.binder)
                SupportLeaseFixture.grant(address, session = 1)
                volume(root); more(root); attach()
                cells().last().second.performClick().also { idle(200) } // Hub ANC.
                service.advance(121)
                service.request(2, "another-entry-transparency")
                settled("mirrorAllRoots")
                assertTrue("new shared target must bypass the old local tap grace", cells().first().second.isSelected)
                assertFalse(cells().last().second.isSelected)
                val pendingText = activity.getString(me.hyperpods.bridge.R.string.notification_card_pending,
                    activity.getString(me.hyperpods.bridge.R.string.mode_transparency))
                fun hasPending(view: View): Boolean = view.isShown && (
                    view is TextView && view.text.toString() == pendingText ||
                        view is ViewGroup && (0 until view.childCount).any { hasPending(view.getChildAt(it)) })
                val pendingCell = cells().first().second
                fun icon(cell: View) = (cell as com.miui.circulate.world.headset.ui.HeadsetSelectItemView).z
                assertFalse("normal pending must not insert a footer", hasPending(root))
                assertEquals("pending retains the ordinary selected icon", 255, icon(pendingCell).imageAlpha)
                assertEquals("mode labels keep full contrast", 1f, pendingCell.alpha, 0f)
                assertEquals(pendingText, androidx.core.view.ViewCompat.getStateDescription(pendingCell))
                settled("mirrorAllRoots")
                assertEquals("repeated reports must not progressively dim the button",
                    255, icon(pendingCell).imageAlpha)
                root.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                val pendingHeight = root.measuredHeight
                System.getenv("HP_RENDER_EVIDENCE_DIR")?.let { directory ->
                    root.setBackgroundColor(0xFF242424.toInt())
                    root.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                    root.layout(0, 0, 360, root.measuredHeight)
                    val file = File(directory, "hub-mode-pending.png")
                    assertFalse(file.exists()); file.parentFile.mkdirs()
                    val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
                    root.draw(Canvas(bitmap))
                    file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    bitmap.recycle()
                }
                call("withdraw", root)
                assertFalse("withdrawing enhancement removes its live pending status", hasPending(root))
                assertEquals("withdraw restores the original host view", 255, icon(pendingCell).imageAlpha)
                assertNull(androidx.core.view.ViewCompat.getStateDescription(pendingCell))
                attach()
                settled("mirrorAllRoots")
                assertEquals("reattachment reflects the still-pending service operation",
                    255, icon(cells().first().second).imageAlpha)
                service.advance(1300); service.report(2); service.advance(121)
                settled("mirrorAllRoots")
                assertTrue(cells().first().second.isSelected)
                assertFalse("physical confirmation removes the pending Hub status", hasPending(root))
                assertEquals(255, icon(cells().first().second).imageAlpha)
                assertNull(androidx.core.view.ViewCompat.getStateDescription(cells().first().second))
                root.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                assertEquals("confirmation must not shift the card layout", pendingHeight, root.measuredHeight)

                cells().last().second.performClick().also { idle(200) }
                service.request(1, "another-entry-same-target")
                service.modeWriteResult = AirPodsResult.ERR_PROTOCOL
                org.robolectric.shadows.ShadowToast.reset()
                service.advance(2300)
                settled("mirrorAllRoots"); idle()
                assertTrue(cells().first().second.isSelected)
                assertEquals("a delayed Hub confirmation cannot announce a replacement's failure",
                    0, org.robolectric.shadows.ShadowToast.shownToastCount())
            } finally {
                call("withdraw", root)
                field("control").set(null, original)
            }
        }
    }

    @Test fun anExcludedModelKeepsItsNativeHostUnchanged() {
        modelNumber = "A1914"
        volume(root); more(root)
        val section = host(root)
        attach()
        assertNull(fallback())
        assertEquals(labels, HubNoiseRow.modeCells(section).map { it.first })
        assertTrue(commands.isEmpty())
    }

    @Test fun lateAnchorAfterFortyAttemptsStillRecovers() {
        volume(root)
        watch()
        idle()
        repeat(45) { layout(); idle(250) }
        assertNull(fallback())
        more(root)
        idle(5000)
        assertEquals(labels, cells().map { it.first })
        val first = fallback()
        repeat(5) { layout(); idle(250) }
        assertSame(first, fallback())
    }

    private fun setEnhancementPaused(paused: Boolean) {
        SystemEnhancementGateFixture.setPaused(paused)
        SystemEnhancementGate::class.java.getDeclaredMethod("changed").apply { isAccessible = true }
            .invoke(SystemEnhancementGate)
    }

    @Test fun lateEnhancementResumeRecoversWithoutAnotherLayout() {
        volume(root); more(root)
        setEnhancementPaused(true)
        watch(); idle()
        assertNull(fallback())
        setEnhancementPaused(false)
        idle(5000)
        assertNotNull(fallback())
    }

    private fun withoutPush(test: () -> Unit) {
        val push = field("pushRegistered")
        val previous = push.getBoolean(null)
        push.setBoolean(null, false)
        try { test() } finally { push.setBoolean(null, previous) }
    }

    @Test fun hiddenModeMirrorStopsPeriodicCapturesAndResumesWithoutAHostCallback() = withoutPush {
        volume(root); more(root); attach(); idle()
        assertTrue(root.isAttachedToWindow && root.isShown && root.windowVisibility == View.VISIBLE)
        val before = snapshotReads.get()
        root.visibility = View.GONE
        layout()
        live = 2
        idle(6_000)
        println("HUB_MODE_HIDDEN seconds=6 reads=${snapshotReads.get() - before}")
        assertEquals("hidden mode presentation must not poll", before, snapshotReads.get())
        root.visibility = View.VISIBLE
        layout(); idle(200)
        assertTrue("showing the same card immediately reads the current mode", cells().first().second.isSelected)
        // The visible recovery's 200 ms already includes the coalesced peer capture.
        val resumed = snapshotReads.get()
        assertTrue(resumed > before)
        idle(999)
        assertEquals(resumed, snapshotReads.get())
        idle(81)
        assertTrue("the original no-push heartbeat remains live", snapshotReads.get() > resumed)
    }

    @Test fun hiddenModeMirrorIgnoresPushAndExplicitRefreshUntilShown() {
        volume(root); more(root); attach(); idle()
        root.visibility = View.INVISIBLE
        layout()
        val before = snapshotReads.get()
        live = 1
        val callback = field("stateCallback").get(null) as me.hyperpods.bridge.IAirPodsCallback
        repeat(3) { callback.onStateChanged(true, 1, 70, 60, 50, true, false, "Pods", "") }
        settled("mirrorAllRoots")
        call("refreshRootsFromPush")
        idle()
        println("HUB_MODE_HIDDEN_PUSH events=4 reads=${snapshotReads.get() - before}")
        assertEquals("hidden callbacks must not capture state", before, snapshotReads.get())
        assertEquals(3, (field("lastMode").get(null) as Map<*, *>)[root])
        root.visibility = View.VISIBLE
        layout(); idle(200)
        assertTrue(cells().last().second.isSelected)
    }

    private fun pushState() = (field("stateCallback").get(null) as me.hyperpods.bridge.IAirPodsCallback)
        .onStateChanged(true, live, 70, 60, 50, true, false, "Pods", "")

    @Test fun aConcurrentPushBurstUsesOneSharedBackgroundCaptureAndNoMainBinderRead() {
        volume(root); more(root); attach(); idle(200)
        val before = snapshotReads.get()
        val mainBefore = mainSnapshotReads.get()
        val release = java.util.concurrent.CountDownLatch(1)
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        live = 1
        val workers = List(4) { index -> Thread({
            runCatching { release.await(); repeat(5) { pushState() } }.onFailure(failure::set)
        }, "hub-push-$index").apply { start() } }
        release.countDown()
        workers.forEach { it.join(5_000); assertFalse("callback must not wait for UI work", it.isAlive) }
        failure.get()?.let { throw it }
        assertEquals("Binder callbacks never capture or paint directly", before, snapshotReads.get())
        idle()
        val synchronous = snapshotReads.get() - before
        assertFalse("notification scheduling must not paint unscoped callback mode", cells().last().second.isSelected)
        idle(80)
        val total = snapshotReads.get() - before
        println("HUB_PUSH_BURST events=20 synchronousReads=$synchronous totalReads=$total")
        assertEquals("the entire main-thread push turn is Binder-free", 0, synchronous)
        assertEquals("mode and peer subscriptions share one physical capture", 1, total)
        assertEquals("even capture completion must leave main Binder reads unchanged", mainBefore, mainSnapshotReads.get())
        assertTrue("the authenticated background result chooses the current mode", cells().last().second.isSelected)
    }

    @Test fun readyDoesNotForceACaptureButAnOfflineBurstSchedulesOneScopedBackgroundCheck() {
        volume(root); more(root); attach(); idle(200)
        val before = snapshotReads.get()
        live = 2
        val callback = field("stateCallback").get(null) as me.hyperpods.bridge.IAirPodsCallback
        repeat(20) { callback.onLinkState(0) }
        idle(80)
        assertEquals("CONTROL_READY is not a disconnect fallback", before, snapshotReads.get())
        repeat(20) { callback.onLinkState(2) }
        idle()
        assertEquals("OFFLINE notification never reads Binder on main", before, snapshotReads.get())
        idle(80)
        assertTrue("a delayed unscoped offline callback cannot clear a still-authenticated current root",
            cells().first().second.isSelected)
        assertNotNull(fallback())
        assertEquals("the burst requires one shared worker capture", before + 1, snapshotReads.get())
    }

    @Test fun anOfflineRefreshSurvivesAMergedStateEventWhoseLeaseExpires() {
        volume(root); more(root); attach(); idle(200)
        val before = snapshotReads.get()
        val callback = field("stateCallback").get(null) as me.hyperpods.bridge.IAirPodsCallback
        callback.onLinkState(2)
        pushState()
        physicalSession++
        SupportLeaseFixture.grant(address, session = physicalSession)
        idle()
        assertNull("the unconditional offline check must still withdraw expired controls", fallback())
        assertFalse((field("ownedRoots").get(null) as Map<*, *>).containsKey(root))
        assertEquals("withdrawal does not query the expired session", before, snapshotReads.get())
        live = 1
        attach(); idle(200)
        assertTrue(cells().last().second.isSelected)
        cells().last().second.performClick().also { idle(200) }
        assertEquals(listOf(1), commands)
    }

    @Test fun callbackPayloadModeCannotOverrideTheCurrentAuthenticatedSnapshot() {
        volume(root); more(root); attach(); idle(200)
        val before = snapshotReads.get()
        live = 2
        val callback = field("stateCallback").get(null) as me.hyperpods.bridge.IAirPodsCallback
        callback.onStateChanged(true, 1, 70, 60, 50, true, false, "old callback", "")
        assertEquals("Binder callback is notification-only", before, snapshotReads.get())
        idle()
        assertEquals("the queued main turn is still Binder-free", before, snapshotReads.get())
        idle(80)
        assertTrue("only the identity-checked current snapshot chooses the mode", cells().first().second.isSelected)
        assertFalse(cells().last().second.isSelected)
        assertEquals(before + 1, snapshotReads.get())
    }

    @Test fun systemLinkDoesNotRefreshAndOfflineRevokesAnOldSessionImmediately() {
        volume(root); more(root); attach(); idle(200)
        val callback = field("stateCallback").get(null) as me.hyperpods.bridge.IAirPodsCallback
        val before = snapshotReads.get()
        repeat(20) { callback.onLinkState(1) }
        idle(80)
        assertEquals("SYSTEM_LINK is not control readiness", before, snapshotReads.get())
        physicalSession++
        SupportLeaseFixture.grant(address, session = physicalSession)
        callback.onLinkState(2)
        idle()
        assertNull("OFFLINE must check and revoke stale root ownership without a heartbeat", fallback())
        assertFalse((field("ownedRoots").get(null) as Map<*, *>).containsKey(root))
        assertEquals("expired ownership cannot issue another snapshot read", before, snapshotReads.get())
    }

    @Test fun aDelayedOfflineCallbackCannotWithdrawANewerSameAddressSession() {
        volume(root); more(root); attach(); idle(200)
        physicalSession++
        SupportLeaseFixture.grant(address, session = physicalSession)
        call("withdraw", root)
        live = 2
        attach(); idle(200)
        val newRow = fallback()
        (field("stateCallback").get(null) as me.hyperpods.bridge.IAirPodsCallback).onLinkState(2)
        idle(80)
        assertSame("offline is notification-only, not authority to clear a new session", newRow, fallback())
        assertTrue(cells().first().second.isSelected)
        cells().last().second.performClick().also { idle(200) }
        assertEquals("the new session remains authorized", listOf(1), commands)
    }

    @Test fun aDisconnectedStateCallbackAlsoRevokesControlsWithoutAnActiveLease() {
        volume(root); more(root); attach(); idle(200)
        val before = snapshotReads.get()
        physicalSession++
        SupportLeaseFixture.grant(address, session = physicalSession)
        (field("stateCallback").get(null) as me.hyperpods.bridge.IAirPodsCallback)
            .onStateChanged(false, 1, 70, 60, 50, true, false, "old callback", "")
        idle()
        assertNull(fallback())
        assertEquals(before, snapshotReads.get())
    }

    @Test fun aQueuedPushWhoseLeaseWasReplacedCannotPaintTheOldRoot() {
        volume(root); more(root); attach(); idle(200)
        val originalRow = fallback()
        val before = snapshotReads.get()
        live = 1
        pushState()
        physicalSession++
        SupportLeaseFixture.grant(address, session = physicalSession)
        idle()
        assertEquals("a delayed notification cannot read under its retired lease", before, snapshotReads.get())
        assertSame(originalRow, fallback())
        assertFalse("raw callback noise mode cannot paint a stale root", cells().last().second.isSelected)
    }

    @Test fun aQueuedPushFollowedByDetachNeverStartsAnotherCapture() {
        volume(root); more(root); attach(); idle(200)
        val oldCells = cells()
        val before = snapshotReads.get()
        live = 1
        pushState()
        activity.setContentView(View(activity))
        idle(80)
        assertEquals("detached roots cannot begin a queued Binder capture", before, snapshotReads.get())
        assertFalse("a queued raw payload cannot paint the detached cells", oldCells.last().second.isSelected)
    }

    /** Run the real reader worker but retain its main-thread delivery across an ownership change. */
    private fun holdPushResult(changeOwnership: () -> Unit) {
        val background = java.util.ArrayDeque<Runnable>()
        val delivery = java.util.ArrayDeque<Runnable>()
        val main = android.os.Handler(Looper.getMainLooper())
        val mirror = (field("mirrorPollers").get(null) as Map<*, *>)[root]!!
        mirror.javaClass.getDeclaredMethod("clearPushSubscription").apply { isAccessible = true }.invoke(mirror)
        val originalReader = field("peerSnapshotReader").get(null)
        field("peerSnapshotReader").set(null, NativeUiSnapshotReader(
            { task, ms -> main.postDelayed(task, ms); Unit },
            { background.addLast(it); Unit }, { delivery.addLast(it); Unit }))
        live = 1
        pushState(); idle(80)
        assertEquals("a push schedules one mode capture on the worker", 1, background.size)
        val task = background.removeFirst()
        Thread(task, "hub-held-push-read").apply { start(); join(5_000); assertFalse(isAlive) }
        assertEquals(1, delivery.size)
        field("peerSnapshotReader").set(null, originalReader)
        changeOwnership()
        delivery.removeFirst().run()
    }

    @Test fun aLateWorkerResultCannotPaintANewSessionAtTheSameAddress() {
        volume(root); more(root); attach(); idle(200)
        val oldRow = fallback()
        holdPushResult {
            physicalSession++
            SupportLeaseFixture.grant(address, session = physicalSession)
            call("withdraw", root)
            live = 2
            attach()
        }
        assertNotSame(oldRow, fallback())
        assertTrue("the new session keeps its own authenticated mode", cells().first().second.isSelected)
        assertFalse("the old session's late ANC result has no authority", cells().last().second.isSelected)
    }

    @Test fun aLateWorkerResultCannotPaintAClosedAndReattachedOwnershipEpoch() {
        volume(root); more(root); attach(); idle(200)
        val oldRow = fallback()
        holdPushResult {
            call("withdraw", root)
            activity.setContentView(View(activity))
            activity.setContentView(root)
            live = 2
            attach()
        }
        assertNotSame(oldRow, fallback())
        assertTrue("a fresh root epoch remains on its current mode", cells().first().second.isSelected)
        assertFalse(cells().last().second.isSelected)
    }

    @Test fun aLateWorkerResultCannotPaintAfterTheBinderIsReplaced() {
        volume(root); more(root); attach(); idle(200)
        holdPushResult {
            val old = field("control").get(null) as IAirPodsControl
            class Replacement : IAirPodsControl.Default() {
                private val binder = android.os.Binder().apply {
                    attachInterface(this@Replacement, NativeUiSnapshotTransaction.DESCRIPTOR)
                }
                override fun asBinder(): android.os.IBinder = binder
                override fun getUiSnapshot(): android.os.Bundle = old.uiSnapshot
            }
            field("control").set(null, Replacement())
            live = 2
            settled("mirrorOnce", root)
        }
        assertTrue("the replacement binding owns the displayed mode", cells().first().second.isSelected)
        assertFalse("an old Binder result cannot replace it", cells().last().second.isSelected)
    }

    @Test fun aHiddenRootDropsAWorkerResultAlreadyAwaitingMainDelivery() {
        volume(root); more(root); attach(); idle(200)
        holdPushResult { root.visibility = View.GONE; layout() }
        assertEquals("hidden delivery cannot change presentation", 3, (field("lastMode").get(null) as Map<*, *>)[root])
        root.visibility = View.VISIBLE
        live = 2
        layout(); idle(200)
        assertTrue("showing the card still recovers through the normal mirror", cells().first().second.isSelected)
    }

    @Test fun modelProfileLookupUsesEachOwnedRootAndNeverTheGlobalActiveHeadset() {
        volume(root); more(root); attach(); idle(200)
        @Suppress("UNCHECKED_CAST")
        val owned = field("ownedRoots").get(null) as MutableMap<View, DeviceSupportRegistry.Lease>
        val original = requireNotNull(owned[root])
        val other = LinearLayout(activity)
        val firstChild = View(activity).also(root::addView)
        val secondChild = View(activity).also(other::addView)
        val lookup = CirculateInjector::class.java.getDeclaredMethod("ownedModel", View::class.java)
            .apply { isAccessible = true }
        val consumer = CirculateInjector::class.java.getDeclaredMethod("twoModeModel", View::class.java)
            .apply { isAccessible = true }
        fun profile(view: View) = lookup.invoke(CirculateInjector, view) as? me.hyperpods.bridge.protocol.AirPodsModel
        fun isTwoMode(view: View) = consumer.invoke(CirculateInjector, view) as Boolean
        val first = me.hyperpods.bridge.protocol.AirPodsModels.of("A2084")
        val second = me.hyperpods.bridge.protocol.AirPodsModels.of("A3049")
        assertTrue(me.hyperpods.bridge.protocol.AirPodsModels.isKnown("A2084"))
        assertTrue(me.hyperpods.bridge.protocol.AirPodsModels.isKnown("A3049"))
        assertFalse(first.supports(me.hyperpods.bridge.protocol.Capability.ADAPTIVE_AUDIO))
        assertTrue(second.supports(me.hyperpods.bridge.protocol.Capability.ADAPTIVE_AUDIO))
        try {
            owned[root] = original.copy(model = "A2084")
            owned[other] = original.copy(address = "11:22:33:44:55:66", model = "A3049")
            assertSame("the first captured root keeps its Pro 1 profile while global is Pro 2", first, profile(firstChild))
            assertSame("another root keeps its independent adaptive-capable profile", second, profile(secondChild))
            assertEquals(!first.transparency, isTwoMode(firstChild))
            assertEquals(!second.transparency, isTwoMode(secondChild))
            SupportLeaseFixture.grant(address, model = "A2084")
            assertSame(first, profile(root))
            assertSame("changing the global model cannot rewrite a different card", second, profile(other))
            assertEquals(!first.transparency, isTwoMode(root))
            assertEquals(!second.transparency, isTwoMode(other))
            assertNull(profile(View(activity)))
            assertFalse("an unowned view must not borrow the global model", isTwoMode(View(activity)))

            // Beats remain excluded: this test must not fabricate an admitted two-mode headset.
            val current = DeviceSupport.enhancedLease()
            assertFalse(me.hyperpods.bridge.protocol.AirPodsModels.isKnown("A1914"))
            assertTrue("an excluded model cannot acquire support", runCatching {
                SupportLeaseFixture.grant(address, model = "A1914")
            }.exceptionOrNull() is IllegalStateException)
            assertEquals("rejected support cannot replace the admitted headset", current, DeviceSupport.enhancedLease())
        } finally {
            owned[root] = original
            owned.remove(other)
            root.removeView(firstChild)
        }
    }

    @Test fun pushesArrivingDuringCaptureProduceOneFreshFollowUp() {
        volume(root); more(root); attach(); idle(200)
        val before = snapshotReads.get()
        afterSnapshot = { live = 2; repeat(3) { pushState() } }
        pushState()
        idle()
        assertEquals("the first push merely schedules the worker", before, snapshotReads.get())
        idle(80)
        assertEquals("the first capture has completed but its in-flight event needs a fresh capture", before + 1, snapshotReads.get())
        idle(80)
        println("HUB_PUSH_REENTRANT laterEvents=3 totalReads=${snapshotReads.get() - before}")
        assertTrue("the event raised during capture must not be swallowed", cells().first().second.isSelected)
        assertEquals("the first capture and exactly one fresh follow-up are required", before + 2, snapshotReads.get())
    }

    @Test fun aFailedCaptureReleasesTheQueueForImmediateLaterPushes() {
        volume(root); more(root); attach(); idle(200)
        val before = snapshotReads.get()
        afterSnapshot = { throw android.os.RemoteException("one failed snapshot") }
        pushState(); idle(80)
        assertEquals(before + 1, snapshotReads.get())
        live = 2
        pushState(); idle(80)
        assertTrue(cells().first().second.isSelected)
        assertEquals(before + 2, snapshotReads.get())
        live = 1
        pushState(); idle(80)
        assertTrue(cells().last().second.isSelected)
        assertEquals("a failed worker capture cannot keep later notifications queued", before + 3, snapshotReads.get())
    }

    @Test fun aPushBurstKeepsTheAcceptedModeRetryAndTapFeedback() {
        volume(root); more(root); attach(); idle(200)
        result = AirPodsResult.ERR_NOT_CONNECTED
        cells().last().second.performClick().also { idle(200) }
        assertEquals(listOf(1), commands)
        repeat(20) { pushState() }
        idle()
        assertTrue("the existing tap grace is retained", cells().last().second.isSelected)
        assertFalse("presentation work does not revoke the user's bounded retry", pendingTasks().isEmpty())
        assertEquals(listOf(1), commands)
        result = AirPodsResult.OK
        live = 1
        idle(3_000)
        assertEquals(listOf(1, 1), commands)
        assertTrue(cells().last().second.isSelected)
    }

    private fun setWindowVisibility(visibility: Int) {
        val info = View::class.java.getDeclaredField("mAttachInfo").apply { isAccessible = true }.get(root)
        info.javaClass.getDeclaredField("mWindowVisibility").apply { isAccessible = true }.setInt(info, visibility)
        activity.window.decorView.dispatchWindowVisibilityChanged(visibility)
    }

    private fun windowFocusGained() {
        root.viewTreeObserver.javaClass.getDeclaredMethod("dispatchOnWindowFocusChange", java.lang.Boolean.TYPE)
            .apply { isAccessible = true }.invoke(root.viewTreeObserver, true)
    }

    @Test fun hiddenWindowStopsRecoveryAndMirroringAndFocusRestoresBoth() {
        volume(root); more(root); watch(); idle(200)
        // Measure new hidden-window work after the visible peer-card capture has completed.
        val before = snapshotReads.get()
        try {
            setWindowVisibility(View.GONE)
            assertTrue("window visibility is independent of the view's shown flag", root.isShown)
            assertEquals(View.GONE, root.windowVisibility)
            idle(6_000)
            println("HUB_WINDOW_HIDDEN seconds=6 reads=${snapshotReads.get() - before}")
            assertEquals("both recovery and mirror must respect the hidden window", before, snapshotReads.get())
            root.removeView(fallback())
            live = 1
            setWindowVisibility(View.VISIBLE)
            windowFocusGained(); idle(200)
            assertNotNull("focus can recover a lost row without another layout", fallback())
            assertTrue(cells().last().second.isSelected)
        } finally { setWindowVisibility(View.VISIBLE) }
    }

    @Test fun aHiddenCardDoesNotRebindADeadChannel() {
        var binds = 0
        val recording = object : android.content.ContextWrapper(activity) {
            override fun getApplicationContext(): Context = this
            override fun bindService(intent: android.content.Intent, connection: android.content.ServiceConnection,
                flags: Int): Boolean { binds++; return false }
            override fun unbindService(connection: android.content.ServiceConnection) = Unit
        }
        val card = LinearLayout(recording).apply { orientation = LinearLayout.VERTICAL }
        activity.setContentView(card)
        volume(card); more(card); watch(card); idle()
        val api = field("control").get(null)
        field("activeBinding").get(null)?.let { call("retire", it, "replay reset", false) }
        field("control").set(null, null)
        try {
            card.visibility = View.GONE
            card.viewTreeObserver.dispatchOnGlobalLayout()
            val before = binds
            settled("mirrorAllRoots"); idle(6_000)
            println("HUB_MODE_HIDDEN_BIND seconds=6 binds=${binds - before}")
            assertEquals("offscreen recovery must not pull the service back up", before, binds)
            card.visibility = View.VISIBLE
            card.viewTreeObserver.dispatchOnGlobalLayout(); idle()
            assertTrue("visible recovery must still request a binding", binds > before)
        } finally { field("control").set(null, api) }
    }

    @Test fun pendingSharedModeFeedbackSurvivesHideAndReshow() {
        me.hyperpods.bridge.service.ModeCrossSurfaceReplayTest.Fixture(address).use { service ->
            val original = field("control").get(null)
            try {
                field("control").set(null, service.binder)
                SupportLeaseFixture.grant(address, session = 1)
                volume(root); more(root); attach(); idle()
                cells().last().second.performClick().also { idle(200) }
                service.advance(121)
                settled("mirrorAllRoots")
                val pendingCell = cells().last().second
                assertNotNull(androidx.core.view.ViewCompat.getStateDescription(pendingCell))
                root.visibility = View.GONE
                layout(); idle(200)
                root.visibility = View.VISIBLE
                layout(); idle(200)
                assertTrue(pendingCell.isSelected)
                assertNotNull("hiding presentation must retain the accepted operation",
                    androidx.core.view.ViewCompat.getStateDescription(pendingCell))
                service.advance(1_300); service.report(1); service.advance(121)
                settled("mirrorAllRoots")
                assertTrue(pendingCell.isSelected)
                assertNull(androidx.core.view.ViewCompat.getStateDescription(pendingCell))
            } finally { call("withdraw", root); field("control").set(null, original) }
        }
    }

    @Test fun hidingOneCardKeepsTheOtherCardCurrent() {
        val parent = android.widget.FrameLayout(activity)
        activity.setContentView(parent)
        parent.addView(root)
        val other = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        parent.addView(other)
        volume(root); more(root); volume(other); more(other)
        attach(root); attach(other); idle(200)
        val otherRow = fallback(other)
        root.visibility = View.GONE
        layout()
        live = 1
        val before = snapshotReads.get()
        settled("mirrorOnce", root)
        assertEquals("an explicit refresh of the hidden card stays quiet", before, snapshotReads.get())
        settled("mirrorAllRoots"); idle(200)
        assertTrue(cells(other).last().second.isSelected)
        assertEquals(3, (field("lastMode").get(null) as Map<*, *>)[root])
        root.visibility = View.VISIBLE
        layout(); idle(200)
        assertTrue(cells(root).last().second.isSelected)
        assertSame("the other card keeps its existing row", otherRow, fallback(other))
    }

    private data class TitleArt(val container: LinearLayout, val image: android.widget.ImageView,
        val label: TextView, val original: android.graphics.drawable.Drawable)

    /** Alias only the two verified ROM slot names; drawable loading still uses real resources. */
    private fun titleArt(card: LinearLayout = root): TitleArt {
        val base = activity.resources
        val resources = object : android.content.res.Resources(base.assets, base.displayMetrics, base.configuration) {
            override fun getResourceEntryName(id: Int): String = when (id) {
                me.hyperpods.bridge.R.id.heroProductImage -> "device_item"
                me.hyperpods.bridge.R.id.batteryLeft -> "headset_device_name"
                else -> super.getResourceEntryName(id)
            }
        }
        val context = object : android.content.ContextWrapper(activity) {
            override fun getResources() = resources
        }
        val original = android.graphics.drawable.ColorDrawable(android.graphics.Color.RED)
        val image = android.widget.ImageView(context).apply {
            id = me.hyperpods.bridge.R.id.heroProductImage
            setImageDrawable(original)
            imageTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.GREEN)
            scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
        }
        val label = TextView(context).apply { id = me.hyperpods.bridge.R.id.batteryLeft; text = "AirPods Pro" }
        val container = LinearLayout(activity).apply {
            addView(image, LinearLayout.LayoutParams(64, 64)); addView(label)
        }
        card.addView(container, 0)
        return TitleArt(container, image, label, original)
    }

    @Test fun aVisibleMirrorUsesOneCaptureForTheArtAndCurrentMode() {
        val art = titleArt()
        volume(root); more(root); attach(); idle(200)
        assertNotSame(art.original, art.image.drawable)
        val before = snapshotReads.get()
        repeat(20) { index ->
            live = if (index % 2 == 0) 1 else 2
            settled("mirrorOnce", root)
            assertTrue(cells().single { NoiseRowLabels.modeFor(it.first) == live }.second.isSelected)
        }
        println("HUB_VISIBLE_FRAME frames=20 backgroundReads=${snapshotReads.get() - before}")
        assertEquals("art and mode share one accepted background capture", 20, snapshotReads.get() - before)
    }

    @Test fun unchangedHubArtworkRetainsTheLoadedDrawableAcrossMirrors() {
        val art = titleArt()
        volume(root); more(root); attach(); idle(200)
        val initial = art.image.drawable
        assertNotSame(art.original, initial)
        var replacements = 0
        repeat(20) {
            val previous = art.image.drawable
            settled("mirrorOnce", root)
            if (previous !== art.image.drawable) replacements++
        }
        println("HUB_VISIBLE_ART frames=20 drawableReplacements=$replacements")
        assertEquals("unchanged product art must not reload on every mode refresh", 0, replacements)
        assertSame(initial, art.image.drawable)
    }

    @Test fun failedCaptureRestoresArtWithoutRereadingAndTheNextFrameRecovers() {
        val art = titleArt()
        volume(root); more(root); attach(); idle(200)
        live = 1
        afterSnapshot = { throw android.os.RemoteException("replay read failed") }
        val before = snapshotReads.get()
        settled("mirrorOnce", root)
        assertEquals("a failed capture cannot turn into a second observation in the same paint", 1,
            snapshotReads.get() - before)
        assertSame(art.original, art.image.drawable)
        assertTrue("the last honest mode remains until a fresh frame", cells()[1].second.isSelected)
        settled("mirrorOnce", root)
        assertNotSame(art.original, art.image.drawable)
        assertTrue(cells().last().second.isSelected)
    }

    @Test fun aBindingReplacedDuringCaptureCannotPaintTheRetiredApi() {
        val art = titleArt()
        volume(root); more(root); attach(); idle(200)
        val accepted = art.image.drawable
        val previous = field("control").get(null) as IAirPodsControl
        class Replacement : IAirPodsControl.Default() {
            private val binder by lazy { android.os.Binder().apply {
                attachInterface(this@Replacement, NativeUiSnapshotTransaction.DESCRIPTOR)
            } }
            override fun asBinder(): android.os.IBinder = binder
            override fun getUiSnapshot(): android.os.Bundle = previous.uiSnapshot
        }
        val replacement = Replacement()
        live = 1
        afterSnapshot = { field("control").set(null, replacement); live = 2 }
        settled("mirrorOnce", root)
        assertTrue("a retired capture cannot change mode selection", cells()[1].second.isSelected)
        assertSame("a retired capture cannot repaint the picture", accepted, art.image.drawable)
        settled("mirrorOnce", root)
        assertTrue("the replacement binding remains usable", cells().first().second.isSelected)
        assertNotSame(art.original, art.image.drawable)
    }

    @Test fun aRecycledTargetDuringCaptureCannotReceiveTheOldDevicesArtOrMode() {
        val (view, card) = detail()
        val art = titleArt(card)
        settled("mirrorOnce", view); idle(200)
        assertNotSame(art.original, art.image.drawable)
        live = 1
        afterSnapshot = { view.headsetForTest = Headset("66:77:88:99:AA:BB") }
        settled("mirrorOnce", view)
        assertSame("a recycled target must restore its host artwork", art.original, art.image.drawable)
        assertFalse("old device ownership cannot survive a target change",
            (field("ownedRoots").get(null) as Map<*, *>).containsKey(view))
        view.headsetForTest = Headset(address)
        settled("attachTo", view, activity as Context, "replay-recovered-target")
        settled("mirrorOnce", view)
        assertTrue(HubNoiseRow.modeCells(card).last().second.isSelected)
        assertNotSame(art.original, art.image.drawable)
    }

    @Test fun standaloneHubArtRechecksAccessAfterItsSnapshotRead() {
        val art = titleArt()
        bindTarget(root)
        val api = field("control").get(null) as IAirPodsControl
        NativeDeviceArt.hub(root, api)
        assertNotSame(art.original, art.image.drawable)
        afterSnapshot = { setEnhancementPaused(true) }
        NativeDeviceArt.hub(root, api)
        assertFalse(SystemEnhancementGate.enabled())
        assertSame("pause during capture must not paint the product back", art.original, art.image.drawable)
        setEnhancementPaused(false)
        NativeDeviceArt.hub(root, api)
        assertNotSame("the existing standalone entry point still recovers", art.original, art.image.drawable)
    }

    @Test fun movingTheTitleRestoresTheOldSlotAndPreservesTheLatestHostRepaint() {
        val first = titleArt()
        volume(root); more(root); attach(); idle(200)
        first.container.removeView(first.label)
        val next = titleArt()
        settled("mirrorOnce", root)
        assertSame("the previous title subtree no longer belongs to us", first.original, first.image.drawable)
        assertNotSame(next.original, next.image.drawable)
        val host = android.graphics.drawable.ColorDrawable(android.graphics.Color.CYAN)
        val tint = android.content.res.ColorStateList.valueOf(android.graphics.Color.BLUE)
        next.image.setImageDrawable(host)
        next.image.imageTintList = tint
        next.image.scaleType = android.widget.ImageView.ScaleType.FIT_END
        settled("mirrorOnce", root)
        assertNotSame("host async repaint still gets repaired", host, next.image.drawable)
        assertNull(next.image.imageTintList)
        setEnhancementPaused(true)
        NativeDeviceArt.hub(root, field("control").get(null) as IAirPodsControl)
        assertSame(host, next.image.drawable)
        assertSame(tint, next.image.imageTintList)
        assertEquals(android.widget.ImageView.ScaleType.FIT_END, next.image.scaleType)
        assertSame(first.original, first.image.drawable)
    }

    @Test fun ambiguousTitleSlotsRestoreTheHostAndRecoverWhenUnambiguous() {
        val first = titleArt()
        volume(root); more(root); attach(); idle(200)
        val second = titleArt()
        settled("mirrorOnce", root)
        assertSame(first.original, first.image.drawable)
        assertSame(second.original, second.image.drawable)
        root.removeView(second.container)
        settled("mirrorOnce", root)
        assertNotSame(first.original, first.image.drawable)
        assertSame(second.original, second.image.drawable)
    }

    @Test fun hostTintOnlyRepaintIsRepairedWithoutReloadingTheProduct() {
        val art = titleArt()
        volume(root); more(root); attach(); idle(200)
        val product = art.image.drawable
        assertNotSame(art.original, product)
        art.image.imageTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.BLUE)
        art.image.colorFilter = android.graphics.LightingColorFilter(android.graphics.Color.RED, 0)
        art.image.scaleType = android.widget.ImageView.ScaleType.FIT_END
        settled("mirrorOnce", root)
        assertSame(product, art.image.drawable)
        assertNull(art.image.imageTintList)
        assertNull(art.image.colorFilter)
        assertEquals(android.widget.ImageView.ScaleType.FIT_CENTER, art.image.scaleType)
        NativeDeviceArt.restoreHub(root)
        assertSame(art.original, art.image.drawable)
        assertEquals(android.graphics.Color.GREEN, art.image.imageTintList!!.defaultColor)
        assertNull(art.image.colorFilter)
        assertEquals(android.widget.ImageView.ScaleType.CENTER_CROP, art.image.scaleType)
    }

    @Test fun eachFreshAdmissionUsesItsCaptureForTheImmediateModeFrame() {
        volume(root); more(root); bindTarget(root)
        val before = snapshotReads.get()
        repeat(20) { index ->
            live = if (index % 2 == 0) 1 else 2
            settled("attachTo", root, activity as Context, "replay-first-frame")
            assertTrue("the first authenticated asynchronous observation selects the correct mode",
                cells().single { NoiseRowLabels.modeFor(it.first) == live }.second.isSelected)
            call("withdraw", root)
        }
        println("HUB_ADMISSION frames=20 backgroundReads=${snapshotReads.get() - before}")
        assertEquals("admission and the immediate mode frame share one capture", 20, snapshotReads.get() - before)
    }

    @Test fun theFirstFrameKeepsItsAdmissionObservationAndQueuedRefreshReadsTheNext() {
        volume(root); more(root); bindTarget(root)
        live = 3
        afterSnapshot = { live = 1 }
        settled("attachTo", root, activity as Context, "replay-first-frame")
        assertTrue("the synchronous frame uses its own accepted observation", cells()[1].second.isSelected)
        idle(200)
        assertTrue("the separately queued mirror still obtains a new observation", cells().last().second.isSelected)
    }

    @Test fun aBindingLostDuringAdmissionCannotTakeOverTheHost() {
        volume(root); more(root); bindTarget(root)
        val api = field("control").get(null)
        val registration = field("activeBinding").get(null)
        try {
            afterSnapshot = { field("control").set(null, null) }
            settled("attachTo", root, activity as Context, "replay-lost-binding")
            assertNull("an old binding cannot add a control row", fallback())
            assertFalse((field("ownedRoots").get(null) as Map<*, *>).containsKey(root))
            field("control").set(null, api)
            settled("attachTo", root, activity as Context, "replay-binding-recovered")
            assertTrue(cells()[1].second.isSelected)
        } finally {
            field("activeBinding").get(null)?.takeIf { it !== registration }?.let {
                call("retire", it, "replay cleanup", false)
            }
            field("control").set(null, api)
        }
    }

    @Test fun aTargetRecycledDuringAdmissionKeepsItsNativeControls() {
        val (view, card) = detail(null)
        val nativeLabels = listOf("通透", "降噪", "关闭")
        assertEquals(nativeLabels, HubNoiseRow.modeCells(card).map { it.first })
        view.headsetForTest = Headset(address)
        afterSnapshot = { view.headsetForTest = Headset("66:77:88:99:AA:BB") }
        settled("attachTo", view, activity as Context, "replay-recycled-admission")
        assertEquals("a different target keeps the host's original row", nativeLabels,
            HubNoiseRow.modeCells(card).map { it.first })
        assertFalse((field("ownedRoots").get(null) as Map<*, *>).containsKey(view))
        view.headsetForTest = Headset(address)
        settled("attachTo", view, activity as Context, "replay-target-recovered")
        assertEquals(labels, HubNoiseRow.modeCells(card).map { it.first })
    }

    @Test fun aCardHiddenDuringAdmissionWaitsForVisibleRecovery() {
        volume(root); more(root); bindTarget(root)
        afterSnapshot = { root.visibility = View.GONE }
        settled("attachTo", root, activity as Context, "replay-hidden-admission")
        assertNull("a read finishing after hiding cannot create presentation work", fallback())
        assertFalse((field("ownedRoots").get(null) as Map<*, *>).containsKey(root))
        root.visibility = View.VISIBLE
        settled("attachTo", root, activity as Context, "replay-visible-again")
        assertTrue(cells()[1].second.isSelected)
    }

    @Test fun aCardDetachedDuringAdmissionCannotBeReclaimedByTheOldRead() {
        volume(root); more(root); bindTarget(root)
        afterSnapshot = { activity.setContentView(View(activity)) }
        settled("attachTo", root, activity as Context, "replay-detached-admission")
        assertFalse(root.isAttachedToWindow)
        assertNull("pre-attachment preparation does not permit an expired attached read", fallback())
        assertFalse((field("ownedRoots").get(null) as Map<*, *>).containsKey(root))
        activity.setContentView(root)
        settled("attachTo", root, activity as Context, "replay-reattached")
        assertTrue(cells()[1].second.isSelected)
    }

    @Test fun aFailedOlderAdmissionCannotWithdrawANewerAcceptedSession() {
        volume(root); more(root); bindTarget(root)
        val accepted = holdAdmissionResult {
            physicalSession++
            SupportLeaseFixture.grant(address, session = physicalSession)
            live = 1
            call("attachTo", root, activity as Context, "replay-new-session")
        }
        assertNotNull(accepted)
        assertSame("the old capture's rejection cannot undo a newer admission", accepted, fallback())
        assertTrue(cells().last().second.isSelected)
        cells().last().second.performClick().also { idle(200) }
        assertEquals("the accepted session's controls remain live", listOf(1), commands)
    }

    @Test fun anExplicitUnattachedPreparationStillPaintsBeforeTheFirstAttach() {
        activity.setContentView(View(activity))
        volume(root); more(root); bindTarget(root)
        live = 1
        settled("attachTo", root, activity as Context, "replay-prepare-unattached")
        assertFalse(root.isAttachedToWindow)
        assertTrue(cells().last().second.isSelected)
        live = 2
        activity.setContentView(root)
        idle(200)
        assertTrue(cells().first().second.isSelected)
    }

    @Test fun admissionPreservesAnotherEntrysPendingModeOnTheImmediateFrame() {
        me.hyperpods.bridge.service.ModeCrossSurfaceReplayTest.Fixture(address).use { service ->
            val previous = field("control").get(null)
            try {
                field("control").set(null, service.binder)
                SupportLeaseFixture.grant(address, session = 1)
                service.request(1, "replay-before-hub-entry")
                service.advance(121)
                volume(root); more(root); bindTarget(root)
                settled("attachTo", root, activity as Context, "replay-shared-first-frame")
                val selected = cells().last().second
                assertTrue(selected.isSelected)
                assertNotNull(androidx.core.view.ViewCompat.getStateDescription(selected))
                service.advance(1_300); service.report(1); service.advance(121)
                settled("mirrorOnce", root)
                assertTrue(selected.isSelected)
                assertNull(androidx.core.view.ViewCompat.getStateDescription(selected))
            } finally { call("withdraw", root); field("control").set(null, previous) }
        }
    }

    @Test fun aBindingLostWhileReportingNewControlsIsCheckedBeforePublishingTheFrame() {
        volume(root); more(root); bindTarget(root)
        val api = field("control").get(null)
        val previousReport = field("lastWiringReport").get(null)
        field("lastWiringReport").set(null, null)
        var reported = false
        try {
            duringWiringReport = { reported = true; field("control").set(null, null) }
            settled("attachTo", root, activity as Context, "replay-report-binding-loss")
            assertTrue("exercise the actual reporting IPC boundary after row construction", reported)
            assertNull("a lost binding cannot publish the newly constructed control row", fallback())
            assertFalse((field("ownedRoots").get(null) as Map<*, *>).containsKey(root))
            field("control").set(null, api)
            settled("attachTo", root, activity as Context, "replay-report-recovered")
            assertTrue(cells()[1].second.isSelected)
        } finally { field("control").set(null, api); field("lastWiringReport").set(null, previousReport) }
    }

    @Test fun hidingWhileRepairingControlsKeepsTheExistingModeRetry() {
        volume(root); more(root); attach(); idle(200)
        result = AirPodsResult.ERR_NOT_CONNECTED
        cells().last().second.performClick().also { idle(200) }
        val retries = pendingTasks()
        assertFalse(retries.isEmpty())
        assertEquals(listOf(1), commands)
        val previousReport = field("lastWiringReport").get(null)
        field("lastWiringReport").set(null, null)
        try {
            duringWiringReport = { root.visibility = View.GONE }
            settled("attachTo", root, activity as Context, "replay-hide-during-repair")
            layout()
            assertTrue("hiding does not revoke an existing command owner",
                (field("ownedRoots").get(null) as Map<*, *>).containsKey(root))
            assertTrue("the original bounded retry remains scheduled", pendingTasks().containsAll(retries))
            result = AirPodsResult.OK
            live = 1
            idle(3_000)
            assertEquals("the pending user intent still retries once", listOf(1, 1), commands)
            root.visibility = View.VISIBLE
            layout(); idle(200)
            assertTrue(cells().last().second.isSelected)
        } finally { field("lastWiringReport").set(null, previousReport) }
    }

    @Test fun aFailedOlderAdmissionCannotWithdrawARebuiltRowInTheSameSession() {
        volume(root); more(root); attach(); idle(200)
        val accepted = holdAdmissionResult {
            root.removeView(fallback())
            live = 1
            call("attachTo", root, activity as Context, "replay-newer-same-session")
        }
        assertNotNull(accepted)
        assertSame("read ordering is independent of the physical session and ownership", accepted, fallback())
        assertTrue(cells().last().second.isSelected)
        cells().last().second.performClick().also { idle(200) }
        assertEquals(listOf(1), commands)
    }

    @Test fun aFirstFrameCannotOverwriteACompletedReentrantAdmission() {
        volume(root); more(root); bindTarget(root)
        val previousReport = field("lastWiringReport").get(null)
        field("lastWiringReport").set(null, null)
        var accepted: View? = null
        try {
            duringWiringReport = {
                android.os.Handler(Looper.getMainLooper()).post {
                    root.removeView(fallback())
                    live = 1
                    call("attachTo", root, activity as Context, "replay-later-frame")
                    accepted = fallback()
                }
            }
            settled("attachTo", root, activity as Context, "replay-earlier-frame")
            idle(200)
            assertNotNull(accepted)
            assertSame(accepted, fallback())
            settled("attachTo", root, activity as Context, "replay-next-layout")
            assertTrue("a later layout must not revive the earlier frame's mode", cells().last().second.isSelected)
        } finally { field("lastWiringReport").set(null, previousReport) }
    }

    /** Hold a failed old delivery, admit a newer capture, then deliver the old failure on main. */
    private fun holdAdmissionResult(changeOwnership: () -> Unit): View? {
        val background = java.util.ArrayDeque<Runnable>()
        val delivery = java.util.ArrayDeque<Runnable>()
        val main = android.os.Handler(Looper.getMainLooper())
        val originalReader = field("peerSnapshotReader").get(null)
        @Suppress("UNCHECKED_CAST")
        val reads = field("admissionReads").get(null) as MutableMap<View, Any>
        reads.remove(root)?.let { it.javaClass.getDeclaredMethod("close").apply { isAccessible = true }.invoke(it) }
        field("peerSnapshotReader").set(null, NativeUiSnapshotReader(
            { task, ms -> main.postDelayed(task, ms); Unit },
            { background.addLast(it); Unit }, { delivery.addLast(it); Unit }))
        call("attachTo", root, activity as Context, "replay-held-admission")
        idle(80)
        afterSnapshot = { throw android.os.RemoteException("old admission failed") }
        val task = background.removeFirst()
        Thread(task, "replay-held-admission").apply { start(); join(5_000); check(!isAlive) }
        assertEquals(1, delivery.size)
        val oldRead = reads.remove(root)!! // Retain its valid token: the slot identity must reject it.
        field("peerSnapshotReader").set(null, originalReader)
        changeOwnership()
        idle(200)
        val accepted = fallback()
        delivery.removeFirst().run()
        oldRead.javaClass.getDeclaredMethod("close").apply { isAccessible = true }.invoke(oldRead)
        return accepted
    }

    @Suppress("UNCHECKED_CAST")
    private fun pendingTasks(view: View = root): List<Runnable> =
        ((field("pendingRootTasks").get(null) as Map<View, Set<Runnable>>)[view]).orEmpty().toList()

    private fun clickListener(view: View): View.OnClickListener {
        val info = View::class.java.getDeclaredField("mListenerInfo").apply { isAccessible = true }.get(view)
        return info.javaClass.getDeclaredField("mOnClickListener").apply { isAccessible = true }
            .get(info) as View.OnClickListener
    }

    @Test fun lockedCardNeverCapturesHostViewsAndActivationRecoversThatSameCard() {
        volume(root); more(root)
        val nativeLabels = listOf("通透", "降噪", "关闭")
        val section = host(root, nativeLabels)
        var hostClicks = 0
        val originalCell = HubNoiseRow.modeCells(section).first().second
        originalCell.setOnClickListener { hostClicks++ }
        setEnhancementPaused(true)
        watch(); idle()
        assertFalse((field("ownedRoots").get(null) as Map<*, *>).containsKey(root))
        val saved = HostViewRestore::class.java.getDeclaredField("saved").apply { isAccessible = true }
            .get(HostViewRestore) as Map<*, *>
        assertFalse("a paused enhancement must not snapshot or claim the host", saved.containsKey(root))
        assertEquals(nativeLabels, HubNoiseRow.modeCells(section).map { it.first })
        originalCell.performClick().also { idle(200) }
        assertEquals(1, hostClicks)
        assertTrue(commands.isEmpty())
        setEnhancementPaused(false)
        idle(200)
        assertEquals(labels, HubNoiseRow.modeCells(section).map { it.first })
        originalCell.performClick().also { idle(200) }
        assertEquals(listOf(2), commands)
        assertEquals(1, hostClicks)
    }

    @Test fun supportRevocationRestoresHostAndPermanentlyCancelsOldClicksAndRetries() {
        volume(root); more(root)
        val nativeLabels = listOf("通透", "降噪", "关闭")
        val section = host(root, nativeLabels)
        var hostClicks = 0
        val originalCells = HubNoiseRow.modeCells(section).map { it.second }
        originalCells.forEach { it.setOnClickListener { hostClicks++ } }
        watch(); idle()
        assertEquals(labels, HubNoiseRow.modeCells(section).map { it.first })
        val cell = originalCells.first()
        val oldClick = clickListener(cell)
        val support = DeviceSupport.enhancedLease(address)
        result = AirPodsResult.ERR_NOT_CONNECTED
        cell.performClick().also { idle(200) }
        val oldTasks = pendingTasks()
        assertFalse("the actual Binder result must enqueue a retry", oldTasks.isEmpty())
        assertEquals(listOf(2), commands)
        // Even before the listener reaches the main queue, the old listener cannot write.
        setEnhancementPaused(true)
        oldClick.onClick(cell)
        assertEquals(listOf(2), commands)
        idle()
        assertFalse((field("ownedRoots").get(null) as Map<*, *>).containsKey(root))
        assertFalse((field("mirrorPollers").get(null) as Map<*, *>).containsKey(root))
        assertTrue(pendingTasks().isEmpty())
        assertEquals(nativeLabels, HubNoiseRow.modeCells(section).map { it.first })
        assertNull(fallback())
        cell.performClick().also { idle(200) }
        assertEquals("the original host listener is restored", 1, hostClicks)
        oldClick.onClick(cell)
        oldTasks.forEach(Runnable::run)
        idle(2_000)
        assertEquals(listOf(2), commands)

        result = AirPodsResult.OK
        setEnhancementPaused(false)
        idle(200)
        assertEquals("reopening access must not need a new headset session", support, DeviceSupport.enhancedLease(address))
        assertEquals(labels, HubNoiseRow.modeCells(section).map { it.first })
        oldClick.onClick(cell)
        oldTasks.forEach(Runnable::run)
        assertEquals("old callbacks stay invalid after access is restored", listOf(2), commands)
        cell.performClick().also { idle(200) }
        assertEquals(listOf(2, 2), commands)
        assertEquals(1, hostClicks)
    }

    @Test fun revokedFallbackIsRemovedAndItsOldControlsStayInertAfterReactivation() {
        volume(root); more(root); watch(); idle()
        val oldRow = fallback()!!
        val oldCell = cells().first().second
        result = AirPodsResult.ERR_NOT_CONNECTED
        oldCell.performClick().also { idle(200) }
        val oldTasks = pendingTasks()
        assertFalse(oldTasks.isEmpty())
        setEnhancementPaused(true)
        idle()
        assertNull(fallback())
        assertNull(oldRow.parent)
        oldCell.performClick().also { idle(200) }
        oldTasks.forEach(Runnable::run)
        assertEquals(listOf(2), commands)
        result = AirPodsResult.OK
        setEnhancementPaused(false)
        idle(200)
        assertNotSame(oldRow, fallback())
        assertEquals(labels, cells().map { it.first })
        oldCell.performClick().also { idle(200) }
        oldTasks.forEach(Runnable::run)
        assertEquals(listOf(2), commands)
        cells().last().second.performClick().also { idle(200) }
        assertEquals(listOf(2, 1), commands)
    }

    @Test fun backToBackClearAndReactivationWithdrawsOldFallbackBeforeRestoringAccess() {
        volume(root); more(root); watch(); idle()
        val oldRow = fallback()!!
        val oldCell = cells().first().second
        val oldClick = clickListener(oldCell)
        result = AirPodsResult.ERR_NOT_CONNECTED
        oldCell.performClick().also { idle(200) }
        val oldTasks = pendingTasks()
        assertFalse("the real control result queued a retry", oldTasks.isEmpty())
        assertEquals(listOf(2), commands)
        setEnhancementPaused(true)
        result = AirPodsResult.OK
        setEnhancementPaused(false)
        idle(200)
        assertNull("revocation is observed even without an intervening idle", oldRow.parent)
        assertNotSame(oldRow, fallback())
        oldClick.onClick(oldCell)
        oldTasks.forEach(Runnable::run)
        idle(2_000)
        assertEquals("old ownership never revives on the same headset session", listOf(2), commands)
        cells().last().second.performClick().also { idle(200) }
        assertEquals(listOf(2, 1), commands)
    }

    @Test fun aSingleMirrorAllTurnRefreshesEachRealPeerCardOnlyOnce() {
        volume(root); more(root); attach(); idle(200)
        @Suppress("UNCHECKED_CAST")
        val cards = field("peerCards").get(null) as MutableMap<View, NativeHubPeerAudio>
        @Suppress("UNCHECKED_CAST")
        val owned = field("ownedRoots").get(null) as Map<View, DeviceSupportRegistry.Lease>
        val support = requireNotNull(owned[root])
        val api = field("control").get(null) as IAirPodsControl
        var refreshes = 0
        // Exercise the real peer refresh, counting its single binding lookup before any
        // asynchronous capture/delivery can run. Duplicate outer+inner refreshes are observable.
        val peer = NativeHubPeerAudio(root, support, { DeviceSupport.isCurrentEnhanced(support) },
            { refreshes++; api }, ReplaySnapshotReader.create())
        val original = requireNotNull(cards.put(root, peer))
        try {
            call("mirrorAllRoots")
            assertEquals("one mode-root mirror must not also refresh its peer in the outer loop", 1, refreshes)
            call("mirrorAllRoots")
            assertEquals("the rule holds with an already-bound peer subscription", 2, refreshes)
        } finally {
            cards[root] = original
            peer.close()
        }
    }

    @Test fun realInjectorUsesPeerSnapshotsAndWithdrawsPeerCardWithNativeControls() {
        peerPhase = "idle"
        volume(root); more(root); watch(); idle(250)
        val peer = root.findViewWithTag<me.hyperpods.bridge.ui.PeerAudioCardView>(NativeHubPeerAudio.TAG)!!
        val oldAction = peer.getChildAt(1)
        assertEquals(View.VISIBLE, peer.visibility)
        assertTrue(oldAction.isEnabled)
        peerPhase = "requesting"
        settled("mirrorAllRoots"); idle(250)
        assertEquals(View.GONE, peer.getChildAt(1).visibility)
        peerPhase = "confirmed"
        settled("mirrorAllRoots"); idle(250)
        assertEquals(View.VISIBLE, peer.visibility)
        setEnhancementPaused(true); idle()
        assertNull(root.findViewWithTag<View>(NativeHubPeerAudio.TAG))
        assertNull(fallback())
        oldAction.performClick().also { idle(200) }
        assertTrue(commands.isEmpty())
        peerPhase = "idle"
        setEnhancementPaused(false); idle(250)
        assertNotNull(root.findViewWithTag<View>(NativeHubPeerAudio.TAG))
        assertNotNull(fallback())
        peerOccupancy = "local_media"
        settled("mirrorAllRoots"); idle(250)
        assertNull("local playback leaves the original card layout", root.findViewWithTag<View>(NativeHubPeerAudio.TAG))
    }

    @Test fun nonAncHeadsetGetsPeerAudioWithoutInventingNoiseModes() {
        modelNumber = "A1523"
        SupportLeaseFixture.grant(address, model = modelNumber)
        peerPhase = "idle"
        volume(root); more(root); watch(); idle(250)
        assertNotNull(root.findViewWithTag<View>(NativeHubPeerAudio.TAG))
        assertNull("peer audio does not imply listening-mode capability", fallback())
        assertTrue(commands.isEmpty())
        val before = snapshotReads.get()
        peerPhase = "requesting"
        repeat(20) { pushState() }
        idle()
        assertEquals("non-ANC roots do not synchronously read a mode they cannot expose", before, snapshotReads.get())
        idle(80)
        assertEquals("the coalesced push must still refresh the peer-only root exactly once", before + 1, snapshotReads.get())
        val peer = root.findViewWithTag<me.hyperpods.bridge.ui.PeerAudioCardView>(NativeHubPeerAudio.TAG)!!
        assertEquals(View.GONE, peer.getChildAt(1).visibility)
    }

    @Test fun twoActualWindowsBothRecoverThroughTheInjector() {
        val secondActivity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        val second = LinearLayout(secondActivity).apply { orientation = LinearLayout.VERTICAL }
        secondActivity.setContentView(second)
        try {
            volume(root); more(root)
            volume(second); more(second)
            watch(root); watch(second)
            idle()
            assertNotNull(fallback(root)); assertNotNull(fallback(second))
            assertNotSame(fallback(root), fallback(second))
        } finally { secondActivity.finish() }
    }

    @Test fun hiddenMoreSettingsIsNotAnInsertionAnchor() {
        volume(root)
        val anchor = more(root).apply { visibility = View.GONE }
        attach(); assertNull(fallback())
        anchor.visibility = View.VISIBLE
        attach(); assertNotNull(fallback())
    }

    @Test fun rebuiltHostAndDetachAttachRecoverWithoutDuplicating() {
        volume(root); more(root); watch(); idle()
        assertNotNull(fallback())
        root.removeAllViews()
        idle(5000)
        volume(root); more(root)
        idle(5000)
        assertNotNull(fallback())
        activity.setContentView(View(activity))
        root.removeView(fallback())
        idle(10000)
        assertNull(fallback())
        activity.setContentView(root)
        idle(5000)
        assertNotNull(fallback())
    }

    @Test fun twoWindowsCoalesceIndependentlyAndThrottleActualAttempts() {
        var a = 0; var b = 0
        val other = LinearLayout(activity)
        root.addView(other)
        val one = HubRowRecovery(root, { true }, { a++ }, {})
        val two = HubRowRecovery(other, { true }, { b++ }, {})
        idle()
        repeat(100) { one.onGlobalLayout(); two.onGlobalLayout() }
        idle(249)
        assertEquals(1, a); assertEquals(1, b)
        idle(1)
        assertEquals(2, a); assertEquals(2, b)
        one.onViewDetachedFromWindow(root); two.onViewDetachedFromWindow(other)
        idle(10000)
        assertEquals(2, a); assertEquals(2, b)
        one.onViewAttachedToWindow(root); two.onViewAttachedToWindow(other)
        idle()
        assertEquals(3, a); assertEquals(3, b)
        one.onViewDetachedFromWindow(root); two.onViewDetachedFromWindow(other)
    }

    @Test fun fortyAttemptsDemoteToFiveSecondsWithoutDisablingRecovery() {
        var attempts = 0
        val recovery = HubRowRecovery(root, { true }, { attempts++ }, {})
        idle()
        repeat(39) { recovery.onGlobalLayout(); idle(250) }
        assertEquals(40, attempts)
        repeat(19) { recovery.onGlobalLayout(); idle(250) }
        assertEquals(40, attempts)
        idle(250)
        assertEquals(41, attempts)
        recovery.onViewDetachedFromWindow(root)
    }

    @Test fun failedCellConstructionAndMissingAnchorHaveDistinctReasons() {
        val reasons = mutableListOf<String>()
        volume(root)
        assertNull(HubNoiseRow.place(root, "噪声控制", "更多设置", "音量", labels, tag, reasons::add) { _, _ -> null })
        assertEquals(listOf("anchor"), reasons)
        more(root)
        reasons.clear()
        assertNull(HubNoiseRow.place(root, "噪声控制", "更多设置", "音量", labels, tag, reasons::add) { _, _ -> null })
        assertEquals(listOf("host-cell:通透"), reasons)
        assertNull(fallback())
    }

    @Test fun nestedMoreSettingsUsesItsDirectBranchAndSkipsUnrelatedCard() {
        val unrelated = LinearLayout(activity)
        more(unrelated); root.addView(unrelated)
        val card = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        root.addView(card); volume(card)
        val wrapper = LinearLayout(activity)
        card.addView(wrapper)
        more(wrapper)
        attach()
        assertNull(fallback(unrelated))
        val row = fallback(card)!!
        assertSame(card, row.parent)
        assertEquals(card.indexOfChild(wrapper) - 1, card.indexOfChild(row))
    }

    @Test fun hiddenOrTitleOnlyHostNeverDeletesFallbackButCompleteHostWins() {
        volume(root); more(root); attach()
        val first = fallback()
        val incomplete = host(root, emptyList())
        attach(); assertSame(first, fallback())
        root.removeView(incomplete)
        val hidden = host(root).apply { visibility = View.GONE }
        attach(); assertSame(first, fallback())
        hidden.visibility = View.VISIBLE
        attach(); assertNull(fallback())
        assertTrue(HubNoiseRow.complete(HubNoiseRow.modeCells(hidden)))
        root.removeView(hidden)
        attach(); assertNotNull(fallback())
    }

    @Test fun fullHostInAnotherCardDoesNotSuppressTheTargetFallback() {
        volume(root); more(root)
        val other = LinearLayout(activity)
        host(other)
        // A separate card is a sibling, not part of the target card's section.
        val outer = LinearLayout(activity)
        activity.setContentView(outer)
        outer.addView(other); outer.addView(root)
        attach(root)
        assertNotNull(fallback())
    }

    @Test fun titleDirectlyOnCardExcludesFallbackFromHostCellCount() {
        volume(root); more(root); attach()
        root.addView(TextView(activity).apply { text = "噪声控制" }, 0)
        labels.forEach { label -> root.addView(TextView(activity).apply { text = label; isClickable = true }) }
        attach()
        assertNull(fallback())
    }

    @Test fun rebuildingDuringTapGraceKeepsOptimisticHighlightWithoutResettingGrace() {
        volume(root); more(root); attach()
        cells().first().second.performClick().also { idle(200) }
        val tap = (field("lastTapAt").get(null) as Map<*, *>)[root]
        root.removeView(fallback())
        attach()
        assertTrue(cells().first().second.isSelected)
        assertEquals(tap, (field("lastTapAt").get(null) as Map<*, *>)[root])
    }

    @Test fun clickGraceLastIntentFailureAndExternalMirrorsUseProductionPaths() {
        volume(root); more(root); attach()
        val cells = cells()
        result = AirPodsResult.ERR_NOT_READY
        cells.first().second.performClick().also { idle(200) }
        val tap = (field("lastTapAt").get(null) as Map<*, *>)[root]
        attach()
        assertEquals(tap, (field("lastTapAt").get(null) as Map<*, *>)[root])
        assertTrue("an explicit failure may already restore the authenticated mode", cells[1].second.isSelected)
        result = AirPodsResult.OK
        cells.last().second.performClick().also { idle(200) }
        live = 1
        idle(3000)
        assertEquals(listOf(2, 1), commands)
        result = AirPodsResult.ERR_PROTOCOL
        cells.first().second.performClick().also { idle(200) }
        idle()
        assertNotNull(org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
        assertEquals(0L, (field("lastTapAt").get(null) as Map<*, *>)[root])
        settled("mirrorOnce", root)
        assertTrue(cells.last().second.isSelected)
        live = 3
        pushState(); idle(80)
        assertTrue(cells[1].second.isSelected)
        live = 2
        settled("mirrorOnce", root)
        assertTrue(cells.first().second.isSelected)
    }

    @Test fun productionFallbackRendersReadableThreeCellsAboveMoreSettings() {
        root.setPadding(20, 20, 20, 20)
        root.setBackgroundColor(0xFF242424.toInt())
        volume(root); val more = more(root); attach()
        root.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 360, 400)
        assertTrue(fallback()!!.bottom <= more.top)
        for ((_, cell) in cells()) {
            assertTrue(cell.width >= 100)
            val label = (cell as ViewGroup).getChildAt(1) as TextView
            assertTrue(label.paint.measureText(label.text.toString()) <= label.width)
        }
        val bitmap = Bitmap.createBitmap(360, 400, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bitmap))
        val out = File(System.getenv("HP_RENDER_EVIDENCE_DIR") ?: "../work/hub-recovery-render").apply { mkdirs() }
        File(out, "production-fallback.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }
}
