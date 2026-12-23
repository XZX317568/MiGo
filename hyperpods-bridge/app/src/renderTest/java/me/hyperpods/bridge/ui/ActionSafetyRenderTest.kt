package me.hyperpods.bridge.ui

import android.Manifest
import android.app.Application
import android.app.Dialog
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.TextView
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.R
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.protocol.UiSessionRegistry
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAudioManager
import org.robolectric.shadows.ShadowToast

/** Counts entry to the real player's route lookup; no output device or audio track is supplied. */
@Implements(AudioManager::class)
class FindAudioReadProbe : ShadowAudioManager() {
    @Implementation override fun getDevices(flags: Int): Array<AudioDeviceInfo> {
        reads++
        return super.getDevices(flags)
    }
    companion object { var reads = 0 }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE,
    application = Application::class, shadows = [FindAudioReadProbe::class])
@LooperMode(LooperMode.Mode.PAUSED)
class ActionSafetyRenderTest {
    private lateinit var controller: ActivityController<UiStatePolishRenderTest.PolishActivity>
    private val device = UiStatePolishRenderTest.PolishControl()
    private lateinit var originalClock: () -> Long

    @Before fun setUp() {
        originalClock = HpControlBus.monotonicMs
        HpControlBus.monotonicMs = { SystemClock.elapsedRealtime() }
        HpControlBus.attach(null)
        UiSessionRegistry.resetForTest()
        DailyReadiness.invalidate()
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("hyperpods_settings", 0).edit()
            .putInt(OnboardingProgress.KEY, OnboardingProgress.COMPLETE).commit()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.POST_NOTIFICATIONS)
        ShadowToast.reset()
    }

    @After fun tearDown() {
        if (::controller.isInitialized) controller.close()
        AudioPlayer.stopAll()
        HpControlBus.attach(null)
        HpControlBus.monotonicMs = originalClock
        UiSessionRegistry.resetForTest()
        DailyReadiness.invalidate()
        UiStatePolishRenderTest.PolishActivity.pending = null
    }

    @Test fun anExistingNameOver32CharactersIsNotSubmittableFromEitherDoneButton() {
        device.name = "A".repeat(33)
        val activity = launch()
        val input = rename(activity)
        assertEquals(device.name, input.text.toString())
        assertFalse(activity.findViewById<View>(R.id.btnNavAction).isEnabled)
        input.onEditorAction(EditorInfo.IME_ACTION_DONE)
        assertEquals(0, device.renameWrites)
        assertEquals(activity.getString(R.string.inject_rename_too_long), input.error.toString())
    }

    @Test fun aNameOver64Utf8BytesExplainsTheLimitWithoutCallingTheService() {
        val activity = launch()
        val input = rename(activity)
        input.setText("耳".repeat(22))
        assertFalse(activity.findViewById<View>(R.id.btnNavAction).isEnabled)
        input.onEditorAction(EditorInfo.IME_ACTION_DONE)
        assertEquals(0, device.renameWrites)
        assertEquals(activity.getString(R.string.inject_rename_too_long), input.error.toString())
        assertTrue(input.hasFocus())
    }

    @Test fun pastingAValidTrimmedUnicodeNameKeepsEveryCharacter() {
        val name = "书房".repeat(4) + "🎧" + "A".repeat(22)
        assertEquals(32, name.length)
        assertTrue(name.toByteArray(Charsets.UTF_8).size <= 64)
        val activity = launch()
        val input = rename(activity)
        input.text.replace(0, input.length(), " $name ")
        assertEquals(" $name ", input.text.toString())
        assertTrue(activity.findViewById<View>(R.id.btnNavAction).isEnabled)
        input.onEditorAction(EditorInfo.IME_ACTION_DONE)
        assertEquals(1, device.renameWrites)
        assertEquals(name, device.name)
    }

    @Test fun pastingAnOverLimitNameKeepsTheDraftAndNeverWritesATruncatedName() {
        val name = "书房🎧" + "A".repeat(32)
        val activity = launch()
        val input = rename(activity)
        input.text.replace(0, input.length(), name)
        assertEquals(name, input.text.toString())
        assertFalse(activity.findViewById<View>(R.id.btnNavAction).isEnabled)
        input.onEditorAction(EditorInfo.IME_ACTION_DONE)
        assertEquals(0, device.renameWrites)
        assertEquals(activity.getString(R.string.inject_rename_too_long), input.error.toString())
    }

    @Test fun theSameTrimmedLengthIsUsedForTheButtonAndTheActualRename() {
        device.name = " " + "A".repeat(32) + " "
        val activity = launch()
        val input = rename(activity)
        assertTrue(activity.findViewById<View>(R.id.btnNavAction).isEnabled)
        input.onEditorAction(EditorInfo.IME_ACTION_DONE)
        assertEquals(1, device.renameWrites)
        assertEquals("A".repeat(32), device.name)
    }

    @Test fun aRejectedRenameKeepsTheDraftAndCanBeRetried() {
        device.renameResult = -5
        val activity = launch()
        val input = rename(activity)
        input.setText("书房")
        input.onEditorAction(EditorInfo.IME_ACTION_DONE); settle()
        assertSame(input, descendants(livePage(activity)).filterIsInstance<EditText>().single())
        assertEquals("书房", input.text.toString())
        assertEquals(activity.getString(R.string.toast_set_failed, -5), ShadowToast.getTextOfLatestToast())
        device.renameResult = 0
        input.onEditorAction(EditorInfo.IME_ACTION_DONE); settle()
        assertEquals("书房", device.name)
        assertEquals(2, device.renameWrites)
    }

    @Test fun aRenameDraftCannotBeAppliedToAnotherConnectedDeviceWithoutAStatePush() {
        val activity = launch()
        val input = rename(activity)
        input.setText("书房")
        device.address = "00:00:00:00:00:02"
        input.onEditorAction(EditorInfo.IME_ACTION_DONE)
        assertEquals(0, device.renameWrites)
        assertEquals("书房", input.text.toString())
        assertEquals(activity.getString(R.string.rename_target_changed), input.error.toString())
        assertSame(input, descendants(livePage(activity)).filterIsInstance<EditText>().single())
    }

    @Test fun aRenameDraftCannotFollowAnotherDeviceDuringHandshake() {
        val activity = launch()
        val input = rename(activity)
        input.setText("书房")
        device.address = "00:00:00:00:00:02"
        device.physicalSession++
        device.connected = false // Public readiness is false, but the snapshot already identifies B.
        val original = device.name
        input.onEditorAction(EditorInfo.IME_ACTION_DONE); settle()
        device.connected = true; device.publishState(); settle()
        assertEquals(0, device.renameWrites)
        assertEquals(original, device.name)
        assertSame(input, descendants(livePage(activity)).filterIsInstance<EditText>().single())
        assertEquals("书房", input.text.toString())
    }

    @Test fun aRestoredRenameDraftKeepsItsOriginalDeviceTarget() {
        val activity = launch()
        rename(activity).setText("书房")
        device.address = "00:00:00:00:00:02"
        controller.recreate(); settle()
        val restored = controller.get()
        val input = descendants(livePage(restored)).filterIsInstance<EditText>().single()
        assertEquals("书房", input.text.toString())
        input.onEditorAction(EditorInfo.IME_ACTION_DONE)
        assertEquals(0, device.renameWrites)
        assertEquals(restored.getString(R.string.rename_target_changed), input.error.toString())
    }

    @Test fun aRenameDraftCannotFollowAReplacementBindingForAnotherDevice() {
        val activity = launch()
        val input = rename(activity)
        input.setText("书房")
        val replacement = UiStatePolishRenderTest.PolishControl().apply { address = "00:00:00:00:00:02" }
        MainActivity::class.java.getDeclaredField("control").apply { isAccessible = true }.set(activity, replacement)
        HpControlBus.attach(replacement)
        input.onEditorAction(EditorInfo.IME_ACTION_DONE)
        assertEquals(0, device.renameWrites)
        assertEquals(0, replacement.renameWrites)
        assertEquals("书房", input.text.toString())
    }

    @Test fun aRenameDraftStillSavesLocallyAfterDisconnection() {
        val activity = launch()
        val input = rename(activity)
        input.setText("书房")
        device.connected = false; device.publishState(); settle()
        input.onEditorAction(EditorInfo.IME_ACTION_DONE); settle()
        assertEquals(1, device.renameWrites)
        assertEquals("书房", device.name)
    }

    @Test fun aRenameDraftStillAppliesToTheSameAddressAfterReconnection() {
        val activity = launch()
        val input = rename(activity)
        input.setText("书房")
        device.connected = false; device.publishState(); settle()
        device.physicalSession++
        device.connected = true; device.publishState(); settle()
        input.onEditorAction(EditorInfo.IME_ACTION_DONE); settle()
        assertEquals(1, device.renameWrites)
        assertEquals("书房", device.name)
    }

    @Test fun reopeningRenameCapturesTheNewDeviceInsteadOfTheAbandonedDraftsTarget() {
        val activity = launch()
        rename(activity).setText("书房")
        activity.onBackPressedDispatcher.onBackPressed(); settle()
        device.address = "00:00:00:00:00:02"
        val newInput = rename(activity)
        newInput.setText("客厅")
        newInput.onEditorAction(EditorInfo.IME_ACTION_DONE); settle()
        assertEquals(1, device.renameWrites)
        assertEquals("客厅", device.name)
    }

    @Test fun anOfflineRenameEntryKeepsItsExistingLocalSaveContract() {
        device.connected = false
        val activity = launch()
        val input = rename(activity)
        input.setText("书房")
        input.onEditorAction(EditorInfo.IME_ACTION_DONE); settle()
        assertEquals(1, device.renameWrites)
    }

    @Test fun findConfirmationDoesNotFollowAnotherConnectedDevice() {
        val activity = launch()
        val dialog = openFind(activity)
        device.address = "00:00:00:00:00:02"
        device.publishState(); settle()
        play(dialog, activity)
        assertEquals("换耳机后不能进入播放器查询新路由", 0, FindAudioReadProbe.reads)
        assertFalse(AudioPlayer.isPlaying)
        assertFalse(dialog.isShowing)
    }

    @Test fun findConfirmationDoesNotFollowAReplacementServiceBinding() {
        val activity = launch()
        val dialog = openFind(activity)
        val replacement = UiStatePolishRenderTest.PolishControl()
        MainActivity::class.java.getDeclaredField("control").apply { isAccessible = true }.set(activity, replacement)
        HpControlBus.attach(replacement)
        play(dialog, activity)
        assertEquals("同地址但绑定已替换也不能补执行旧确认", 0, FindAudioReadProbe.reads)
    }

    @Test fun reconnectingTheSameAddressDoesNotReviveAnEarlierConfirmation() {
        val activity = launch()
        val dialog = openFind(activity)
        device.connected = false; device.publishState(); settle()
        device.connected = true; device.publishState(); settle()
        play(dialog, activity)
        assertEquals("同地址重连也是新会话，需重新确认", 0, FindAudioReadProbe.reads)
        assertFalse(AudioPlayer.isPlaying)
    }

    @Test fun findConfirmationCannotAdoptAReplacementPhysicalSessionBeforeItsBroadcastArrives() {
        val activity = launch()
        val dialog = openFind(activity)
        device.physicalSession++
        play(dialog, activity)
        assertEquals("旧确认须在读取当前物理会话时拒绝，不能进入播放器", 0, FindAudioReadProbe.reads)
        assertFalse(AudioPlayer.isPlaying)
    }

    @Test fun peerCallPreventsFindStartAndEndsRouteWaitBeforeAnyRenewal() {
        val activity = launch()
        device.grantFindRoute = true
        val first = openFind(activity)
        device.settingOverrides = mapOf("peer_occupancy" to "remote_call")
        play(first, activity)
        assertEquals(0, FindAudioReadProbe.reads)
        assertTrue(device.routeActions.isEmpty())
        device.settingOverrides = mapOf("peer_occupancy" to "remote_media")
        play(openFind(activity), activity)
        assertEquals("ACQUIRE", device.routeActions.first().name)
        val beforeCall = device.routeActions.size
        device.settingOverrides = mapOf("peer_occupancy" to "remote_call")
        settle()
        assertEquals(listOf("RELEASE"), device.routeActions.drop(beforeCall).map { it.name })
        assertFalse(AudioPlayer.isPlaying)
    }

    @Test fun confirmingTheSameDeviceStillAttemptsTheProtectedAudioRoute() {
        val activity = launch()
        val dialog = openFind(activity)
        play(dialog, activity)
        assertEquals(1, FindAudioReadProbe.reads)
        assertFalse("夹具没有音频设备，不会实际发声", AudioPlayer.isPlaying)
        assertEquals(activity.getString(R.string.toast_find_unavailable), ShadowToast.getTextOfLatestToast())
    }

    @Test fun aCapturedPhysicalFindScopeCannotFallBackWhenItsSnapshotDisappears() {
        val activity = launch()
        var readable = true
        installSnapshotProxy(activity) { if (readable) device.getUiSnapshot() else null }
        val dialog = openFind(activity)
        readable = false
        play(dialog, activity)
        assertEquals(0, FindAudioReadProbe.reads)
        assertFalse(AudioPlayer.isPlaying)
    }

    @Test fun aLegacyServiceWithoutSnapshotsKeepsItsConfirmedFindRoute() {
        val activity = launch()
        installSnapshotProxy(activity) { null }
        val dialog = openFind(activity)
        play(dialog, activity)
        assertEquals("legacy service retains its Binder/address/UI-session contract", 1, FindAudioReadProbe.reads)
        assertFalse(AudioPlayer.isPlaying)
    }

    @Test fun aModernSnapshotFailureCannotOpenAnUnscopedFindConfirmation() {
        val activity = launch()
        installSnapshotProxy(activity) { throw android.os.RemoteException("read failed") }
        activity.openPage("find"); settle()
        activity.findViewById<View>(R.id.rowFindLeft).performClick()
        val dialog = MainActivity::class.java.getDeclaredField("confirmFindDialog")
            .apply { isAccessible = true }.get(activity) as? Dialog
        assertFalse("a failed modern snapshot read must not become legacy authorization", dialog?.isShowing == true)
    }

    @Test fun disconnectingOrLeavingTheFindPageNeverStartsAudio() {
        val activity = launch()
        val dialog = openFind(activity)
        device.connected = false
        device.publishState(); settle()
        play(dialog, activity)
        assertEquals(0, FindAudioReadProbe.reads)
        device.connected = true; device.publishState(); settle()
        val second = openFind(activity)
        activity.openPage("more"); settle()
        assertFalse(second.isShowing)
        assertEquals(0, FindAudioReadProbe.reads)
    }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h800dp-mdpi")
    fun languageChangeRestoresTheCurrentChoiceTitleWithoutAWrite() {
        val before = launch()
        before.openPage("sounds"); settle()
        val source = descendants(livePage(before)).filterIsInstance<IosRow>()
            .single { it.choiceKey() == "mic_mode" }
        before.openChoicePage(source); settle()
        val oldTitle = before.findViewById<TextView>(R.id.tvNavTitle).text.toString()
        controller.configurationChange(android.content.res.Configuration(before.resources.configuration).apply {
            setLocale(java.util.Locale.US)
        })
        settle()
        val after = controller.get()
        assertNotSame(before, after)
        assertNotEquals(oldTitle, after.getString(R.string.row_mic))
        assertEquals(after.getString(R.string.row_mic),
            after.findViewById<TextView>(R.id.tvNavTitle).text.toString())
        assertTrue(device.choiceWrites.isEmpty())
    }

    @Test fun recreationDismissesFindConfirmationWithoutStartingAudio() {
        val before = launch()
        val dialog = openFind(before)
        controller.recreate()
        settle()
        assertFalse(dialog.isShowing)
        assertEquals(0, FindAudioReadProbe.reads)
        assertFalse(AudioPlayer.isPlaying)
        assertNull(MainActivity::class.java.getDeclaredField("confirmFindDialog")
            .apply { isAccessible = true }.get(controller.get()))
    }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h800dp-mdpi")
    fun languageChangeRestoresTheCurrentPressHoldTitleWithoutAWrite() {
        val before = launch()
        before.openPage("gestures"); settle()
        val source = descendants(livePage(before)).filterIsInstance<IosRow>()
            .single { it.choiceKey() == "press_hold_left" }
        before.openPressHoldPage(source); settle()
        val oldTitle = before.findViewById<TextView>(R.id.tvNavTitle).text.toString()
        controller.configurationChange(android.content.res.Configuration(before.resources.configuration).apply {
            setLocale(java.util.Locale.US)
        })
        settle()
        val after = controller.get()
        assertNotSame(before, after)
        assertNotEquals(oldTitle, after.getString(R.string.row_side_left))
        assertEquals(after.getString(R.string.row_side_left),
            after.findViewById<TextView>(R.id.tvNavTitle).text.toString())
        assertTrue(device.choiceWrites.isEmpty())
    }

    private fun launch(): MainActivity {
        UiStatePolishRenderTest.PolishActivity.pending = device
        controller = Robolectric.buildActivity(UiStatePolishRenderTest.PolishActivity::class.java,
            Intent(RuntimeEnvironment.getApplication(), UiStatePolishRenderTest.PolishActivity::class.java))
        return controller.setup().get()
    }
    private fun installSnapshotProxy(activity: MainActivity, snapshot: () -> android.os.Bundle?) {
        val proxy = object : IAirPodsControl by device {
            override fun getUiSnapshot(): android.os.Bundle? = snapshot()
        }
        MainActivity::class.java.getDeclaredField("control").apply { isAccessible = true }.set(activity, proxy)
        HpControlBus.attach(proxy)
    }
    private fun rename(activity: MainActivity): EditText {
        activity.openPage("device"); settle()
        activity.openRenamePage(activity.findViewById(R.id.rowName)); settle()
        return descendants(livePage(activity)).filterIsInstance<EditText>().single()
    }
    private fun openFind(activity: MainActivity): Dialog {
        activity.openPage("find"); settle()
        activity.findViewById<View>(R.id.rowFindLeft).performClick()
        val dialog = MainActivity::class.java.getDeclaredField("confirmFindDialog")
            .apply { isAccessible = true }.get(activity) as Dialog
        assertTrue(dialog.isShowing)
        FindAudioReadProbe.reads = 0
        return dialog
    }
    private fun play(dialog: Dialog, activity: MainActivity) {
        descendants(dialog.window!!.decorView).filterIsInstance<TextView>()
            .single { it.text.toString() == activity.getString(R.string.btn_find_play) }.performClick()
        shadowOf(Looper.getMainLooper()).idle()
    }
    private fun livePage(activity: MainActivity) = activity.findViewById<ViewGroup>(R.id.pageContainer).getChildAt(0)
    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
}
