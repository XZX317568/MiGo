package me.hyperpods.bridge.ui

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.bottomsheet.BottomSheetDialog
import androidx.core.widget.TextViewCompat
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModelProvider
import me.hyperpods.bridge.R
import me.hyperpods.bridge.preferences.DevicePreferences
import me.hyperpods.bridge.preferences.HeadPreferences
import me.hyperpods.bridge.preferences.LocalPreferenceTransfer
import me.hyperpods.bridge.preferences.PhonePreferences
import me.hyperpods.bridge.widget.BatterySnapshotStore
import me.hyperpods.bridge.xposed.NativeDialogFactory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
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

/**
 * 全界面显示总验收（20261220-fullcheck1）Robolectric 真实 View 渲染回归测试。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "zh-rCN-w400dp-h800dp-mdpi",
    application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class FullDisplayAuditRenderTest {

    @After
    fun tearDown() {
        RuntimeEnvironment.setFontScale(1f)
        HpControlBus.attach(null)
        DiagnosticEventHistory.clear()
    }

    private fun themedActivity(): Activity =
        Robolectric.buildActivity(Activity::class.java).setup().get().apply {
            setTheme(R.style.Theme_HyperPodsBridge)
        }

    private fun descendants(root: View): List<View> = buildList {
        add(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) addAll(descendants(root.getChildAt(i)))
        }
    }

    @Test
    fun p1_1_presentationNoRootHintStaysGoneAfterEnhancementCardRecompute() {
        val activity = themedActivity()
        val page = LayoutInflater.from(activity).inflate(R.layout.page_presentation, null)
        val hint = page.findViewById<TextView>(R.id.presentationNoRootHint)
        val footer = page.findViewById<TextView>(R.id.presentationEnhancementsFooter)
        val card = page.findViewById<IosCard>(R.id.presentationEnhancementsCard)
        val row = page.findViewById<IosRow>(R.id.rowSystemEnhancements)

        hint.visibility = View.GONE
        val applySection = MainActivity::class.java.getDeclaredMethod("applySectionVisibility", View::class.java)
        applySection.isAccessible = true
        val mainController = Robolectric.buildActivity(SystemEnhancementsRenderTest.CatalogActivity::class.java)
        try {
            val main = mainController.create().get()
            applySection.invoke(main, page)
        } finally {
            mainController.close()
        }

        // 模拟收到蓝牙/电量刷新后 IosRow 触发所在卡片重算
        row.recomputeContainingCard()
        card.recomputeEmptiness()

        assertEquals("系统增强已就绪时 presentationNoRootHint 不得被卡片重算翻回 VISIBLE", View.GONE, hint.visibility)
        assertEquals("常规脚注仍跟随卡片保持 VISIBLE", View.VISIBLE, footer.visibility)
    }

    @Test
    @Config(qualifiers = "zh-rCN-w400dp-h800dp-night-mdpi")
    fun p1_2_onboardingSelectedChoiceAndRecheckUseHighContrastTintInDarkMode() {
        val activity = themedActivity()
        val view = OnboardingView(activity)
        activity.setContentView(view)

        // 先检查「连接准备」页的次要按钮文字色
        view.showStep(OnboardingProgress.CONNECT, reviewing = false)
        val secondary = view.findViewWithTag<TextView>("onboarding-secondary")
        assertNotNull(secondary)
        assertEquals(activity.getColor(R.color.hp_text_tint), secondary.currentTextColor)

        // 再检查功能选择页的选中态按钮文字色
        val featureStep = OnboardingProgress.FIRST_FEATURE
        val feature = requireNotNull(OnboardingProgress.feature(featureStep))
        view.showStep(featureStep, reviewing = false)
        view.showFeature(
            OnboardingFeatureControls.State(
                feature = feature,
                status = OnboardingFeatureControls.Status.DEVICE_CONFIRMED,
                value = true
            ),
            outcome = null
        )
        val yesButton = view.findViewWithTag<Button>("setup-choice-on")
        assertNotNull(yesButton)
        assertTrue(yesButton.isSelected)
        assertEquals(
            "深色模式下选中按钮文字应为高对比度 hp_text_tint 而非发暗的 hp_enhancement_primary",
            activity.getColor(R.color.hp_text_tint),
            yesButton.currentTextColor
        )
    }

    @Test
    fun p1_4_sliderBlockUpdatesTalkBackDescriptionsOnProgressChange() {
        val activity = themedActivity()
        val (_, seek) = NativeDialogFactory.buildSliderBlock(activity, 80)
        assertEquals("80%", seek.contentDescription?.toString())
        assertEquals("80%", seek.stateDescription?.toString())

        seek.progress = 30
        assertEquals("拖动滑杆后 contentDescription 必须同步更新", "30%", seek.contentDescription?.toString())
        assertEquals("拖动滑杆后 stateDescription 必须同步更新", "30%", seek.stateDescription?.toString())
    }

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    fun p1_5_eqGraphUnavailableMessageWrapsInsideNarrowLargeFontWidth() {
        RuntimeEnvironment.setFontScale(2.0f)
        val activity = themedActivity()
        val graph = IosEqGraph(activity).apply {
            setPadding(16, 12, 16, 12)
            showUnavailable(activity.getString(R.string.eq_connect_to_adjust))
        }
        val width = 180
        val height = 180
        graph.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        graph.layout(0, 0, width, height)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            graph.draw(Canvas(bitmap))
        } finally {
            bitmap.recycle()
        }
        val availableWidth = width - graph.paddingLeft - graph.paddingRight
        val layout = requireNotNull(graph.unavailableTextLayout(availableWidth))
        assertTrue("窄屏 2.0x 大字号下提示文本应自动折行避免左右裁切", layout.lineCount >= 2)
        for (i in 0 until layout.lineCount) {
            assertTrue("第 $i 行宽度不得超出可用净宽", layout.getLineWidth(i) <= availableWidth + 1f)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp-mdpi")
    fun p1_6_lidPopupAutoSizesPercentDeepensLightSecondaryAndLocalizesA11y() {
        RuntimeEnvironment.setFontScale(2.0f)
        val activity = themedActivity()
        val snap = BatterySnapshotStore.Snapshot(
            connected = true,
            name = "AirPods Pro",
            left = 100,
            right = 100,
            caseBatt = 100,
            modelNumber = "A3049",
            status = "Connected",
            updatedMs = System.currentTimeMillis()
        )
        val root = LidPopupWindow.build(activity, snap)
        val allTextViews = descendants(root).filterIsInstance<TextView>()

        val percentViews = allTextViews.filter { it.text.toString() == "100%" }
        assertEquals(3, percentViews.size)
        for (tv in percentViews) {
            assertEquals(
                "电量数字必须开启 uniform auto-size 防止 320dp+2.0x 裁切 100%",
                TextViewCompat.AUTO_SIZE_TEXT_TYPE_UNIFORM,
                TextViewCompat.getAutoSizeTextType(tv)
            )
        }

        val statusView = allTextViews.single { it.text.toString() == "Connected" }
        assertEquals("浅色副标题应提深至 #68686E", 0xFF68686E.toInt(), statusView.currentTextColor)

        val leftLabel = activity.getString(R.string.lid_popup_left)
        val leftCell = descendants(root).firstOrNull {
            it.contentDescription?.toString() == "$leftLabel, 100%"
        }
        assertNotNull("英文读屏应使用本地化逗号分隔（无硬编码中文逗号）", leftCell)
    }

    @Test
    fun p2_1_systemEnhancementsHubSetupHasHorizontalMarginAndDismissesOnDetach() {
        val activity = themedActivity()
        val host = FrameLayout(activity)
        val view = SystemEnhancementsView(activity)
        host.addView(view)
        activity.setContentView(host)

        val showHubSetup = SystemEnhancementsView::class.java.getDeclaredMethod("showHubSetup")
        showHubSetup.isAccessible = true
        showHubSetup.invoke(view)

        val dialog = ShadowDialog.getLatestDialog() as? BottomSheetDialog
        assertNotNull("showHubSetup 应弹出 BottomSheetDialog", dialog)
        assertTrue(dialog!!.isShowing)
        val container = dialog.window?.decorView?.findViewWithTag<View>("hub-setup-container")
        assertNotNull("showHubSetup 应包裹水平安全边距容器", container)
        assertTrue("左右安全边距至少 16dp 且保留底部悬浮间距",
            container!!.paddingLeft >= 16 && container.paddingRight >= 16 && container.paddingBottom >= 10)

        host.removeView(view)
        assertFalse("detach 时必须自动关闭 hubSetupDialog 防止 WindowLeaked", dialog.isShowing)
    }

    @Test
    @Config(qualifiers = "zh-rCN-w360dp-h640dp-mdpi")
    fun p2_2_diagnosticSupportReportButtonsStackWhenNarrowAndMatchHeightWhenWide() {
        RuntimeEnvironment.setFontScale(1.2f)
        val context = RuntimeEnvironment.getApplication()
        val controller = Robolectric.buildActivity(
            DiagnosticSupportActivity::class.java,
            Intent(context, DiagnosticSupportActivity::class.java).putExtra("report", true)
        )
        controller.get().setTheme(R.style.Theme_HyperPodsBridge)
        controller.setup()
        try {
            val activity = controller.get()
            val model = ViewModelProvider(activity)[DiagnosticSupportModel::class.java]
            val snapshot = DiagnosticExportSnapshot(
                "0.2.0+test", "Xiaomi", "Redmi Turbo 4 Pro", "17", 37, "HyperOS 4", "2026-12-20",
                "A3049", true, SupportConnection.CONTROL_READY,
                listOf(SupportCapabilityState(SupportCapability.CONTROL, SupportAvailability.AVAILABLE,
                    SupportReason.HANDSHAKE_AND_MODEL_CONFIRMED)),
                emptyList(), emptyList(), 1_000L
            )
            (model.state as MutableLiveData).value = DiagnosticSupportState(snapshot)
            shadowOf(Looper.getMainLooper()).idle()

            val actionBar = activity.findViewById<ViewGroup>(android.R.id.content)
                .findViewWithTag<LinearLayout>("support-report-actions")
            assertNotNull(actionBar)

            // 宽屏 900px 测量：横排且三按钮高度 MATCH_PARENT
            actionBar.measure(
                View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.AT_MOST)
            )
            actionBar.layout(0, 0, 900, actionBar.measuredHeight)
            assertEquals(LinearLayout.HORIZONTAL, actionBar.orientation)
            for (i in 0 until actionBar.childCount) {
                assertEquals(LinearLayout.LayoutParams.MATCH_PARENT, actionBar.getChildAt(i).layoutParams.height)
            }

            // 窄槽宽 200px 测量：自动切竖排避免折出孤字
            actionBar.measure(
                View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.AT_MOST)
            )
            assertEquals(LinearLayout.VERTICAL, actionBar.orientation)
        } finally {
            controller.close()
        }
    }

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    fun p2_3_preferenceTransferPreviewRowsStackUnderLargeText() {
        RuntimeEnvironment.setFontScale(1.8f)
        ViewModelProvider.AndroidViewModelFactory::class.java.getDeclaredField("sInstance")
            .apply { isAccessible = true }.set(null, null)
        val controller = Robolectric.buildActivity(PreferenceTransferActivity::class.java)
        controller.get().setTheme(R.style.Theme_HyperPodsBridge)
        controller.setup()
        try {
            val activity = controller.get()
            val model = ViewModelProvider(activity)[PreferenceTransferModel::class.java]
            val value = LocalPreferenceTransfer(
                "test-1",
                PhonePreferences(false, true, true, true, true),
                HeadPreferences(true, false, false, 0, setOf("com.android.settings")),
                DevicePreferences(false, 0, 1, 4)
            )
            @Suppress("UNCHECKED_CAST")
            (model.state as MutableLiveData<PreferenceTransferState>).value = PreferenceTransferState(
                document = value,
                importing = false
            )
            shadowOf(Looper.getMainLooper()).idle()

            val root = activity.findViewById<ViewGroup>(android.R.id.content)
            val titleView = descendants(root).filterIsInstance<TextView>()
                .first { it.text.toString() == activity.getString(R.string.audio_return_policy_title) }
            val row = titleView.parent as LinearLayout
            assertEquals("窄屏/大字号下预览键值行必须切竖排", LinearLayout.VERTICAL, row.orientation)
        } finally {
            controller.close()
            ViewModelProvider.AndroidViewModelFactory::class.java.getDeclaredField("sInstance")
                .apply { isAccessible = true }.set(null, null)
        }
    }
}
