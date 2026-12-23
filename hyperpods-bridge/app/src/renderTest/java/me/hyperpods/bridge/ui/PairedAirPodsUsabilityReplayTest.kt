package me.hyperpods.bridge.ui

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.ControlUiSnapshot
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    qualifiers = "zh-rCN-w320dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PairedAirPodsUsabilityReplayTest {
    private fun context(): Context =
        ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_HyperPodsBridge)
    private fun descendants(view: View): List<View> =
        listOf(view) + if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) }
        else emptyList()
    private fun action(panel: View, label: String): IosOptionRow =
        descendants(panel).filterIsInstance<IosOptionRow>().single { it.contentDescription == label }

    @Test fun pickerActionsReadAsButtonsWhileTheCurrentDeviceRemainsAChoice() {
        val panel = PairedAirPodsView(context())
        panel.showDevices(listOf(PairedAirPodsDevice("通勤 AirPods", "AA:BB:CC:DD:EE:01", "A3049", true)))
        var reloads = 0
        var settings = 0
        panel.onReload = { reloads++ }
        panel.onSettings = { settings++ }
        val refresh = action(panel, panel.context.getString(R.string.paired_airpods_refresh))
        val bluetooth = action(panel, panel.context.getString(R.string.paired_airpods_settings))
        for (button in listOf(refresh, bluetooth)) {
            val node = button.createAccessibilityNodeInfo()
            assertEquals("Navigation and reload are actions, not unchecked choices",
                android.widget.Button::class.java.name, node.className.toString())
            assertFalse(node.isCheckable)
            assertFalse(node.isChecked)
            assertTrue(node.isClickable)
            assertTrue(button.performClick())
        }
        assertEquals(1, reloads); assertEquals(1, settings)
        val current = descendants(panel).filterIsInstance<IosOptionRow>()
            .single { it.tag == "AA:BB:CC:DD:EE:01" }.createAccessibilityNodeInfo()
        assertTrue(current.isCheckable)
        assertTrue(current.isChecked)
        assertTrue(current.contentDescription.contains(panel.context.getString(R.string.paired_device_current)))
        panel.setBusy(true)
        assertFalse(refresh.performClick())
        assertFalse(refresh.createAccessibilityNodeInfo().isClickable)
        assertTrue("Bluetooth settings remains an available escape while verifying", bluetooth.performClick())
        assertEquals(1, reloads); assertEquals(2, settings)
    }

    @Test fun verificationStatusCanBeAnnouncedWithoutFindingTheFooterAgain() {
        val panel = PairedAirPodsView(context())
        val controller = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).setup()
        controller.get().setContentView(panel)
        try {
            panel.showDevices(listOf(PairedAirPodsDevice("AirPods", "AA:BB:CC:DD:EE:01")))
            val message = panel.context.getString(R.string.paired_airpods_verifying)
            panel.showMessage(message)
            val status = descendants(panel).filterIsInstance<TextView>().single { it.text == message }
            val node = status.createAccessibilityNodeInfo()
            assertEquals(message, node.text.toString())
            assertEquals("Status changes expose a polite announcement without moving focus",
                View.ACCESSIBILITY_LIVE_REGION_POLITE, node.liveRegion)
            var changes = 0
            status.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) { changes++ }
                override fun afterTextChanged(text: android.text.Editable?) = Unit
            })
            panel.showMessage(message)
            val completed = panel.context.getString(R.string.paired_airpods_connected)
            panel.showMessage(completed)
            panel.showMessage(completed)
            assertEquals("Repeated snapshots do not rewrite the same status", 1, changes)
        } finally { controller.close() }
    }

    @Test fun narrowLargeTextKeepsDuplicateNamesHistoryAndUnknownIdentityDistinct() {
        renderPicker("paired-large-light")
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h800dp-night-mdpi")
    fun narrowLargeTextKeepsTheSameChoicesReadableInDarkTheme() {
        renderPicker("paired-large-dark")
    }

    private fun renderPicker(name: String) {
        RuntimeEnvironment.setFontScale(1.8f)
        val panel = PairedAirPodsView(context())
        val sameName = "我的通勤与办公室共用 AirPods Pro"
        val first = "AA:BB:CC:DD:11:22"
        val second = "AA:BB:CC:EE:11:22"
        panel.showDevices(listOf(
            PairedAirPodsDevice(sameName, first, "A3049", true),
            PairedAirPodsDevice(sameName, second, "A3049"),
            PairedAirPodsDevice("", "AA:BB:CC:DD:33:44")))
        panel.showConnection(ControlUiSnapshot(1, 1, first, true, 1,
            textValues = mapOf(ControlUiSnapshot.MODEL_NUMBER to "A3049")))
        panel.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        panel.layout(0, 0, 320, panel.measuredHeight)
        val rows = descendants(panel).filterIsInstance<IosOptionRow>().filter { it.visibility == View.VISIBLE }
        for (row in rows) {
            assertTrue(row.height >= 48)
            for (text in descendants(row).filterIsInstance<TextView>().filter { it.visibility == View.VISIBLE }) {
                val layout = requireNotNull(text.layout)
                assertTrue("Every visible label has room for all its lines",
                    layout.height <= text.height - text.compoundPaddingTop - text.compoundPaddingBottom)
                for (line in 0 until layout.lineCount) assertEquals(0, layout.getEllipsisCount(line))
            }
        }
        val namedRows = rows.filter { it.tag == first || it.tag == second }
        assertEquals(2, namedRows.size)
        assertTrue(namedRows.single { it.tag == first }.contentDescription.contains(first))
        assertTrue(namedRows.single { it.tag == second }.contentDescription.contains(second))
        assertNotEquals(namedRows[0].contentDescription, namedRows[1].contentDescription)
        assertTrue(rows.single { it.tag == "AA:BB:CC:DD:33:44" }.contentDescription
            .contains(panel.context.getString(R.string.paired_device_unverified)))
        val output = File(System.getProperty("hp.connection.artifacts", "build/reports/ui-render/paired-usability"), "$name.png")
        output.parentFile.mkdirs()
        val bitmap = Bitmap.createBitmap(panel.width, panel.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(panel.context.getColor(R.color.hp_grouped_bg))
        panel.draw(canvas)
        output.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }
}
