package me.hyperpods.bridge.power

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Binder
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File
import java.lang.reflect.Proxy
import java.time.Duration
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.R
import me.hyperpods.bridge.SystemHostFixture
import me.hyperpods.bridge.backend.AirPodsBackend
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.protocol.BatteryFeedContract
import me.hyperpods.bridge.protocol.DeviceSupportChannel
import me.hyperpods.bridge.protocol.FastConnectBattery
import me.hyperpods.bridge.protocol.SecurityCenterBatteryFeed
import me.hyperpods.bridge.service.AirPodsControlService
import me.hyperpods.bridge.service.awaitStateReader
import me.hyperpods.bridge.service.BackendLifecycleGate
import me.hyperpods.bridge.service.PeerIslandPublisher
import me.hyperpods.bridge.ui.HpControlBus
import me.hyperpods.bridge.ui.IosSwitch
import me.hyperpods.bridge.ui.LidPopupWindow
import me.hyperpods.bridge.ui.MainActivity
import me.hyperpods.bridge.ui.OnboardingProgress
import me.hyperpods.bridge.widget.BatterySnapshotStore
import me.hyperpods.bridge.xposed.NativeDeviceArt
import me.hyperpods.bridge.xposed.SupportLeaseFixture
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowChoreographer

/**
 * Behavioral verification for power3: real wakeups, disk writes, cross-process broadcasts,
 * main-thread view-tree allocations/exceptions, and Apple-native tactile/gesture physics.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "zh-rCN-w400dp-h800dp-mdpi", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class PowerAndFluidExperienceReplayTest {

    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Before fun setUp() {
        SystemHostFixture.installBatteryHosts(app)
        SystemHostFixture.install(app, PeerIslandPublisher.NOTIFICATION_HOST)
        SystemHostFixture.install(app, "com.android.settings")
        SystemHostFixture.install(app, "com.milink.service")
        SupportLeaseFixture.resetPublisher(app)
        FastConnectBattery.forget()
        SecurityCenterBatteryFeed.clear(app, ADDRESS)
        LidPopupWindow.hide()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After fun tearDown() {
        LidPopupWindow.hide()
        shadowOf(Looper.getMainLooper()).idle()
        HpControlBus.attach(null)
    }

    @Test fun steadyLeaseRenewalsDoNotRewriteSharedPreferencesOnEveryTick() {
        var diskCommits = 0
        val counting = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
                val delegate = super.getSharedPreferences(name, mode)
                if (name != DeviceSupportChannel.PREFS) return delegate
                return Proxy.newProxyInstance(
                    SharedPreferences::class.java.classLoader,
                    arrayOf(SharedPreferences::class.java)
                ) { _, method, args ->
                    if (method.name == "edit") {
                        val editor = delegate.edit()
                        Proxy.newProxyInstance(
                            SharedPreferences.Editor::class.java.classLoader,
                            arrayOf(SharedPreferences.Editor::class.java)
                        ) { proxy, editorMethod, editorArgs ->
                            if (editorMethod.name == "apply" || editorMethod.name == "commit") diskCommits++
                            val res = editorMethod.invoke(editor, *(editorArgs ?: emptyArray()))
                            if (res === editor) proxy else res
                        }
                    } else {
                        method.invoke(delegate, *(args ?: emptyArray()))
                    }
                } as SharedPreferences
            }
        }
        repeat(20) {
            DeviceSupportChannel.publish(counting, ADDRESS, "A3049", 7L, true)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(16))
        }
        assertEquals("only the first write should persist an unchanged verified model", 1, diskCommits)
        assertEquals("A3049", app.getSharedPreferences(DeviceSupportChannel.PREFS, 0).getString(ADDRESS, null))
        // A genuine model change must still persist immediately.
        DeviceSupportChannel.publish(counting, ADDRESS, "A3063", 8L, true)
        assertEquals(2, diskCommits)
        assertEquals("A3063", app.getSharedPreferences(DeviceSupportChannel.PREFS, 0).getString(ADDRESS, null))
    }

    @Test fun unchangedSecurityCenterBatteryFeedUsesSixtySecondKeepAliveNotTenSecondSpam() {
        val sent = mutableListOf<Intent>()
        val recorder = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun sendBroadcast(intent: Intent) { sent += Intent(intent) }
        }
        DeviceSupportChannel.publish(recorder, ADDRESS, "A3049", 7L, true)
        val token = requireNotNull(DeviceSupportChannel.token(ADDRESS))
        sent.clear()
        val readingAt = SystemClock.elapsedRealtime().coerceAtLeast(1L)
        // Simulate 5 unchanged 10-second chargingTick pushes within one minute.
        repeat(5) { step ->
            if (step > 0) shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
            DeviceSupportChannel.publish(recorder, ADDRESS, "A3049", 7L, true)
            SecurityCenterBatteryFeed.publish(recorder, ADDRESS, 80, 82, 60, readingAt, token, "A3049")
        }
        val feedSends = sent.count { it.action == BatteryFeedContract.ACTION }
        assertEquals("one initial batch of 4 host broadcasts covers the whole 60s window", 4, feedSends)
        // A genuine percentage change still broadcasts immediately without waiting 60s.
        SecurityCenterBatteryFeed.publish(recorder, ADDRESS, 79, 82, 60, readingAt + 1L, token, "A3049")
        assertEquals(8, sent.count { it.action == BatteryFeedContract.ACTION })
        // After 60 seconds, unchanged keepalive re-publishes once for restarted hosts.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(60))
        DeviceSupportChannel.publish(recorder, ADDRESS, "A3049", 7L, true)
        SecurityCenterBatteryFeed.publish(recorder, ADDRESS, 79, 82, 60, readingAt + 1L, token, "A3049")
        assertEquals(12, sent.count { it.action == BatteryFeedContract.ACTION })
    }

    @Test fun steadyConnectedChargingTickEliminatesDuplicateAppAndNonChargingSettingsBroadcasts() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
        var readingAt = SystemClock.elapsedRealtime()
        var leftCharging = false
        val backend = Proxy.newProxyInstance(
            AirPodsBackend::class.java.classLoader,
            arrayOf(AirPodsBackend::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "isConnected" -> true
                "uiSnapshot" -> ControlUiSnapshot(
                    7L, SystemClock.elapsedRealtime(), ADDRESS, true, 0,
                    mapOf("model_number" to "A3049", "battery_reading_at" to readingAt.toString(),
                        "battery_sequence" to "1", "device_name" to "AirPods Pro"),
                    mapOf("battery_left_charging" to leftCharging, "battery_right_charging" to false,
                        "battery_case_charging" to false),
                    mapOf("battery_left" to 85, "battery_right" to 84, "battery_case" to 70, "noise_mode" to 1)
                )
                else -> throw AssertionError("unexpected backend call: ${method.name}")
            }
        } as AirPodsBackend
        val gate = BackendLifecycleGate(create = { backend }, start = {}, stop = {})
        gate.acquire().close()
        val controller = Robolectric.buildService(AirPodsControlService::class.java)
        val service = controller.get()
        AirPodsControlService::class.java.getDeclaredField("backendHolder").apply {
            isAccessible = true; set(service, gate)
        }
        val tick = AirPodsControlService::class.java.getDeclaredField("chargingTick").apply {
            isAccessible = true
        }.get(service) as Runnable
        val shadowApp = shadowOf(app)
        try {
            DeviceSupportChannel.publish(app, ADDRESS, "A3049", 7L, true)
            val before = shadowApp.broadcastIntents.size
            tick.run()
            service.awaitStateReader()
            repeat(5) { step ->
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
                service.awaitStateReader()
                DeviceSupportChannel.publish(app, ADDRESS, "A3049", 7L, true)
            }
            val sent = shadowApp.broadcastIntents.drop(before)
            assertEquals("unchanged periodic App state broadcasts must dedupe to initial send",
                1, sent.count { it.action == AirPodsControlService.ACTION_STATE_CHANGED })
            assertEquals("unchanged non-charging Settings broadcasts must dedupe to initial send",
                1, sent.count { it.action == AirPodsControlService.ACTION_CHARGING_STATE })
            assertEquals("unchanged SecurityCenter feeds must dedupe within 60s",
                4, sent.count { it.action == BatteryFeedContract.ACTION })

            // Transitioning to charging must broadcast on the due tick and keep refreshing
            // on each BatteryPushPolicy.STABLE_TICK_MS (30s) tick without 10s spam.
            leftCharging = true
            readingAt = SystemClock.elapsedRealtime()
            val beforeCharge = shadowApp.broadcastIntents.size
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
            service.awaitStateReader()
            assertEquals("first charging broadcast arrives on the due t=60s tick",
                1, shadowApp.broadcastIntents.drop(beforeCharge).count { it.action == AirPodsControlService.ACTION_CHARGING_STATE })
            repeat(2) {
                DeviceSupportChannel.publish(app, ADDRESS, "A3049", 7L, true)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
                service.awaitStateReader()
            }
            assertEquals("stable 30s cadence must not repeat every 10s before the next tick",
                1, shadowApp.broadcastIntents.drop(beforeCharge).count { it.action == AirPodsControlService.ACTION_CHARGING_STATE })
            DeviceSupportChannel.publish(app, ADDRESS, "A3049", 7L, true)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
            service.awaitStateReader()
            val chargingSent = shadowApp.broadcastIntents.drop(beforeCharge)
            assertEquals("active charging refreshes Settings on each stable tick",
                2, chargingSent.count { it.action == AirPodsControlService.ACTION_CHARGING_STATE })
            assertEquals("App state updates immediately when charging changes, then stays quiet",
                1, chargingSent.count { it.action == AirPodsControlService.ACTION_STATE_CHANGED })
        } finally {
            gate.close()
        }
    }

    @Test fun peerIslandUsesThirtySecondRenewalInsteadOfOneHertzPolling() {
        val sent = mutableListOf<Intent>()
        val sender = object : ContextWrapper(app) {
            override fun sendBroadcast(intent: Intent) { sent += Intent(intent) }
        }
        val token = DeviceSupportChannel.Token(ADDRESS, 101L, 41L)
        var refreshes = 0
        val publisher = PeerIslandPublisher(sender, { token.takeIf { it.address == ADDRESS } }) {
            refreshes++
        }
        try {
            val snap = ControlUiSnapshot(
                41L, SystemClock.elapsedRealtime(), ADDRESS, true, 2,
                textValues = mapOf("model_number" to "A3049", "peer_generation" to "7", "device_name" to "AirPods"),
                booleanValues = mapOf("peer_visible" to true, "peer_can_return" to true)
            )
            publisher.update(snap)
            shadowOf(Looper.getMainLooper()).idle()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(150))
            assertEquals("renewal cadence matches 30s host keepalive: 5 wakeups instead of 150", 5, refreshes)
            assertEquals("first publish plus 5 renewals at 30/60/90/120/150s", 6, sent.size)
            // Disabling peer island withdraws immediately without waiting for the 30s timer.
            val beforeRevoke = sent.size
            me.hyperpods.bridge.service.PeerIslandPreferences.setEnabled(app, false)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(beforeRevoke + 1, sent.size)
            assertTrue(sent.last().getBooleanExtra("clear", false))
        } finally {
            publisher.stop()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun nativeDeviceArtSkipsResourceLookupForAnonymousViews() {
        var invalidLookups = 0
        val resources = object : android.content.res.Resources(
            app.resources.assets, app.resources.displayMetrics, app.resources.configuration
        ) {
            override fun getResourceEntryName(resid: Int): String {
                if (resid == View.NO_ID) {
                    invalidLookups++
                    throw NotFoundException("View.NO_ID must not be resolved")
                }
                return app.resources.getResourceEntryName(resid)
            }
        }
        val themed = object : ContextWrapper(app) {
            override fun getResources() = resources
        }
        val root = LinearLayout(themed)
        repeat(40) { root.addView(TextView(themed)) }
        repeat(5) { root.addView(ImageView(themed)) }
        NativeDeviceArt.apply(root, "A3049", setOf("tic"))
        assertEquals("anonymous View.NO_ID views must never trigger getResourceEntryName exceptions",
            0, invalidLookups)
    }

    @Test fun iosSwitchUsesHardwareRenderingStretchesOnPressAndSupportsDirectHorizontalDrag() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val sw = IosSwitch(activity)
        val toggles = mutableListOf<Boolean>()
        sw.onUserToggle = { toggles += it }
        val container = FrameLayout(activity).apply {
            addView(sw, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        activity.setContentView(container)
        sw.measure(View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(100, View.MeasureSpec.AT_MOST))
        sw.layout(0, 0, sw.measuredWidth, sw.measuredHeight)

        assertEquals("hardware-accelerated rendering avoids software bitmap overhead",
            View.LAYER_TYPE_NONE, sw.layerType)

        fun draw(): Bitmap {
            val bmp = Bitmap.createBitmap(sw.width, sw.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            canvas.drawColor(Color.WHITE)
            sw.draw(canvas)
            return bmp
        }
        fun save(name: String, bmp: Bitmap) {
            val dir = System.getenv("HP_RENDER_EVIDENCE_DIR") ?: return
            val file = File(dir, "$name.png")
            file.parentFile!!.mkdirs()
            file.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }

        val restingOff = draw()
        save("ios-switch-off-rest", restingOff)

        // Pressing down immediately stretches the thumb horizontally (Apple liquid-pill feedback).
        val t0 = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, sw.width * 0.25f, sw.height / 2f, 0)
        assertTrue(sw.dispatchTouchEvent(down)); down.recycle()
        repeat(8) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }
        val pressedOff = draw()
        save("ios-switch-off-pressed", pressedOff)
        assertFalse("touch-down must visibly stretch the thumb before release", restingOff.sameAs(pressedOff))
        assertTrue("pressing without release does not commit yet", toggles.isEmpty())

        // Dragging horizontally past midpoint tracks 1:1 and commits ON on release.
        val dragMid = MotionEvent.obtain(t0, t0 + 135, MotionEvent.ACTION_MOVE, sw.width * 0.6f, sw.height / 2f, 0)
        sw.dispatchTouchEvent(dragMid); dragMid.recycle()
        val dragged = draw()
        save("ios-switch-mid-drag", dragged)
        val dragEnd = MotionEvent.obtain(t0, t0 + 150, MotionEvent.ACTION_MOVE, sw.width * 0.85f, sw.height / 2f, 0)
        sw.dispatchTouchEvent(dragEnd); dragEnd.recycle()
        val up = MotionEvent.obtain(t0, t0 + 160, MotionEvent.ACTION_UP, sw.width * 0.85f, sw.height / 2f, 0)
        sw.dispatchTouchEvent(up); up.recycle()
        assertTrue("horizontal drag across midpoint toggles the switch ON", sw.isChecked)
        assertEquals(listOf(true), toggles)
        repeat(20) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }
        val restingOn = draw()
        save("ios-switch-on-rest", restingOn)

        // Dragging past midpoint and then returning back before release cancels the toggle.
        val t1 = SystemClock.uptimeMillis()
        val down2 = MotionEvent.obtain(t1, t1, MotionEvent.ACTION_DOWN, sw.width * 0.8f, sw.height / 2f, 0)
        sw.dispatchTouchEvent(down2); down2.recycle()
        val moveLeft = MotionEvent.obtain(t1, t1 + 32, MotionEvent.ACTION_MOVE, sw.width * 0.15f, sw.height / 2f, 0)
        sw.dispatchTouchEvent(moveLeft); moveLeft.recycle()
        val moveBack = MotionEvent.obtain(t1, t1 + 64, MotionEvent.ACTION_MOVE, sw.width * 0.8f, sw.height / 2f, 0)
        sw.dispatchTouchEvent(moveBack); moveBack.recycle()
        val upBack = MotionEvent.obtain(t1, t1 + 80, MotionEvent.ACTION_UP, sw.width * 0.8f, sw.height / 2f, 0)
        sw.dispatchTouchEvent(upBack); upBack.recycle()
        assertTrue("dragging back to origin preserves ON state", sw.isChecked)
        assertEquals(listOf(true), toggles)
    }

    @Test fun edgeSwipeUsesRecentFlickVelocityAndReversalProjectionLikeIos() {
        app.getSharedPreferences("hyperpods_settings", 0).edit()
            .putInt(OnboardingProgress.KEY, OnboardingProgress.COMPLETE).commit()
        shadowOf(app).grantPermissions(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.POST_NOTIFICATIONS
        )
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            shadowOf(Looper.getMainLooper()).idle()
            val container = activity.findViewById<ViewGroup>(R.id.pageContainer)
            container.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
            container.layout(0, 0, 400, 800)
            val openPage = MainActivity::class.java.getDeclaredMethod("openPage", String::class.java)
                .apply { isAccessible = true }
            val finish = MainActivity::class.java.getDeclaredMethod("finishPageTransition")
                .apply { isAccessible = true }
            val stackField = MainActivity::class.java.getDeclaredField("pageStack")
                .apply { isAccessible = true }
            fun depth(): Int = (stackField.get(activity) as Collection<*>).size

            // Scenario 1: Hold on left edge for 600ms, then flick fast right (< 35% width).
            // Old dx/totalElapsed gave 100/630*1000 = 158 px/s -> wrongly snapped back!
            openPage.invoke(activity, "sounds")
            finish.invoke(activity)
            assertEquals(2, depth())
            val t0 = SystemClock.uptimeMillis()
            fun dispatch(action: Int, x: Float, dt: Long) {
                val ev = MotionEvent.obtain(t0, t0 + dt, action, x, 200f, 0)
                activity.dispatchTouchEvent(ev); ev.recycle()
            }
            dispatch(MotionEvent.ACTION_DOWN, 8f, 0)
            dispatch(MotionEvent.ACTION_MOVE, 24f, 600)
            dispatch(MotionEvent.ACTION_MOVE, 65f, 616)
            dispatch(MotionEvent.ACTION_MOVE, 108f, 632)
            dispatch(MotionEvent.ACTION_UP, 108f, 632)
            assertEquals("a quick flick after holding on the edge must commit back", 1, depth())
            finish.invoke(activity)

            // Scenario 2: Drag past 35% width, then flick briskly back to the left edge.
            // Old dx/totalElapsed stayed positive -> wrongly committed back!
            openPage.invoke(activity, "sounds")
            finish.invoke(activity)
            assertEquals(2, depth())
            val t1 = SystemClock.uptimeMillis()
            fun dispatch2(action: Int, x: Float, dt: Long) {
                val ev = MotionEvent.obtain(t1, t1 + dt, action, x, 200f, 0)
                activity.dispatchTouchEvent(ev); ev.recycle()
            }
            dispatch2(MotionEvent.ACTION_DOWN, 8f, 0)
            dispatch2(MotionEvent.ACTION_MOVE, 220f, 120)
            dispatch2(MotionEvent.ACTION_MOVE, 185f, 136)
            dispatch2(MotionEvent.ACTION_MOVE, 150f, 152)
            dispatch2(MotionEvent.ACTION_UP, 150f, 152)
            assertEquals("reversing direction back to the left edge must cancel navigation", 2, depth())
        } finally {
            controller.close()
        }
    }

    @Test fun lidPopupSupportsSwipeUpToDismissAndCleanTeardown() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val snap = BatterySnapshotStore.Snapshot(true, 88, 86, 65, "AirPods Pro", "", 1L, modelNumber = "A3049")
        assertTrue(LidPopupWindow.show(app, snap, Long.MAX_VALUE))
        val currentField = LidPopupWindow::class.java.getDeclaredField("current").apply { isAccessible = true }
        val overlay = requireNotNull(currentField.get(LidPopupWindow) as ViewGroup)
        overlay.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.AT_MOST))
        overlay.layout(0, 0, overlay.measuredWidth, overlay.measuredHeight)
        val card = overlay.getChildAt(0)
        // Advance entrance animation to rest.
        repeat(20) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }
        assertEquals(1f, card.alpha, 0.01f)

        // Swipe upward on the card to dismiss it cleanly.
        val t0 = SystemClock.uptimeMillis()
        fun touch(action: Int, y: Float, dt: Long) {
            val ev = MotionEvent.obtain(t0, t0 + dt, action, card.width / 2f, y, 0)
            card.dispatchTouchEvent(ev); ev.recycle()
        }
        touch(MotionEvent.ACTION_DOWN, 120f, 0)
        touch(MotionEvent.ACTION_MOVE, 80f, 16)
        touch(MotionEvent.ACTION_MOVE, 20f, 32)
        touch(MotionEvent.ACTION_UP, 20f, 32)
        repeat(20) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }
        assertNull("swiping up on the AirPods lid popup must dismiss it", currentField.get(LidPopupWindow))
        assertNull("swiping up to dismiss must not launch MainActivity", shadowOf(app).nextStartedActivity)
    }

    companion object {
        private const val ADDRESS = "00:11:22:33:44:55"
    }
}
