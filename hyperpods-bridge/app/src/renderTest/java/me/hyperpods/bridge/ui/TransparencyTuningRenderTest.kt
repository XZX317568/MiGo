package me.hyperpods.bridge.ui

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import me.hyperpods.bridge.R
import me.hyperpods.bridge.protocol.transparency.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "zh-rCN-w400dp-h800dp-mdpi", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class TransparencyTuningRenderTest {
    @After fun reset() { RuntimeEnvironment.setFontScale(1f) }

    @Test fun startsOffWithExplicitReadAndNoControlDefaults() = render("off", TransparencyTuningState()) { root ->
        assertTrue(descendants(root).none { it is SeekBar || it is IosSwitch })
        assertNotNull(descendants(root).filterIsInstance<Button>().singleOrNull { it.text == root.context.getString(R.string.transparency_read) })
    }

    @Test fun confirmedValuesAndAccessibleApply() = render("ready", ready()) { root ->
        var requested: TransparencyEdit? = null
        root.onEdit = { requested = it }
        val seek = descendants(root).filterIsInstance<SeekBar>().first()
        assertTrue(seek.performAccessibilityAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id,
            Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 150f) }))
        assertNull("Dragging or accessibility adjustment must not write before Apply", requested)
        val apply = descendants(root).filterIsInstance<Button>().first { it.text == root.context.getString(R.string.transparency_apply) }
        assertTrue(apply.isEnabled)
        assertTrue(apply.performClick())
        assertTrue(requested is TransparencyEdit.Amplification)
        assertTrue(apply.contentDescription.contains(root.context.getString(R.string.transparency_amplification)))
    }

    @Test fun acceptedButUnreadHasNoActualValues() = render("accepted-unknown",
        TransparencyTuningState(TransparencyPhase.ACCEPTED_UNCONFIRMED, failure = TransparencyFailure.TIMEOUT)) { root ->
        assertTrue(descendants(root).none { it is SeekBar || it is IosSwitch })
    }

    @Test fun busyControlsStayDisabledAndCancellationRemainsAvailable() = render("writing",
        ready().copy(phase = TransparencyPhase.WRITING)) { root ->
        assertTrue(descendants(root).filterIsInstance<SeekBar>().all { !it.isEnabled })
        assertTrue(descendants(root).filterIsInstance<IosSwitch>().all { !it.isEnabled })
        val cancel = descendants(root).filterIsInstance<Button>().single { it.text == root.context.getString(R.string.transparency_stop) }
        var stopped = false
        root.onDisable = { stopped = true }
        assertTrue(cancel.performClick())
        assertTrue(stopped)
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h800dp-night-mdpi")
    fun englishDark() = render("ready-en-dark", ready())

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    fun narrowLargeChinese() = render("ready-zh-large", ready(), 320, 1.8f)

    @Test @Config(qualifiers = "en-rUS-w320dp-h640dp-night-mdpi")
    fun narrowLargeEnglish() = render("ready-en-large", ready(), 320, 1.8f)

    @Test @Config(qualifiers = "en-rUS-w320dp-h640dp-night-mdpi")
    fun unsupportedLargeEnglish() = render("unavailable-en-large",
        TransparencyTuningState(TransparencyPhase.UNAVAILABLE, failure = TransparencyFailure.UNAVAILABLE), 320, 1.8f)

    private fun ready(): TransparencyTuningState {
        val body = ByteArray(108)
        ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN).apply {
            putFloat(0, 1f); putFloat(36, -.2f); putFloat(84, .2f)
            putFloat(40, -.4f); putFloat(88, .6f); putFloat(48, .25f); putFloat(96, .75f)
            putFloat(92, 1f)
        }
        return TransparencyTuningState(TransparencyPhase.READY, TransparencySettings.decode(body))
    }

    private fun render(name: String, state: TransparencyTuningState, width: Int = 400, font: Float = 1f,
                       check: (TransparencyTuningView) -> Unit = {}) {
        RuntimeEnvironment.setFontScale(font)
        val activity = Robolectric.buildActivity(Activity::class.java).create().get()
        activity.setTheme(R.style.Theme_HyperPodsBridge)
        val root = TransparencyTuningView(activity).apply {
            setBackgroundResource(R.color.hp_grouped_bg)
            render(state)
        }
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        root.layout(0, 0, width, root.measuredHeight)
        for (text in descendants(root).filterIsInstance<TextView>().filter { it.text.isNotBlank() }) {
            val layout = text.layout
            assertNotNull("Text not laid out: ${text.text}", layout)
            assertEquals(text.text.length, layout.getLineEnd(layout.lineCount - 1))
            assertTrue("Text clipped: ${text.text}", layout.height <= text.height - text.compoundPaddingTop - text.compoundPaddingBottom)
            for (line in 0 until layout.lineCount) assertEquals(0, layout.getEllipsisCount(line))
        }
        val minimumTarget = (48 * activity.resources.displayMetrics.density).roundToInt()
        for (control in descendants(root).filter { it is Button || it is SeekBar || it is IosSwitch }) {
            val target = if (control is IosSwitch) control.parent as? View ?: control else control
            val bounds = Rect().also(target::getHitRect)
            assertTrue("${control.javaClass.simpleName} ${control.contentDescription}: hit area ${bounds.width()} x ${bounds.height()}px under 48dp",
                bounds.height() >= minimumTarget && bounds.width() >= minimumTarget)
        }
        check(root)
        System.getenv("HP_RENDER_EVIDENCE_DIR")?.let { folder ->
            val output = File(folder, "transparency-$name.png")
            assertFalse(output.exists())
            output.parentFile.mkdirs()
            val bitmap = Bitmap.createBitmap(width, root.height, Bitmap.Config.ARGB_8888)
            try {
                root.draw(Canvas(bitmap))
                output.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { bitmap.recycle() }
        }
        activity.finish()
    }

    private fun descendants(view: View): List<View> = buildList {
        add(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) addAll(descendants(view.getChildAt(index)))
    }
}
