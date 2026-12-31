package me.hyperpods.bridge.xposed

import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.ContextWrapper
import android.content.Intent
import android.os.SystemClock
import android.widget.LinearLayout
import android.widget.TextView
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import java.io.File
import com.android.bluetooth.ble.app.fastconnect.airpods.AirPodsInfo
import com.android.bluetooth.ble.app.fastconnect.airpods.MiuiAirPodsFastConnectController
import com.xiaomi.bluetooth.peripheral.R
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import me.hyperpods.bridge.ModuleContract
import me.hyperpods.bridge.protocol.BatteryFreshness
import me.hyperpods.bridge.protocol.BatteryPublishDecision
import me.hyperpods.bridge.protocol.BatteryPushPolicy
import me.hyperpods.bridge.protocol.DeviceSupportChannel
import me.hyperpods.bridge.protocol.FastConnectBattery
import org.junit.Assert.*
import org.junit.Test
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock
import java.lang.ref.WeakReference
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NativeFastConnectBatteryTest {
    private val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    private val address = "11:22:33:44:55:66"
    private val ids = listOf(R.id.textViewHeadsetLBatteryPercent, R.id.textViewHeadsetBatteryPercent,
        R.id.textViewHeadsetRBatteryPercent, R.id.textViewBoxBatteryPercent)
    private lateinit var support: me.hyperpods.bridge.protocol.DeviceSupportChannel.Token
    @Before fun verifiedTarget() {
        me.hyperpods.bridge.SystemHostFixture.install(activity, "com.android.bluetooth", "com.xiaomi.bluetooth")
        SystemEnhancementGateFixture.enable(activity)
        me.hyperpods.bridge.protocol.DeviceSupportChannel.publish(activity, address, "A3049", 7, true)
        support = requireNotNull(me.hyperpods.bridge.protocol.DeviceSupportChannel.token(address))
        SupportLeaseFixture.grant(address, support.session, publisher = support.publisher)
    }

    private fun model(): AirPodsInfo {
        NativeFastConnectBatteryDisplay.install(AirPodsInfo::class.java)
        return XposedBridge.constructHooked(AirPodsInfo::class.java.getDeclaredConstructor(String::class.java), address) as AirPodsInfo
    }
    private fun render(info: AirPodsInfo): List<String> {
        NativeFastConnectBatteryDisplay.install(MiuiAirPodsFastConnectController::class.java)
        val root = LinearLayout(activity)
        root.setBackgroundColor(Color.WHITE)
        ids.forEach { id -> root.addView(TextView(activity).apply {
            this.id = id
            textSize = 24f
            setTextColor(Color.BLACK)
            setPadding(16, 16, 16, 16)
        }, LinearLayout.LayoutParams(160, 100)) }
        val controller = MiuiAirPodsFastConnectController(info)
        XposedBridge.invokeHooked(controller.javaClass.getDeclaredMethod("setConnectSuccessLayoutDetail", android.view.View::class.java), controller, root)
        root.measure(android.view.View.MeasureSpec.makeMeasureSpec(640, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(100, android.view.View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 640, 100)
        val bitmap = Bitmap.createBitmap(640, 100, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bitmap))
        val output = File(
            System.getenv("HP_RENDER_EVIDENCE_DIR")?.takeIf { it.isNotBlank() } ?: "build/render-evidence/lidbattery1",
            "labels-${info.leftBattery}-${info.rightBattery}-${info.boxBattery}.png"
        )
        output.parentFile.mkdirs()
        output.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return ids.map { root.findViewById<TextView>(it).text.toString() }
    }

    @Test fun aNewNativeModelStartsUnknownRatherThanEmpty() {
        // Reproduce the ROM's default-zero initialization independently of the installed hook.
        val old = AirPodsInfo(address)
        assertEquals(0, old.leftBattery)
        val info = model()
        assertEquals(-1, info.leftBattery)
        assertEquals(-1, info.rightBattery)
        assertEquals(-1, info.boxBattery)
        assertEquals(listOf("—", "—", "—", "—"), render(info))
    }
    @Test fun actualZeroAndPartialReportsRemainTruthful() {
        val info = model().apply { leftBattery = 0; rightBattery = 74 }
        assertEquals(listOf("0%", "0%", "74%", "—"), render(info))
        info.boxBattery = 58
        assertEquals(listOf("0%", "0%", "74%", "58%"), render(info))
        info.rightBattery = -1
        assertEquals(listOf("0%", "0%", "—", "58%"), render(info))
    }
    @Test fun aConnectingProviderStateDoesNotPretendToBeEmptyOrConnected() {
        val info = model().apply { leftBattery = 0; rightBattery = 74; boxBattery = 58; connectState = 1 }
        assertEquals(listOf("—", "—", "—", "—"), render(info))
        assertEquals(1, info.connectState)
        info.connectState = 2
        assertEquals(listOf("0%", "0%", "74%", "58%"), render(info))
    }

    class RecordingContext(base: android.content.Context) : ContextWrapper(base) {
        val sent = mutableListOf<Pair<Intent, String?>>()
        override fun sendBroadcast(intent: Intent) { sent += Intent(intent) to null }
        override fun sendBroadcast(intent: Intent, permission: String?) { sent += Intent(intent) to permission }
    }
    class Helper(context: android.content.Context) {
        @JvmField val mFastConnectService = WeakReference(context)
        @JvmField var mClientCallBackForAirPods: Any? = Any()
        @JvmField var mIsShowFastConnectDialog = true
    }
    @Test fun aReadySheetRequestsOnlyItsSelectedDeviceWithSignatureReceiverPermission() {
        val ctx = RecordingContext(activity)
        val helper = Helper(ctx)
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(address)
        XposedHelpers.setAdditionalInstanceField(helper, "hyperpods.fastConnectTarget", device)
        FastConnectBatteryFeed.requestSnapshot(helper)
        assertEquals(1, ctx.sent.size)
        val (intent, permission) = ctx.sent.single()
        assertEquals(FastConnectBattery.ACTION_REQUEST, intent.action)
        assertEquals(ModuleContract.APPLICATION_ID, intent.`package`)
        assertEquals(address, intent.getStringExtra(FastConnectBattery.EXTRA_ADDRESS))
        assertEquals(FastConnectBattery.SENDER_PERMISSION, permission)
        assertEquals(support.publisher, intent.getLongExtra("support_publisher", -1))
        assertEquals(support.session, intent.getLongExtra("support_session", -1))
        helper.mClientCallBackForAirPods = null
        FastConnectBatteryFeed.requestSnapshot(helper)
        helper.mClientCallBackForAirPods = Any()
        helper.mIsShowFastConnectDialog = false
        FastConnectBatteryFeed.requestSnapshot(helper)
        helper.mIsShowFastConnectDialog = true
        XposedHelpers.removeAdditionalInstanceField(helper, "hyperpods.fastConnectTarget")
        FastConnectBatteryFeed.requestSnapshot(helper)
        assertEquals(1, ctx.sent.size)
    }
    @Test fun delayedOpeningRequestsKeepTheirOriginAcrossSameAddressReconnects() {
        val ctx = RecordingContext(activity)
        val helper = Helper(ctx)
        val original = requireNotNull(DeviceSupport.lease(address))
        FastConnectBatteryFeed.requestSnapshot(helper, address, 10, 1_000, support = original)
        assertEquals(1, ctx.sent.size)
        SupportLeaseFixture.grant(address, session = original.session + 1)
        FastConnectBatteryFeed.requestSnapshot(helper, address, 10, 1_000, support = original)
        FastConnectBatteryFeed.requestSnapshot(helper, address, 10, 1_000)
        assertEquals("old or absent origin cannot start another request", 1, ctx.sent.size)
        FastConnectBatteryFeed.requestSnapshot(helper, address, 10, 1_000, cancel = true, support = original)
        val cancel = ctx.sent.last().first
        assertEquals(2, ctx.sent.size)
        assertTrue(cancel.getBooleanExtra(FastConnectBattery.EXTRA_CANCEL, false))
        assertEquals(original.publisher, cancel.getLongExtra("support_publisher", -1))
        assertEquals(original.session, cancel.getLongExtra("support_session", -1))
    }

    @Test fun snapshotBypassesDuplicateSuppressionButNeverInventsAnUnknownReading() {
        val ctx = RecordingContext(activity)
        FastConnectBattery.forget()
        fun send(force: Boolean, left: Int = 0, right: Int = 74, case: Int = -1) =
            FastConnectBattery.publish(ctx, address, left, right, case, false, false, false, force,
                modelNumber = "A3049", support = support)
        assertEquals(BatteryPublishDecision.SENT, send(false))
        assertEquals(BatteryPublishDecision.SUPPRESSED, send(false))
        assertEquals(BatteryPublishDecision.SENT, send(true))
        assertEquals(BatteryPublishDecision.SUPPRESSED, send(false))
        assertEquals(4, ctx.sent.size)
        assertTrue(ctx.sent.all { it.first.getIntExtra(FastConnectBattery.EXTRA_LEFT, -9) == 0 })
        assertEquals(BatteryPublishDecision.INVALID, send(true, -1, -1, -1))
        assertEquals(4, ctx.sent.size)
        FastConnectBattery.forget()
    }

    @Test fun renewedControlLeaseCannotRepublishExpiredBatteryOnTickOrSheetRequest() {
        val ctx = RecordingContext(activity)
        FastConnectBattery.forget()
        fun send(at: Long, force: Boolean = false) = FastConnectBattery.publish(
            ctx, address, -1, 74, 18, false, false, true, force, "A3049", at, support)

        val sampled = SystemClock.elapsedRealtime()
        assertEquals(BatteryPublishDecision.SENT, send(sampled))
        ShadowSystemClock.advanceBy(Duration.ofMillis(BatteryFreshness.STALE_AFTER_MS))
        DeviceSupportChannel.publish(activity, address, "A3049", support.session, true)
        assertEquals(BatteryPublishDecision.SENT, send(sampled))
        ctx.sent.clear()

        ShadowSystemClock.advanceBy(Duration.ofMillis(1))
        assertEquals(BatteryPublishDecision.INVALID, send(sampled, force = true))
        ShadowSystemClock.advanceBy(Duration.ofMillis(BatteryPushPolicy.KEEPALIVE_MS))
        DeviceSupportChannel.publish(activity, address, "A3049", support.session, true)
        assertEquals(BatteryPublishDecision.INVALID, send(sampled))
        assertTrue(ctx.sent.isEmpty())

        assertEquals(BatteryPublishDecision.SENT, send(SystemClock.elapsedRealtime()))
        assertEquals(2, ctx.sent.size)
        FastConnectBattery.forget()
    }

    @Test fun freshSampleWithUnchangedLevelsFollowsCachedSnapshotOnce() {
        val ctx = RecordingContext(activity)
        FastConnectBattery.forget()
        fun send(sampled: Long, force: Boolean = false) = FastConnectBattery.publish(
            ctx, address, 0, 74, -1, false, false, false, force, "A3049", sampled, support)
        assertEquals(BatteryPublishDecision.SENT, send(100L, true))
        assertEquals(BatteryPublishDecision.SENT, send(200L))
        assertEquals(BatteryPublishDecision.SUPPRESSED, send(200L))
        assertEquals(listOf(100L, 100L, 200L, 200L),
            ctx.sent.map { it.first.getLongExtra(FastConnectBattery.EXTRA_READING_AT, -1) })
        FastConnectBattery.forget()
    }
}
