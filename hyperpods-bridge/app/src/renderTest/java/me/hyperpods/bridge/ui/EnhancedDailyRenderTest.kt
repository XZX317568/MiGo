package me.hyperpods.bridge.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.ControlUiSnapshot
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    qualifiers = "zh-rCN-w400dp-h900dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EnhancedDailyRenderTest {
    private fun context() = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_HyperPodsBridge)
    private fun snapshot(phase: String = "idle") = ControlUiSnapshot(7, 100, "AA:BB:CC:DD:EE:FF", true, 0,
        mapOf("peer_phase" to phase, "peer_occupancy" to "remote_media", "peer_generation" to "9",
            "peer_name" to "客厅里用于工作与视频会议的 iPad Pro"),
        mapOf("peer_can_return" to true, "system_enhancements_active" to true,
            "enhancements_paused" to false, "automatic_audio_return" to false))

    @Before fun clearHint() {
        RuntimeEnvironment.getApplication().getSharedPreferences("hyperpods_settings", 0).edit()
            .remove("notification_controls_hint_dismissed").commit()
    }
    @After fun resetScale() { RuntimeEnvironment.setFontScale(1f) }

    @Test fun chineseLight() = render("zh-light", 360, 1f)
    @Test @Config(qualifiers = "zh-rCN-w400dp-h900dp-night-mdpi")
    fun chineseDark() = render("zh-dark", 360, 1f)
    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    fun chineseNarrowLarge() = render("zh-narrow-large", 280, 1.8f)
    @Test @Config(qualifiers = "en-rUS-w320dp-h640dp-night-mdpi")
    fun englishNarrowLarge() = render("en-narrow-large", 280, 1.8f)

    private fun render(name: String, width: Int, scale: Float) {
        RuntimeEnvironment.setFontScale(scale)
        val context = context()
        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        for (phase in listOf("idle", "requesting", "confirmed", "failed")) {
            column.addView(PeerAudioCardView(context).apply { showSnapshot(snapshot(phase)) })
        }
        column.addView(AutomaticReturnView(context).apply { showSnapshot(snapshot()) })
        column.addView(AutomaticReturnView(context).apply {
            showSnapshot(snapshot().let { it.copy(booleanValues = it.booleanValues + ("automatic_audio_return" to true)) })
        })
        column.addView(AutomaticReturnView(context).apply { showSnapshot(null) })
        column.addView(NotificationControlHintView(context).apply { showIfUseful(true, true) })
        layout(column, width)
        for (label in descendants(column).filterIsInstance<TextView>().filter { shown(it, column) }) {
            val textLayout = label.layout ?: error("Text was not laid out: ${label.text}")
            assertEquals(label.text.toString(), label.text.length, textLayout.getLineEnd(textLayout.lineCount - 1))
            assertTrue("Text height clipped: ${label.text}", textLayout.height <=
                label.height - label.compoundPaddingTop - label.compoundPaddingBottom)
            for (line in 0 until textLayout.lineCount) {
                assertEquals(label.text.toString(), 0, textLayout.getEllipsisCount(line))
                assertTrue("Line clipped: ${label.text}", textLayout.getLineMax(line) <=
                    label.width - label.compoundPaddingLeft - label.compoundPaddingRight + 1)
            }
        }
        descendants(column).filter { shown(it, column) && (it is Button || it is IosOptionRow) }.forEach {
            assertTrue("48dp action: ${it.contentDescription}", it.height >= 48)
        }
        val out = System.getenv("HP_RENDER_EVIDENCE_DIR")?.let { File(it).apply { mkdirs() } } ?: return
        val file = File(out, "enhanced-daily-$name.png")
        assertFalse("Evidence must not overwrite an earlier run", file.exists())
        val bitmap = Bitmap.createBitmap(width, column.height, Bitmap.Config.ARGB_8888)
        try {
            Canvas(bitmap).apply { drawColor(context.getColor(R.color.hp_grouped_bg)); column.draw(this) }
            file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
    }

    @Test fun returnButtonHasAButtonRoleAndCannotSubmitWhileBusyOrDuringCalls() {
        val panel = PeerAudioCardView(context())
        var returned: PeerAudioPresentation.Target? = null
        panel.onReturn = { returned = it }
        val current = snapshot()
        panel.showSnapshot(current)
        val action = descendants(panel).filterIsInstance<Button>().single()
        assertEquals(Button::class.java.name, action.createAccessibilityNodeInfo().className.toString())
        action.performClick()
        assertEquals(PeerAudioPresentation.Target(current.deviceAddress, 7, 9), returned)
        returned = null
        panel.showSnapshot(current, PeerAudioPresentation.from(current).target)
        assertFalse(action.isEnabled)
        action.performClick()
        assertNull(returned)
        panel.showSnapshot(current.copy(booleanValues = current.booleanValues + ("peer_local_call" to true)))
        assertEquals(View.GONE, action.visibility)
        assertFalse(descendants(panel).filterIsInstance<TextView>().any {
            it.text.toString() == panel.context.getString(R.string.peer_audio_confirmed)
        })
    }

    @Test fun policySelectionWaitsForReadbackAndUnknownPolicyHasNoInventedCheck() {
        val panel = AutomaticReturnView(context())
        var chosen: Boolean? = null
        panel.onChoose = { chosen = it }
        panel.showSnapshot(snapshot())
        val options = descendants(panel).filterIsInstance<IosOptionRow>()
        assertTrue(options[0].isSelected)
        assertFalse(options[1].isSelected)
        assertTrue(options[1].performClick())
        assertEquals(true, chosen)
        assertTrue("Acceptance does not invent readback", options[0].isSelected)
        panel.showSnapshot(snapshot().let { it.copy(booleanValues = it.booleanValues - "automatic_audio_return") })
        assertFalse(options[0].isSelected)
        assertFalse(options[1].isSelected)
        assertFalse(options[0].isEnabled)
        assertFalse(options[1].isEnabled)
        assertTrue(descendants(panel).filterIsInstance<TextView>().any {
            shown(it, panel) && it.text == panel.context.getString(R.string.audio_return_unread)
        })
    }

    @Test fun notificationHintAppearsOnlyWhenUsefulAndDismissalSurvivesRecreation() {
        val panel = NotificationControlHintView(context())
        panel.showIfUseful(false, true)
        assertEquals(View.GONE, panel.visibility)
        panel.showIfUseful(true, false)
        assertEquals(View.GONE, panel.visibility)
        panel.showIfUseful(true, true)
        assertEquals(View.VISIBLE, panel.visibility)
        descendants(panel).filterIsInstance<Button>().single().performClick()
        assertEquals(View.GONE, panel.visibility)
        val recreated = NotificationControlHintView(context())
        recreated.showIfUseful(true, true)
        assertEquals(View.GONE, recreated.visibility)
    }

    @Test fun batteryAgeUsesReadableLocalizedMinutes() {
        val context = context()
        assertEquals(context.getString(R.string.battery_age_minutes, 5), BatteryAgeText.relative(context, 1_000, 289_000))
        assertEquals(context.getString(R.string.battery_age_broadcast, BatteryAgeText.relative(context, 1_000, 289_000)),
            BatteryAgeText.report(context, 1_000, 289_000, approximate = true))
    }

    @Test fun missingEarbudTimeAndInvalidCaseTimeRemainVisibleWithoutAnEmptyReadingNotice() {
        val context = context()
        val empty = me.hyperpods.bridge.backend.BatteryDisplaySnapshot()
        val buds = empty.copy(left = me.hyperpods.bridge.backend.BatteryDisplaySnapshot.Slot(80))
        val unknown = context.getString(R.string.battery_age_unknown)
        assertEquals(context.getString(R.string.battery_age_report, unknown), BatteryAgeText.summary(context, buds, 1000))
        assertEquals("", BatteryAgeText.summary(context, empty, 1000))
        val timestampOnly = empty.copy(observedAtElapsedMs = 900, approximate = true)
        assertFalse(BatteryAgeText.worthAnnouncing(timestampOnly, 1000))
        assertEquals("", BatteryAgeText.summary(context, timestampOnly, 1000))
        val future = buds.copy(observedAtElapsedMs = 900, caseObservedAtElapsedMs = 1100,
            case = me.hyperpods.bridge.backend.BatteryDisplaySnapshot.Slot(20))
        assertTrue(BatteryAgeText.worthAnnouncing(future, 1000))
        assertTrue(BatteryAgeText.summary(context, future, 1000).contains(unknown))
    }

    @Test fun caseAgeNeverFallsBackToTheGlobalReportTime() {
        val context = context()
        val current = me.hyperpods.bridge.backend.BatteryDisplaySnapshot(
            case = me.hyperpods.bridge.backend.BatteryDisplaySnapshot.Slot(40),
            observedAtElapsedMs = 288_000, caseObservedAtElapsedMs = 288_000)
        assertEquals(BatteryAgeText.report(context, 288_000, 289_000, false),
            BatteryAgeText.summary(context, current, 289_000))
        val legacy = current.copy(caseObservedAtElapsedMs = 0)
        assertEquals(BatteryAgeText.report(context, 288_000, 289_000, false) + "\n" +
            context.getString(R.string.battery_case_report_age, context.getString(R.string.battery_age_unknown)),
            BatteryAgeText.summary(context, legacy, 289_000))
        val historical = current.copy(approximate = true, caseObservedAtElapsedMs = 1_000, caseHistorical = true)
        assertEquals(BatteryAgeText.report(context, 288_000, 289_000, true) + "\n" +
            context.getString(R.string.battery_case_history_age, context.getString(R.string.battery_age_minutes, 5)),
            BatteryAgeText.summary(context, historical, 289_000))
        assertEquals(context.getString(R.string.battery_case_report_age, context.getString(R.string.battery_age_unknown)),
            BatteryAgeText.caseReport(context, 290_000, 289_000, false))
    }

    private fun layout(view: View, width: Int) {
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        view.layout(0, 0, width, view.measuredHeight)
    }
    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
    private fun shown(view: View, root: View): Boolean {
        var current: View? = view
        while (current != null) {
            if (current.visibility != View.VISIBLE) return false
            if (current === root) return true
            current = current.parent as? View
        }
        return false
    }
}
