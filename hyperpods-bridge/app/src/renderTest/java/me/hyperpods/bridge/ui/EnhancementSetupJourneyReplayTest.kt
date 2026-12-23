package me.hyperpods.bridge.ui

import android.app.Activity
import android.app.Application
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import com.google.android.material.bottomsheet.BottomSheetDialog
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.ViewModelProvider
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec
import me.hyperpods.bridge.protocol.UiSessionRegistry
import me.hyperpods.bridge.service.SystemEnhancementPreferences
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.util.concurrent.TimeUnit

/** Runs the actual setup button and the actual diagnostic reader, renderer and export. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    qualifiers = "zh-rCN-w400dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class EnhancementSetupJourneyReplayTest {
    class HostActivity : Activity(), IosHost {
        var openedPage: String? = null
        override fun openPage(pageId: String) { openedPage = pageId }
        override fun openChoicePage(row: IosRow) = Unit
        override fun openRenamePage(row: IosRow) = Unit
        override fun openPressHoldPage(row: IosRow) = Unit
        override fun runRowAction(action: String, row: IosRow) = Unit
    }

    @Before fun setup() {
        val context = RuntimeEnvironment.getApplication()
        HpControlBus.attach(null)
        SystemEnhancementPreferences.setPaused(context, false)
    }

    @After fun reset() {
        ShadowDialog.getLatestDialog()?.dismiss()
        HpControlBus.attach(null)
        UiSessionRegistry.resetForTest()
        DiagnosticEventHistory.clear()
        RuntimeEnvironment.setFontScale(1f)
    }

    @Test fun hubSetupOpensConcreteStepsAndTheExistingRepairEntry() = hubGuide(400, 1f, "zh")

    @Test @Config(qualifiers = "en-rUS-w320dp-h640dp-mdpi")
    fun hubSetupRemainsOperableWithLargeEnglishText() = hubGuide(320, 1.8f, "en-large")

    @Test fun absentHubHostKeepsTheFreeCompatibilityAction() {
        val controller = Robolectric.buildActivity(HostActivity::class.java).setup()
        try {
            val activity = controller.get().apply { setTheme(R.style.Theme_HyperPodsBridge) }
            val page = SystemEnhancementsView(activity)
            activity.setContentView(page)
            val rowAction = page.findViewWithTag<Button>("setup-native_hub-action")
            assertEquals(View.GONE, rowAction.visibility)
            val summaryAction = page.findViewWithTag<Button>("setup-compatibility-summary")
            assertEquals(View.VISIBLE, (summaryAction.parent as View).visibility)
            assertEquals(activity.getString(R.string.onboarding_compatibility_entry), summaryAction.text)
            summaryAction.performClick()
            assertEquals(DiagnosticSupportActivity::class.java.name,
                shadowOf(activity).nextStartedActivity.component?.className)
            assertNull(activity.openedPage)
        } finally { controller.close() }
    }

    @Test fun setupStatusAnnouncementsIdentifyTheirEntryAndUpdateWithTheCurrentObservation() {
        var snapshot = runtimeSnapshot()
        HpControlBus.attach(object : IAirPodsControl.Default() {
            override fun getUiSnapshot() = ControlUiSnapshotCodec.encode(snapshot)
        })
        val controller = Robolectric.buildActivity(HostActivity::class.java).setup()
        try {
            val activity = controller.get().apply { setTheme(R.style.Theme_HyperPodsBridge) }
            val page = SystemEnhancementsView(activity)
            activity.setContentView(page)
            val entries = mapOf(
                "native_settings" to R.string.enhanced_setup_bluetooth,
                "native_hub" to R.string.enhanced_setup_hub,
                "native_island" to R.string.enhanced_setup_island,
                "official_widget" to R.string.enhanced_setup_widget,
                "multi_device" to R.string.enhanced_setup_multi)
            entries.forEach { (id, title) ->
                val status = page.findViewWithTag<TextView>("setup-$id-state")
                val node = status.createAccessibilityNodeInfo()
                val spoken = (node.contentDescription ?: node.text).toString()
                assertTrue("An independently announced state must name its entry: $spoken",
                    spoken.contains(activity.getString(title)))
                assertTrue("The announced entry must retain its visible current state", spoken.contains(status.text))
                assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, node.liveRegion)
            }
            val multi = page.findViewWithTag<TextView>("setup-multi_device-state")
            val before = multi.createAccessibilityNodeInfo().contentDescription.toString()
            assertTrue(before.contains(activity.getString(R.string.enhanced_setup_unsupported)))
            snapshot = snapshot.copy(
                capturedAtElapsedMs = SystemClock.elapsedRealtime(),
                intValues = snapshot.intValues + ("runtime_multi_device_state" to 1),
                textValues = snapshot.textValues + ("runtime_multi_device_reason" to "session_readback_observed"))
            page.refreshRuntime()
            val after = multi.createAccessibilityNodeInfo().contentDescription.toString()
            assertTrue(after.contains(activity.getString(R.string.enhanced_setup_multi)))
            assertTrue(after.contains(activity.getString(R.string.enhanced_setup_available)))
            assertFalse("The accessibility node must not retain the previous result", after.contains(
                activity.getString(R.string.enhanced_setup_unsupported)))
        } finally { controller.close() }
    }

    @Test fun pausedHardwareAndUnreadyHostKeepTheirDifferentReasons() {
        val active = me.hyperpods.bridge.service.EnhancementAccess.State(paused = false).append(runtimeSnapshot())
        val reasons = DiagnosticSupportReader.capabilities(active, active.capturedAtElapsedMs).associateBy { it.capability }
        assertEquals(SupportReason.HARDWARE_UNSUPPORTED, reasons.getValue(SupportCapability.MULTI_DEVICE).reason)
        assertEquals(SupportReason.HOST_WIRING_UNAVAILABLE, reasons.getValue(SupportCapability.NATIVE_HUB).reason)
        val paused = me.hyperpods.bridge.service.EnhancementAccess.State(paused = true).append(runtimeSnapshot())
        val pausedReasons = DiagnosticSupportReader.capabilities(paused, paused.capturedAtElapsedMs)
        assertTrue(pausedReasons.filter { it.capability !in freeCapabilities }.all {
            it.reason == SupportReason.SYSTEM_ENHANCEMENTS_PAUSED
        })
        assertTrue(pausedReasons.filter { it.capability in freeCapabilities }.all {
            it.availability == SupportAvailability.AVAILABLE
        })
    }

    private fun hubGuide(width: Int, font: Float, name: String) {
        RuntimeEnvironment.setFontScale(font)
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = NativeHubLauncher.HOST
            versionName = "test"
            applicationInfo = ApplicationInfo().apply { packageName = NativeHubLauncher.HOST }
        })
        val controller = Robolectric.buildActivity(HostActivity::class.java).setup()
        try {
            val activity = controller.get().apply { setTheme(R.style.Theme_HyperPodsBridge) }
            val page = SystemEnhancementsView(activity)
            activity.setContentView(page)
            val action = page.findViewWithTag<Button>("setup-native_hub-action")
            assertEquals(activity.getString(R.string.enhanced_setup_open_guide), action.text)
            action.performClick()
            assertNull("setup must not reset the user to onboarding", activity.openedPage)
            val dialog = ShadowDialog.getLatestDialog() as? BottomSheetDialog
            assertNotNull("the promised setup steps must open", dialog)
            val guide = dialog!!
            val decor = guide.window!!.decorView as ViewGroup
            val stepsView = decor.findViewWithTag<TextView>("hub-setup-steps")
            assertNotNull("setup steps body must be present", stepsView)
            assertTrue(stepsView.text.contains("LSPosed"))
            val repair = decor.findViewWithTag<Button>("hub-setup-repair")
            val close = decor.findViewWithTag<Button>("hub-setup-close")
            assertNotNull("repair button must be present in custom guide sheet", repair)
            assertNotNull("close button must be present in custom guide sheet", close)
            assertEquals(activity.getString(R.string.enhanced_setup_open_repair), repair.text)
            assertEquals(activity.getString(R.string.enhanced_setup_close), close.text)
            layout(decor, width, if (width == 320) 640 else 800)
            evidence(decor, "hub-setup-$name")
            assertGuideTailReachable(decor, stepsView, name)
            for (button in descendants(decor).filterIsInstance<Button>().filter { it.isShown }) {
                assertTrue("guide action must be visible", button.isShown)
                assertTrue("guide action target must be at least 48dp",
                    button.height >= (48 * activity.resources.displayMetrics.density).toInt())
                assertCompleteText(button)
                // TextView may scroll its internal single-line text layout by a large amount.
                // getDrawingRect supplies the viewport in its content coordinates; the ancestor
                // conversion then removes that scroll exactly once, yielding the actual target.
                val bounds = Rect()
                button.getDrawingRect(bounds)
                decor.offsetDescendantRectToMyCoords(button, bounds)
                println("GUIDE_ACTION $name ${button.text}: $bounds viewport=${decor.width}x${decor.height}")
                assertTrue("the whole action must be reachable inside the dialog: ${button.text} $bounds",
                    bounds.left >= 0 && bounds.right <= decor.width &&
                        bounds.top >= 0 && bounds.bottom <= decor.height)
            }
            @Suppress("DEPRECATION")
            guide.onBackPressed()
            settle()
            assertFalse("Android back must dismiss setup", guide.isShowing)
            assertNull("return keeps the current configuration page", activity.openedPage)
            action.performClick()
            val second = (ShadowDialog.getLatestDialog() as BottomSheetDialog).window!!.decorView as ViewGroup
            second.findViewWithTag<Button>("hub-setup-repair").performClick()
            settle()
            assertEquals("lab", activity.openedPage)
            assertFalse(SystemEnhancementPreferences.paused(activity))
        } finally { controller.close() }
    }

    private fun assertGuideTailReachable(decor: ViewGroup, message: TextView, name: String) {
        assertCompleteText(message)
        val finalStep = message.text.toString().lastIndexOf("\n\n") + 2
        assertTrue("The recovery step remains present", message.text.substring(finalStep).startsWith("3."))
        val scroll = descendants(decor).filterIsInstance<NestedScrollView>()
            .single { descendants(it).contains(message) }
        val viewport = Rect(scroll.paddingLeft, scroll.paddingTop,
            scroll.width - scroll.paddingRight, scroll.height - scroll.paddingBottom)
        val content = scroll.getChildAt(0)
        val maxScroll = (content.height + scroll.paddingTop + scroll.paddingBottom - scroll.height)
            .coerceAtLeast(0)
        val textLayout = message.layout
        val firstLine = textLayout.getLineForOffset(finalStep)
        val finalLine = textLayout.lineCount - 1
        fun lineBounds(line: Int): Rect {
            val bounds = Rect(message.compoundPaddingLeft,
                message.compoundPaddingTop + textLayout.getLineTop(line),
                message.width - message.compoundPaddingRight,
                message.compoundPaddingTop + textLayout.getLineBottom(line))
            scroll.offsetDescendantRectToMyCoords(message, bounds)
            bounds.offset(-scroll.scrollX, -scroll.scrollY)
            return bounds
        }
        scroll.scrollTo(0, 0)
        val stepTop = lineBounds(firstLine).top - viewport.top
        scroll.scrollTo(0, stepTop.coerceIn(0, maxScroll))
        assertTrue("The beginning of recovery step 3 must be readable", viewport.contains(lineBounds(firstLine)))
        evidence(decor, "hub-setup-$name-step3")
        scroll.scrollTo(0, maxScroll)
        assertEquals("The guide can scroll to its actual bottom", maxScroll, scroll.scrollY)
        assertTrue("The final recovery line must be readable", viewport.contains(lineBounds(finalLine)))
        evidence(decor, "hub-setup-$name-bottom")
    }

    private fun inactiveDiagnostic(name: String) {
        HpControlBus.attach(object : IAirPodsControl.Default() {
            override fun isBridgeStarted() = true
            override fun isConnected() = true
            override fun getConnectedDeviceAddress() = "AA:BB:CC:DD:EE:FF"
            override fun getUiSnapshot() = ControlUiSnapshotCodec.encode(
                me.hyperpods.bridge.service.EnhancementAccess.State(paused = true).append(runtimeSnapshot()))
        })
        val controller = Robolectric.buildActivity(DiagnosticSupportActivity::class.java)
        controller.get().setTheme(R.style.Theme_HyperPodsBridge)
        controller.setup()
        try {
            val activity = controller.get()
            val model = ViewModelProvider(activity)[DiagnosticSupportModel::class.java]
            repeat(100) { if (model.current.busy) { Thread.sleep(10); settle() } }
            assertFalse("the real finite diagnostic read must finish", model.current.busy)
            assertFalse("the diagnostic read must succeed", model.current.failed)
            val snapshot = model.current.snapshot!!
            assertTrue(snapshot.capabilities.filter { it.capability !in freeCapabilities }.all {
                it.availability == SupportAvailability.UNVERIFIED && it.reason.name == "ENHANCEMENT_NOT_ENABLED"
            })
            assertTrue("ordinary control and state reading stay free",
                snapshot.capabilities.filter { it.capability in freeCapabilities }.all {
                    it.availability == SupportAvailability.AVAILABLE
                })
            val root = activity.findViewById<ViewGroup>(android.R.id.content)
            val reasonId = activity.resources.getIdentifier("support_reason_enhancement_not_enabled", "string", activity.packageName)
            assertNotEquals("activation has its own readable explanation", 0, reasonId)
            val reason = activity.getString(reasonId)
            assertEquals(snapshot.capabilities.size - freeCapabilities.size,
                descendants(root).filterIsInstance<TextView>().count { it.text == reason })
            layout(root, 400, 800)
            val explanation = descendants(root).filterIsInstance<TextView>().first { it.text == reason }
            assertCompleteText(explanation)
            val scroll = descendants(root).filterIsInstance<NestedScrollView>().single()
            val explanationBounds = Rect(0, 0, explanation.width, explanation.height)
            scroll.offsetDescendantRectToMyCoords(explanation, explanationBounds)
            scroll.scrollTo(0, (explanationBounds.top - 72).coerceAtLeast(0))
            evidence(root, "access-diagnostic-$name")
            descendants(root).filterIsInstance<Button>().single {
                it.text == activity.getString(R.string.support_export_preview)
            }.performClick()
            val preview = root.findViewWithTag<TextView>("diagnostic-export-preview").text.toString()
            assertTrue(preview.contains("multi_device=unverified; reason=enhancement_not_enabled"))
            assertTrue(preview.contains("native_hub=unverified; reason=enhancement_not_enabled"))
            assertFalse(preview.contains("AA:BB:CC:DD:EE:FF"))
        } finally { controller.close() }
    }

    private fun runtimeSnapshot() = ControlUiSnapshot(
        1, SystemClock.elapsedRealtime(), "AA:BB:CC:DD:EE:FF", true, 0,
        textValues = mapOf(
            "model_number" to "A3049",
            "runtime_aacp_control_reason" to "handshake_and_model_confirmed",
            "runtime_aacp_read_reason" to "session_readback_observed",
            "runtime_multi_device_reason" to "hardware_unsupported",
            "runtime_native_hub_reason" to "host_wiring_unavailable"),
        intValues = SupportCapability.entries.associate {
            "runtime_${it.wireId}_state" to if (it in freeCapabilities) 1 else 2
        })

    private fun layout(root: View, width: Int, height: Int) {
        // Finish WindowManager/BottomSheetDialog's queued traversal first. A traversal after our
        // explicit fixture layout can move DecorView children into Robolectric's virtual window.
        settle()
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, width, height)
        assertEquals(width, root.width)
        assertEquals(height, root.height)
    }

    private fun assertCompleteText(text: TextView) {
        val layout = text.layout
        assertNotNull("text must be laid out", layout)
        assertEquals(text.text.length, layout.getLineEnd(layout.lineCount - 1))
        assertTrue(layout.height <= text.height - text.compoundPaddingTop - text.compoundPaddingBottom)
        for (line in 0 until layout.lineCount) assertEquals(0, layout.getEllipsisCount(line))
    }

    private fun evidence(root: View, name: String) {
        System.getenv("HP_RENDER_EVIDENCE_DIR")?.let { folder ->
            val output = File(folder, "$name.png")
            assertFalse(output.exists())
            output.parentFile.mkdirs()
            val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
            try {
                root.draw(Canvas(bitmap))
                output.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { bitmap.recycle() }
        }
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
    private fun descendants(view: View): List<View> = buildList {
        add(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) addAll(descendants(view.getChildAt(index)))
    }
    private val freeCapabilities = setOf(SupportCapability.CONTROL, SupportCapability.READBACK)
}
