package me.hyperpods.bridge.ui

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModelProvider
import me.hyperpods.bridge.R
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.io.File
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "zh-rCN-w400dp-h800dp-mdpi", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class DiagnosticSupportRenderTest {
    @After fun reset() {
        RuntimeEnvironment.setFontScale(1f)
        HpControlBus.attach(null)
        DiagnosticEventHistory.clear()
    }

    private fun snapshot() = DiagnosticExportSnapshot(
        "0.2.0+product-test", "Xiaomi", "Redmi Turbo 4 Pro", "17", 37, "HyperOS 4 test build", "2026-10-01",
        "A3049", true, SupportConnection.CONTROL_READY,
        SupportCapability.entries.map { id -> SupportCapabilityState(id,
            if (id == SupportCapability.CONTROL) SupportAvailability.AVAILABLE else SupportAvailability.UNVERIFIED,
            if (id == SupportCapability.CONTROL) SupportReason.HANDSHAKE_AND_MODEL_CONFIRMED else SupportReason.HOST_UNCONFIRMED) },
        listOf(SupportCheck(DiagnosticKind.CONNECTION, DiagnosticLevel.OK, SupportIssue.NONE)),
        listOf(SupportEvent(1_000, SupportConnection.OFFLINE), SupportEvent(2_000, SupportConnection.CONTROL_READY)), 3_000
    )

    @Test fun compatibilityLight() = scenario("compatibility-light", false, 400, 1f)
    @Test fun reportLight() = scenario("report-light", true, 400, 1f)
    @Test @Config(qualifiers = "en-rUS-w400dp-h800dp-night-mdpi")
    fun compatibilityDarkEnglish() = scenario("compatibility-dark-en", false, 400, 1f)
    @Test @Config(qualifiers = "en-rUS-w400dp-h800dp-night-mdpi")
    fun reportDarkEnglish() = scenario("report-dark-en", true, 400, 1f)
    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    fun compatibilityNarrowLargeText() = scenario("compatibility-narrow-large", false, 320, 1.8f)
    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    fun reportNarrowLargeText() = scenario("report-narrow-large", true, 320, 1.8f)
    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    fun compatibilityNarrowExtraLargeTextStacksRowsWithoutOverlap() =
        scenario("compatibility-narrow-2x", false, 320, 2.0f)
    @Test @Config(qualifiers = "en-rUS-w320dp-h640dp-mdpi")
    fun compatibilityEnglishNarrowLargeTextStacksRowsWithoutOverlap() =
        scenario("compatibility-narrow-en-18x", false, 320, 1.8f)

    @Test fun openingPreviewFromCompatibilityBottomRevealsActionsAndUpdatesKeepReadingPosition() {
        HpControlBus.attach(null)
        val context = RuntimeEnvironment.getApplication()
        val controller = Robolectric.buildActivity(DiagnosticSupportActivity::class.java,
            Intent(context, DiagnosticSupportActivity::class.java))
        controller.get().setTheme(R.style.Theme_HyperPodsBridge)
        controller.setup()
        try {
            val activity = controller.get()
            val model = ViewModelProvider(activity)[DiagnosticSupportModel::class.java]
            repeat(100) { if (model.current.busy) { Thread.sleep(10); settle() } }
            assertFalse("initial finite read must finish", model.current.busy)
            val updates = model.state as MutableLiveData
            updates.value = DiagnosticSupportState(snapshot())
            val root = activity.findViewById<ViewGroup>(android.R.id.content)
            fun layout() {
                root.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
                root.layout(0, 0, 400, 800)
                settle()
            }
            layout()
            val scroll = descendants(root).filterIsInstance<NestedScrollView>().single()
            val preview = descendants(root).filterIsInstance<Button>().single {
                it.text == activity.getString(R.string.support_export_preview)
            }
            scroll.scrollTo(0, scroll.getChildAt(0).height)
            assertTrue("the compatibility page must actually be scrolled", scroll.scrollY > 0)
            assertInViewport(scroll, preview)
            assertTrue(preview.performClick())
            layout()
            assertEquals("enter the report at its start", 0, scroll.scrollY)
            val navTitle = descendants(root).filterIsInstance<TextView>()
                .single { it.text == activity.getString(R.string.support_export_title) }
            assertFalse("the report title lives in the nav bar, not the scrolling content",
                descendants(scroll).contains(navTitle))
            for (id in listOf(R.string.support_share, R.string.support_save)) {
                val view = descendants(root).filterIsInstance<TextView>().single { it.text == activity.getString(id) }
                assertInViewport(scroll, view)
            }

            scroll.scrollTo(0, 320)
            assertEquals(320, scroll.scrollY)
            updates.value = model.current.copy(busy = true)
            layout()
            assertEquals("an asynchronous update keeps the report position", 320, scroll.scrollY)
            updates.value = model.current.copy(busy = false, saveResult = true)
            layout()
            assertNull("the real save acknowledgment has rendered", model.current.saveResult)
            assertEquals("save completion must not reset the report", 320, scroll.scrollY)
        } finally { controller.close() }
    }

    private fun assertInViewport(scroll: NestedScrollView, view: View) {
        val bounds = Rect(0, 0, view.width, view.height)
        scroll.offsetDescendantRectToMyCoords(view, bounds)
        bounds.offset(-scroll.scrollX, -scroll.scrollY)
        assertTrue("${(view as? TextView)?.text} must be visible: $bounds", view.isShown &&
            bounds.left >= scroll.paddingLeft && bounds.right <= scroll.width - scroll.paddingRight &&
            bounds.top >= scroll.paddingTop && bounds.bottom <= scroll.height - scroll.paddingBottom)
    }

    @Test fun backFromPushedReportReturnsToCompatibilityThenFinishes() {
        HpControlBus.attach(null)
        val context = RuntimeEnvironment.getApplication()
        val controller = Robolectric.buildActivity(DiagnosticSupportActivity::class.java,
            Intent(context, DiagnosticSupportActivity::class.java))
        controller.get().setTheme(R.style.Theme_HyperPodsBridge)
        controller.setup()
        try {
            val activity = controller.get()
            val model = ViewModelProvider(activity)[DiagnosticSupportModel::class.java]
            repeat(100) { if (model.current.busy) { Thread.sleep(10); settle() } }
            (model.state as MutableLiveData).value = DiagnosticSupportState(snapshot())
            settle()
            val root = activity.findViewById<ViewGroup>(android.R.id.content)
            val preview = descendants(root).filterIsInstance<Button>().single {
                it.text == activity.getString(R.string.support_export_preview)
            }
            assertTrue(preview.performClick())
            settle()
            fun navTitle(): String {
                val scroll = descendants(root).filterIsInstance<NestedScrollView>().single()
                return descendants(root).filterIsInstance<TextView>()
                    .single { !descendants(scroll).contains(it) }
                    .text.toString()
            }
            assertEquals(activity.getString(R.string.support_export_title), navTitle())
            activity.onBackPressedDispatcher.onBackPressed()
            settle()
            assertEquals(activity.getString(R.string.support_compatibility_title), navTitle())
            assertFalse(activity.isFinishing)
            activity.onBackPressedDispatcher.onBackPressed()
            settle()
            assertTrue("compatibility root back must finish", activity.isFinishing)
        } finally { controller.close() }
    }

    @Test fun directReportIntentFinishesOnBack() {
        HpControlBus.attach(null)
        val context = RuntimeEnvironment.getApplication()
        val controller = Robolectric.buildActivity(DiagnosticSupportActivity::class.java,
            Intent(context, DiagnosticSupportActivity::class.java).putExtra("report", true))
        controller.get().setTheme(R.style.Theme_HyperPodsBridge)
        controller.setup()
        try {
            val activity = controller.get()
            val model = ViewModelProvider(activity)[DiagnosticSupportModel::class.java]
            repeat(100) { if (model.current.busy) { Thread.sleep(10); settle() } }
            (model.state as MutableLiveData).value = DiagnosticSupportState(snapshot())
            settle()
            activity.onBackPressedDispatcher.onBackPressed()
            settle()
            assertTrue("a report launched directly must finish, not drop to compatibility", activity.isFinishing)
        } finally { controller.close() }
    }

    private fun scenario(name: String, report: Boolean, width: Int, font: Float) {
        RuntimeEnvironment.setFontScale(font)
        HpControlBus.attach(null)
        val context = RuntimeEnvironment.getApplication()
        val intent = Intent(context, DiagnosticSupportActivity::class.java).putExtra("report", report)
        val controller = Robolectric.buildActivity(DiagnosticSupportActivity::class.java, intent)
        controller.get().setTheme(R.style.Theme_HyperPodsBridge)
        controller.setup()
        try {
            val activity = controller.get()
            val model = ViewModelProvider(activity)[DiagnosticSupportModel::class.java]
            repeat(100) { if (model.current.busy) { Thread.sleep(10); settle() } }
            assertFalse("initial finite read must finish", model.current.busy)
            (model.state as MutableLiveData).value = DiagnosticSupportState(snapshot())
            settle()
            val root = activity.findViewById<ViewGroup>(android.R.id.content)
            val height = if (width == 320) 640 else 800
            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, width, height)
            settle()
            val scroll = descendants(root).filterIsInstance<NestedScrollView>().single()
            if (!report && (width < 360 || font > 1.2f)) {
                val phoneLabel = descendants(scroll).filterIsInstance<TextView>()
                    .first { it.text.toString() == activity.getString(R.string.support_phone_label) }
                val infoRow = phoneLabel.parent as LinearLayout
                assertEquals("F-08: 窄屏/大字号下信息行应纵向堆叠", LinearLayout.VERTICAL, infoRow.orientation)
                val capabilityTitle = descendants(scroll).filterIsInstance<TextView>()
                    .first { it.text.toString() == activity.getString(R.string.support_cap_control) }
                val capHeader = capabilityTitle.parent as LinearLayout
                assertEquals("F-08: 窄屏/大字号下能力标题与状态胶囊应纵向堆叠", LinearLayout.VERTICAL, capHeader.orientation)
                assertTrue("F-08: 状态胶囊应位于能力标题下方且无重叠", capHeader.getChildAt(1).top >= capHeader.getChildAt(0).bottom)
            }
            // F-09: 大字号下 IosSubpageScaffold 顶栏标题纵向不裁切，且返回按钮扩展热区已挂载。
            val navBar = descendants(root).filterIsInstance<android.widget.FrameLayout>()
                .first { it.childCount >= 2 && it.touchDelegate != null }
            val navTitle = navBar.getChildAt(1) as TextView
            val navLayout = requireNotNull(navTitle.layout)
            assertTrue(
                "F-09: 顶栏标题纵向不可被固定高度裁切",
                navLayout.height <= navTitle.height - navTitle.compoundPaddingTop - navTitle.compoundPaddingBottom + 1
            )
            // Ellipsizing the nav-bar title is intended (Apple does it); body content must not clip.
            for (text in descendants(scroll).filterIsInstance<TextView>().filter { it.isShown && it.text.isNotBlank() }) {
                val layout = text.layout
                assertNotNull("text must be laid out: ${text.text}", layout)
                assertEquals(text.text.length, layout.getLineEnd(layout.lineCount - 1))
                assertTrue("text clipped vertically: ${text.text}", layout.height <= text.height - text.compoundPaddingTop - text.compoundPaddingBottom)
                for (line in 0 until layout.lineCount) assertEquals(0, layout.getEllipsisCount(line))
            }
            if (report) {
                val preview = descendants(root).filterIsInstance<TextView>().single { it.tag == "diagnostic-export-preview" }
                val share = descendants(root).filterIsInstance<Button>().single { it.text == activity.getString(R.string.support_share) }
                assertTrue(share.performClick())
                val chooser = shadowOf(activity).nextStartedActivity
                @Suppress("DEPRECATION")
                val send = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                assertEquals(Intent.ACTION_SEND, send?.action)
                assertEquals(preview.text.toString(), send?.getStringExtra(Intent.EXTRA_TEXT))
                val save = descendants(root).filterIsInstance<Button>().single { it.text == activity.getString(R.string.support_save) }
                assertTrue(save.performClick())
                assertEquals(preview.text.toString(), model.pendingSaveText)
                assertEquals(Intent.ACTION_CREATE_DOCUMENT, shadowOf(activity).nextStartedActivity.action)
            }
            System.getenv("HP_RENDER_EVIDENCE_DIR")?.let { folder ->
                val output = File(folder, "support-$name.png")
                assertFalse(output.exists())
                output.parentFile.mkdirs()
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                try {
                    root.draw(Canvas(bitmap))
                    output.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                } finally { bitmap.recycle() }
            }
        } finally { controller.close() }
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
    private fun descendants(view: View): List<View> = buildList {
        add(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) addAll(descendants(view.getChildAt(index)))
    }
}
