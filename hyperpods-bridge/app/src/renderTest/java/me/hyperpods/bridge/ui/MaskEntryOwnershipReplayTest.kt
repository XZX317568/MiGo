package me.hyperpods.bridge.ui

import android.Manifest
import android.app.Application
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec
import me.hyperpods.bridge.protocol.SessionSettingsControllerTest
import me.hyperpods.bridge.protocol.UiSessionRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Real mode-row callback -> IPC-shaped boundary -> real settings owner/payload. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class MaskEntryOwnershipReplayTest {
    class Activity : MainActivity() {
        override fun onCreate(state: Bundle?) {
            setTheme(R.style.Theme_HyperPodsBridge)
            super.onCreate(state)
        }
        override fun previewControl(): IAirPodsControl = pending!!
        override fun requestAppState(requestId: String) = Unit
        override fun startService(intent: Intent) = intent.component ?: componentName
        override fun startForegroundService(intent: Intent) = intent.component ?: componentName
        override fun bindService(intent: Intent, conn: ServiceConnection, flags: Int) = true
        override fun unbindService(conn: ServiceConnection) = Unit
        companion object { var pending: IAirPodsControl? = null }
    }

    @Test fun tappingAdaptiveCannotRestoreOffRemovedAfterThePageRead() = tapAdaptive()

    @Test fun olderServicePointsToUpdatesWithoutWritingTheLegacyMask() =
        tapAdaptive(me.hyperpods.bridge.AirPodsResult.ERR_UNSUPPORTED)

    @Test fun protocolFailureKeepsItsActualErrorWithoutSuggestingAnUpdate() =
        tapAdaptive(me.hyperpods.bridge.AirPodsResult.ERR_PROTOCOL)

    @Test @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun writeOnlyPressHoldAndModeChecklistWorkWithoutFirmwareReadbacks() = editLeft(false)

    @Test fun aPartialHoldFailureNeverLetsALeftTapResetTheRightEar() = editLeft(true)

    private fun editLeft(partialFailure: Boolean) {
        val f = SessionSettingsControllerTest.Fixture()
        if (partialFailure) {
            f.wire.stemAccepted = false
            assertEquals(me.hyperpods.bridge.AirPodsResult.ERR_PROTOCOL, f.controller.applyScopedGestureEdit(
                me.hyperpods.bridge.backend.ScopedGestureEdit.Actions(f.deviceAddress, f.sessionId, 0, 1)))
            f.wire.stemAccepted = true
        }
        // No 0x16, 0x1A, or 0x34 readbacks — matches real AirPods Pro 2 (A3049) firmware.
        val api = object : IAirPodsControl.Default() {
            private val binder = Binder()
            override fun asBinder() = binder
            override fun isConnected() = true
            override fun isCaseConnected() = true
            override fun isBridgeStarted() = true
            override fun getLinkState() = 0
            override fun getModelNumber() = f.modelNumber
            override fun getModelName() = "AirPods Pro 2"
            override fun getDeviceName() = "AirPods"
            override fun getConnectedDeviceAddress() = f.deviceAddress
            override fun getPressHoldLeft() = f.state.pressHoldLeft
            override fun getLongPressNoiseModes() = f.state.longPressNoiseModes
            override fun getUiSnapshot(): Bundle = ControlUiSnapshotCodec.encode(ControlUiSnapshot(
                f.sessionId, 1, f.deviceAddress, true, 0,
                textValues = f.controller.settingStatusFields() + ("model_number" to f.modelNumber)))
            override fun setPressHoldLeft(action: Int) = f.controller.setPressHoldLeft(action)
            override fun setExtendedConfigJson(json: String): Int =
                when (val g = me.hyperpods.bridge.backend.ScopedGestureEditCodec.decode(json)) {
                    is me.hyperpods.bridge.backend.ScopedGestureEditCodec.Decoded.Edit ->
                        f.controller.applyScopedGestureEdit(g.value)
                    else -> me.hyperpods.bridge.AirPodsResult.ERR_UNSUPPORTED
                }
        }
        HpControlBus.attach(null)
        UiSessionRegistry.resetForTest()
        DailyReadiness.invalidate()
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("hyperpods_settings", 0).edit()
            .putInt(OnboardingProgress.KEY, OnboardingProgress.COMPLETE).commit()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.POST_NOTIFICATIONS)
        Activity.pending = api
        val controller = Robolectric.buildActivity(Activity::class.java,
            Intent(app, Activity::class.java))
        try {
            val activity = controller.setup().get()
            activity.openPage("gestures"); settle()
            val left = descendants(livePage(activity)).filterIsInstance<IosRow>()
                .single { it.choiceKey() == "press_hold_left" }
            assertEquals(IosRow.UNREAD_CHOICE, left.choiceIndex())
            activity.openPressHoldPage(left); settle()
            val options = descendants(livePage(activity)).filterIsInstance<IosOptionRow>()
            val listeningOpt = options.single { r -> descendants(r).filterIsInstance<TextView>()
                .any { it.text.toString() == activity.getString(R.string.mode_listening) } }
            val siriOpt = options.single { r -> descendants(r).filterIsInstance<TextView>()
                .any { it.text.toString() == "Siri" } }
            val adaptiveOpt = options.single { r -> descendants(r).filterIsInstance<TextView>()
                .any { it.text.toString() == activity.getString(R.string.mode_adaptive_ios) } }
            assertFalse("the editor default is not a current action", listeningOpt.isSelected)
            assertFalse(siriOpt.isSelected)
            assertTrue(adaptiveOpt.isShown && adaptiveOpt.isEnabled)
            assertFalse("no readback means no pre-checked default", adaptiveOpt.isSelected)
            val prior = f.wire.commands.toList()
            adaptiveOpt.performClick(); settle()
            val picker = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            assertEquals(1, picker.listView.checkedItemCount)
            assertTrue(picker.listView.isItemChecked(1))
            picker.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); settle()
            assertTrue(picker.isShowing)
            assertEquals(prior, f.wire.commands)
            picker.listView.performItemClick(picker.listView.getChildAt(0), 0, 0L); settle()
            picker.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick(); settle()
            assertFalse(picker.isShowing)
            assertEquals(prior + (0x1a to listOf(12)), f.wire.commands)
            assertFalse("a submitted mask is not a readback", adaptiveOpt.isSelected)
            // Right may already be Siri on another host. A single left tap cannot choose for it.
            val before = f.wire.commands.toList()
            siriOpt.performClick(); settle()
            assertEquals(before, f.wire.commands)
            assertFalse(siriOpt.isSelected)
            val cancelled = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            cancelled.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE).performClick(); settle()
            assertEquals(before, f.wire.commands)
            siriOpt.performClick(); settle()
            val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            assertTrue(dialog.isShowing)
            val content = dialog.window!!.decorView
            assertTrue(descendants(content).filterIsInstance<TextView>().any {
                it.text.toString() == activity.getString(R.string.row_press_hold_right) })
            assertEquals(2, dialog.listView.count)
            if (!partialFailure) System.getenv("HP_RENDER_EVIDENCE_DIR")?.let { dir ->
                val file = java.io.File(dir, "hold-right-choice.png")
                check(file.createNewFile())
                val image = android.graphics.Bitmap.createBitmap(content.width, content.height, android.graphics.Bitmap.Config.ARGB_8888)
                content.draw(android.graphics.Canvas(image))
                file.outputStream().use { assertTrue(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
                image.recycle()
            }
            dialog.listView.performItemClick(null, 1, 1L); settle() // Explicitly choose Siri on the right too.
            assertEquals(0x16 to listOf(1, 1), f.wire.commands.last())
            assertTrue(siriOpt.isSelected)
            assertEquals(1, left.choiceIndex())
            assertTrue(f.wire.commands.any { it.first == 0x16 })
        } finally {
            controller.close()
            HpControlBus.attach(null)
            UiSessionRegistry.resetForTest()
            DailyReadiness.invalidate()
            Activity.pending = null
        }
    }

    private fun tapAdaptive(refusedWith: Int? = null) {
        val f = SessionSettingsControllerTest.Fixture()
        f.prepareCompositeReadbacks()
        f.report(0x1a, 7)
        var scopedEdits = 0
        var legacyEdits = 0
        val api = object : IAirPodsControl.Default() {
            private val binder = Binder()
            override fun asBinder() = binder
            override fun isConnected() = true
            override fun isCaseConnected() = true
            override fun isBridgeStarted() = true
            override fun getLinkState() = 0
            override fun getModelNumber() = f.modelNumber
            override fun getModelName() = "AirPods Pro 2"
            override fun getDeviceName() = "AirPods"
            override fun getConnectedDeviceAddress() = f.deviceAddress
            override fun getToggle(id: String) = id == "allow_off"
            override fun getPressHoldLeft() = f.state.pressHoldLeft
            override fun getLongPressNoiseModes() = f.state.longPressNoiseModes
            override fun getUiSnapshot(): Bundle = ControlUiSnapshotCodec.encode(ControlUiSnapshot(
                f.sessionId, 1, f.deviceAddress, true, 0,
                textValues = f.controller.settingStatusFields() + ("model_number" to f.modelNumber)))
            override fun setLongPressNoiseModes(mask: Int): Int {
                legacyEdits++
                // The other device removes Off after the row captured its previous mask.
                f.report(0x1a, 6)
                return f.controller.setLongPressNoiseModes(mask)
            }
            override fun setExtendedConfigJson(json: String): Int {
                val edit = (me.hyperpods.bridge.backend.SharedListeningMaskEditCodec.decode(json) as
                    me.hyperpods.bridge.backend.SharedListeningMaskEditCodec.Decoded.Edit).value
                scopedEdits++
                assertEquals(7, edit.expected)
                assertEquals(15, edit.target)
                if (refusedWith != null) return refusedWith
                f.report(0x1a, 6)
                return f.controller.applySharedListeningMaskEdit(edit)
            }
        }
        HpControlBus.attach(null)
        UiSessionRegistry.resetForTest()
        DailyReadiness.invalidate()
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("hyperpods_settings", 0).edit()
            .putInt(OnboardingProgress.KEY, OnboardingProgress.COMPLETE).commit()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.POST_NOTIFICATIONS)
        Activity.pending = api
        val controller = Robolectric.buildActivity(Activity::class.java,
            Intent(app, Activity::class.java))
        try {
            val activity = controller.setup().get()
            activity.openPage("gestures")
            settle()
            val left = descendants(livePage(activity)).filterIsInstance<IosRow>()
                .single { it.choiceKey() == "press_hold_left" }
            activity.openPressHoldPage(left)
            settle()
            val adaptive = descendants(livePage(activity)).filterIsInstance<IosOptionRow>()
                .single { row -> descendants(row).filterIsInstance<TextView>()
                    .any { it.text.toString() == activity.getString(R.string.mode_adaptive_ios) } }
            assertTrue(adaptive.isEnabled)
            adaptive.performClick()
            assertEquals(1, scopedEdits)
            assertEquals(0, legacyEdits)
            assertFalse(adaptive.isSelected)
            if (refusedWith != null) {
                assertEquals(activity.getString(if (refusedWith == me.hyperpods.bridge.AirPodsResult.ERR_UNSUPPORTED)
                    R.string.scoped_control_service_unsupported else R.string.toast_set_failed, refusedWith),
                    org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
                assertEquals(7, f.state.longPressNoiseModes)
            }
            // Reject the stale complete-mask write, or merge only the selected bit.
            assertTrue("one Adaptive tap must not re-enable Off: ${f.wire.commands}",
                f.wire.commands.none { it.first == 0x1a && it.second.single() and 1 != 0 })
        } finally {
            controller.close()
            HpControlBus.attach(null)
            UiSessionRegistry.resetForTest()
            DailyReadiness.invalidate()
            Activity.pending = null
        }
    }

    private fun livePage(activity: MainActivity) =
        activity.findViewById<ViewGroup>(R.id.pageContainer).getChildAt(0)
    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) }
        else emptyList()
    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
}
