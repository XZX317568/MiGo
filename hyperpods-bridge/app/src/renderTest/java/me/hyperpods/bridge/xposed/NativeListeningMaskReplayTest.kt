package me.hyperpods.bridge.xposed

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.Context
import android.content.DialogInterface
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.SharedListeningMaskEditCodec
import me.hyperpods.bridge.protocol.SessionSettingsControllerTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class NativeListeningMaskReplayTest {
    @Test fun nativeApplyCannotRestoreOffChangedBetweenItsFinalReadAndWrite() = applyMask()

    @Test fun olderServicePointsToUpdatesWithoutWritingTheLegacyMask() =
        applyMask(me.hyperpods.bridge.AirPodsResult.ERR_UNSUPPORTED)

    @Test fun protocolFailureKeepsItsActualErrorWithoutSuggestingAnUpdate() =
        applyMask(me.hyperpods.bridge.AirPodsResult.ERR_PROTOCOL)

    private fun applyMask(refusedWith: Int? = null) {
        val f = SessionSettingsControllerTest.Fixture()
        f.prepareCompositeReadbacks()
        f.report(0x1a, 7)
        var sentScoped = false
        var legacyEdits = 0
        val api = object : IAirPodsControl.Default() {
            override fun isConnected() = true
            override fun getModelNumber() = f.modelNumber
            override fun setExtendedConfigJson(json: String): Int {
                val edit = (SharedListeningMaskEditCodec.decode(json) as SharedListeningMaskEditCodec.Decoded.Edit).value
                sentScoped = true
                if (refusedWith != null) return refusedWith
                f.report(0x1a, 6)
                return f.controller.applySharedListeningMaskEdit(edit)
            }
            override fun setLongPressNoiseModes(mask: Int): Int {
                legacyEdits++
                f.report(0x1a, 6)
                return f.controller.setLongPressNoiseModes(mask)
            }
        }
        lateinit var visible: NativeDialogFactory.HpDialog
        val host = object : NativeEditorHost {
            override val control = api
            override fun settingValues() = NativeUiValues(ControlUiSnapshot(f.sessionId, 1,
                f.deviceAddress, true, 0, textValues = f.controller.settingStatusFields() +
                    ("model_number" to f.modelNumber)))
            override fun controlSession() = f.sessionId to f.deviceAddress
            override fun controlOrRetry(ctx: Context, tag: String?, retry: () -> Unit) = api
            override fun nativeEditGuard(ctx: Context, api: IAirPodsControl) = { true }
            override fun announceControlUnavailable(ctx: Context, c: IAirPodsControl) = Unit
            override fun supportedModelCaps() = emptySet<String>()
            override fun showDialog(dialog: NativeDialogFactory.HpDialog) { visible = dialog; dialog.show() }
            override fun closeOpenNative() = Unit
            override fun refresh(screen: Any?) = Unit
        }
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get()
            ModuleStrings.resetForTest()
            NativeGestureEditors(host).showHoldModesPicker(activity, activity)
            val dialog = NativeDialogFactory.HpDialog::class.java.getDeclaredField("obj")
                .apply { isAccessible = true }.get(visible) as AlertDialog
            val list = dialog.listView
            assertEquals(3, list.count - list.footerViewsCount)
            assertEquals(1, list.footerViewsCount)
            assertFalse(list.isItemChecked(1))
            list.performItemClick(list.getChildAt(1), 1, list.adapter.getItemId(1))
            assertTrue(list.isItemChecked(1))
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue(sentScoped)
            assertEquals(0, legacyEdits)
            assertTrue(f.wire.commands.isEmpty())
            assertTrue(f.wire.stem.isEmpty())
            assertEquals(if (refusedWith == null) 6 else 7, f.state.longPressNoiseModes)
            if (refusedWith != null) {
                val expected = if (refusedWith == me.hyperpods.bridge.AirPodsResult.ERR_UNSUPPORTED)
                    ModuleStrings.resolve(activity, "scoped_control_service_unsupported")
                else ModuleStrings.resolve(activity, "inject_cmd_failed_retry", refusedWith)
                assertEquals(expected, org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
            }
            visible.dismiss()
        } finally { controller.close() }
    }
}
