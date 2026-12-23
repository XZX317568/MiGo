package me.hyperpods.bridge.ui

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.backend.ScopedNoiseModeEdit
import me.hyperpods.bridge.backend.ScopedNoiseModeEditCodec
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowChoreographer
import java.io.File
import java.time.Duration
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w400dp-h900dp-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ListeningWorkbenchReplayTest {
    @Before fun clock() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
    }

    private fun advance(milliseconds: Long) {
        val end = SystemClock.uptimeMillis() + milliseconds
        while (SystemClock.uptimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(minOf(16, end - SystemClock.uptimeMillis())))
            val writer = IosAdaptiveStrengthControl::class.java.getDeclaredField("WRITER")
                .apply { isAccessible = true }.get(null) as ExecutorService
            writer.submit {}.get(5, TimeUnit.SECONDS)
        }
    }

    @Test fun settingsScenariosRepeatWithIdenticalOutcomes() = exercise("settings")
    @Test fun appScenariosRepeatWithIdenticalOutcomes() = exercise("app")

    private fun exercise(style: String) {
        val intent = Intent().putExtra("style", style)
        val owner = Robolectric.buildActivity(ListeningWorkbenchActivity::class.java, intent).setup().visible()
        val activity = owner.get()
        try {
            advance(100)
            val evidence = evidence().resolve(style).apply { mkdirs() }
            var iteration = 0
            for (name in WorkbenchScenarios.names) {
                val scenario = WorkbenchScenarios.scenario(name)
                val outcomes = mutableListOf<String>()
                repeat(3) {
                    activity.startReplay(scenario)
                    advance(scenario.getLong("durationMs") + 200)
                    val output = File(activity.filesDir, "workbench/manual/${++iteration}")
                    val result = JSONObject(File(output, "result.json").readText())
                    assertTrue("$style $name: ${result.getJSONObject("checks")}\n${result.getJSONArray("events")}",
                        result.getBoolean("passed"))
                    val final = result.getJSONObject("final")
                    outcomes.add(listOf("mode", "writes", "attempts", "phase", "strength")
                        .joinToString { final.get(it).toString() })
                    output.copyRecursively(evidence.resolve("$name-${it + 1}"), overwrite = true)
                }
                assertEquals("$name reproducible outcomes", 1, outcomes.toSet().size)
            }
        } finally { owner.pause().stop().destroy() }
    }

    @Test fun scopedRequestsRejectWrongSessionsAndStopCancelsConfirmation() {
        val control = WorkbenchControl().apply { reset() }
        val invalid = ScopedNoiseModeEdit(WorkbenchControl.ADDRESS, control.sessionId + 1, NoiseMode.ADAPTIVE)
        assertEquals(AirPodsResult.ERR_NOT_READY,
            control.setExtendedConfigJson(ScopedNoiseModeEditCodec.encode(invalid)))
        assertEquals(0, control.modes.attempts)
        val valid = invalid.copy(sessionId = control.sessionId)
        control.modes.confirmationDelayMs = 500
        assertEquals(0, control.setExtendedConfigJson(ScopedNoiseModeEditCodec.encode(valid)))
        assertTrue(control.modes.operation.pending)
        control.modes.cancelPending()
        advance(4500)
        assertEquals(NoiseMode.TRANSPARENCY, control.mode)
        assertEquals(1, control.modes.writes)
    }

    @Test fun leavingActivityCancelsReplayAndWritesCancelledResult() {
        val owner = Robolectric.buildActivity(ListeningWorkbenchActivity::class.java).setup().visible()
        val activity = owner.get()
        activity.startReplay(WorkbenchScenarios.scenario("delayed"))
        advance(200)
        owner.pause().stop()
        val writes = activity.control.modes.writes
        advance(5000)
        assertEquals(writes, activity.control.modes.writes)
        assertEquals(NoiseMode.TRANSPARENCY, activity.control.mode)
        assertTrue(JSONObject(File(activity.filesDir, "workbench/manual/1/result.json").readText()).getBoolean("cancelled"))
        owner.destroy()
    }

    @Test fun renderTransitionFramesInBothStylesAndThemes() {
        for (style in listOf("app", "settings")) for (night in listOf(false, true)) {
            val owner = Robolectric.buildActivity(ListeningWorkbenchActivity::class.java,
                Intent().putExtra("style", style).putExtra("night", night)
                    .putExtra("run_id", "frames-$style-$night")).setup().visible()
            try {
                val activity = owner.get()
                activity.startReplay(WorkbenchScenarios.scenario("delayed"))
                val output = evidence().resolve("frames-$style-$night").apply { mkdirs() }
                val views = descendants(activity.window.decorView)
                val row = views.filterIsInstance<IosSegmented>().single()
                val labels = (row.getChildAt(1) as ViewGroup).let { labelRow ->
                    (0 until labelRow.childCount).map { labelRow.getChildAt(it) as android.widget.TextView }
                }
                repeat(24) { frame ->
                    advance(16)
                    val bitmap = Bitmap.createBitmap(row.width.coerceAtLeast(1), row.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(bitmap)
                    canvas.drawColor(if (night) 0xFF191919.toInt() else 0xFFFFFFFF.toInt())
                    row.draw(canvas)
                    File(output, "frame-${frame.toString().padStart(2, '0')}.png").outputStream().use {
                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                    }
                    bitmap.recycle()
                    assertTrue(row.width > 0 && row.height > 0)
                }
                assertTrue("$style horizontal labels must remain single-line", labels.all { it.maxLines == 1 })
                val decor = activity.window.decorView
                val screen = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
                decor.draw(Canvas(screen))
                File(output, "workbench.png").outputStream().use { screen.compress(Bitmap.CompressFormat.PNG, 100, it) }
                screen.recycle()
            } finally { owner.pause().stop().destroy() }
        }
    }

    @Test @Config(qualifiers = "en-w320dp-h900dp-mdpi")
    fun narrowLargeTextKeepsControlsWithinStage() {
        val owner = Robolectric.buildActivity(ListeningWorkbenchActivity::class.java,
            Intent().putExtra("font_scale", 1.8f).putExtra("style", "settings")).setup().visible()
        try {
            owner.get().startReplay(WorkbenchScenarios.scenario("delayed"))
            advance(1500)
            val row = descendants(owner.get().window.decorView).filterIsInstance<IosSegmented>().single()
            assertTrue(row.width <= 320 && row.height > 0)
            val result = JSONObject(File(owner.get().filesDir, "workbench/manual/1/result.json").readText())
            assertTrue(result.getJSONObject("checks").toString(), result.getBoolean("passed"))
        } finally { owner.pause().stop().destroy() }
    }

    private fun evidence() = File(System.getenv("HP_RENDER_EVIDENCE_DIR") ?: "build/workbench-evidence")
    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
}
