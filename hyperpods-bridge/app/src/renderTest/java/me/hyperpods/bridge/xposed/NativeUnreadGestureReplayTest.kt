package me.hyperpods.bridge.xposed

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.Context
import android.content.DialogInterface
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.RadioGroup
import android.widget.TextView
import java.io.File
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.HoldActionSource
import me.hyperpods.bridge.backend.HoldActionValue
import me.hyperpods.bridge.backend.ScopedGestureEdit
import me.hyperpods.bridge.backend.ScopedGestureEditCodec
import me.hyperpods.bridge.protocol.SessionSettingsControllerTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    qualifiers = "zh-rCN-w400dp-h800dp-notnight-mdpi")
class NativeUnreadGestureReplayTest {
    private class Harness {
        val f = SessionSettingsControllerTest.Fixture()
        var guard = true
        var dialogCount = 0
        var settingFields = emptyMap<String, String>()
        lateinit var dialog: AlertDialog
        val edits = mutableListOf<ScopedGestureEdit>()
        val api = object : IAirPodsControl.Default() {
            override fun isConnected() = f.connected
            override fun getModelNumber() = f.modelNumber
            override fun setPressHoldLeft(action: Int) = f.controller.setPressHoldLeft(action)
            override fun setPressHoldRight(action: Int) = f.controller.setPressHoldRight(action)
            override fun setExtendedConfigJson(json: String): Int {
                val edit = (ScopedGestureEditCodec.decode(json) as ScopedGestureEditCodec.Decoded.Edit).value
                edits += edit
                return f.controller.applyScopedGestureEdit(edit)
            }
        }
        fun snapshot() = ControlUiSnapshot(f.sessionId, 1, f.deviceAddress, f.connected, 0,
            f.controller.settingStatusFields() + settingFields)
        val host = object : NativeEditorHost {
            override val control = api
            override fun settingValues() = NativeUiValues(snapshot())
            override fun controlSession() = f.sessionId to f.deviceAddress
            override fun controlOrRetry(ctx: Context, tag: String?, retry: () -> Unit) = api
            override fun nativeEditGuard(ctx: Context, api: IAirPodsControl) = { guard }
            override fun announceControlUnavailable(ctx: Context, c: IAirPodsControl) = Unit
            override fun supportedModelCaps() = emptySet<String>()
            override fun showDialog(value: NativeDialogFactory.HpDialog) {
                dialogCount++
                dialog = NativeDialogFactory.HpDialog::class.java.getDeclaredField("obj")
                    .apply { isAccessible = true }.get(value) as AlertDialog
                value.show()
            }
            override fun closeOpenNative() = Unit
            override fun refresh(screen: Any?) = Unit
        }
        val editors = NativeGestureEditors(host)
        fun click(index: Int) {
            val list = dialog.listView
            list.performItemClick(list.getChildAt(index), index, list.adapter.getItemId(index))
            idle()
        }
        fun choices(left: Boolean): RadioGroup = dialog.window!!.decorView.findViewWithTag(
            if (left) "hold_left_choices" else "hold_right_choices")
        fun choose(left: Boolean, action: Int) {
            choices(left).getChildAt(action).performClick()
            idle()
        }
        fun saveLocal(left: Int, right: Int) {
            f.prefs.saved["press_hold_left"] = left
            f.prefs.saved["press_hold_right"] = right
        }
        fun idle() = shadowOf(Looper.getMainLooper()).idle()
    }

    private fun run(test: (Activity, Harness) -> Unit) {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val h = Harness()
        try {
            ModuleStrings.resetForTest()
            controller.get().setTheme(android.R.style.Theme_Material_Light)
            ModuleStrings::class.java.getDeclaredField("moduleContext").apply {
                isAccessible = true
                set(null, RuntimeEnvironment.getApplication())
            }
            ShadowToast.reset()
            test(controller.get(), h)
        } finally {
            if (h.dialogCount > 0) h.dialog.dismiss()
            controller.close()
            ModuleStrings.resetForTest()
            RuntimeEnvironment.setFontScale(1f)
        }
    }

    @Test fun localActionsOfferTwoChoicesAndRetainTheCompanion() {
        for (left in listOf(true, false)) for (action in 0..1) run { activity, h ->
            h.saveLocal(left = 1, right = 0)
            h.editors.showPressHoldSide(activity, activity, left)
            h.idle()
            assertEquals(2, h.dialog.listView.count)
            assertEquals(0, h.dialog.listView.footerViewsCount)
            assertEquals(if (left) 1 else 0, h.dialog.listView.checkedItemPosition)
            assertTrue(hasText(h.dialog, ModuleStrings.resolve(activity,
                if (left) "row_press_hold_left" else "row_press_hold_right")))
            assertTrue(h.f.wire.commands.isEmpty())
            h.click(action)
            val expectedLeft = if (left) action else 1
            val expectedRight = if (left) 0 else action
            assertEquals(listOf(holdCommand(expectedLeft, expectedRight)), h.f.wire.commands)
            assertEquals(expectedLeft, h.f.prefs.saved["press_hold_left"])
            assertEquals(expectedRight, h.f.prefs.saved["press_hold_right"])
            assertEquals(listOf(true, true, true, expectedLeft == 1 || expectedRight == 1), h.f.wire.stem.single())
            assertEquals(ScopedGestureEdit.Side(h.f.deviceAddress, h.f.sessionId, left, action,
                HoldActionValue(if (left) 0 else 1, HoldActionSource.LOCAL)), h.edits.single())
            assertFalse(h.dialog.isShowing)
        }
    }

    @Test fun confirmedActionsOfferOnlyTwoChoicesAndKeepTheOtherEar() {
        for (left in listOf(true, false)) run { activity, h ->
            h.f.report(0x16, 1, 5) // right: assistant, left: listening
            h.editors.showPressHoldSide(activity, activity, left)
            assertEquals(2, h.dialog.listView.count)
            assertEquals(0, h.dialog.listView.footerViewsCount)
            assertEquals(if (left) 0 else 1, h.dialog.listView.checkedItemPosition)
            h.click(if (left) 1 else 0)
            val expected = if (left) 1 else 5
            assertEquals(listOf(0x16 to listOf(expected, expected)), h.f.wire.commands)
            assertEquals(HoldActionSource.CONFIRMED, (h.edits.single() as ScopedGestureEdit.Side).companion.source)
        }
    }

    @Test fun rememberedAndAppliedActionsRetainTheirSourceInTheRequest() {
        for (applied in listOf(false, true)) run { activity, h ->
            if (applied) {
                assertEquals(AirPodsResult.OK, h.f.controller.applyScopedGestureEdit(
                    ScopedGestureEdit.Actions(h.f.deviceAddress, h.f.sessionId, 0, 1)))
                h.f.wire.commands.clear()
                h.f.wire.stem.clear()
            } else {
                h.f.report(0x16, 1, 5)
                h.f.sessionId++
            }
            h.editors.showPressHoldSide(activity, activity, true)
            h.idle()
            assertEquals(2, h.dialog.listView.count)
            assertEquals(0, h.dialog.listView.footerViewsCount)
            assertEquals(0, h.dialog.listView.checkedItemPosition)
            h.click(1)
            assertEquals(listOf(holdCommand(1, 1)), h.f.wire.commands)
            assertEquals(if (applied) HoldActionSource.APPLIED else HoldActionSource.RECALLED,
                (h.edits.single() as ScopedGestureEdit.Side).companion.source)
        }
    }

    @Test fun cancellingOrLosingTheSessionLeavesBothActionsUntouched() = run { activity, h ->
        h.saveLocal(left = 1, right = 0)
        h.editors.showPressHoldSide(activity, activity, false)
        h.dialog.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        h.idle()
        assertTrue(h.f.wire.commands.isEmpty())
        h.editors.showPressHoldSide(activity, activity, false)
        h.f.sessionId++
        h.click(1)
        assertTrue(h.f.wire.commands.isEmpty())
        assertTrue(h.f.wire.stem.isEmpty())
    }

    @Test fun changingTheCompanionAfterOpeningRejectsTheCapturedChoice() {
        for (changeSource in listOf(false, true)) run { activity, h ->
            h.saveLocal(left = 1, right = 0)
            h.editors.showPressHoldSide(activity, activity, true)
            if (changeSource) h.f.report(0x16, 5, 1)
            else h.f.prefs.saved["press_hold_right"] = 1
            h.click(0)
            assertEquals(HoldActionValue(0, HoldActionSource.LOCAL),
                (h.edits.single() as ScopedGestureEdit.Side).companion)
            assertTrue(h.f.wire.commands.isEmpty())
            assertTrue(h.f.wire.stem.isEmpty())
        }
    }

    @Test fun unknownActionsUseIndependentGroupsWithoutInventingSelections() {
        for (leftAction in 0..1) for (rightAction in 0..1) run { activity, h ->
            h.editors.showPressHoldSide(activity, activity, true)
            assertNull(h.dialog.listView)
            assertEquals(-1, h.choices(true).checkedRadioButtonId)
            assertEquals(-1, h.choices(false).checkedRadioButtonId)
            val apply = h.dialog.getButton(DialogInterface.BUTTON_POSITIVE)
            assertFalse(apply.isEnabled)
            h.choose(true, leftAction)
            assertFalse(apply.isEnabled)
            h.choose(false, rightAction)
            assertTrue(apply.isEnabled)
            assertTrue(h.f.wire.commands.isEmpty())
            apply.performClick()
            h.idle()
            assertEquals(listOf(holdCommand(leftAction, rightAction)), h.f.wire.commands)
            assertEquals(ScopedGestureEdit.Actions(h.f.deviceAddress, h.f.sessionId, leftAction, rightAction),
                h.edits.single())
        }
    }

    @Test fun initialGroupsKeepOnlyTheKnownEarSelected() = run { activity, h ->
        h.f.prefs.saved["press_hold_left"] = 1
        h.editors.showPressHoldSide(activity, activity, true)
        assertEquals(h.choices(true).getChildAt(1).id, h.choices(true).checkedRadioButtonId)
        assertEquals(-1, h.choices(false).checkedRadioButtonId)
        assertFalse(h.dialog.getButton(DialogInterface.BUTTON_POSITIVE).isEnabled)
        h.choose(false, 0)
        h.dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        h.idle()
        assertEquals(listOf(holdCommand(1, 0)), h.f.wire.commands)
    }

    @Test fun cancellingInitialSetupDoesNotSaveEitherEar() = run { activity, h ->
        h.editors.showPressHoldSide(activity, activity, false)
        h.choose(true, 1)
        h.dialog.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        h.idle()
        assertTrue(h.edits.isEmpty())
        assertTrue(h.f.wire.commands.isEmpty())
        assertTrue(h.f.prefs.saved.isEmpty())
    }

    @Test fun aPendingActionDoesNotOpenOrOverwriteEitherPicker() {
        for (pendingSide in listOf("left", "right")) run { activity, h ->
            h.saveLocal(left = 1, right = 0)
            h.settingFields = mapOf(
                "setting_press_hold_${pendingSide}_state" to "requested",
                "setting_press_hold_${pendingSide}_target" to "1")
            h.editors.showPressHoldSide(activity, activity, true)
            assertEquals(0, h.dialogCount)
            assertTrue(h.edits.isEmpty())
            assertTrue(h.f.wire.commands.isEmpty())
            assertEquals(ModuleStrings.resolve(activity, "setting_value_sent"), ShadowToast.getTextOfLatestToast())
        }
    }

    @Test fun aFailedPartialWriteRequiresBothChoicesAgain() = run { activity, h ->
        h.f.wire.stemAccepted = false
        assertNotEquals(AirPodsResult.OK, h.f.controller.applyScopedGestureEdit(
            ScopedGestureEdit.Actions(h.f.deviceAddress, h.f.sessionId, 0, 1)))
        h.f.wire.commands.clear()
        h.f.wire.stem.clear()
        h.editors.showPressHoldSide(activity, activity, true)
        assertEquals(-1, h.choices(true).checkedRadioButtonId)
        assertEquals(-1, h.choices(false).checkedRadioButtonId)
        assertFalse(h.dialog.getButton(DialogInterface.BUTTON_POSITIVE).isEnabled)
        assertTrue(h.f.wire.commands.isEmpty())
    }

    @Test fun unknownModeSelectionStartsEmptyAndReplacesOnlyTheExplicitMask() = run { activity, h ->
        h.editors.showHoldModesPicker(activity, activity)
        h.idle()
        assertEquals(3, h.dialog.listView.count - h.dialog.listView.footerViewsCount)
        assertEquals(1, h.dialog.listView.footerViewsCount)
        assertFalse(h.dialog.listView.adapter.isEnabled(3))
        assertEquals(0, h.dialog.listView.checkedItemCount)
        assertTrue(hasText(h.dialog, ModuleStrings.resolve(activity, "hold_modes_minimum")))
        assertTrue(h.f.wire.commands.isEmpty())
        h.click(0)
        h.click(2)
        h.dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        h.idle()
        assertEquals(listOf(0x1a to listOf(6)), h.f.wire.commands)
        assertTrue(h.f.wire.stem.isEmpty())
    }

    @Test fun theModeFooterCannotCountAsASecondMode() = run { activity, h ->
        h.editors.showHoldModesPicker(activity, activity)
        assertFalse(h.dialog.listView.adapter.isEnabled(3))
        h.click(0)
        val decor = h.dialog.window!!.decorView
        repeat(2) {
            decor.measure(View.MeasureSpec.makeMeasureSpec(368, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.AT_MOST))
            decor.layout(0, 0, decor.measuredWidth, decor.measuredHeight)
            h.idle()
        }
        val list = h.dialog.listView
        list.scrollListBy(list.height)
        h.idle()
        val footer = requireNotNull(list.getChildAt(3 - list.firstVisiblePosition))
        val visible = Rect()
        assertTrue(footer.getLocalVisibleRect(visible))
        assertTrue(visible.width() > 0 && visible.height() > 0)
        list.offsetDescendantRectToMyCoords(footer, visible)
        val downTime = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(downTime, downTime + if (action == MotionEvent.ACTION_UP) 40 else 0,
                action, visible.exactCenterX(), visible.exactCenterY(), 0)
            try { list.dispatchTouchEvent(event) } finally { event.recycle() }
        }
        h.idle()
        assertTrue(h.dialog.isShowing)
        assertEquals(1, list.checkedItemCount)
        assertTrue(list.isItemChecked(0))
        assertFalse(list.isItemChecked(3))
        assertTrue(h.edits.isEmpty())
        h.dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        h.idle()
        assertTrue("fewer than 2 modes must keep the dialog open", h.dialog.isShowing)
        assertTrue(h.edits.isEmpty())
        assertTrue(h.f.wire.commands.isEmpty())
        assertEquals(ModuleStrings.resolve(activity, "inject_hold_need_two"), ShadowToast.getTextOfLatestToast())
    }

    @Test fun codecRejectsIncompleteMixedAndMalformedSelections() {
        val actions = ScopedGestureEdit.Actions("AA:BB:CC:DD:EE:FF", 17, 1, 0)
        val modes = ScopedGestureEdit.Modes(actions.address, 17, 6)
        for (edit in listOf(actions, modes)) assertEquals(ScopedGestureEditCodec.Decoded.Edit(edit),
            ScopedGestureEditCodec.decode(ScopedGestureEditCodec.encode(edit)))
        val json = ScopedGestureEditCodec.encode(actions)
        for (bad in listOf(json.dropLast(1) + ",\"mask\":6}",
            json.replace("\"left\":1", "\"left\":true"), json + "{}",
            json.replace("\"session\":17", "\"session\":0"))) {
            assertEquals(bad, ScopedGestureEditCodec.Decoded.Invalid, ScopedGestureEditCodec.decode(bad))
        }
        for (left in listOf(true, false)) for (source in HoldActionSource.entries) {
            val side = ScopedGestureEdit.Side(actions.address, 17, left, if (left) 1 else 0,
                HoldActionValue(if (left) 0 else 1, source))
            assertEquals(ScopedGestureEditCodec.Decoded.Edit(side),
                ScopedGestureEditCodec.decode(ScopedGestureEditCodec.encode(side)))
        }
        val sideJson = ScopedGestureEditCodec.encode(ScopedGestureEdit.Side(actions.address, 17, true, 1,
            HoldActionValue(0, HoldActionSource.LOCAL)))
        val invalidFields = listOf(
            "side" to "both", "side" to true, "source" to "unknown", "source" to 0
        ) + listOf("action", "companion").flatMap { key ->
            listOf(-1, 2, 0.5, "1", true).map { value -> key to value }
        }
        for ((key, value) in invalidFields) {
            val bad = org.json.JSONObject(sideJson).put(key, value).toString()
            assertEquals(bad, ScopedGestureEditCodec.Decoded.Invalid, ScopedGestureEditCodec.decode(bad))
        }
        val mixed = org.json.JSONObject(sideJson).put("left", 1).put("right", 0).toString()
        assertEquals(ScopedGestureEditCodec.Decoded.Invalid, ScopedGestureEditCodec.decode(mixed))
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "zh-rCN-w400dp-h800dp-night-mdpi")
    fun simplifiedHoldDialogsChineseDark() = renderDialogs("zh-dark", 400, 800, 1f, true)

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en-rUS-w320dp-h640dp-notnight-mdpi")
    fun simplifiedHoldDialogsEnglishNarrowLarge() = renderDialogs("en-narrow-large", 320, 640, 1.8f, false)

    private fun renderDialogs(name: String, width: Int, height: Int, scale: Float, dark: Boolean) = run { activity, h ->
        RuntimeEnvironment.setFontScale(scale)
        (activity.getSystemService(Context.UI_MODE_SERVICE) as android.app.UiModeManager).setNightMode(
            if (dark) android.app.UiModeManager.MODE_NIGHT_YES else android.app.UiModeManager.MODE_NIGHT_NO)
        activity.setTheme(if (dark) android.R.style.Theme_Material else android.R.style.Theme_Material_Light)
        h.saveLocal(left = 1, right = 0)
        for (left in listOf(true, false)) {
            h.editors.showPressHoldSide(activity, activity, left)
            assertEquals(2, h.dialog.listView.count)
            assertEquals(0, h.dialog.listView.footerViewsCount)
            capture(h, "hold-simple-$name-${if (left) "left" else "right"}-local", width, height)
            assertBothHoldChoicesVisible(h.dialog, name)
            h.dialog.cancel()
            h.idle()
        }
        h.f.prefs.saved.clear()
        h.editors.showPressHoldSide(activity, activity, true)
        assertFalse(h.dialog.getButton(DialogInterface.BUTTON_POSITIVE).isEnabled)
        capture(h, "hold-simple-$name-initial", width, height)
        h.dialog.cancel()
        h.idle()
        h.editors.showHoldModesPicker(activity, activity)
        assertEquals(3, h.dialog.listView.count - h.dialog.listView.footerViewsCount)
        assertTrue(hasText(h.dialog, ModuleStrings.resolve(activity, "setting_hold_modes_select")))
        capture(h, "hold-simple-$name-modes", width, height)
        assertModesCanBeSelectedAndRead(h, activity, name, width, height)
        h.dialog.cancel()
        h.idle()
        assertTrue(h.edits.isEmpty())
        assertTrue(h.f.wire.commands.isEmpty())
    }

    private fun capture(h: Harness, name: String, width: Int, height: Int) {
        val window = h.dialog.window!!
        val decor = window.decorView
        // Size the attached window, then let ViewRoot perform its own measure/layout.
        // Manually sizing decor fights the queued window traversal and can retain the
        // old list height after its rows wrap at the new width.
        window.setLayout(width - 32, WindowManager.LayoutParams.WRAP_CONTENT)
        shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
        if (name.endsWith("-local")) logHoldGeometry(h.dialog, name)
        assertEquals("$name window must use the requested width", width - 32, decor.width)
        assertTrue(decor.width > 0 && decor.height > 0)
        assertTrue("$name dialog must fit the screen height", decor.height <= height)
        assertTrue(h.dialog.getButton(DialogInterface.BUTTON_NEGATIVE).isShown)
        for (text in descendants(decor).filterIsInstance<TextView>().filter { it.isShown && it.text.isNotEmpty() }) {
            val layout = text.layout ?: continue
            for (line in 0 until layout.lineCount)
                assertEquals("$name text truncated: ${text.text}", 0, layout.getEllipsisCount(line))
        }
        System.getenv("HP_RENDER_EVIDENCE_DIR")?.let { dir ->
            val file = File(dir, "$name.png")
            file.parentFile.mkdirs()
            assertFalse("Evidence must not be overwritten: $file", file.exists())
            val image = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
            try {
                decor.draw(Canvas(image))
                file.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { image.recycle() }
        }
    }

    private fun assertModesCanBeSelectedAndRead(h: Harness, ctx: Context, name: String,
        width: Int, height: Int) {
        val list = h.dialog.listView
        val labels = listOf("inject_mode_transparency_full", "mode_adaptive", "mode_anc")
            .map { ModuleStrings.resolve(ctx, it) }
        for (index in labels.indices) {
            list.setSelectionFromTop(index, 0)
            h.idle()
            val row = requireNotNull(list.getChildAt(index - list.firstVisiblePosition))
            assertFullyReadableRow(row, labels[index], "$name mode $index")
            list.performItemClick(row, index, list.adapter.getItemId(index))
            h.idle()
            assertTrue("$name mode $index can be selected", list.isItemChecked(index))
        }
        // The instruction is not selectable. Scroll the list itself to reveal its complete text.
        list.scrollListBy(list.height)
        h.idle()
        capture(h, "hold-simple-$name-modes-bottom", width, height)
        val footer = requireNotNull(list.getChildAt(labels.size - list.firstVisiblePosition))
        assertFullyReadableRow(footer, ModuleStrings.resolve(ctx, "hold_modes_minimum"), "$name mode instruction")
        assertFalse(list.adapter.isEnabled(labels.size))
        assertEquals(labels.size, list.checkedItemCount)
    }

    private fun assertFullyReadableRow(row: View, expected: String, label: String) {
        val visible = Rect()
        assertTrue("$label must be visible after scrolling", row.getGlobalVisibleRect(visible))
        assertEquals("$label must be fully visible after scrolling", row.height, visible.height())
        val text = descendants(row).filterIsInstance<TextView>().filter { it.text.isNotEmpty() }.single()
        assertEquals(expected, text.text.toString())
        val layout = requireNotNull(text.layout)
        assertTrue("$label text must fit its row",
            layout.height <= text.height - text.compoundPaddingTop - text.compoundPaddingBottom)
        for (line in 0 until layout.lineCount)
            assertEquals("$label text must not be ellipsized", 0, layout.getEllipsisCount(line))
    }

    private fun assertBothHoldChoicesVisible(dialog: AlertDialog, name: String) {
        val list = dialog.listView
        assertEquals("$name must contain only the two actions", 2, list.count)
        assertEquals("$name must have no companion footer", 0, list.footerViewsCount)
        assertEquals("$name must show the first action without scrolling", 0, list.firstVisiblePosition)
        assertEquals("$name must show the second action without scrolling", 1, list.lastVisiblePosition)
        assertEquals("$name must lay out both actions", 2, list.childCount)
        for (index in 0..1) {
            val row = list.getChildAt(index)
            val visible = Rect()
            assertTrue("$name action $index must be visible", row.getGlobalVisibleRect(visible))
            assertEquals("$name action $index must be fully visible", row.height, visible.height())
            for (text in descendants(row).filterIsInstance<TextView>().filter { it.text.isNotEmpty() }) {
                assertEquals(holdActionLabel(dialog.context, index), text.text.toString())
                val layout = requireNotNull(text.layout)
                assertTrue("$name action $index text must fit its row",
                    layout.height <= text.height - text.compoundPaddingTop - text.compoundPaddingBottom)
            }
        }
    }

    private fun logHoldGeometry(dialog: AlertDialog, label: String) {
        val decor = dialog.window!!.decorView
        val list = dialog.listView
        val rows = (0 until list.childCount).joinToString { index ->
            val row = list.getChildAt(index)
            val visible = Rect()
            row.getGlobalVisibleRect(visible)
            "$index:${row.top}..${row.bottom}/visible=${visible.height()}"
        }
        println("$label decor=${decor.width}x${decor.height} list=${list.width}x${list.height}" +
            " first=${list.firstVisiblePosition} checked=${list.checkedItemPosition}" +
            " selected=${list.selectedItemPosition} scroll=${list.scrollY} rows=[$rows]")
        var node: View? = list
        while (node != null) {
            println("$label ${node.javaClass.name} bounds=${node.width}x${node.height}" +
                " measured=${node.measuredWidth}x${node.measuredHeight} min=${node.minimumHeight}" +
                " lp=${node.layoutParams.width}x${node.layoutParams.height} requested=${node.isLayoutRequested}")
            node = node.parent as? View
        }
    }

    private fun holdCommand(left: Int, right: Int) =
        0x16 to listOf(if (right == 0) 5 else 1, if (left == 0) 5 else 1)

    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    private fun hasText(dialog: AlertDialog, text: String) =
        descendants(dialog.window!!.decorView).filterIsInstance<TextView>().any { it.text.toString() == text }
}
