package me.hyperpods.bridge.ui

import android.app.Activity
import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.LinearLayout
import java.io.File
import java.util.Locale
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.R
import me.hyperpods.bridge.protocol.UiSessionRegistry
import me.hyperpods.bridge.service.awaitStateReader
import me.hyperpods.bridge.service.ModeCrossSurfaceReplayTest
import me.hyperpods.bridge.xposed.NativeAdaptiveStrength
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowToast

/** Real Activity recreation and mode Binder/scheduler; only the protocol backend is recorded. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class MediaConfigurationReplayTest {
    private var controller: ActivityController<MediaActivity>? = null
    private lateinit var fixture: ModeCrossSurfaceReplayTest.Fixture

    @Before fun launch() {
        HpControlBus.attach(null)
        UiSessionRegistry.resetForTest()
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("hyperpods_settings", 0).edit()
            .putInt(OnboardingProgress.KEY, OnboardingProgress.COMPLETE).commit()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.POST_NOTIFICATIONS)
        fixture = ModeCrossSurfaceReplayTest.Fixture()
        MediaActivity.pending = fixture.binder
        controller = Robolectric.buildActivity(MediaActivity::class.java).setup()
        fixture.advance(500)
        ShadowToast.reset()
    }

    @After fun close() {
        controller?.close()
        fixture.close()
        MediaActivity.pending = null
        HpControlBus.attach(null)
        UiSessionRegistry.resetForTest()
    }

    @Test fun recreationKeepsPendingTargetWithoutAnotherWriteOrDeadline() {
        assertEquals(0, HpControlBus.selectNoiseMode(NoiseMode.NOISE_CANCELLATION))
        fixture.advance(121)
        val operation = fixture.snapshot().textValues
        controller!!.recreate()
        fixture.advance(500)
        assertTrue(HpControlBus.displayedNoiseModePending())
        assertEquals(NoiseMode.NOISE_CANCELLATION, HpControlBus.displayedNoiseMode())
        assertEquals(operation["mode_operation_token"], fixture.snapshot().textValues["mode_operation_token"])
        assertEquals(listOf("mode:1:1"), fixture.writes)
        fixture.advance(4200)
        fixture.service.awaitStateReader()
        fixture.advance(100)
        assertFalse(HpControlBus.displayedNoiseModePending())
        assertEquals("expired_no_new_report", fixture.snapshot().textValues["mode_operation_phase"])
        assertEquals(listOf("mode:1:1"), fixture.writes)
        refresh()
        assertTrue("the recreated page must explain the unconfirmed switch", visibleModeText()
            .contains(controller!!.get().getString(R.string.mode_change_unconfirmed)))
        val count = ShadowToast.shownToastCount()
        refresh()
        assertEquals("one accepted operation has one failure notice", count, ShadowToast.shownToastCount())
    }

    @Test fun aNewPhysicalSessionCannotInheritTheRetainedFailure() {
        assertEquals(0, HpControlBus.selectNoiseMode(NoiseMode.NOISE_CANCELLATION))
        fixture.advance(121)
        fixture.session++
        controller!!.recreate()
        fixture.advance(4200)
        refresh()
        assertNull(ShadowToast.getTextOfLatestToast())
        assertFalse(visibleModeText().contains(controller!!.get().getString(R.string.mode_change_unconfirmed)))
        assertEquals("idle", fixture.snapshot().textValues["mode_operation_phase"])
        assertEquals(listOf("mode:1:1"), fixture.writes)
    }

    @Test fun anotherEntrysRequestDuringRecreationDoesNotBecomeTheAppsFailure() {
        assertEquals(0, HpControlBus.selectNoiseMode(NoiseMode.NOISE_CANCELLATION))
        fixture.advance(121)
        fixture.request(NoiseMode.TRANSPARENCY, "replacement-entry")
        controller!!.recreate()
        fixture.advance(4200)
        refresh()
        assertNull(ShadowToast.getTextOfLatestToast())
        assertEquals("replacement-entry", fixture.snapshot().textValues["mode_operation_token"])
    }

    @Test fun aNewAcceptedRequestReplacesTheRestoredSendFailure() {
        fixture.modeWriteResult = AirPodsResult.ERR_PROTOCOL
        assertEquals(0, HpControlBus.selectNoiseMode(NoiseMode.NOISE_CANCELLATION))
        fixture.advance(121)
        controller!!.recreate()
        fixture.advance(500)
        refresh()
        assertTrue(visibleModeText().contains(controller!!.get().getString(R.string.mode_change_send_failed)))
        fixture.modeWriteResult = AirPodsResult.OK
        assertEquals(0, HpControlBus.selectNoiseMode(NoiseMode.TRANSPARENCY))
        fixture.advance(1300)
        fixture.service.awaitStateReader()
        fixture.advance(100)
        val oldFailureCopy = controller!!.get().getString(R.string.mode_change_send_failed)
        val modeTextsAfterRetry = visibleModeText()
        val retryPhase = fixture.snapshot().textValues["mode_operation_phase"]
        assertFalse("new accepted request must remove its old failure within the unchanged 1300ms; pending=${HpControlBus.displayedNoiseModePending()}; phase=$retryPhase; texts=$modeTextsAfterRetry",
            modeTextsAfterRetry.contains(oldFailureCopy))
        assertTrue(HpControlBus.displayedNoiseModePending())
        fixture.report(NoiseMode.TRANSPARENCY)
        fixture.advance(121)
        refresh()
        assertFalse(HpControlBus.displayedNoiseModePending())
        assertEquals(listOf("mode:1:1", "mode:1:2"), fixture.writes)
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun darkLargeTextRecreationShowsTheWholeUnconfirmedMessage() = renderUnconfirmedStatus(true)

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun lightLargeTextRecreationShowsTheWholeUnconfirmedMessage() = renderUnconfirmedStatus(false)

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun zhDarkLargeTextRecreationShowsTheWholeUnconfirmedMessage() =
        renderUnconfirmedStatus(true, Locale.SIMPLIFIED_CHINESE)

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun zhLightLargeTextRecreationShowsTheWholeUnconfirmedMessage() =
        renderUnconfirmedStatus(false, Locale.SIMPLIFIED_CHINESE)

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun englishDarkParentRemeasureShowsTheWholeUnconfirmedMessage() =
        renderUnconfirmedStatus(true, Locale.US, true)

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun englishLightParentRemeasureShowsTheWholeUnconfirmedMessage() =
        renderUnconfirmedStatus(false, Locale.US, true)

    private fun renderUnconfirmedStatus(
        dark: Boolean,
        requestedLocale: Locale = Locale.US,
        remeasureControl: Boolean = false
    ) {
        assertEquals(0, HpControlBus.selectNoiseMode(NoiseMode.NOISE_CANCELLATION))
        fixture.advance(121)
        val before = controller!!.get()
        controller!!.configurationChange(Configuration(before.resources.configuration).apply {
            if (requestedLocale == Locale.US) setLocale(Locale.US) else setLocale(requestedLocale)
            fontScale = 1.8f
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        })
        assertNotSame(before, controller!!.get())
        // Robolectric configurationChange rebuilds the Activity but does not attach
        // its replacement window in native graphics mode until visible().
        controller!!.visible()
        fixture.advance(500)
        fixture.advance(4200)
        val bannerShownAt = android.os.SystemClock.uptimeMillis()
        refresh()
        val activity = controller!!.get()
        val root = activity.findViewById<View>(R.id.appRoot)
        val width = (320 * activity.resources.displayMetrics.density).toInt()
        val height = (640 * activity.resources.displayMetrics.density).toInt()
        repeat(2) {
            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, width, height)
            fixture.advance(300)
        }
        val modes = descendants(root).filterIsInstance<IosSegmented>().single()
        assertTrue(modes.isAttachedToWindow)
        assertEquals("expired_no_new_report", fixture.snapshot().textValues["mode_operation_phase"])
        val unconfirmed = activity.getString(R.string.mode_change_unconfirmed)
        BannerScope.fit(activity, width, height)
        val overlayParent = BannerScope.overlayParentOf(modes)
        assertSame("the mounted fixture must use the actual decor overlay", activity.window.decorView, overlayParent)
        assertEquals("one banner per real overlay", 1, BannerScope.bannersIn(overlayParent).size)
        val status = BannerScope.bannersIn(overlayParent).firstOrNull { it.text.toString() == unconfirmed }
        assertNotNull("Missing status; bannerCount=${BannerScope.bannersIn(overlayParent).size}; texts=${BannerScope.textsIn(overlayParent)}", status)
        assertTrue("the banner must actually be shown", status!!.isShown)
        BannerScope.assertRendered(activity, modes, status, bannerShownAt)
        val diagnosticCase = "${requestedLocale.toLanguageTag()}-${if (dark) "dark" else "light"}-${if (remeasureControl) "parent-remeasure" else "original-parent"}"
        // This control is a separate new case. The two original English cases do
        // not request another layout and keep their exact timing and assertions.
        if (remeasureControl) {
            printA2LayoutSnapshot(activity, status, diagnosticCase, "before-request-layout")
            saveA2DiagnosticPNG(activity, "a2-$diagnosticCase-before-request-layout.png")
            status.requestLayout()
            BannerScope.fit(activity, width, height)
            printA2LayoutSnapshot(activity, status, diagnosticCase, "after-parent-remeasure")
            BannerScope.assertRendered(activity, modes, status, bannerShownAt)
        }
        val bannerLayout = requireNotNull(status.layout)
        val contentHeight = status.height - status.paddingTop - status.paddingBottom
        val geometry = "dark=$dark height=${status.height} paddingTop=${status.paddingTop} paddingBottom=${status.paddingBottom} contentHeight=$contentHeight layoutHeight=${bannerLayout.height} lineCount=${bannerLayout.lineCount} maxLines=${status.maxLines} ellipsize=${status.ellipsize} delta=${contentHeight - bannerLayout.height} density=${activity.resources.displayMetrics.density} fontScale=${activity.resources.configuration.fontScale}"
        println("BANNER_LAYOUT $geometry")
        printA2LayoutSnapshot(activity, status, diagnosticCase, "before-height-assert")
        saveA2DiagnosticPNG(activity, "a2-$diagnosticCase-before-height-assert.png")
        // Capture the original geometry above before drawing another diagnostic
        // bitmap. No remeasurement or relaxed assertion in the baseline cases.
        assertTrue("all banner lines must fit the parent-laid-out content height; $geometry",
            contentHeight >= bannerLayout.height)
        for (line in 0 until bannerLayout.lineCount) {
            assertEquals("the banner must not ellipsize", 0, bannerLayout.getEllipsisCount(line))
        }
        assertEquals("the whole sentence must be laid out", unconfirmed.length,
            bannerLayout.getLineEnd(bannerLayout.lineCount - 1))
        val bannerRoot = activity.window.decorView
        assertTrue("the evidence decor must have positive dimensions", bannerRoot.width > 0 && bannerRoot.height > 0)
        val bitmap = Bitmap.createBitmap(bannerRoot.width, bannerRoot.height, Bitmap.Config.ARGB_8888)
        bannerRoot.draw(Canvas(bitmap))
        val evidence = System.getenv("HP_RENDER_EVIDENCE_DIR")
        val dir = File(evidence ?: "build/render-evidence/media-config")
        dir.mkdirs()
        val file = File(dir, if (requestedLocale == Locale.US && !remeasureControl)
            "mode-unconfirmed-${if (dark) "dark" else "light"}-large.png"
        else "a2-$diagnosticCase-after-whole-message-assert.png")
        if (evidence != null) assertFalse("this evidence file must be new", file.exists())
        file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
        val saved = requireNotNull(android.graphics.BitmapFactory.decodeFile(file.absolutePath))
        try {
            assertEquals("saved PNG must use the real decor width", bannerRoot.width, saved.width)
            assertEquals("saved PNG must use the real decor height", bannerRoot.height, saved.height)
        } finally { saved.recycle() }
        assertEquals(listOf("mode:1:1"), fixture.writes)
    }

    private fun printA2LayoutSnapshot(
        activity: Activity,
        status: TextView,
        diagnosticCase: String,
        phase: String
    ) {
        val layout = requireNotNull(status.layout)
        val metrics = activity.resources.displayMetrics
        val config = activity.resources.configuration
        val decor = activity.window.decorView
        val params = status.layoutParams
        println("A2_LAYOUT case=$diagnosticCase phase=$phase locale=${config.locales[0].toLanguageTag()} textLocale=${status.context.resources.configuration.locales[0].toLanguageTag()} textLength=${status.text.length} textSize=${status.textSize} lineHeight=${status.lineHeight} width=${status.width} height=${status.height} measuredWidth=${status.measuredWidth} measuredHeight=${status.measuredHeight} layoutWidth=${layout.width} layoutHeight=${layout.height} lineCount=${layout.lineCount} maxLines=${status.maxLines} ellipsize=${status.ellipsize} textMaxWidth=${status.maxWidth} paddingLeft=${status.paddingLeft} paddingTop=${status.paddingTop} paddingRight=${status.paddingRight} paddingBottom=${status.paddingBottom} layoutParamsWidth=${params.width} layoutParamsHeight=${params.height} fontScale=${config.fontScale} density=${metrics.density} scaledDensity=${metrics.scaledDensity} decorWidth=${decor.width} decorHeight=${decor.height} resourceWidthPixels=${metrics.widthPixels}")
        println("A2_TEXT case=$diagnosticCase phase=$phase text=${status.text}")
        for (line in 0 until layout.lineCount) {
            println("A2_LINE case=$diagnosticCase phase=$phase line=$line top=${layout.getLineTop(line)} bottom=${layout.getLineBottom(line)} maxWidth=${layout.getLineMax(line)} visibleEnd=${layout.getLineVisibleEnd(line)} end=${layout.getLineEnd(line)} ellipsis=${layout.getEllipsisCount(line)}")
        }
    }

    private fun saveA2DiagnosticPNG(activity: Activity, name: String) {
        val decor = activity.window.decorView
        assertTrue("diagnostic decor must have positive dimensions", decor.width > 0 && decor.height > 0)
        val evidence = System.getenv("HP_RENDER_EVIDENCE_DIR")
        val dir = File(evidence ?: "build/render-evidence/media-config")
        assertTrue("diagnostic evidence directory must exist", dir.isDirectory || dir.mkdirs())
        val file = File(dir, name)
        if (evidence != null)
            assertFalse("diagnostic evidence must not overwrite any old image", file.exists())
        val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        try {
            decor.draw(Canvas(bitmap))
            file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
        val saved = requireNotNull(android.graphics.BitmapFactory.decodeFile(file.absolutePath))
        try {
            assertEquals("diagnostic PNG must use real decor width", decor.width, saved.width)
            assertEquals("diagnostic PNG must use real decor height", decor.height, saved.height)
        } finally { saved.recycle() }
        println("A2_PNG file=${file.name} width=${decor.width} height=${decor.height} bytes=${file.length()}")
    }

    @Test fun aRecreatedNativeModeRowReadsTheSameFailureAndDropsItForANewSession() {
        assertEquals(0, HpControlBus.selectNoiseMode(NoiseMode.NOISE_CANCELLATION))
        fixture.advance(4300)
        val host = Robolectric.buildActivity(Activity::class.java).setup().visible()
        val activity = host.get().apply { setTheme(R.style.Theme_HyperPodsBridge) }
        val adapter = NativeAdaptiveStrength({ fixture.binder }, { fixture.reportedMode },
            { fixture.session to fixture.snapshot().deviceAddress }, { fixture.snapshot() })
        try {
            val root = LinearLayout(activity)
            val native = LinearLayout(activity)
            for (id in listOf(R.string.mode_off, R.string.mode_anc, R.string.mode_transparency))
                native.addView(TextView(activity).apply { setText(id) })
            root.addView(native)
            activity.setContentView(root)
            assertTrue(adapter.mount(native) { false })
            val row = descendants(root).filterIsInstance<IosSegmented>().single()
            // A1-b 正向前置独立报数：不手动 show，不把未创建归咎于 matcher。
            val hostParent = BannerScope.overlayParentOf(row)
            assertSame("the mounted host must use the actual decor overlay", activity.window.decorView, hostParent)
            fun showsFailure() = BannerScope.bannersIn(hostParent).any {
                it.text.toString() == activity.getString(R.string.mode_change_unconfirmed)
            }
            assertTrue("retained host failure must be created; bannerCount=${BannerScope.bannersIn(hostParent).size}; texts=${BannerScope.textsIn(hostParent)}",
                showsFailure())
            fixture.session = 2L
            adapter.refresh()
            fixture.advance(200)
            assertTrue("the captured host overlay must remain attached", hostParent.isAttachedToWindow)
            assertFalse("a new session must remove the old structural banner; texts=${BannerScope.textsIn(hostParent)}", showsFailure())
            assertEquals(listOf("mode:1:1"), fixture.writes)
        } finally { adapter.release(); host.close() }
    }

    @Test fun mountingNativeRowAfterExpiryShowsItsRetainedFailureOnlyOnce() {
        assertEquals(0, HpControlBus.selectNoiseMode(NoiseMode.NOISE_CANCELLATION))
        fixture.advance(4300)
        withNativeRow { activity, adapter, row ->
            val parent = BannerScope.overlayParentOf(row)
            assertSame(activity.window.decorView, parent)
            assertEquals("expired_no_new_report", fixture.snapshot().textValues["mode_operation_phase"])
            fixture.advance(200)
            val copy = activity.getString(R.string.mode_change_unconfirmed)
            val banners = BannerScope.bannersIn(parent)
            assertEquals("A1-b retained failure must be created; bannerCount=${banners.size}; texts=${BannerScope.textsIn(parent)}",
                1, banners.size)
            assertEquals(copy, banners.single().text.toString())
            val banner = banners.single()
            fixture.advance(1_000)
            repeat(3) { adapter.refresh() }
            assertSame("same retained failure must reuse the original notice", banner, BannerScope.bannersIn(parent).single())
            fixture.advance(2_200)
            assertTrue("repeated refresh must not extend the retained failure hold", BannerScope.bannersIn(parent).isEmpty())
            assertEquals(listOf("mode:1:1"), fixture.writes)
        }
    }

    @Test fun aMountedNativeRowDropsItsNewFailureForANewSession() {
        withNativeRow { activity, adapter, row ->
            val parent = BannerScope.overlayParentOf(row)
            assertSame(activity.window.decorView, parent)
            fixture.modeWriteResult = AirPodsResult.ERR_PROTOCOL
            assertEquals(0, HpControlBus.selectNoiseMode(NoiseMode.NOISE_CANCELLATION))
            fixture.advance(121)
            fixture.advance(500)
            adapter.refresh()
            fixture.advance(200)
            assertEquals("a newly generated mounted failure must create one banner", 1, BannerScope.bannersIn(parent).size)
            assertEquals(activity.getString(R.string.mode_change_send_failed), BannerScope.bannersIn(parent).single().text.toString())
            fixture.session = 2L
            adapter.refresh()
            fixture.advance(200)
            assertTrue("the captured overlay must still be attached", parent.isAttachedToWindow)
            // Session invalidates the old failure, but may produce a new legitimate unknown-strength hint.
            val sessionBanners = BannerScope.bannersIn(parent)
            val sessionTexts = sessionBanners.map { it.text.toString() }
            val oldFailureCopy = activity.getString(R.string.mode_change_send_failed)
            val unknownStrengthCopy = activity.getString(R.string.adaptive_strength_unknown)
            assertFalse("a new session must remove the old structural failure before 1.3s; texts=$sessionTexts",
                sessionTexts.any { it == oldFailureCopy })
            assertTrue("a surviving new-session banner may only contain the actual unknown-strength hint; texts=$sessionTexts",
                sessionTexts.all { it == unknownStrengthCopy })
            assertTrue("session replacement must not stack banners", sessionBanners.size <= 1)
            assertEquals(listOf("mode:1:1"), fixture.writes)
        }
    }

    @Test fun releasingTheNativeRowClearsItsBannerBeforeTheHoldExpires() {
        withNativeRow { activity, adapter, row ->
            val parent = BannerScope.overlayParentOf(row)
            assertSame(activity.window.decorView, parent)
            fixture.modeWriteResult = AirPodsResult.ERR_PROTOCOL
            assertEquals(0, HpControlBus.selectNoiseMode(NoiseMode.NOISE_CANCELLATION))
            fixture.advance(121)
            fixture.advance(500)
            adapter.refresh()
            fixture.advance(200)
            assertEquals("real mounted failure must precede release", 1, BannerScope.bannersIn(parent).size)
            assertEquals(activity.getString(R.string.mode_change_send_failed), BannerScope.bannersIn(parent).single().text.toString())
            adapter.release()
            assertFalse("the real adapter release must detach its row", row.isAttachedToWindow)
            fixture.advance(200)
            assertTrue("release must leave the captured overlay attached", parent.isAttachedToWindow)
            assertTrue("release must remove the structural banner before 1.3s; texts=${BannerScope.textsIn(parent)}",
                BannerScope.bannersIn(parent).isEmpty())
            fixture.advance(1_000)
            assertTrue(BannerScope.bannersIn(parent).isEmpty())
            assertEquals(listOf("mode:1:1"), fixture.writes)
        }
    }

    private fun withNativeRow(block: (Activity, NativeAdaptiveStrength, IosSegmented) -> Unit) {
        val host = Robolectric.buildActivity(Activity::class.java).setup().visible()
        val activity = host.get().apply { setTheme(R.style.Theme_HyperPodsBridge) }
        val adapter = NativeAdaptiveStrength({ fixture.binder }, { fixture.reportedMode },
            { fixture.session to fixture.snapshot().deviceAddress }, { fixture.snapshot() })
        try {
            val root = LinearLayout(activity)
            val native = LinearLayout(activity)
            for (id in listOf(R.string.mode_off, R.string.mode_anc, R.string.mode_transparency))
                native.addView(TextView(activity).apply { setText(id) })
            root.addView(native)
            activity.setContentView(root)
            assertTrue(adapter.mount(native) { false })
            val row = descendants(root).filterIsInstance<IosSegmented>().single()
            assertTrue("the real mounted native row must be attached", row.isAttachedToWindow)
            block(activity, adapter, row)
        } finally { adapter.release(); host.close() }
    }

    private fun refresh() {
        MainActivity::class.java.getDeclaredMethod("refresh").apply { isAccessible = true }
            .invoke(controller!!.get())
        fixture.advance(100)
    }

    /** 真实范围：overlay root（decorView）的直接子横幅；原来只在行内找，等于看不见横幅。 */
    private fun visibleModeText(): List<String> = BannerScope.texts(controller!!.get())
    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    class MediaActivity : MainActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_HyperPodsBridge)
            super.onCreate(savedInstanceState)
        }
        override fun previewControl() = requireNotNull(pending)
        override fun requestAppState(requestId: String) = Unit
        override fun startService(intent: Intent): ComponentName = intent.component!!
        override fun startForegroundService(intent: Intent): ComponentName = intent.component!!
        override fun bindService(intent: Intent, conn: ServiceConnection, flags: Int) = true
        override fun unbindService(conn: ServiceConnection) = Unit
        companion object { var pending: IAirPodsControl? = null }
    }
}
