package me.hyperpods.bridge.xposed

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.DialogInterface
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Binder
import android.os.IBinder
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.PopupWindow
import android.widget.SeekBar
import android.widget.TextView
import java.io.File
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.backend.ScopedGestureEdit
import me.hyperpods.bridge.backend.ScopedGestureEditCodec
import me.hyperpods.bridge.backend.SharedEqEdit
import me.hyperpods.bridge.backend.SharedEqEditCodec
import me.hyperpods.bridge.backend.SharedEqValue
import me.hyperpods.bridge.ui.FindAudioReadProbe
import me.hyperpods.bridge.utils.AudioPlayer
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
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowToast

/** Production dialog callbacks and Handler waits; only the Android service is replaced. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "zh-rCN-w400dp-h800dp-mdpi",
    application = Application::class, shadows = [FindAudioReadProbe::class])
@LooperMode(LooperMode.Mode.PAUSED)
class InjectorDialogReplayTest {
    private lateinit var controller: ActivityController<Activity>
    private lateinit var host: Context
    private lateinit var services: DelayedServiceContext
    private val api = RecordingControl()
    private lateinit var page: NativeFeaturePageSession

    @Before fun setUp() {
        page = NativeFeaturePageSession(snapshotReader = ReplaySnapshotReader.create())
        ModuleStrings.resetForTest()
        controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        activity.setTheme(android.R.style.Theme_Material_Light)
        services = DelayedServiceContext(activity.applicationContext)
        host = object : ContextWrapper(activity) {
            override fun getApplicationContext(): Context = services
        }
        ModuleStrings::class.java.getDeclaredField("moduleContext").apply {
            isAccessible = true
            set(null, RuntimeEnvironment.getApplication())
        }
        SystemEnhancementGateFixture.enable(services)
        val lease = SupportLeaseFixture.grant(api.address)
        pageField("pageAddress", api.address)
        pageField("pageSupport", lease)
        ShadowToast.reset()
    }

    @After fun tearDown() {
        page.releasePage()
        AudioPlayer.stopAll()
        controller.close()
        ModuleStrings.resetForTest()
        RuntimeEnvironment.setFontScale(1f)
    }

    @Test fun nativeChoiceDismissesWhenTheWriteIsRejected() {
        setControl(api)
        api.writeResult = -5
        val dialog = openMicrophone()
        shadowOf(dialog).clickOnItem(1)

        assertEquals(listOf(1), api.micWrites)
        assertFalse("拒绝写入后不能保留新选项的勾", dialog.isShowing)
        assertEquals(-1, api.mic)
        assertEquals(UiCopy.failure(host, -5), ShadowToast.getTextOfLatestToast())
    }

    @Test fun nativeChoiceStillDismissesAfterAnAcceptedWrite() {
        setControl(api)
        val dialog = openMicrophone()
        shadowOf(dialog).clickOnItem(2)

        assertEquals(listOf(2), api.micWrites)
        assertEquals(2, api.mic)
        assertFalse(dialog.isShowing)
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test fun nativeChoiceLeavesAnUnreadValueUnselected() {
        setControl(api)
        val dialog = openMicrophone()
        assertEquals(-1, dialog.listView.checkedItemPosition)
        assertTrue(dialogHasText(dialog, ModuleStrings.resolve(host, "dlg_mic_title")))
        assertTrue(api.micWrites.isEmpty())
    }

    @Test fun rememberedMicrophoneValueIsCheckedAndLabelled() {
        api.settingFields = mapOf(
            "setting_mic_mode_state" to "remembered",
            "setting_mic_mode_confirmed" to "2",
            "setting_mic_mode_recalled" to "d")
        setControl(api)
        val dialog = openMicrophone()

        assertEquals(2, dialog.listView.checkedItemPosition)
        assertTrue(dialogHasText(dialog, ModuleStrings.resolve(host, "dlg_mic_title") +
            " · " + ModuleStrings.resolve(host, "setting_value_recalled")))
    }

    @Test fun localGenericChoiceValueIsCheckedAndLabelled() {
        api.settingFields = mapOf(
            "setting_double_click_interval_state" to "local",
            "setting_double_click_interval_local" to "1")
        setControl(api)
        val dialog = openGenericChoice("double_click_interval")

        assertEquals(1, dialog.listView.checkedItemPosition)
        assertTrue(dialogHasText(dialog, ModuleStrings.resolve(host, "row_double_click_interval") +
            " · " + ModuleStrings.resolve(host, "setting_value_local")))
    }

    @Test fun genericChoiceLeavesAnUnreadValueUnselected() {
        api.settingFields = mapOf("setting_double_click_interval_state" to "unknown")
        setControl(api)
        val dialog = openGenericChoice("double_click_interval")
        assertEquals(-1, dialog.listView.checkedItemPosition)
        assertTrue(dialogHasText(dialog, ModuleStrings.resolve(host, "row_double_click_interval")))
        assertTrue(api.choiceWrites.isEmpty())
    }

    @Test fun outOfRangeHistoryIsNotCheckedButStillLabelled() {
        api.settingFields = mapOf(
            "setting_double_click_interval_state" to "remembered",
            "setting_double_click_interval_confirmed" to "9",
            "setting_double_click_interval_recalled" to "d")
        setControl(api)
        val dialog = openGenericChoice("double_click_interval")

        assertEquals(-1, dialog.listView.checkedItemPosition)
        assertTrue(dialogHasText(dialog, ModuleStrings.resolve(host, "row_double_click_interval") +
            " · " + ModuleStrings.resolve(host, "setting_value_recalled")))
    }

    @Test fun volumeSwipeIntervalStillRequiresAConfirmedParent() {
        api.settingFields = mapOf(
            "setting_volume_swipe_state" to "remembered",
            "setting_volume_swipe_confirmed" to "true",
            "setting_volume_swipe_recalled" to "a",
            "setting_volume_swipe_interval_state" to "local",
            "setting_volume_swipe_interval_local" to "1")
        setControl(api)
        val dialog = openGenericChoice("volume_swipe_interval")

        assertEquals(1, dialog.listView.checkedItemPosition)
        assertTrue(dialogHasText(dialog, ModuleStrings.resolve(host, "row_volume_swipe_interval") +
            " · " + ModuleStrings.resolve(host, "setting_value_local")))
        shadowOf(dialog).clickOnItem(2)

        assertTrue("An old swipe setting cannot authorize a dependent write", api.choiceWrites.isEmpty())
        assertEquals(UiCopy.failure(host, AirPodsResult.ERR_NOT_READY), ShadowToast.getTextOfLatestToast())
    }

    @Test fun anUnreadSwipeParentRejectsUntilTheHeadsetReportsEnabled() {
        for (phase in listOf("unknown", "local", "requested", "confirmed")) {
            api.settingFields = mapOf("setting_volume_swipe_state" to phase,
                "setting_volume_swipe_local" to "true", "setting_volume_swipe_confirmed" to "true")
            setControl(api)
            val dialog = openGenericChoice("volume_swipe_interval")
            shadowOf(dialog).clickOnItem(2)
            if (phase == "confirmed") assertEquals(listOf("volume_swipe_interval" to 2), api.choiceWrites)
            else assertTrue(phase, api.choiceWrites.isEmpty())
        }
    }

    @Test fun aLateServiceBindingStillOpensTheRequestedDialogOnce() {
        page.audioEditors.showMicModeDialog(host, Any())
        assertNull(ShadowAlertDialog.getLatestAlertDialog())
        assertEquals(1, services.bindCalls)
        assertEquals(UiCopy.connecting(host), ShadowToast.getTextOfLatestToast())
        idle(750)
        services.deliver(api)
        idle(300)

        val dialog = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
        assertTrue("首个500ms之后绑定完成也应续上本次点击", dialog.isShowing)
        assertEquals(1, services.bindCalls)
        shadowOf(dialog).clickOnItem(1)
        idle(1_000)
        assertEquals(listOf(1), api.micWrites)
        assertFalse(dialog.isShowing)
    }

    @Test fun anUnavailableServiceEndsTheWaitWithARetryMessage() {
        page.audioEditors.showMicModeDialog(host, Any())
        idle(2_000)

        assertNull(ShadowAlertDialog.getLatestAlertDialog())
        assertEquals(UiCopy.controlConnecting(host), ShadowToast.getTextOfLatestToast())
        assertEquals(2, ShadowToast.shownToastCount())
        idle(10_000)
        assertEquals("失败提示不能变成无尽轮询", 2, ShadowToast.shownToastCount())
        services.deliver(api)
        idle(1_000)
        assertNull("等待结束后不能突然冒出过时弹窗", ShadowAlertDialog.getLatestAlertDialog())
    }

    @Test fun leavingThePageCancelsThePendingDialogAndItsFeedback() {
        page.audioEditors.showMicModeDialog(host, Any())
        page.releasePage()
        services.deliver(api)
        idle(2_000)

        assertNull(ShadowAlertDialog.getLatestAlertDialog())
        assertEquals(1, ShadowToast.shownToastCount())
        assertEquals(1, services.unbindCalls)
    }

    @Test fun anEmptyNativeRenameKeepsItsEditorOpen() {
        val dialog = openRename()
        val input = renameInput(dialog)
        input.setText(" ")
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle(1)
        assertTrue("输入无效不能丢掉整个编辑框", dialog.isShowing)
        assertEquals(ModuleStrings.resolve(host, "inject_rename_empty"), renameError(dialog).text.toString())
        assertEquals(View.VISIBLE, renameError(dialog).visibility)
        assertTrue(api.renameWrites.isEmpty())
    }

    @Test fun aNativeRenameOver32CharactersIsRejectedBeforeTheService() {
        val dialog = openRename()
        val input = renameInput(dialog)
        input.setText("A".repeat(33))
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle(1)
        assertTrue(dialog.isShowing)
        assertEquals(ModuleStrings.resolve(host, "inject_rename_too_long"), renameError(dialog).text.toString())
        assertEquals(View.VISIBLE, renameError(dialog).visibility)
        assertTrue(api.renameWrites.isEmpty())
    }

    @Test fun aNativeRenameOver64BytesKeepsTheDraftForCorrection() {
        val dialog = openRename()
        val input = renameInput(dialog)
        input.setText("耳".repeat(22))
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle(1)
        assertTrue(dialog.isShowing)
        assertEquals("耳".repeat(22), input.text.toString())
        assertEquals(ModuleStrings.resolve(host, "inject_rename_too_long"), renameError(dialog).text.toString())
        assertEquals(View.VISIBLE, renameError(dialog).visibility)
        assertTrue(api.renameWrites.isEmpty())
    }

    @Test fun aRejectedNativeRenameKeepsTheDraftAndCanBeRetried() {
        api.writeResult = -5
        val dialog = openRename()
        val epoch = page.controlEpoch
        val input = renameInput(dialog)
        input.setText("书房")
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle(1)
        assertTrue(dialog.isShowing)
        assertEquals("a rejected write must not expire its still-active page", epoch, page.controlEpoch)
        assertEquals(listOf("书房"), api.renameWrites)
        assertEquals("书房", input.text.toString())
        assertEquals(ModuleStrings.resolve(host, "inject_rename_failed", -5), ShadowToast.getTextOfLatestToast())
        api.writeResult = 0
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle(1)
        assertFalse(dialog.isShowing)
        assertEquals(listOf("书房", "书房"), api.renameWrites)
    }

    @Test fun aNativeRenameOpenedOnlineCanStillSaveWhenTheConnectionDrops() {
        val dialog = openRename()
        // 打开入口仍须在线；已经打开后断连的本机暂存行为保持。
        api.connected = false
        renameInput(dialog).setText("  书房  ")
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle(1)
        assertFalse(dialog.isShowing)
        assertEquals(listOf("书房"), api.renameWrites)
        assertEquals(me.hyperpods.bridge.protocol.RenameOfflineNotice.message(false, false, "书房"),
            ShadowToast.getTextOfLatestToast())
    }

    @Test fun aNativeRenameDraftCannotFollowAnotherConnectedDevice() {
        val dialog = openRename()
        val input = renameInput(dialog)
        input.setText("书房")
        api.address = "00:11:22:33:44:66"
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle(1)
        assertTrue(api.renameWrites.isEmpty())
        assertTrue(dialog.isShowing)
        assertEquals("书房", input.text.toString())
        assertEquals(ModuleStrings.resolve(host, "rename_target_changed"), renameError(dialog).text.toString())
        assertEquals(View.VISIBLE, renameError(dialog).visibility)
    }

    @Test fun nativeRenameReadFailureLeavesInputBlankInsteadOfPrefillingAirPods() {
        val activity = controller.get()
        activity.intent = Intent().putExtra("address", api.address)
        pageField("activeFragmentRef", java.lang.ref.WeakReference(activity))
        pageField("pageModel", api.model)
        setControl(api)
        api.throwDeviceName = true
        page.deviceActions.showRenameDialog(host, Any())
        val dialog = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
        assertEquals("", renameInput(dialog).text.toString())
    }

    @Test fun stemPressUnknownValueDisplaysUnreadAndLeavesSelectionUnchecked() {
        api.stemActions = mutableMapOf(0 to -1, 1 to -1, 2 to -1)
        setControl(api)
        page.gestureEditors.showControlsGesturesHub(host, Any())
        val hub = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
        val unread = ModuleStrings.resolve(host, "device_info_unread")
        val hubTexts = (0 until hub.listView.adapter.count).map { hub.listView.adapter.getItem(it).toString() }
        assertTrue("hub rows must show unread instead of Play/Pause: $hubTexts", hubTexts.all { it.contains(unread) })
        hub.cancel(); idle(1)

        page.gestureEditors.showStemPressPicker(host, Any(), 1)
        val picker = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
        assertEquals("unknown -1 must not pre-select any item", -1, picker.listView.checkedItemPosition)
        assertTrue(api.stemWrites.isEmpty())
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "zh-rCN-w320dp-h560dp-notnight-mdpi")
    fun equalizerDialogWrapsInScrollViewWithTalkBackAndSurvivesLargeFont() {
        RuntimeEnvironment.setFontScale(2.0f)
        setControl(api)
        page.audioEditors.showEqualizerDialog(host, Any())
        val dialog = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
        assertTrue(dialog.isShowing)
        val decor = dialog.window!!.decorView
        val seekers = descendants(decor).filterIsInstance<SeekBar>()
        assertEquals(3, seekers.size)
        var parent: android.view.ViewParent? = seekers.first().parent
        var eqScroll: android.widget.ScrollView? = null
        while (parent is View) {
            if (parent is android.widget.ScrollView) { eqScroll = parent; break }
            parent = parent.parent
        }
        val scroll = requireNotNull(eqScroll) { "equalizer dialog must wrap bands in ScrollView" }
        assertFalse("EQ ScrollView must use isFillViewport=false", scroll.isFillViewport)
        val bandNames = listOf(
            ModuleStrings.resolve(host, "eq_band_low"),
            ModuleStrings.resolve(host, "eq_band_mid"),
            ModuleStrings.resolve(host, "eq_band_high")
        )
        seekers.forEachIndexed { idx, seek ->
            val desc = seek.contentDescription?.toString().orEmpty()
            assertTrue("SeekBar $idx must describe its band (${bandNames[idx]}): $desc", desc.contains(bandNames[idx]))
            assertNotNull("SeekBar $idx stateDescription must be set", seek.stateDescription)
        }
        seekers[0].progress = 85
        assertTrue(seekers[0].contentDescription.toString().contains(UiCopy.bandValue(85)))
        assertEquals(UiCopy.bandValue(85), seekers[0].stateDescription.toString())
        repeat(2) {
            decor.measure(View.MeasureSpec.makeMeasureSpec(320 - 32, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(560, View.MeasureSpec.AT_MOST))
            decor.layout(0, 0, decor.measuredWidth, decor.measuredHeight)
            idle(20)
        }
        assertTrue(decor.width > 0 && decor.height > 0)
        assertTrue(dialog.getButton(AlertDialog.BUTTON_POSITIVE).isShown)
        dialog.cancel(); idle(1)
    }

    @Test fun aNativeRenameDraftStillAppliesToTheSameAddressAfterAnEpochChange() {
        val dialog = openRename()
        renameInput(dialog).setText("书房")
        incrementEpoch()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle(1)
        assertEquals(listOf("书房"), api.renameWrites)
        assertFalse(dialog.isShowing)
    }

    @Test fun aNewNativeRenameEditorTargetsTheNewDevice() {
        val previous = openRename()
        renameInput(previous).setText("书房")
        previous.dismiss(); idle(1)
        api.address = "00:11:22:33:44:66"
        pageField("pageAddress", api.address)
        pageField("pageSupport", SupportLeaseFixture.grant(api.address))
        val next = openRename()
        renameInput(next).setText("客厅")
        next.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle(1)
        assertEquals(listOf("客厅"), api.renameWrites)
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "zh-rCN-w400dp-h800dp-notnight-mdpi")
    fun nativeRenameErrorsLight() = nativeRenameErrorScenario("light", 400, 800, 1f, false)

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "zh-rCN-w400dp-h800dp-night-mdpi")
    fun nativeRenameErrorsDark() = nativeRenameErrorScenario("dark", 400, 800, 1f, true)

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "zh-rCN-w320dp-h640dp-notnight-mdpi")
    fun nativeRenameErrorsNarrowLargeText() = nativeRenameErrorScenario("narrow-large-text", 320, 640, 1.8f, false)

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "zh-rCN-w400dp-h800dp-notnight-mdpi")
    fun extractedEditorsChineseLight() = renderEditors("zh-light", 400, 800, 1f, false)

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "zh-rCN-w400dp-h800dp-night-mdpi")
    fun extractedEditorsChineseDark() = renderEditors("zh-dark", 400, 800, 1f, true)

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "zh-rCN-w320dp-h640dp-notnight-mdpi")
    fun extractedEditorsChineseNarrowLarge() = renderEditors("zh-narrow-large", 320, 640, 1.8f, false)

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en-rUS-w400dp-h800dp-notnight-mdpi")
    fun extractedEditorsEnglishLight() = renderEditors("en-light", 400, 800, 1f, false)

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en-rUS-w400dp-h800dp-night-mdpi")
    fun extractedEditorsEnglishDark() = renderEditors("en-dark", 400, 800, 1f, true)

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en-rUS-w320dp-h640dp-notnight-mdpi")
    fun extractedEditorsEnglishNarrowLarge() = renderEditors("en-narrow-large", 320, 640, 1.8f, false)

    private fun renderEditors(name: String, width: Int, height: Int, scale: Float, dark: Boolean) {
        RuntimeEnvironment.setFontScale(scale)
        (host.getSystemService(Context.UI_MODE_SERVICE) as android.app.UiModeManager).setNightMode(
            if (dark) android.app.UiModeManager.MODE_NIGHT_YES else android.app.UiModeManager.MODE_NIGHT_NO)
        controller.get().setTheme(if (dark) android.R.style.Theme_Material else android.R.style.Theme_Material_Light)
        setControl(api)
        val screen = Any()
        val editors = linkedMapOf<String, () -> Unit>(
            "mic" to { page.audioEditors.showMicModeDialog(host, screen) },
            "choice" to { page.choiceEditors.showChoiceDialog(host, screen,
                CHOICE_UI.single { it.id == "double_click_interval" }) },
            "chime" to { page.audioEditors.showChimeVolumeDialog(host, screen) },
            "eq" to { page.audioEditors.showEqualizerDialog(host, screen) },
            "stem" to { page.gestureEditors.showStemPressPicker(host, screen, 1) },
            "hold-action" to { page.gestureEditors.showPressHoldSide(host, screen, true) },
            "hold-modes" to { page.gestureEditors.showHoldModesPicker(host, screen) },
            "gestures" to { page.gestureEditors.showControlsGesturesHub(host, screen) }
        )
        for ((editor, open) in editors) {
            open(); idle(20)
            val dialog = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
            assertTrue(dialog.isShowing)
            val decor = dialog.window!!.decorView
            repeat(2) {
                decor.measure(View.MeasureSpec.makeMeasureSpec(width - 32, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.AT_MOST))
                decor.layout(0, 0, decor.measuredWidth, decor.measuredHeight)
                idle(20)
            }
            assertTrue(decor.width > 0 && decor.height > 0)
            assertTrue("取消/返回必须可用", dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isShown)
            for (text in descendants(decor).filterIsInstance<TextView>().filter { it.isShown && it.text.isNotEmpty() }) {
                val layout = text.layout ?: continue
                for (line in 0 until layout.lineCount) {
                    assertEquals("$name/$editor 文字不能省略: ${text.text}", 0, layout.getEllipsisCount(line))
                }
            }
            System.getenv("HP_RENDER_EVIDENCE_DIR")?.let { dir ->
                val file = File(dir, "$name-$editor.png")
                file.parentFile.mkdirs()
                assertFalse("证据不能覆盖: $file", file.exists())
                val image = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
                try {
                    decor.draw(Canvas(image))
                    file.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                } finally { image.recycle() }
            }
            dialog.cancel(); idle(20)
            assertFalse(dialog.isShowing)
        }
        assertTrue("被动打开及取消不发送命令", api.micWrites.isEmpty() && api.choiceWrites.isEmpty() &&
            api.toneWrites.isEmpty() && api.eqModeWrites.isEmpty() && api.eqBandWrites.isEmpty() &&
            api.stemWrites.isEmpty() && api.holdWrites.isEmpty() && api.maskWrites.isEmpty())
    }

    private fun nativeRenameErrorScenario(name: String, width: Int, height: Int, scale: Float, dark: Boolean) {
        RuntimeEnvironment.setFontScale(scale)
        (host.getSystemService(Context.UI_MODE_SERVICE) as android.app.UiModeManager).setNightMode(
            if (dark) android.app.UiModeManager.MODE_NIGHT_YES else android.app.UiModeManager.MODE_NIGHT_NO)
        controller.get().setTheme(if (dark) android.R.style.Theme_Material else android.R.style.Theme_Material_Light)
        val dialog = openRename()
        val input = renameInput(dialog)
        dialog.window!!.decorView.dispatchWindowFocusChanged(true)
        input.requestFocus()
        input.setText("耳".repeat(22))
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle(20)
        assertTrue(dialog.isShowing)
        assertTrue(api.renameWrites.isEmpty())
        captureNativeRename(dialog, input, "native-rename-length-$name", width, height)
        input.setText("书房")
        api.address = "00:11:22:33:44:66"
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle(20)
        assertTrue(dialog.isShowing)
        assertTrue(api.renameWrites.isEmpty())
        assertEquals("书房", input.text.toString())
        captureNativeRename(dialog, input, "native-rename-target-$name", width, height)
    }

    private fun captureNativeRename(dialog: AlertDialog, input: EditText, name: String, width: Int, height: Int) {
        val decor = dialog.window!!.decorView
        repeat(2) {
            decor.measure(View.MeasureSpec.makeMeasureSpec(width - 32, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.AT_MOST))
            decor.layout(0, 0, decor.measuredWidth, decor.measuredHeight)
            idle(20)
        }
        val errorTv = renameError(dialog)
        assertEquals(View.VISIBLE, errorTv.visibility)
        assertTrue(errorTv.text.isNotEmpty())
        fun capture(view: View, suffix: String) {
            assertTrue(view.width > 0 && view.height > 0)
            for (text in descendants(view).filterIsInstance<TextView>().filter { it.isShown && it.text.isNotEmpty() }) {
                val lines = text.layout ?: continue
                for (line in 0 until lines.lineCount) {
                    assertEquals("$name 提示被截断: ${text.text}", 0, lines.getEllipsisCount(line))
                    val bottom = lines.getLineBottom(line)
                    assertTrue("$name 提示文字高度不足: ${text.text}",
                        bottom <= text.height - text.compoundPaddingTop - text.compoundPaddingBottom + 1)
                }
            }
            val out = System.getenv("HP_RENDER_EVIDENCE_DIR")?.let { File(it).apply { mkdirs() } } ?: return
            val file = File(out, "$name$suffix.png")
            assertFalse("Evidence must not overwrite an earlier run: $file", file.exists())
            val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            try {
                view.draw(Canvas(image))
                file.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { image.recycle() }
        }
        capture(decor, "")
    }

    @Test fun nativeFindConfirmationDoesNotFollowAnotherDevice() {
        val confirmation = openFindConfirmation()
        api.address = "00:11:22:33:44:66"
        confirmation.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle(1)
        assertEquals("原耳机的确认不能授权新耳机播放", 0, FindAudioReadProbe.reads)
        assertFalse(AudioPlayer.isPlaying)
    }

    @Test fun nativeFindConfirmationDoesNotFollowAReplacementBinding() {
        val confirmation = openFindConfirmation()
        setControl(RecordingControl())
        confirmation.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle(1)
        assertEquals(0, FindAudioReadProbe.reads)
    }

    @Test fun nativeFindConfirmationDoesNotSurviveAConnectionEpochChange() {
        val confirmation = openFindConfirmation()
        incrementEpoch()
        confirmation.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle(1)
        assertEquals(0, FindAudioReadProbe.reads)
    }

    @Test fun nativeFindConfirmationCannotAdoptAnUndeliveredReplacementPhysicalSession() {
        val confirmation = openFindConfirmation()
        api.physicalSession++
        confirmation.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle(1)
        assertEquals("本次读到的新物理连接不能刷新旧确认的授权", 0, FindAudioReadProbe.reads)
    }

    @Test fun obsoleteNativeConfirmationCannotStopTheNewPlaybackBeforeRejectingItsTarget() {
        val confirmation = openFindConfirmation()
        incrementEpoch()
        val session = AudioPlayer::class.java.getDeclaredField("session").apply { isAccessible = true }
            .get(null) as me.hyperpods.bridge.utils.FindToneSession
        val current = session.begin()
        confirmation.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle(1)
        assertEquals(0, FindAudioReadProbe.reads)
        assertTrue("旧确认被拒绝时不得先全局停止新一代查找", AudioPlayer.isPlayingSession(current))
    }

    @Test fun nativeFindRechecksPeerCallAfterConfirmationBeforeTouchingAudio() {
        val confirmation = openFindConfirmation()
        api.settingFields = mapOf("peer_occupancy" to "remote_call")
        confirmation.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle(1)
        assertEquals(0, FindAudioReadProbe.reads)
        assertEquals(ModuleStrings.resolve(host, "find_call_blocked"), ShadowToast.getTextOfLatestToast())
        assertFalse(AudioPlayer.isPlaying)
    }

    @Test fun nativeFindStillAttemptsTheSameConfirmedDevice() {
        val confirmation = openFindConfirmation()
        confirmation.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle(1)
        assertEquals(1, FindAudioReadProbe.reads)
        assertFalse(AudioPlayer.isPlaying)
    }

    @Test fun nativeCapturedFindScopeCannotFallBackWhenTheSnapshotDisappears() {
        val confirmation = openFindConfirmation()
        api.snapshotUnsupported = true
        confirmation.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle(1)
        assertEquals(0, FindAudioReadProbe.reads)
        assertFalse(AudioPlayer.isPlaying)
    }

    @Test fun nativeLegacyServiceWithoutSnapshotTransactionKeepsItsConfirmedFindRoute() {
        setControl(api)
        api.snapshotUnsupported = true
        pageField("pageSupport", SupportLeaseFixture.grant(api.address, session = 0L))
        val confirmation = openFindConfirmation()
        confirmation.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle(1)
        assertEquals(1, FindAudioReadProbe.reads)
        assertFalse(AudioPlayer.isPlaying)
    }

    @Test fun nativeModernSnapshotFailureCannotOpenAnUnscopedFindConfirmation() {
        setControl(api)
        api.snapshotFailure = android.os.RemoteException("read failed")
        page.deviceActions.showFindAirPods(host); idle(1)
        assertFalse("modern failures must not become legacy authorization",
            ShadowAlertDialog.getLatestAlertDialog()?.isShowing == true)
    }

    @Test fun dismissCleanupKeepsTheOwnersCallbackForBothCancelAndExplicitDismiss() {
        for (cancel in listOf(true, false)) {
            var ownerCalls = 0
            val handle = NativeDialogFactory.HpDialogBuilder.of(host)
                .setOnDismissListener { ownerCalls++ }.create()
            page.showDialog(handle)
            val raw = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
            if (cancel) raw.cancel() else handle.dismiss()
            idle(1)
            assertEquals("清句柄不能盖掉停止声音等已有清理", 1, ownerCalls)
            assertFalse(page.ownsDialog(handle))
        }
    }

    @Test fun anOpenNativeChoiceCannotApplyToADifferentDeviceOrModel() {
        for (changeModel in listOf(false, true)) {
            setControl(api)
            val dialog = openMicrophone()
            if (changeModel) api.model = "A2031" else api.address = "00:11:22:33:44:66"
            shadowOf(dialog).clickOnItem(1); idle(1)
            assertTrue(api.micWrites.isEmpty())
            assertFalse(dialog.isShowing)
            assertEquals(ModuleStrings.resolve(host, "setting_session_changed"), ShadowToast.getTextOfLatestToast())
            api.model = "A3049"; api.address = "00:11:22:33:44:55"
        }
    }

    @Test fun anOpenNativeChimeSliderCannotApplyAfterTheBindingChanges() {
        setControl(api)
        page.audioEditors.showChimeVolumeDialog(host, Any())
        val dialog = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
        descendants(dialog.window!!.decorView).filterIsInstance<SeekBar>().single().progress = 80
        setControl(RecordingControl())
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle(1)
        assertTrue(api.toneWrites.isEmpty())
        assertEquals(ModuleStrings.resolve(host, "setting_session_changed"), ShadowToast.getTextOfLatestToast())
    }

    @Test fun aNativeChimeEditCannotCrossAnUndeliveredSameAddressReconnect() {
        setControl(api)
        page.audioEditors.showChimeVolumeDialog(host, Any())
        val dialog = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
        descendants(dialog.window!!.decorView).filterIsInstance<SeekBar>().single().progress = 80
        api.physicalSession++
        // Keep the opening pageSupport/uiValues/controlEpoch; no snapshot delivery.
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle(1)
        assertTrue(api.toneWrites.isEmpty())
        assertEquals(UiCopy.failure(host, -10), ShadowToast.getTextOfLatestToast())
    }

    @Test fun aNativeChimeEditCannotCrossAReconnectAtTheFinalSetter() {
        setControl(api)
        page.audioEditors.showChimeVolumeDialog(host, Any())
        val dialog = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
        descendants(dialog.window!!.decorView).filterIsInstance<SeekBar>().single().progress = 80
        api.reconnectAtToneCommand = true
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle(1)
        assertTrue(api.toneWrites.isEmpty())
        assertEquals(UiCopy.failure(host, -10), ShadowToast.getTextOfLatestToast())
    }

    @Test fun aNativeChimeSliderStillAppliesToItsOriginalSession() {
        setControl(api)
        page.audioEditors.showChimeVolumeDialog(host, Any())
        val dialog = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
        descendants(dialog.window!!.decorView).filterIsInstance<SeekBar>().single().progress = 80
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle(1)
        assertEquals(listOf(80), api.toneWrites)
    }

    @Test fun nativeEqualizerApplyAndResetCannotWriteAfterTheDeviceChanges() {
        for (button in listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEUTRAL)) {
            setControl(api)
            page.audioEditors.showEqualizerDialog(host, Any())
            val dialog = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
            assertEquals(3, descendants(dialog.window!!.decorView).filterIsInstance<SeekBar>().size)
            api.address = "00:11:22:33:44:66"
            dialog.getButton(button).performClick(); idle(1)
            assertTrue(api.eqModeWrites.isEmpty())
            assertTrue(api.eqBandWrites.isEmpty())
            assertTrue(api.eqEdits.isEmpty())
            api.address = "00:11:22:33:44:55"
        }
    }

    @Test fun nativeEqualizerStillAppliesTheOriginalSessionsEditedBands() {
        setControl(api)
        page.audioEditors.showEqualizerDialog(host, Any())
        val dialog = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
        descendants(dialog.window!!.decorView).filterIsInstance<SeekBar>().first().progress = 80
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle(1)
        assertEquals(listOf(SharedEqEdit(api.address, 7, SharedEqValue(true, 70, 50, 35),
            SharedEqValue(true, 80, 50, 35))), api.eqEdits)
        assertTrue(api.eqModeWrites.isEmpty()); assertTrue(api.eqBandWrites.isEmpty())
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test fun nativeEqualizerCannotApplyOrResetAnUnreadDraft() {
        api.unreadEq = true
        setControl(api)
        val previous = ShadowAlertDialog.getLatestAlertDialog()
        page.audioEditors.showEqualizerDialog(host, Any())
        assertSame("no apply or reset affordance without a baseline", previous, ShadowAlertDialog.getLatestAlertDialog())
        assertEquals(ModuleStrings.resolve(host, "device_info_unread"), ShadowToast.getTextOfLatestToast())
        assertTrue(api.eqEdits.isEmpty()); assertTrue(api.eqModeWrites.isEmpty()); assertTrue(api.eqBandWrites.isEmpty())
    }

    @Test fun unreadOrUnchangedEarbudChimeCannotSubmitTheDefault() {
        api.settingFields = mapOf("setting_chime_volume_state" to "unknown")
        setControl(api)
        val previous = ShadowAlertDialog.getLatestAlertDialog()
        page.audioEditors.showChimeVolumeDialog(host, Any())
        assertSame(previous, ShadowAlertDialog.getLatestAlertDialog())
        assertEquals(ModuleStrings.resolve(host, "device_info_unread"), ShadowToast.getTextOfLatestToast())
        assertTrue(api.toneWrites.isEmpty())
        api.settingFields = emptyMap()
        setControl(api)
        page.audioEditors.showChimeVolumeDialog(host, Any())
        requireNotNull(ShadowAlertDialog.getLatestAlertDialog()).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle(1)
        assertTrue(api.toneWrites.isEmpty())
    }

    @Test fun nativeEqualizerResetUsesOneCompleteScopedRequest() {
        setControl(api)
        page.audioEditors.showEqualizerDialog(host, Any())
        requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
            .getButton(AlertDialog.BUTTON_NEUTRAL).performClick(); idle(1)
        assertEquals(listOf(SharedEqEdit(api.address, 7, SharedEqValue(true, 70, 50, 35),
            SharedEqValue.RECOMMENDED)), api.eqEdits)
        assertTrue(api.eqModeWrites.isEmpty()); assertTrue(api.eqBandWrites.isEmpty())
    }

    @Test fun unchangedNativeEqualizerApplySendsNothing() {
        setControl(api)
        page.audioEditors.showEqualizerDialog(host, Any())
        requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
            .getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle(1)
        assertTrue(api.eqEdits.isEmpty())
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test fun rejectedNativeEqualizerResetShowsFailureAndDoesNotAttemptSecondWrite() {
        setControl(api); api.writeResult = -5
        page.audioEditors.showEqualizerDialog(host, Any())
        requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
            .getButton(AlertDialog.BUTTON_NEUTRAL).performClick(); idle(1)
        assertEquals(1, api.eqEdits.size)
        assertTrue(api.eqModeWrites.isEmpty()); assertTrue(api.eqBandWrites.isEmpty())
        assertEquals(UiCopy.failure(host, -5), ShadowToast.getTextOfLatestToast())
    }

    @Test fun aNativeStemPickerCannotWriteAnEarlierDevicesAction() {
        setControl(api)
        page.gestureEditors.showStemPressPicker(host, Any(), 1)
        val dialog = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
        api.address = "00:11:22:33:44:66"
        shadowOf(dialog).clickOnItem(1); idle(1)
        assertTrue(api.stemWrites.isEmpty())
    }

    @Test fun nativeHoldActionAndModePickersCannotWriteAfterTheSessionChanges() {
        setControl(api)
        page.gestureEditors.showPressHoldSide(host, Any(), true)
        val action = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
        incrementEpoch()
        shadowOf(action).clickOnItem(1); idle(1)
        assertTrue(api.holdWrites.isEmpty())

        page.gestureEditors.showHoldModesPicker(host, Any())
        val modes = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
        incrementEpoch()
        modes.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle(1)
        assertTrue(api.maskWrites.isEmpty())
    }

    @Test fun anOpenNativeValueListCannotApplyToADifferentDevice() {
        setControl(api)
        page.choiceEditors.showChoiceDialog(host, Any(), CHOICE_UI.single { it.id == "double_click_interval" })
        val dialog = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
        api.address = "00:11:22:33:44:66"
        shadowOf(dialog).clickOnItem(1); idle(1)
        assertTrue(api.choiceWrites.isEmpty())
        assertFalse(dialog.isShowing)
    }

    @Test fun anOpenNativeChoiceCannotWriteAfterDisconnection() {
        setControl(api)
        val dialog = openMicrophone()
        api.connected = false
        shadowOf(dialog).clickOnItem(1); idle(1)
        assertTrue(api.micWrites.isEmpty())
        assertFalse(dialog.isShowing)
        assertEquals(ModuleStrings.resolve(host, "setting_session_changed"), ShadowToast.getTextOfLatestToast())
    }

    @Test fun nativeControlEditsStillApplyWithinTheirOriginalSession() {
        setControl(api)
        page.gestureEditors.showStemPressPicker(host, Any(), 1)
        shadowOf(requireNotNull(ShadowAlertDialog.getLatestAlertDialog())).clickOnItem(1); idle(1)
        assertEquals(1, api.stemWrites.size)

        page.gestureEditors.showPressHoldSide(host, Any(), true)
        shadowOf(requireNotNull(ShadowAlertDialog.getLatestAlertDialog())).clickOnItem(1); idle(1)
        assertEquals(listOf(1), api.holdWrites)

        page.gestureEditors.showHoldModesPicker(host, Any())
        requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
            .getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle(1)
        assertEquals(listOf(0x0E), api.maskWrites)
    }

    @Test fun anUnknownAddressCannotOpenANativeControlEditor() {
        api.address = ""
        setControl(api)
        val previous = ShadowAlertDialog.getLatestAlertDialog()
        previous?.dismiss()
        page.audioEditors.showMicModeDialog(host, Any())
        idle(1)
        assertSame("no new editor may replace the last closed dialog", previous, ShadowAlertDialog.getLatestAlertDialog())
        assertFalse(ShadowAlertDialog.getLatestAlertDialog()?.isShowing == true)
        assertTrue(api.micWrites.isEmpty())
    }

    private fun incrementEpoch() { page.controlEpoch++ }

    private fun openRename(): AlertDialog {
        // Rejected writes refresh their page; production requires a live host
        // with the same target and model throughout that refresh.
        val activity = controller.get()
        activity.intent = Intent().putExtra("address", api.address)
        pageField("activeFragmentRef", java.lang.ref.WeakReference(activity))
        pageField("pageModel", api.model)
        setControl(api)
        page.deviceActions.showRenameDialog(host, Any())
        return requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
    }

    private fun renameInput(dialog: AlertDialog) = descendants(dialog.window!!.decorView)
        .filterIsInstance<EditText>().single()

    private fun renameError(dialog: AlertDialog): TextView = descendants(dialog.window!!.decorView)
        .filterIsInstance<TextView>().single { it.tag == "hp_rename_error" }

    private fun openFindConfirmation(): AlertDialog {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
        setControl(api)
        page.deviceActions.showFindAirPods(host)
        shadowOf(requireNotNull(ShadowAlertDialog.getLatestAlertDialog())).clickOnItem(0)
        return requireNotNull(ShadowAlertDialog.getLatestAlertDialog()).also {
            assertTrue(it.isShowing)
            FindAudioReadProbe.reads = 0
        }
    }

    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    private fun openMicrophone(): AlertDialog {
        page.audioEditors.showMicModeDialog(host, Any())
        return requireNotNull(ShadowAlertDialog.getLatestAlertDialog()).also { assertTrue(it.isShowing) }
    }

    private fun openGenericChoice(id: String): AlertDialog {
        page.choiceEditors.showChoiceDialog(host, Any(), CHOICE_UI.single { it.id == id })
        return requireNotNull(ShadowAlertDialog.getLatestAlertDialog()).also { assertTrue(it.isShowing) }
    }

    private fun dialogHasText(dialog: AlertDialog, text: String): Boolean =
        descendants(dialog.window!!.decorView).filterIsInstance<TextView>().any { it.text.toString() == text }

    private fun pageField(name: String, value: Any?) {
        NativeFeaturePageSession::class.java.getDeclaredField(name).apply { isAccessible = true }.set(page, value)
    }
    private fun setControl(value: IAirPodsControl) {
        NativeFeaturePageSession::class.java.getDeclaredField("snapshotSubscription").apply { isAccessible = true }
            .let { (it.get(page) as? NativeUiSnapshotReader.Subscription)?.close() }
        page.control = value
        val reader = ReplaySnapshotReader.create()
        pageField("snapshotSubscription", reader.subscribe(value) {})
        idle(100)
    }

    private fun idle(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)

    private class DelayedServiceContext(base: Context) : ContextWrapper(base) {
        var bindCalls = 0
        var unbindCalls = 0
        private var connection: ServiceConnection? = null
        private var component: ComponentName? = null
        override fun startForegroundService(intent: Intent): ComponentName? = intent.component
        override fun bindService(intent: Intent, conn: ServiceConnection, flags: Int): Boolean {
            bindCalls++
            connection = conn
            component = intent.component
            return true
        }
        override fun unbindService(conn: ServiceConnection) { unbindCalls++ }
        fun deliver(value: IAirPodsControl) = connection?.onServiceConnected(component, value.asBinder())
    }

    private class RecordingControl : IAirPodsControl.Default() {
        var physicalSession = 7L
        var snapshotUnsupported = false
        var snapshotFailure: Throwable? = null
        var unreadEq = false
        var settingFields: Map<String, String> = emptyMap()
        override fun getUiSnapshot(): android.os.Bundle {
            snapshotFailure?.let { throw it }
            if (snapshotUnsupported) throw NativeUiSnapshotTransaction.Unsupported()
            val s = NativeLegacyUiSnapshot.read(this)
            val physical = sharedReadbackFixture(me.hyperpods.bridge.backend.ControlUiSnapshot(physicalSession, s.capturedAtElapsedMs, s.deviceAddress,
                    s.connected, s.linkState, s.textValues + mapOf(
                        "setting_long_press_modes_state" to "confirmed", "setting_long_press_modes_confirmed" to "14"),
                    s.booleanValues, s.intValues, s.toggles, s.choices))
            val fields = if (!unreadEq) physical.textValues else
                physical.textValues.filterKeys { !it.startsWith("setting_eq_") } +
                    listOf("enabled", "low", "mid", "high").associate { "setting_eq_${it}_state" to "unknown" }
            return me.hyperpods.bridge.backend.ControlUiSnapshotCodec.encode(
                physical.copy(textValues = fields + settingFields))
        }
        var mic = -1
        var connected = true
        var address = "00:11:22:33:44:55"
        var model = "A3049"
        var writeResult = 0
        var throwDeviceName = false
        var stemActions = mutableMapOf(0 to 0, 1 to 1, 2 to 2)
        val micWrites = mutableListOf<Int>()
        val renameWrites = mutableListOf<String>()
        val toneWrites = mutableListOf<Int>()
        var reconnectAtToneCommand = false
        private fun enterToneCommand() {
            if (reconnectAtToneCommand) { physicalSession++; reconnectAtToneCommand = false }
        }
        val eqModeWrites = mutableListOf<Boolean>()
        val eqBandWrites = mutableListOf<List<Int>>()
        val eqEdits = mutableListOf<SharedEqEdit>()
        val stemWrites = mutableListOf<Pair<Int, Int>>()
        val holdWrites = mutableListOf<Int>()
        val maskWrites = mutableListOf<Int>()
        val choiceWrites = mutableListOf<Pair<String, Int>>()
        private val binder: IBinder by lazy {
            Binder().apply { attachInterface(this@RecordingControl, "me.hyperpods.bridge.IAirPodsControl") }
        }
        override fun asBinder() = binder
        override fun isConnected() = connected
        override fun getModelNumber() = model
        override fun getConnectedDeviceAddress() = if (connected) address else ""
        override fun getDeviceName(): String {
            if (throwDeviceName) throw RuntimeException("name unavailable")
            return "AirPods Pro 2"
        }
        override fun getStemPressAction(type: Int): Int = stemActions[type] ?: -1
        override fun setDeviceName(name: String): Int {
            renameWrites += name
            return writeResult
        }
        override fun getMicMode() = mic
        override fun getToneVolume() = 20
        override fun setToneVolume(value: Int): Int {
            enterToneCommand()
            toneWrites += value; return writeResult
        }
        override fun isCustomEqEnabled() = true
        override fun getCustomEqLow() = 70
        override fun getCustomEqMid() = 50
        override fun getCustomEqHigh() = 35
        override fun setCustomEqEnabled(enabled: Boolean): Int { eqModeWrites += enabled; return writeResult }
        override fun setExtendedConfigJson(json: String): Int {
            me.hyperpods.bridge.backend.ScopedRenameEdit.decode(json)?.let {
                if (it.address != address || it.sessionId != physicalSession) return -10
                return setDeviceName(it.name)
            }
            val operation = org.json.JSONObject(json)
            if (operation.optString("schema") == "hyperpods.tone.v1") {
                enterToneCommand()
                if (operation.getString("address") != address ||
                    operation.getLong("session") != physicalSession) return -10
                toneWrites += operation.getInt("target")
                return writeResult
            }
            if (operation.optString("schema") == "hyperpods.listening-mask.v1") {
                val edit = (me.hyperpods.bridge.backend.SharedListeningMaskEditCodec.decode(json) as
                    me.hyperpods.bridge.backend.SharedListeningMaskEditCodec.Decoded.Edit).value
                if (edit.address != address || edit.sessionId != physicalSession ||
                    edit.expected != 0x0E) return -10
                maskWrites += edit.target
                return writeResult
            }
            if (operation.optString("schema") == "hyperpods.gesture-set.v1") {
                val edit = (ScopedGestureEditCodec.decode(json) as ScopedGestureEditCodec.Decoded.Edit).value
                if (edit.address != address || edit.sessionId != physicalSession) return -10
                when (edit) {
                    is ScopedGestureEdit.Side -> holdWrites += edit.action
                    is ScopedGestureEdit.Actions -> holdWrites += listOf(edit.left, edit.right)
                    is ScopedGestureEdit.Modes -> maskWrites += edit.mask
                }
                return writeResult
            }
            val edit = (SharedEqEditCodec.decode(json) as SharedEqEditCodec.Decoded.Edit).value
            if (edit.address != address || edit.sessionId != 7L) return -10
            eqEdits += edit
            return writeResult
        }
        override fun setCustomEq(low: Int, mid: Int, high: Int): Int {
            eqBandWrites += listOf(low, mid, high)
            return writeResult
        }
        override fun getToggle(id: String) = id == "allow_off"
        override fun getLongPressNoiseModes() = 0x0E
        override fun setStemPressAction(type: Int, value: Int): Int { stemWrites += type to value; return writeResult }
        override fun setPressHoldLeft(value: Int): Int { holdWrites += value; return writeResult }
        override fun setLongPressNoiseModes(value: Int): Int { maskWrites += value; return writeResult }
        override fun setChoice(id: String, value: Int): Int { choiceWrites += id to value; return writeResult }
        override fun setMicMode(value: Int): Int {
            micWrites += value
            if (writeResult == 0) mic = value
            return writeResult
        }
    }
}
