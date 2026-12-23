package me.hyperpods.bridge.service

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File
import java.lang.reflect.Proxy
import java.time.Duration
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.AirPodsBackend
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ScopedStrengthEditCodec
import me.hyperpods.bridge.protocol.AdaptiveStrengthReadback
import me.hyperpods.bridge.protocol.HeadTrackingState
import me.hyperpods.bridge.protocol.SessionSettingsControllerTest
import me.hyperpods.bridge.ui.AdaptiveStrengthFeedback
import me.hyperpods.bridge.ui.HpControlBus
import me.hyperpods.bridge.ui.IosAdaptiveStrengthControl
import me.hyperpods.bridge.ui.AppAdaptiveStrengthSource
import me.hyperpods.bridge.xposed.NativeAdaptiveStrength
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock

/**
 * Real settings owner -> Service snapshot -> App bus and native source.
 *
 * 2026-11-13 B1a/D-18：通知栏不再显示强度（连电量与模式都不显示），所以「三面一致」在本文件里
 * 变成 App / 原生详情两面；通知侧只剩**共享缓存**（notificationStrengthAccepted），
 * 断言因此落在 card 的 adaptiveStrength / strengthSent 上，而不是通知上的某行文本。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class StrengthCrossSurfaceReplayTest {
    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "zh-rCN-w360dp-h800dp-notnight")
    fun renderTheSameNewestTargetInAppAndNativeControls() {
        Fixture().use { f ->
            f.notificationWrite(100)
            assertEquals(0, HpControlBus.selectAdaptiveStrength(75))
            assertEquals(0, f.native.write(25))
            HpControlBus.notifyChanged()
            val owner = Robolectric.buildActivity(Activity::class.java).setup()
            try {
                val activity = owner.get().apply { setTheme(R.style.Theme_HyperPodsBridge) }
                val density = activity.resources.displayMetrics.density
                fun dp(value: Int) = (value * density).toInt()
                val root = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(16), dp(12), dp(16), dp(12))
                    setBackgroundColor(android.graphics.Color.WHITE)
                }
                fun label(text: String) = root.addView(TextView(activity).apply {
                    this.text = text
                    textSize = 16f
                    setTextColor(android.graphics.Color.BLACK)
                    setPadding(0, dp(12), 0, dp(8))
                })
                label("App · 最新请求 25")
                val appControl = IosAdaptiveStrengthControl(activity, AppAdaptiveStrengthSource)
                root.addView(appControl, LinearLayout.LayoutParams(-1, dp(56)))
                label("原生详情 · 最新请求 25")
                val nativeControl = IosAdaptiveStrengthControl(activity, f.native)
                root.addView(nativeControl, LinearLayout.LayoutParams(-1, dp(56)))
                // B1a/D-18：通知栏不再显示强度（连模式都不显示），三面变两面。
                activity.setContentView(root)
                appControl.sync(); nativeControl.sync()
                root.measure(View.MeasureSpec.makeMeasureSpec(dp(360), View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(dp(1000), View.MeasureSpec.AT_MOST))
                root.layout(0, 0, root.measuredWidth, root.measuredHeight)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
                assertEquals(25, appControl.progress)
                assertEquals(25, nativeControl.progress)
                assertEquals(25, f.card().adaptiveStrength)
                assertTrue(f.card().strengthSent)
                System.getenv("HP_RENDER_EVIDENCE_DIR")?.let { directory ->
                    val file = File(directory, "strength-shared-requested25.png")
                    assertFalse(file.exists())
                    file.parentFile.mkdirs()
                    val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
                    root.draw(Canvas(bitmap))
                    file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    bitmap.recycle()
                }
            } finally { owner.close() }
        }
    }

    @Test fun anAppAcceptedTargetIsSharedWithTheNativePageAndCommandCache() {
        Fixture().use { f ->
            assertEquals(0, HpControlBus.selectAdaptiveStrength(75))
            assertEquals(75, HpControlBus.displayedAdaptiveStrength().value)
            assertEquals(75, f.native.value())
            assertEquals("the shared cache must not keep the old physical 50 as current", 75, f.card().adaptiveStrength)
            assertTrue(f.card().strengthSent)
            assertEquals(50, f.snapshot().intValues["strength_value"])
        }
    }

    @Test fun aLaterNativeRequestReplacesTheAppsOlderLocalTargetWithoutReadback() {
        Fixture().use { f ->
            assertEquals(0, HpControlBus.selectAdaptiveStrength(75))
            assertEquals(0, f.native.write(25))
            HpControlBus.notifyChanged()
            assertEquals("the App must display the latest accepted operation from another entry", 25,
                HpControlBus.displayedAdaptiveStrength().value)
            assertEquals(25, f.native.value())
            assertEquals(25, f.card().adaptiveStrength)
            assertTrue(f.card().strengthSent)
        }
    }

    @Test fun anOlderCommandTargetCannotMaskANewerNativeRequest() {
        Fixture().use { f ->
            f.notificationWrite(100)
            assertEquals(100, f.card().adaptiveStrength)
            assertEquals(0, f.native.write(25))
            HpControlBus.notifyChanged()
            assertEquals("a notification-only cache must yield to the shared operation", 25, f.card().adaptiveStrength)
            assertEquals(25, HpControlBus.displayedAdaptiveStrength().value)
            assertTrue(f.card().strengthSent)
        }
    }

    @Test fun rejectedRequestShowsTheSameKnownValueOnEverySurface() {
        Fixture().use { f ->
            assertEquals(0, HpControlBus.selectAdaptiveStrength(75))
            f.settings.wire.accepted = false
            assertNotEquals(0, f.native.write(25))
            HpControlBus.notifyChanged()
            assertEquals(50, HpControlBus.displayedAdaptiveStrength().value)
            assertEquals(50, f.native.value())
            assertEquals(50, f.card().adaptiveStrength)
            assertFalse(f.card().strengthSent)
        }
    }

    @Test fun aFreshPhysicalObservationIsSharedAndNeverConfirmsADifferentTarget() {
        Fixture().use { f ->
            assertEquals(0, HpControlBus.selectAdaptiveStrength(75))
            f.report(25)
            HpControlBus.acceptAdaptiveStrengthReport(f.physical)
            HpControlBus.notifyChanged()
            assertEquals("a new observation is a known 25, not success for the requested 75", 25,
                HpControlBus.displayedAdaptiveStrength().value)
            assertEquals(25, f.native.value())
            assertEquals(25, f.card().adaptiveStrength)
            assertFalse(f.card().strengthSent)
            assertNull(f.snapshot().textValues["setting_adaptive_strength_target"])
        }
    }

    @Test fun anUnknownReplacementSessionFallsBackToInteractiveSliderWithoutPendingState() {
        Fixture().use { f ->
            assertEquals(0, HpControlBus.selectAdaptiveStrength(75))
            f.settings.sessionId++
            f.physical = AdaptiveStrengthReadback()
            HpControlBus.notifyChanged()
            val editor = HpControlBus.displayedAdaptiveStrength()
            assertEquals(AdaptiveStrengthFeedback.Phase.EDITOR, editor.phase)
            assertTrue(editor.value in 0..100)
            assertNull(editor.reported)
            assertTrue(f.native.value() in 0..100)
            assertEquals(-1, f.card().adaptiveStrength)
            assertFalse(f.card().strengthSent)
        }
    }

    private class Fixture : AutoCloseable {
        val settings = SessionSettingsControllerTest.Fixture()
        val service = Robolectric.buildService(AirPodsControlService::class.java).get()
        var physical = AdaptiveStrengthReadback()
        private val oldClock = HpControlBus.monotonicMs
        private val backend = Proxy.newProxyInstance(AirPodsBackend::class.java.classLoader,
            arrayOf(AirPodsBackend::class.java)) { _, method, args ->
            when (method.name) {
                "uiSnapshot" -> snapshot()
                "isReady", "isConnected", "systemLinkUp" -> settings.connected
                "connectedDeviceAddress" -> settings.deviceAddress
                "modelNumber" -> settings.modelNumber
                "statusMessage" -> settings.statusMessage
                "noiseMode", "confirmedNoiseMode" -> NoiseMode.ADAPTIVE
                "adaptiveAncStrength" -> settings.state.adaptiveAncStrength
                "headTrackingState" -> HeadTrackingState()
                "setAdaptiveAncStrengthScoped" -> write(args!![0] as Int, args[1] as Long, args[2] as String)
                "setExtendedConfigJson" -> when (val decoded = ScopedStrengthEditCodec.decode(args!![0] as String)) {
                    is ScopedStrengthEditCodec.Decoded.Edit ->
                        write(decoded.value.target, decoded.value.sessionId, decoded.value.address)
                    else -> AirPodsResult.ERR_UNSUPPORTED
                }
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    String::class.java -> ""
                    else -> null
                }
            }
        } as AirPodsBackend
        private val gate = BackendLifecycleGate(create = { backend }, start = {}, stop = {})
        private val api get() = field("binder") as IAirPodsControl
        val native = NativeAdaptiveStrength({ api }, { NoiseMode.ADAPTIVE },
            { settings.sessionId to settings.deviceAddress }, { snapshot() })
        private val receiver: BroadcastReceiver
        init {
            ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
            gate.acquire().close()
            service.javaClass.getDeclaredField("backendHolder").apply { isAccessible = true; set(service, gate) }
            service.javaClass.getDeclaredMethod("registerNotificationStrengthReceiver").apply {
                isAccessible = true; invoke(service)
            }
            receiver = field("notificationStrengthReceiver") as BroadcastReceiver
            report(50)
            HpControlBus.monotonicMs = { SystemClock.elapsedRealtime() }
            HpControlBus.attach(api)
            HpControlBus.acceptAdaptiveStrengthReport(physical)
        }
        private fun write(value: Int, session: Long, address: String): Int {
            if (session != settings.sessionId || address != settings.deviceAddress) return AirPodsResult.ERR_NOT_READY
            return settings.controller.setAdaptiveAncStrength(value)
        }
        fun report(value: Int) {
            settings.report(0x2e, value)
            physical = AdaptiveStrengthReadback(settings.sessionId, physical.sequence + 1,
                SystemClock.elapsedRealtime(), value, value)
        }
        fun snapshot() = ControlUiSnapshot(settings.sessionId, SystemClock.elapsedRealtime(),
            settings.deviceAddress, settings.connected, 0,
            textValues = mapOf("model_number" to settings.modelNumber, "status" to settings.statusMessage,
                "strength_sequence" to physical.sequence.toString(),
                "strength_observed_at" to physical.observedAtMs.toString()) + settings.controller.settingStatusFields(),
            intValues = mapOf("noise_mode" to NoiseMode.ADAPTIVE, "confirmed_noise_mode" to NoiseMode.ADAPTIVE,
                "adaptive_strength" to settings.state.adaptiveAncStrength, "strength_value" to physical.strength))
        /** 通知不再有强度按钮（B1a/D-18）：手工构造与旧通知等价的包内广播，守接收器的作用域与共享缓存。 */
        fun notificationWrite(value: Int) {
            val intent = Intent(NotificationStrengthCommand.ACTION).setPackage(service.packageName)
                .putExtra(NotificationStrengthCommand.EXTRA_VALUE, value)
                .putExtra(NotificationCommandScope.EXTRA_SESSION, settings.sessionId)
                .putExtra(NotificationCommandScope.EXTRA_PUBLISHER, NotificationCommandScope.publisher)
                .putExtra(NotificationCommandScope.EXTRA_ADDRESS, settings.deviceAddress)
            receiver.onReceive(service, intent)
        }
        fun card() = service.javaClass.getDeclaredMethod("notificationCard").apply {
            isAccessible = true
        }.invoke(service) as NotificationCardState
        private fun field(name: String) = service.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(service)
        override fun close() {
            HpControlBus.attach(null)
            HpControlBus.monotonicMs = oldClock
            service.unregisterReceiver(receiver)
            (field("stateHandler") as android.os.Handler).removeCallbacksAndMessages(null)
            gate.close()
        }
    }
}
