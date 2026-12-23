package me.hyperpods.bridge.ui

import android.Manifest
import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.google.android.material.bottomsheet.BottomSheetDialog
import java.io.File
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.R
import me.hyperpods.bridge.protocol.UiSessionRegistry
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
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    qualifiers = "zh-rCN-w320dp-h640dp-notnight-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class ProductNavigationRenderTest {
    private lateinit var controller: ActivityController<UiStatePolishRenderTest.PolishActivity>

    @Before fun setup() {
        HpControlBus.attach(null)
        UiSessionRegistry.resetForTest()
        DailyReadiness.invalidate()
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("hyperpods_settings", 0).edit()
            .putInt(OnboardingProgress.KEY, OnboardingProgress.COMPLETE).commit()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.POST_NOTIFICATIONS)
        UiStatePolishRenderTest.PolishActivity.pending = UiStatePolishRenderTest.PolishControl().apply {
            connected = false
            number = ""
        }
        controller = Robolectric.buildActivity(UiStatePolishRenderTest.PolishActivity::class.java,
            Intent(app, UiStatePolishRenderTest.PolishActivity::class.java)).setup()
        settle()
    }

    @After fun cleanup() {
        controller.close()
        HpControlBus.attach(null)
        UiSessionRegistry.resetForTest()
        DailyReadiness.invalidate()
        RuntimeEnvironment.setFontScale(1f)
        UiStatePolishRenderTest.PolishActivity.pending = null
    }

    @Test fun compatibilityRemainsReachableFromDiagnosticsBeforeAnEarphoneIsIdentified() {
        val activity = controller.get()
        assertTrue("首页不再重复放本机兼容性入口", rows().none { it.rowFeatureName() == "compatibility" })
        rows().single { it.titleText() == activity.getString(R.string.help_settings_title) }.performClick()
        settle()
        rows().single { it.titleText() == activity.getString(R.string.sec_advanced) }.performClick()
        settle()
        val diag = activity.findViewById<DiagnosticsView>(R.id.diagnosticsView)
        val compatButton = descendants(diag).filterIsInstance<android.widget.Button>()
            .single { it.text.toString() == activity.getString(R.string.support_compatibility_title) }
        assertTrue(compatButton.isShown && compatButton.isEnabled)
        assertNull("诊断页底部入口按钮不带安卓默认阴影", compatButton.stateListAnimator)
        compatButton.performClick()
        val intent = requireNotNull(shadowOf(activity).nextStartedActivity)
        assertEquals(DiagnosticSupportActivity::class.java.name, intent.component?.className)
        assertFalse(intent.getBooleanExtra("report", true))
    }

    @Test fun experimentsOpenFromMoreAndRootTestRequiresAnExplicitConfirmation() {
        RuntimeEnvironment.setFontScale(1.8f)
        val activity = controller.get()
        activity.openPage("home"); settle()
        rows().single { it.titleText() == activity.getString(R.string.help_settings_title) }.performClick()
        settle()
        rows().single { it.titleText() == activity.getString(R.string.product_experiments_title) }.performClick()
        settle()
        assertEquals(activity.getString(R.string.product_experiments_title),
            activity.findViewById<TextView>(R.id.tvNavTitle).text.toString())
        val action = rows().single { it.rowFeatureName() == "assistant_root_test" }
        assertTrue(action.isShown && action.isEnabled)
        captureExperiments()
        assertNull(shadowOf(activity).nextStartedActivity)
        action.performClick()
        val declined = ShadowDialog.getLatestDialog() as BottomSheetDialog
        assertTrue(declined.isShowing)
        assertNull(shadowOf(activity).nextStartedActivity)
        declined.window!!.decorView.findViewWithTag<android.widget.Button>("floating-confirm-negative").performClick()
        settle()
        assertNull(shadowOf(activity).nextStartedActivity)
        action.performClick()
        val accepted = ShadowDialog.getLatestDialog() as BottomSheetDialog
        accepted.window!!.decorView.findViewWithTag<android.widget.Button>("floating-confirm-positive").performClick()
        settle()
        val intent = requireNotNull(shadowOf(activity).nextStartedActivity)
        assertEquals(AssistantBridgeActivity::class.java.name, intent.component?.className)
        assertTrue(intent.getBooleanExtra(AssistantBridgeActivity.EXTRA_EXPLICIT_ROOT_TEST, false))
    }

    @Test fun configuredRepositoryOpensHomeAndUpdatesRequireConfirmation() {
        val activity = controller.get()
        val links = requireNotNull(ProjectLinks.forRepository("test-owner/test.repo"))
        val actions = AboutActions(activity, links)
        actions.repository()
        val home = requireNotNull(shadowOf(activity).nextStartedActivity)
        assertEquals(Intent.ACTION_VIEW, home.action)
        assertEquals(links.home, home.dataString)
        actions.updates()
        assertNull(shadowOf(activity).nextStartedActivity)
        val card = activity.supportFragmentManager.fragments.filterIsInstance<UpdateSheet>().single().requireView() as UpdateCard
        card.web.performClick()
        settle()
        assertEquals(links.releases, shadowOf(activity).nextStartedActivity.dataString)
    }

    @Test fun unconfiguredRepositoryAndUpdatesNeverLaunchAnIntent() {
        val activity = controller.get()
        val actions = AboutActions(activity, null)
        for (action in listOf(actions::repository, actions::updates)) {
            action()
            val dialog = ShadowDialog.getLatestDialog() as BottomSheetDialog
            val decor = dialog.window!!.decorView
            val text = decor.findViewWithTag<TextView>("floating-info-message").text.toString()
            assertTrue(text.contains(activity.getString(R.string.about_github_pending)))
            assertNull(decor.findViewWithTag<View>("floating-confirm-positive"))
            assertTrue(decor.findViewWithTag<View>("floating-info-close").isShown)
            assertNull(shadowOf(activity).nextStartedActivity)
            dialog.dismiss()
        }
    }

    @Test fun helpAndAboutExposeOnlyAvailableActions() {
        val activity = controller.get()
        fun tap(title: Int) {
            assertTrue(rows().single { it.isShown && it.titleText() == activity.getString(title) }.performClick())
            settle()
        }
        capturePage("home-full")
        tap(R.string.help_settings_title)
        capturePage("help-full")
        tap(R.string.sec_about_self)
        assertEquals(activity.getString(R.string.sec_about_self), activity.findViewById<TextView>(R.id.tvNavTitle).text)
        assertTrue(activity.findViewById<View>(R.id.aboutProjectCard).isShown)
        tap(R.string.about_donate)
        val support = activity.supportFragmentManager.fragments.filterIsInstance<SupportSheet>().single()
        val supportCard = support.requireView() as SupportCard
        assertTrue(support.requireDialog().isShowing)
        supportCard.close.performClick(); settle()
        assertFalse(support.isAdded)
        tap(R.string.about_github)
        val home = requireNotNull(shadowOf(activity).nextStartedActivity)
        assertEquals(Intent.ACTION_VIEW, home.action)
        assertEquals("https://github.com/XZX317568/MiGo", home.dataString)
        tap(R.string.about_updates)
        val sheet = activity.supportFragmentManager.fragments.filterIsInstance<UpdateSheet>().single()
        val card = sheet.requireView() as UpdateCard
        assertTrue(sheet.requireDialog().isShowing)
        assertEquals(View.GONE, descendants(card).filterIsInstance<TextView>().single {
            it.text.toString().contains(me.hyperpods.bridge.BuildConfig.VERSION_NAME) }.visibility)
        card.version.performClick(); settle()
        val text = descendants(card).filterIsInstance<TextView>().filter { it.isShown }.joinToString { it.text }
        assertEquals(activity.getString(R.string.update_collapse), card.version.contentDescription)
        assertFalse(text.contains("暂无公开版本"))
        assertTrue(text.contains(me.hyperpods.bridge.BuildConfig.VERSION_NAME))
        assertFalse(text.contains("已是最新"))
        val open = card.web
        assertEquals("去 GitHub 查看版本", open.text.toString())
        assertNull(shadowOf(activity).nextStartedActivity)
        open.performClick(); settle()
        val intent = requireNotNull(shadowOf(activity).nextStartedActivity)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertTrue(intent.hasCategory(Intent.CATEGORY_BROWSABLE))
        assertEquals("https://github.com/XZX317568/MiGo/releases", intent.dataString)
        card.close.performClick(); settle()
        assertFalse(sheet.isAdded)
        assertTrue(rows().any { it.isShown && it.titleText() == activity.getString(R.string.transfer_title) })
        capturePage("about-full")
        val version = descendants(rows().single { it.rowFeatureName() == "app_version" })
            .filterIsInstance<TextView>().single { it.text.toString() == me.hyperpods.bridge.BuildConfig.VERSION_NAME }
        val row = version.parent as ViewGroup
        if (version.paint.measureText(version.text.toString()) <= row.width - row.paddingStart - row.paddingEnd) {
            assertEquals("Use the full row before wrapping the build number", 1, version.lineCount)
        }
        activity.findViewById<View>(R.id.btnBack).performClick(); settle()
        tap(R.string.sec_advanced)
        assertEquals(activity.getString(R.string.sec_advanced), activity.findViewById<TextView>(R.id.tvNavTitle).text)
    }

    private fun captureExperiments() = capturePage("experiments-zh-narrow-large-full")

    private fun capturePage(name: String) {
        val activity = controller.get()
        val root = activity.findViewById<View>(R.id.appRoot)
        root.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 320, 640)
        val content = activity.findViewById<ViewGroup>(R.id.pageScroll).getChildAt(0)
        descendants(content).filterIsInstance<TextView>().filter { it.isShown }.forEach { text ->
            val lines = text.layout ?: return@forEach
            for (line in 0 until lines.lineCount) {
                assertEquals("页面文字被截断：${text.text}", 0, lines.getEllipsisCount(line))
            }
        }
        val dir = System.getenv("HP_RENDER_EVIDENCE_DIR")?.let(::File) ?: return
        dir.mkdirs()
        val file = File(dir, "$name.png")
        assertFalse(file.exists())
        val bitmap = Bitmap.createBitmap(content.width, content.height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(activity.getColor(R.color.hp_grouped_bg))
            content.draw(canvas)
            file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
    }

    private fun rows() = descendants(controller.get().findViewById(R.id.pageContainer)).filterIsInstance<IosRow>()
    private fun descendants(view: View): List<View> = buildList {
        add(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) addAll(descendants(view.getChildAt(i)))
    }
    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
}
