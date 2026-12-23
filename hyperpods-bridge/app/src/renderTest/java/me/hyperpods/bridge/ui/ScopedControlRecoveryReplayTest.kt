package me.hyperpods.bridge.ui

import android.app.Activity
import android.app.Application
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowToast

/** Actual App control widgets against an older service that rejects scoped schemas. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class ScopedControlRecoveryReplayTest {
    @Test fun modeRejectionExplainsVersionRecoveryAndNeverUsesTheLegacySetter() {
        withActivity { activity, api ->
            val row = IosSegmented(activity)
            activity.setContentView(row)
            row.refresh()
            assertTrue(row.isEnabled)
            val cell = descendants(row).single {
                it.contentDescription == activity.getString(R.string.mode_anc)
            }
            cell.performClick()
            assertEquals(1, api.scopedWrites)
            assertEquals(0, api.legacyWrites)
            assertRecovery(activity)
        }
    }

    @Test fun strengthRejectionExplainsVersionRecoveryAndRetainsKnownValue() {
        withActivity { activity, api ->
            val source = object : AdaptiveStrengthSource {
                override fun active() = true
                override fun value() = 50
                override fun session() = 1L to ADDRESS
                override fun write(value: Int) = HpControlBus.selectAdaptiveStrength(value)
                override fun write(value: Int, expectedSession: Pair<Long, String>) =
                    HpControlBus.selectAdaptiveStrength(value, HpControlBus.sessionToken())
            }
            val editor = IosAdaptiveStrengthControl(activity, source)
            val root = FrameLayout(activity)
            root.addView(editor, FrameLayout.LayoutParams(300, 60))
            activity.setContentView(root)
            root.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, 400, 800)
            editor.sync()
            editor.onKeyDown(KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT))
            val writer = IosAdaptiveStrengthControl::class.java.getDeclaredField("WRITER")
                .apply { isAccessible = true }.get(null) as ExecutorService
            writer.submit {}.get(5, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, api.scopedWrites)
            assertEquals(0, api.legacyWrites)
            assertEquals(50, editor.progress)
            assertRecovery(activity)
        }
    }

    private fun withActivity(test: (Activity, OldService) -> Unit) {
        val owner = Robolectric.buildActivity(Activity::class.java).setup()
        val original = HpControlBus.monotonicMs
        val api = OldService()
        try {
            ShadowToast.reset()
            val activity = owner.get()
            activity.setTheme(R.style.Theme_HyperPodsBridge)
            HpControlBus.monotonicMs = { SystemClock.elapsedRealtime() }
            HpControlBus.attach(api)
            test(activity, api)
        } finally {
            owner.close()
            val writer = IosAdaptiveStrengthControl::class.java.getDeclaredField("WRITER")
                .apply { isAccessible = true }.get(null) as ExecutorService
            writer.submit {}.get(5, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            HpControlBus.attach(null)
            HpControlBus.monotonicMs = original
        }
    }

    private fun assertRecovery(activity: Activity) {
        val message = ShadowToast.getTextOfLatestToast().toString()
        assertEquals(activity.getString(R.string.scoped_control_service_unsupported), message)
        assertTrue(message.contains(activity.getString(R.string.app_name)))
    }

    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    private class OldService : IAirPodsControl.Default() {
        var scopedWrites = 0
        var legacyWrites = 0
        override fun isConnected() = true
        override fun getConnectedDeviceAddress() = ADDRESS
        override fun getModelNumber() = "A3049"
        override fun getNoiseMode() = NoiseMode.ADAPTIVE
        override fun getAdaptiveAncStrength() = 50
        override fun getUiSnapshot() = ControlUiSnapshotCodec.encode(ControlUiSnapshot(1, 1, ADDRESS, true, 0,
            textValues = mapOf("model_number" to "A3049", "setting_adaptive_strength_state" to "confirmed",
                "setting_adaptive_strength_confirmed" to "50"), intValues = mapOf("noise_mode" to NoiseMode.ADAPTIVE)))
        override fun setExtendedConfigJson(json: String): Int { scopedWrites++; return AirPodsResult.ERR_UNSUPPORTED }
        override fun setNoiseMode(mode: Int): Int { legacyWrites++; return 0 }
        override fun setAdaptiveAncStrength(value: Int): Int { legacyWrites++; return 0 }
    }

    companion object { private const val ADDRESS = "AA:BB:CC:DD:EE:01" }
}
