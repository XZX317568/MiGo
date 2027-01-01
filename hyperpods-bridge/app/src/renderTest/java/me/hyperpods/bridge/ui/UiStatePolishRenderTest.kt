package me.hyperpods.bridge.ui

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.PopupWindow
import android.widget.SeekBar
import android.widget.TextView
import java.io.File
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.IAirPodsCallback
import me.hyperpods.bridge.R
import me.hyperpods.bridge.protocol.UiSessionRegistry
import me.hyperpods.bridge.service.CaseBatteryAlertPreferences
import me.hyperpods.bridge.service.EnhancementAccess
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

internal fun awaitSwitchWriter() {
    val writer = HpControlBus::class.java.getDeclaredField("switchWriter").apply { isAccessible = true }
        .get(HpControlBus) as java.util.concurrent.ExecutorService
    writer.submit {}.get(5, TimeUnit.SECONDS)
}

/** Real App views with only the device transport replaced. Opt in with -PhpUiRender. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "zh-rCN-w400dp-h800dp-mdpi",
    application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class UiStatePolishRenderTest {
    private val controllers = mutableListOf<ActivityController<PolishActivity>>()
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
    }

    @After fun tearDown() {
        controllers.asReversed().forEach { it.close() }
        HpControlBus.attach(null)
        HpControlBus.monotonicMs = originalClock
        UiSessionRegistry.resetForTest()
        DailyReadiness.invalidate()
        RuntimeEnvironment.setFontScale(1f)
        PolishActivity.pending = null
    }

    @Test fun staleRenderedSwitchRequiresAnotherTapAfterTargetChange() {
        val device = PolishControl()
        val activity = launch(device)
        activity.openPage("sounds"); settle()
        val sw = descendants(volumeRow(activity)).filterIsInstance<IosSwitch>().single()
        device.address = "02:11:22:33:44:62"
        device.physicalSession++
        HpControlBus.notifyChangedSoon()
        sw.performClick()
        awaitSwitchWriter()
        assertEquals(0, device.volumeWrites)
        assertFalse(sw.isChecked)
        settle()
        sw.performClick()
        awaitSwitchWriter(); settle()
        assertEquals(1, device.volumeWrites)
        assertTrue(device.volume)
    }

    @Test fun detachedSwitchKeepsLastChoiceOnlyForOriginalSession() {
        for (replace in listOf(false, true)) {
            val device = PolishControl()
            val activity = launch(device)
            activity.openPage("sounds"); settle()
            val row = volumeRow(activity)
            val sw = descendants(row).filterIsInstance<IosSwitch>().single()
            val started = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            device.slowWrite = {
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                if (replace) -10 else device.setAdaptiveVolumeEnabled(true)
            }
            try {
                sw.performClick()
                assertTrue(started.await(2, TimeUnit.SECONDS))
                device.slowWrite = null
                sw.performClick()
                (row.parent as android.view.ViewGroup).removeView(row)
                HpControlBus.attach(null)
                if (replace) { device.address = "02:11:22:33:44:62"; device.physicalSession++ }
            } finally { release.countDown() }
            awaitSwitchWriter(); settle()
            assertFalse(sw.isAttachedToWindow)
            assertEquals(if (replace) 0 else 2, device.volumeWrites)
            assertFalse(device.volume)
            assertFalse(sw.isChecked)
        }
    }

    @Test fun slowSwitchReturnsImmediatelyAndIgnoresStaleReplies() {
        val device = PolishControl()
        val activity = launch(device)
        activity.openPage("sounds"); settle()
        val row = volumeRow(activity)
        val sw = descendants(row).filterIsInstance<IosSwitch>().single()
        for (reconnect in listOf(false, true)) {
            val started = java.util.concurrent.CountDownLatch(1)
            val unblock = java.util.concurrent.CountDownLatch(1)
            val caller = Thread.currentThread()
            var worker: Thread? = null
            device.slowWrite = {
                worker = Thread.currentThread()
                started.countDown()
                unblock.await(5, TimeUnit.SECONDS)
                -1
            }
            try {
                val start = System.nanoTime()
                sw.performClick()
                assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(1))
                assertTrue(started.await(2, TimeUnit.SECONDS))
                assertNotSame(caller, worker)
                assertTrue(sw.isChecked)
                device.slowWrite = null
                if (reconnect) {
                    device.physicalSession++
                    device.volume = true
                    device.publishState(); settle()
                } else {
                    sw.performClick()
                    assertFalse(sw.isChecked)
                }
            } finally { unblock.countDown() }
            awaitSwitchWriter(); settle()
            assertEquals(reconnect, sw.isChecked)
            assertEquals(1, device.volumeWrites)
            assertNotEquals(activity.getString(R.string.toast_set_failed, -1),
                org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
        }
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-notnight-mdpi")
    fun unreadControlsFitNarrowLargeText() {
        RuntimeEnvironment.setFontScale(1.8f)
        val activity = launch(PolishControl().apply { failVolumeRead = true })
        activity.openPage("sounds"); settle(); layout(activity, 320, 640)
        capture(activity, "switch-unread-narrow-large", 320, 640)
        val row = volumeRow(activity)
        val toggle = descendants(row).filterIsInstance<IosSwitch>().single()
        for (label in descendants(row).filterIsInstance<TextView>().filter { it.isShown }) {
            assertTrue(label.layout.height <= label.height)
            assertEquals(0, label.layout.getEllipsisCount(label.lineCount - 1))
            assertTrue((label.parent as View).right <= toggle.left)
        }
    }

    @Test fun editorDefaultIsNotAReportedStrength() {
        val device = PolishControl().apply { settingOverrides = mapOf("setting_adaptive_strength_state" to "unknown") }
        launch(device); settle()
        val initial = HpControlBus.displayedAdaptiveStrength()
        assertEquals(50, initial.value)
        assertNull(initial.reported)
        assertEquals(AdaptiveStrengthFeedback.Phase.EDITOR, initial.phase)
        device.settingOverrides = mapOf("setting_adaptive_strength_state" to "confirmed",
            "setting_adaptive_strength_confirmed" to "50")
        device.publishState(); settle()
        assertEquals(AdaptiveStrengthFeedback.Phase.REPORTED, HpControlBus.displayedAdaptiveStrength().phase)
    }

    @Test fun requestedSwitchShowsSentUntilCurrentSessionReadback() {
        val device = PolishControl().apply {
            settingOverrides = mapOf("setting_adaptive_volume_state" to "requested",
                "setting_adaptive_volume_target" to "true")
        }
        val activity = launch(device)
        activity.openPage("sounds"); settle(); layout(activity, 400, 800)
        val row = volumeRow(activity)
        val sent = activity.getString(activity.resources.getIdentifier("setting_value_sent", "string", activity.packageName))
        assertFalse(descendants(row).filterIsInstance<TextView>().any { it.text.toString().contains(sent) })
        capture(activity, "switch-requested-light", 400, 800)
        device.volume = true; device.settingOverrides = emptyMap()
        device.publishState(); settle()
        assertFalse(descendants(row).filterIsInstance<TextView>().any { it.text.toString().contains(sent) })
    }

    @Test fun physicalReconnectKeepsSwitchVisibleAndInteractive() {
        val device = PolishControl()
        val activity = launch(device)
        activity.openPage("sounds"); settle()
        device.physicalSession++
        device.failVolumeRead = true
        device.publishState(); settle()
        val row = volumeRow(activity)
        assertTrue(row.isEnabled)
        assertTrue(descendants(row).filterIsInstance<IosSwitch>().single().isShown)
    }

    @Test fun disabledEqualizerCannotBeEditedWithTheKeyboard() {
        val graph = IosEqGraph(RuntimeEnvironment.getApplication())
        graph.setBands(40, 50, 60)
        var commits = 0
        graph.onBandCommitted = { _, _, _ -> commits++ }
        graph.graphEnabled = false
        val before = graph.contentDescription.toString()
        graph.onKeyDown(KeyEvent.KEYCODE_DPAD_UP, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP))
        assertEquals("灰色曲线不能通过键盘改写", 0, commits)
        assertEquals("禁用输入也不能偷偷改变界面值", before, graph.contentDescription.toString())
        graph.graphEnabled = true
        graph.onKeyDown(KeyEvent.KEYCODE_DPAD_UP, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP))
        assertEquals("正常的键盘调整仍然可用", 1, commits)
    }

    @Test fun unreadEqualizerDoesNotAnnounceOrShowGuessedValues() {
        val device = PolishControl().apply { failEqReads = true }
        val activity = launch(device)
        activity.openPage("eq"); settle(); layout(activity, 400, 800)
        capture(activity, "eq-unread-light", 400, 800)
        val graph = activity.findViewById<IosEqGraph>(R.id.eqGraph)
        val unread = activity.getString(R.string.device_info_unread)
        assertTrue("未知曲线应明确说未读取，而不是50/50/50", graph.contentDescription.toString().contains(unread))
        assertFalse(graph.graphEnabled)
        assertFalse(activity.findViewById<IosOptionRow>(R.id.eqOptRecommended).isSelected)
        assertFalse(activity.findViewById<IosOptionRow>(R.id.eqOptCustom).isSelected)
        device.failEqReads = false
        device.publishState(); settle()
        assertTrue("回读恢复后正常显示自定义曲线", graph.graphEnabled)
        assertTrue(graph.contentDescription.toString().contains("70"))
        assertTrue(activity.findViewById<IosOptionRow>(R.id.eqOptCustom).isSelected)
    }

    @Test fun unreadEqBlocksPartialEditsButAllowsOneExplicitScopedReset() {
        val device = PolishControl().apply {
            physicalSession = 17L
            failEqReads = true
            settingOverrides = listOf("eq_enabled", "eq_low", "eq_mid", "eq_high")
                .associate { "setting_${it}_state" to "unknown" }
        }
        val activity = launch(device)
        activity.openPage("eq"); settle(); layout(activity, 400, 800)
        capture(activity, "eq-unread-draft", 400, 800)
        val graph = activity.findViewById<IosEqGraph>(R.id.eqGraph)
        val recommended = activity.findViewById<IosOptionRow>(R.id.eqOptRecommended)
        val custom = activity.findViewById<IosOptionRow>(R.id.eqOptCustom)
        fun assertUnavailable(message: Int) {
            assertNull(HpControlBus.eqSnapshot())
            assertEquals(activity.getString(message), graph.contentDescription.toString())
            assertFalse(graph.graphEnabled)
            for (option in listOf(recommended, custom)) {
                assertFalse(option.isSelected)
                assertFalse(option.isEnabled)
            }
        }

        assertUnavailable(R.string.device_info_unread)
        recommended.performClick()
        custom.performClick()
        graph.onKeyDown(KeyEvent.KEYCODE_DPAD_UP, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP))
        settle()
        assertEquals(0, device.eqWrites)
        assertTrue(device.eqEdits.isEmpty())
        assertTrue(device.eqBandWrites.isEmpty())

        descendants(livePage(activity)).filterIsInstance<IosRow>()
            .single { it.rowFeatureName() == "eq_reset" }.performClick()
        settle()
        val reset = me.hyperpods.bridge.backend.SharedEqValue.RECOMMENDED
        assertEquals(listOf(me.hyperpods.bridge.backend.SharedEqEdit(
            device.address, device.physicalSession, reset, reset)), device.eqEdits)
        assertEquals("No separate mode write", 1, device.eqWrites)
        assertTrue(device.eqBandWrites.isEmpty())
        device.publishState(); settle()
        assertUnavailable(R.string.setting_value_sent)

        device.failEqReads = false
        device.acceptEqReadback(); device.publishState(); settle()
        assertEquals(reset, HpControlBus.eqSnapshot()?.value)
        assertTrue(recommended.isSelected)
        assertFalse(custom.isSelected)
        assertEquals(1, device.eqWrites)
        assertTrue(device.eqBandWrites.isEmpty())
    }

    @Test fun disconnectedEqualizerOptionsCannotPretendToBeUsable() {
        val device = PolishControl()
        val activity = launch(device)
        activity.openPage("eq"); settle()
        device.connected = false
        device.publishState(); settle(); layout(activity, 400, 800)
        capture(activity, "eq-disconnected-light", 400, 800)
        val custom = activity.findViewById<IosOptionRow>(R.id.eqOptCustom)
        val recommended = activity.findViewById<IosOptionRow>(R.id.eqOptRecommended)
        assertFalse("断连时单选项与曲线一起禁用", custom.isEnabled)
        assertFalse(recommended.isEnabled)
        custom.performClick()
        assertEquals(0, device.eqWrites)
        device.connected = true
        device.publishState(); settle()
        assertTrue("重新连接后不必退页重进", custom.isEnabled)
        recommended.performClick()
        assertEquals(1, device.eqWrites)
    }

    @Test fun equalizerResetUsesOneRequestAndChecksSelectionOnlyAfterReadback() {
        val device = PolishControl()
        val activity = launch(device)
        activity.openPage("eq"); settle(); layout(activity, 400, 800)
        descendants(livePage(activity)).filterIsInstance<IosRow>()
            .single { it.rowFeatureName() == "eq_reset" }.performClick()
        settle()
        assertEquals(1, device.eqEdits.size)
        val edit = device.eqEdits.single()
        assertEquals(me.hyperpods.bridge.backend.SharedEqValue(true, 70, 50, 35), edit.expected)
        assertEquals(me.hyperpods.bridge.backend.SharedEqValue.RECOMMENDED, edit.target)
        assertEquals(device.address, edit.address); assertEquals(device.physicalSession, edit.sessionId)
        assertTrue("Atomic reset must not call either partial setter", device.eqBandWrites.isEmpty())
        assertNull("sent bands are not a new edit baseline", HpControlBus.eqSnapshot())
        assertFalse(activity.findViewById<IosEqGraph>(R.id.eqGraph).graphEnabled)
        assertFalse(activity.findViewById<IosOptionRow>(R.id.eqOptRecommended).isSelected)
        device.acceptEqReadback(); device.publishState(); settle()
        assertEquals(me.hyperpods.bridge.backend.SharedEqValue.RECOMMENDED, HpControlBus.eqSnapshot()?.value)
        assertTrue(activity.findViewById<IosOptionRow>(R.id.eqOptRecommended).isSelected)
    }

    @Test fun swipeIntervalRequiresASettledTypedDependencyForDisplayAndWrite() {
        val device = PolishControl()
        val activity = launch(device)
        activity.openPage("gestures"); settle(); layout(activity, 400, 800)
        val interval = descendants(livePage(activity)).filterIsInstance<IosRow>()
            .single { it.choiceKey() == "volume_swipe_interval" }
        fun report(state: String, confirmed: Boolean?, target: Boolean? = null) {
            device.settingOverrides = buildMap {
                put("setting_volume_swipe_state", state)
                confirmed?.let { put("setting_volume_swipe_confirmed", it.toString()) }
                target?.let { put("setting_volume_swipe_target", it.toString()) }
            }
            device.publishState(); settle()
        }
        fun blocked() {
            val before = device.choiceWrites.size
            assertFalse(interval.isEnabled)
            assertFalse(interval.isChoiceAvailable())
            assertFalse(interval.applyChoice(1))
            assertEquals(before, device.choiceWrites.size)
        }
        report("unknown", null); blocked()
        report("confirmed", false); blocked()
        report("requested", false, true); blocked()
        report("confirmed", true)
        assertTrue("已确认开启轻扫后，间隔行应能操作", interval.isEnabled)
        assertTrue(interval.isChoiceAvailable())
        assertTrue(interval.applyChoice(1))
        assertEquals(listOf("volume_swipe_interval" to 1), device.choiceWrites)
        report("requested", true, false); blocked()
        report("failed", true)
        assertTrue("失败后恢复已确认的依赖值", interval.isEnabled)
        device.connected = false; device.publishState(); settle(); blocked()
    }

    @Test fun anUnreadSwitchDoesNotSendAGuessedOppositeValue() {
        val device = PolishControl().apply { failVolumeRead = true }
        val activity = launch(device)
        activity.openPage("sounds"); settle(); layout(activity, 400, 800)
        val row = volumeRow(activity)
        capture(activity, "switch-unread-light", 400, 800)
        val sw = descendants(row).filterIsInstance<IosSwitch>().single()
        assertTrue("未回读时仍保持真实开关可见", sw.isShown)
        assertTrue(row.isEnabled)
        val node = row.createAccessibilityNodeInfo()
        assertTrue("开关保持可勾选形态", node.isCheckable)
        assertEquals(activity.getString(R.string.device_info_unread), node.stateDescription)
        assertTrue(descendants(row).filterIsInstance<TextView>().any { it.text == node.stateDescription })
        assertEquals("android.widget.Switch", node.className.toString())
        assertTrue(node.isClickable)
        device.failVolumeRead = false
        device.publishState(); settle()
        assertEquals(activity.getString(R.string.a11y_switch_off),
            row.createAccessibilityNodeInfo().stateDescription.toString())
        assertTrue(row.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, null))
        awaitSwitchWriter(); settle()
        assertEquals("回读恢复后读屏点击只写一次", 1, device.volumeWrites)
        assertTrue(device.volume)
        val confirmed = row.createAccessibilityNodeInfo()
        assertTrue(confirmed.isCheckable)
        assertTrue(confirmed.isChecked)
        assertEquals(activity.getString(R.string.a11y_switch_on), confirmed.stateDescription.toString())
        row.isEnabled = false
        assertFalse(row.createAccessibilityNodeInfo().isClickable)
        assertFalse(row.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, null))
        assertEquals(1, device.volumeWrites)
    }

    @Test fun popupRowUsesOnePreferenceAndCannotPersistEnableWhileEnhancementsArePaused() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("hyperpods_session", 0)
        val canonical = me.hyperpods.bridge.service.LidPopupPreferences.FEATURE_ID
        val legacy = me.hyperpods.bridge.service.LidPopupPreferences.LEGACY_FEATURE_ID
        val island = me.hyperpods.bridge.service.LidIslandPreferences.FEATURE_ID
        val pausedKey = me.hyperpods.bridge.ModuleContract.ENHANCEMENTS_PAUSED_KEY
        val previousPreferences = listOf(canonical, legacy, island, pausedKey).associateWith { prefs.all[it] }
        val provider = me.hyperpods.bridge.service.VendorPrefProvider().apply {
            attachInfo(app, android.content.pm.ProviderInfo().apply {
                authority = me.hyperpods.bridge.ModuleContract.VENDOR_AUTHORITY
            })
        }
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(
            me.hyperpods.bridge.ModuleContract.VENDOR_AUTHORITY, provider)
        fun read(key: String): Boolean = app.contentResolver.query(android.net.Uri.parse(
            "content://${me.hyperpods.bridge.ModuleContract.VENDOR_AUTHORITY}/$key"),
            null, null, null, null)!!.use { assertTrue(it.moveToFirst()); it.getString(0).toBoolean() }
        fun allowed(overlay: Boolean = true, lit: Boolean = true, locked: Boolean = false) =
            me.hyperpods.bridge.protocol.CustomLidPopupPolicy.shouldShow(read(canonical), overlay, lit, locked,
                10_000L, 0L)
        try {
            prefs.edit().remove(canonical).remove(legacy).putBoolean(island, false).putBoolean(pausedKey, true).commit()
            assertFalse(EnhancementAccess.active(app))
            val activity = launch(PolishControl())
            activity.openPage("presentation"); settle()
            val popupRow = descendants(livePage(activity)).filterIsInstance<IosRow>()
                .single { it.rowFeatureName() == canonical }
            val islandRow = descendants(livePage(activity)).filterIsInstance<IosRow>()
                .single { it.rowFeatureName() == island }

            // Island is enhancement-gated: never persist a pretend enable while paused.
            assertTrue(islandRow.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, null))
            settle()
            assertFalse("增强暂停时不得落盘假开启岛", read(island))

            // Custom lid popup is a free local preference: it persists via one canonical key even while paused.
            assertTrue(popupRow.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, null))
            settle()
            assertTrue(read(canonical)); assertTrue(read(legacy)); assertTrue(allowed())
            assertFalse(allowed(overlay = false)); assertFalse(allowed(lit = false)); assertFalse(allowed(locked = true))
            assertTrue(popupRow.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, null))
            settle()
            assertFalse(read(canonical)); assertFalse(read(legacy)); assertFalse(allowed())
            assertFalse(prefs.contains(legacy))

            prefs.edit().putBoolean(pausedKey, false).commit()
            assertTrue(EnhancementAccess.active(app))
            islandRow.onHpStateChanged()
            assertTrue(islandRow.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, null))
            settle()
            assertTrue(read(island))
            assertTrue(islandRow.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, null))
            settle()
            assertFalse(read(island))
        } finally {
            provider.shutdown()
            prefs.edit().apply {
                previousPreferences.forEach { (key, value) ->
                    if (value is Boolean) putBoolean(key, value) else remove(key)
                }
            }.commit()
        }
    }

    @Test fun switchRowsOfferOneLabeledAccessibleTarget() {
        val activity = launch(PolishControl())
        activity.openPage("sounds"); settle()
        val row = volumeRow(activity)
        val switch = descendants(row).filterIsInstance<IosSwitch>().single()
        val info = row.createAccessibilityNodeInfo()
        assertTrue("整行才是完整的开关控件", info.isCheckable)
        assertEquals("android.widget.Switch", info.className.toString())
        assertTrue(info.isEnabled)
        assertFalse(info.isChecked)
        assertFalse("内部旋钮不能重复抢键盘焦点", switch.isFocusable)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, switch.importantForAccessibility)
        assertTrue(info.contentDescription.toString().contains(row.titleText()))
    }

    @Test fun optionsIncludeTheirSupportingTextInOneAccessibleTarget() {
        val row = IosOptionRow(RuntimeEnvironment.getApplication())
        row.bind("麦克风", true, "始终使用左耳")
        val info = android.view.accessibility.AccessibilityNodeInfo.obtain()
        row.onInitializeAccessibilityNodeInfo(info)
        assertTrue("选项的说明是决定含义的一部分", info.contentDescription.toString().contains("始终使用左耳"))
        assertTrue("所选状态使用系统可识别的语义", info.isCheckable)
        assertTrue(info.isChecked)
        row.isEnabled = false
        var calls = 0
        row.onSelected = { calls++; true }
        row.performClick()
        assertEquals("禁用选项不能从读屏/旧回调绕入", 0, calls)
    }

    @Test fun cancelledToneDragCannotCommitLaterWhenTheRowDetaches() {
        val device = PolishControl()
        val activity = launch(device)
        val (row, bar) = toneRow(activity)
        val down = startToneDrag(bar)
        touch(bar, MotionEvent.ACTION_CANCEL, .8f, down)
        settle()
        assertEquals("取消后立即回到设备值", 20, bar.progress)

        (row.parent as ViewGroup).removeView(row)
        settle()

        assertEquals("已取消的手势不能在离页时复活", 0, device.toneWrites)
        assertEquals(20, device.tone)
    }

    @Test fun disconnectedToneDragCannotCommitAfterReconnectAndDetach() {
        val device = PolishControl()
        val activity = launch(device)
        val (row, bar) = toneRow(activity)
        startToneDrag(bar)
        device.connected = false; device.publishState(); settle()
        assertFalse(bar.isEnabled)
        device.connected = true; device.publishState(); settle()
        assertTrue(bar.isEnabled)

        (row.parent as ViewGroup).removeView(row)
        settle()

        assertEquals("断连前的值不写入新会话", 0, device.toneWrites)
        assertEquals(20, device.tone)
    }

    @Test fun aPendingToneEditCannotCrossAnUndeliveredSameAddressReconnect() {
        for (completion in listOf("detach", "debounce", "release")) {
            val device = PolishControl()
            val activity = launch(device)
            val (row, bar) = toneRow(activity)
            val down = if (completion == "release") startToneDrag(bar) else {
                assertTrue(bar.onKeyDown(KeyEvent.KEYCODE_DPAD_RIGHT,
                    KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
                0L
            }
            assertEquals(0, device.toneWrites)
            device.physicalSession++
            // Same Binder/address and no callback or snapshot refresh before submission.
            when (completion) {
                "detach" -> (row.parent as ViewGroup).removeView(row)
                "release" -> touch(bar, MotionEvent.ACTION_UP, .8f, down)
                else -> Unit
            }
            settle()
            assertEquals(completion, 0, device.toneWrites)
            assertEquals(completion, 20, device.tone)
            controllers.last().close()
            controllers.removeAt(controllers.lastIndex)
        }
    }

    @Test fun aToneEditCannotCrossAReconnectAtTheFinalSetter() {
        val device = PolishControl()
        val activity = launch(device)
        val (row, bar) = toneRow(activity)
        assertTrue(bar.onKeyDown(KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
        device.reconnectAtToneCommand = true
        (row.parent as ViewGroup).removeView(row)
        settle()
        assertEquals(0, device.toneWrites)
        assertEquals(20, device.tone)
    }

    @Test fun aFreshToneEditAfterAReconnectStillWritesExactlyOnce() {
        val device = PolishControl()
        val activity = launch(device)
        device.physicalSession++
        HpControlBus.notifyChanged()
        val (row, bar) = toneRow(activity)
        assertTrue(bar.onKeyDown(KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
        val requested = bar.progress
        (row.parent as ViewGroup).removeView(row)
        settle()
        assertEquals(1, device.toneWrites)
        assertEquals(requested, device.tone)
    }

    @Test fun aKeyboardToneNudgeStillFlushesExactlyOnceOnDetach() {
        val device = PolishControl()
        val activity = launch(device)
        val (row, bar) = toneRow(activity)
        assertTrue(bar.onKeyDown(KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
        val requested = bar.progress
        assertTrue(requested > 20)
        assertEquals("防抖尚未到期", 0, device.toneWrites)

        (row.parent as ViewGroup).removeView(row)
        settle()

        assertEquals(1, device.toneWrites)
        assertEquals(requested, device.tone)
    }

    @Test fun aPendingKeyboardToneNudgeCannotCrossSessionsOnDetach() {
        val device = PolishControl()
        val activity = launch(device)
        val (row, bar) = toneRow(activity)
        assertTrue(bar.onKeyDown(KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
        // A new Binder/session may arrive before the coalesced row refresh.
        val nextDevice = PolishControl()
        HpControlBus.attach(nextDevice)
        (row.parent as ViewGroup).removeView(row)
        settle()

        assertEquals(0, device.toneWrites)
        assertEquals("旧页的待写值不能提交到刚接入的设备", 0, nextDevice.toneWrites)
    }

    @Test fun hidingAndRestoringAToneRowDoesNotReviveItsCancelledWriteOnDetach() {
        val device = PolishControl()
        val activity = launch(device)
        val (row, bar) = toneRow(activity)
        assertTrue(bar.onKeyDown(KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
        row.visibility = View.GONE
        row.visibility = View.VISIBLE
        (row.parent as ViewGroup).removeView(row)
        settle()
        assertEquals("Hidden then restored is not a new edit", 0, device.toneWrites)
        assertEquals(20, device.tone)
    }

    @Test fun hidingAToneRowsParentCancelsTheQueuedWriteBeforeItsDeadline() {
        val device = PolishControl()
        val activity = launch(device)
        val (row, bar) = toneRow(activity)
        assertTrue(bar.onKeyDown(KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
        val parent = row.parent as ViewGroup
        parent.visibility = View.INVISIBLE
        settle()
        assertEquals("An invisible page must not submit a delayed edit", 0, device.toneWrites)
        parent.visibility = View.VISIBLE
        parent.removeView(row)
        settle()
        assertEquals(0, device.toneWrites)
    }

    @Test fun aNewToneEditAfterVisibilityRestoresStillFlushesOnce() {
        val device = PolishControl()
        val activity = launch(device)
        val (row, bar) = toneRow(activity)
        assertTrue(bar.onKeyDown(KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
        row.visibility = View.GONE
        row.visibility = View.VISIBLE
        assertEquals(20, bar.progress)
        assertTrue(bar.onKeyDown(KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
        val requested = bar.progress
        (row.parent as ViewGroup).removeView(row)
        settle()
        assertEquals(1, device.toneWrites)
        assertEquals(requested, device.tone)
    }

    @Test fun hidingTheWindowCancelsItsPendingToneEditBeforeReturning() {
        val device = PolishControl()
        val activity = launch(device)
        val (row, bar) = toneRow(activity)
        assertTrue(bar.onKeyDown(KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
        // ViewRootImpl changes the shared window state before dispatching this callback.
        val info = org.robolectric.util.ReflectionHelpers.getField<Any>(row, "mAttachInfo")
        org.robolectric.util.ReflectionHelpers.setField(info, "mWindowVisibility", View.INVISIBLE)
        activity.window.decorView.dispatchWindowVisibilityChanged(View.INVISIBLE)
        settle()
        assertEquals(0, device.toneWrites)
        org.robolectric.util.ReflectionHelpers.setField(info, "mWindowVisibility", View.VISIBLE)
        activity.window.decorView.dispatchWindowVisibilityChanged(View.VISIBLE)
        assertEquals(20, bar.progress)
        (row.parent as ViewGroup).removeView(row)
        settle()
        assertEquals(0, device.toneWrites)
    }

    @Test fun aHiddenToneRowDropsItsPendingKeyboardWrite() {
        val device = PolishControl()
        val activity = launch(device)
        val (row, bar) = toneRow(activity)
        assertTrue(bar.onKeyDown(KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
        row.visibility = View.GONE
        (row.parent as ViewGroup).removeView(row)
        settle()

        assertEquals(0, device.toneWrites)
    }

    @Test fun switchingToANoCaseModelKeepsLocalPopupAndOfflineReminderUsable() {
        val device = PolishControl()
        val activity = launch(device)
        activity.openPage("battery"); settle()
        assertTrue(descendants(livePage(activity)).filterIsInstance<IosRow>().any {
            it.rowFeatureName() == "case_low_battery_alert" && it.isShown })
        device.number = "A3150" // Solo Buds still offers the phone-local display choice.
        device.publishState(); settle()
        activity.openPage("presentation"); settle()
        assertTrue(descendants(livePage(activity)).filterIsInstance<IosRow>().single {
            it.rowFeatureName() == "lid_popup_enabled" }.isShown)
        activity.onBackPressedDispatcher.onBackPressed(); settle()
        activity.onBackPressedDispatcher.onBackPressed(); settle()
        fun batteryEntry() = descendants(livePage(activity)).filterIsInstance<IosRow>()
            .single { it.titleText() == activity.getString(R.string.sec_battery) }
        assertEquals("本机弹窗设置保留电池页入口", View.VISIBLE, batteryEntry().visibility)
        device.connected = false
        device.publishState(); settle()
        assertEquals(View.VISIBLE, batteryEntry().visibility)
        assertTrue(batteryEntry().performClick()); settle()
        val reminder = descendants(livePage(activity)).filterIsInstance<IosRow>()
            .single { it.rowFeatureName() == "case_low_battery_alert" }
        assertTrue(reminder.isShown && reminder.isEnabled)
        val before = CaseBatteryAlertPreferences.enabled(activity)
        reminder.performClick()
        assertEquals(!before, CaseBatteryAlertPreferences.enabled(activity))
    }

    @Test fun microphoneCarriesRenderedAddressAndSessionUntilNextStatePush() {
        val device = PolishControl().apply { address = "02:11:22:33:44:76" }
        val activity = launch(device)
        activity.openPage("sounds"); settle()
        descendants(livePage(activity)).filterIsInstance<IosRow>().single { it.rowFeatureName() == "mic_mode" }.performClick()
        settle()
        val oldSession = device.physicalSession
        device.address = "02:11:22:33:44:77"
        device.physicalSession++
        descendants(livePage(activity)).filterIsInstance<IosOptionRow>()[2].performClick()
        assertEquals("02:11:22:33:44:76", device.choiceAttempts.single().address)
        assertEquals(oldSession, device.choiceAttempts.single().sessionId)
        assertEquals(-1, device.mic)
    }

    @Test fun anUnrecordedMicrophoneHasNoSelectedOptionUntilTheUserChooses() {
        val device = PolishControl()
        val activity = launch(device)
        activity.openPage("sounds"); settle()
        val row = descendants(livePage(activity)).filterIsInstance<IosRow>().single { it.rowFeatureName() == "mic_mode" }
        assertEquals(IosRow.UNREAD_CHOICE, row.choiceIndex())
        assertTrue(descendants(row).filterIsInstance<TextView>().any { it.text.toString() == activity.getString(R.string.device_info_unread) })
        row.performClick(); settle()
        val options = descendants(livePage(activity)).filterIsInstance<IosOptionRow>()
        assertEquals(3, options.size)
        assertFalse(options.any { it.isSelected })
        options[2].performClick(); settle()
        assertEquals(2, device.mic)
        assertEquals(2, row.choiceIndex())
        // Write-only firmware leaves mic_mode in "remembered" state; choiceIndex and option checkmark must still reflect it.
        device.settingOverrides = mapOf(
            "setting_mic_mode_state" to "remembered",
            "setting_mic_mode_confirmed" to "2",
            "setting_mic_mode_recalled" to "a"
        )
        device.publishState(); settle()
        assertEquals(2, row.choiceIndex())
        row.performClick(); settle()
        val reopened = descendants(livePage(activity)).filterIsInstance<IosOptionRow>()
        assertTrue(reopened[2].isSelected)
        assertTrue(reopened[2].createAccessibilityNodeInfo().contentDescription.contains(activity.getString(R.string.setting_value_written)))
    }

    @Test fun emptyNameSubmittedFromTheKeyboardKeepsFocusAndExplainsWhatIsMissing() {
        val device = PolishControl()
        val activity = launch(device)
        activity.openPage("device"); settle()
        val row = descendants(livePage(activity)).filterIsInstance<IosRow>()
            .single { it.titleText() == activity.getString(R.string.row_name) }
        activity.openRenamePage(row); settle()
        val input = descendants(livePage(activity)).filterIsInstance<EditText>().single()
        input.setText(" "); input.requestFocus()
        input.onEditorAction(EditorInfo.IME_ACTION_DONE)
        assertEquals(activity.getString(R.string.rename_name_required), input.error.toString())
        assertTrue(input.hasFocus())
        assertEquals(0, device.renameWrites)
        input.setText("我的 AirPods")
        input.onEditorAction(EditorInfo.IME_ACTION_DONE); settle()
        assertEquals(1, device.renameWrites)
        assertEquals("我的 AirPods", device.name)
    }

    @Test fun diagnosticConnectionRepairDisablesDuplicateActionsAndSurvivesRotation() {
        shadowOf(RuntimeEnvironment.getApplication().getSystemService(android.bluetooth.BluetoothManager::class.java).adapter)
            .setState(android.bluetooth.BluetoothAdapter.STATE_ON)
        val device = PolishControl().apply { connected = false }
        var activity = launch(device)
        activity.openPage("lab"); settle()
        val model = diagnostics(activity)
        model.scan(); awaitIdle(model)
        val repair = descendants(livePage(activity)).filterIsInstance<Button>()
            .single { it.text.toString() == activity.getString(R.string.diag_repair) }
        repair.performClick(); repair.performClick(); settle()
        assertEquals(1, device.connectRequests)
        assertTrue(model.report.busy && model.report.repairing)
        assertFalse(model.beginConnectionRepair())
        assertTrue(descendants(livePage(activity)).filterIsInstance<Button>().none { it.isEnabled })
        layout(activity, 400, 800); capture(activity, "diagnostics-connecting", 400, 800)
        controllers.last().recreate(); activity = controllers.last().get(); settle()
        assertSame(model, diagnostics(activity))
        assertTrue(model.report.busy)
        assertTrue(descendants(livePage(activity)).filterIsInstance<Button>().none { it.isEnabled })
        device.connected = true; device.publishState(); settle(); awaitIdle(model)
        assertEquals(1, device.connectRequests)
        assertNull(model.report.notice)
        assertEquals(DiagnosticLevel.OK, model.report.items.single { it.kind == DiagnosticKind.CONNECTION }.level)
    }

    @Test fun diagnosticTimeoutIsRetryableAndTheWarningDisappearsWhenConnectionRecovers() {
        shadowOf(RuntimeEnvironment.getApplication().getSystemService(android.bluetooth.BluetoothManager::class.java).adapter)
            .setState(android.bluetooth.BluetoothAdapter.STATE_ON)
        val device = PolishControl().apply { connected = false }
        val activity = launch(device)
        activity.openPage("lab"); settle()
        val model = diagnostics(activity)
        model.scan(); awaitIdle(model)
        assertTrue(model.beginConnectionRepair())
        shadowOf(Looper.getMainLooper()).idleFor(ConnectionRecovery.TIMEOUT_MS, TimeUnit.MILLISECONDS)
        awaitIdle(model)
        assertEquals(activity.getString(R.string.diag_connection_timeout), model.report.notice)
        assertTrue(model.report.canRepair)
        device.connected = true; device.publishState(); settle()
        assertNull(model.report.notice)
        assertEquals(DiagnosticLevel.OK, model.report.items.single { it.kind == DiagnosticKind.CONNECTION }.level)
    }

    @Test fun diagnosticImmediateFailureKeepsItsActualReasonRatherThanInventingATimeout() {
        shadowOf(RuntimeEnvironment.getApplication().getSystemService(android.bluetooth.BluetoothManager::class.java).adapter)
            .setState(android.bluetooth.BluetoothAdapter.STATE_OFF)
        val device = PolishControl().apply {
            connected = false
            connectResult = me.hyperpods.bridge.AirPodsResult.ERR_NOT_READY
        }
        val activity = launch(device)
        activity.openPage("lab"); settle()
        val model = diagnostics(activity)
        model.scan(); awaitIdle(model)
        descendants(livePage(activity)).filterIsInstance<Button>()
            .single { it.text.toString() == activity.getString(R.string.diag_repair) }.performClick()
        awaitIdle(model)
        assertEquals(activity.getString(R.string.connect_bluetooth_off), model.report.notice)
        assertTrue(model.report.canRepair)
    }

    @Test fun recoveredConnectionDoesNotEraseASeparateWidgetFailure() {
        shadowOf(RuntimeEnvironment.getApplication().getSystemService(android.bluetooth.BluetoothManager::class.java).adapter)
            .setState(android.bluetooth.BluetoothAdapter.STATE_ON)
        val device = PolishControl().apply { connected = false }
        val activity = launch(device)
        activity.openPage("lab"); settle()
        val model = diagnostics(activity)
        assertTrue(model.beginConnectionRepair())
        val timeout = activity.getString(R.string.diag_connection_timeout)
        model.failConnectionRepair(timeout); awaitIdle(model)
        @Suppress("UNCHECKED_CAST")
        val reports = DiagnosticsModel::class.java.getDeclaredField("updates").apply { isAccessible = true }
            .get(model) as androidx.lifecycle.MutableLiveData<DiagnosticReport>
        reports.value = model.report.copy(notice = "$timeout\n组件规则不匹配，原组件保持不变。")
        device.connected = true; device.publishState(); settle()
        assertEquals("组件规则不匹配，原组件保持不变。", model.report.notice)
    }

    @Test fun widgetRepairRequiresConfirmationBeforeItCanQueueBehindConnection() {
        shadowOf(RuntimeEnvironment.getApplication().getSystemService(android.bluetooth.BluetoothManager::class.java).adapter)
            .setState(android.bluetooth.BluetoothAdapter.STATE_ON)
        val device = PolishControl().apply { connected = false }
        val activity = launch(device)
        activity.openPage("lab"); settle()
        val model = diagnostics(activity)
        // Supply an inspection result, not a root/file operation, to exercise the actual UI consent.
        DiagnosticsModel::class.java.getDeclaredField("widgetInspection").apply { isAccessible = true }
            .set(model, me.hyperpods.bridge.service.OfficialWidgetPatcher.Inspection(repairable = 1))
        model.scan(); awaitIdle(model)
        fun repairButton() = descendants(livePage(activity)).filterIsInstance<Button>()
            .single { it.text.toString() == activity.getString(R.string.diag_repair) }
        repairButton().performClick()
        val declined = org.robolectric.shadows.ShadowDialog.getLatestDialog() as com.google.android.material.bottomsheet.BottomSheetDialog
        assertTrue(declined.isShowing)
        assertEquals(0, device.connectRequests)
        declined.window!!.decorView.findViewWithTag<Button>("floating-confirm-negative").performClick()
        assertFalse(model.report.busy)
        repairButton().performClick()
        val agreed = org.robolectric.shadows.ShadowDialog.getLatestDialog() as com.google.android.material.bottomsheet.BottomSheetDialog
        agreed.window!!.decorView.findViewWithTag<Button>("floating-confirm-positive").performClick(); settle()
        assertTrue(model.report.busy && model.report.repairing)
        assertEquals(1, device.connectRequests)
        assertTrue(DiagnosticsModel::class.java.getDeclaredField("widgetRepairAfterConnection")
            .apply { isAccessible = true }.getBoolean(model))
        assertEquals(R.string.diag_widget_issue, model.report.items.single { it.kind == DiagnosticKind.WIDGET }.detail)
        // Teardown cancels the pending connection before any desktop-file operation can start.
    }

    @Test fun remainingPagesLight() = pageScenario("light", 400, 800, 1f)

    @Test @Config(qualifiers = "zh-rCN-w400dp-h800dp-night-mdpi")
    fun remainingPagesDark() = pageScenario("dark", 400, 800, 1f)

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    fun remainingPagesNarrowLargeText() = pageScenario("narrow-large-text", 320, 640, 1.8f)

    @Test @Config(qualifiers = "zh-rCN-w400dp-h800dp-notnight-mdpi")
    fun renameErrorsLight() = renameErrorScenario("light", 400, 800, 1f)

    @Test @Config(qualifiers = "zh-rCN-w400dp-h800dp-night-mdpi")
    fun renameErrorsDark() = renameErrorScenario("dark", 400, 800, 1f)

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-notnight-mdpi")
    fun renameErrorsNarrowLargeText() = renameErrorScenario("narrow-large-text", 320, 640, 1.8f)

    @Test fun switchToggleShowsPendingSubtitleImmediatelyWhileWriteIsInFlight() {
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val device = PolishControl()
        val activity = launch(device)
        activity.openPage("sounds"); settle(); layout(activity, 400, 800)
        val row = volumeRow(activity)
        val pendingText = activity.getString(R.string.setting_value_pending_short)
        device.slowWrite = {
            started.countDown()
            assertTrue(release.await(5, TimeUnit.SECONDS))
            device.setAdaptiveVolumeEnabled(true)
        }
        try {
            row.performClick()
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val subtitles = descendants(row).filterIsInstance<TextView>()
                .filter { it.isShown && it.text.toString() == pendingText }
            assertEquals("F-04: 点击开关后写入未返回前应立刻可见「发送中」副标题", 1, subtitles.size)
            val node = row.createAccessibilityNodeInfo()
            val stateDesc = androidx.core.view.accessibility.AccessibilityNodeInfoCompat.wrap(node).stateDescription.toString()
            assertTrue("F-05: 发送中时 stateDescription 应包含状态", stateDesc.contains(pendingText))
            assertFalse("F-05: contentDescription 不应重复朗读「发送中」", node.contentDescription.toString().contains(pendingText))
        } finally {
            release.countDown()
        }
        awaitSwitchWriter(); settle()
        device.publishState(); settle()
        assertFalse(
            "F-04: 写入确认后「发送中」副标题应清除",
            descendants(row).filterIsInstance<TextView>().any { it.isShown && it.text.toString() == pendingText }
        )
    }

    @Test fun switchAccessibilityStateDescriptionDoesNotDuplicateSubtitle() {
        val device = PolishControl().apply { failVolumeRead = true }
        val activity = launch(device)
        activity.openPage("sounds"); settle()
        val row = volumeRow(activity)
        val unread = activity.getString(R.string.device_info_unread)
        val node = row.createAccessibilityNodeInfo()
        val stateDesc = androidx.core.view.accessibility.AccessibilityNodeInfoCompat.wrap(node).stateDescription.toString()
        assertEquals("F-05: 未读取开关的 stateDescription 应明确播报未读取", unread, stateDesc)
        assertFalse(
            "F-05: contentDescription 不应重复播报未读取状态",
            node.contentDescription.toString().contains(unread)
        )
    }

    @Test fun switchUnsupportedErrorShowsServiceHintInsteadOfRawCode() {
        val device = PolishControl().apply {
            slowWrite = { me.hyperpods.bridge.AirPodsResult.ERR_UNSUPPORTED }
        }
        val activity = launch(device)
        activity.openPage("sounds"); settle()
        volumeRow(activity).performClick()
        awaitSwitchWriter(); settle()
        val toast = org.robolectric.shadows.ShadowToast.getTextOfLatestToast()
        assertEquals(
            "F-07: ERR_UNSUPPORTED 应提示服务未就绪/不支持而非原始错误码 -12",
            activity.getString(R.string.scoped_control_service_unsupported),
            toast
        )
    }

    @Test fun onboardingRootProbeUsesPillButtonAndSharesInFlightStateWithDiagnostics() {
        val device = PolishControl()
        val activity = launch(device)
        activity.openPage("onboarding"); settle()
        val onboardingPage = livePage(activity).findViewById<OnboardingView>(R.id.onboardingView)
        onboardingPage.showStep(OnboardingProgress.CONNECT, false); settle(); layout(activity, 400, 800)
        onboardingPage.findViewWithTag<Button>("onboarding-advanced").performClick(); settle()
        onboardingPage.findViewWithTag<Button>("onboarding-choice-root").performClick(); settle()
        val probeLabel = activity.getString(R.string.tier_probe_root_action)
        val checkingLabel = activity.getString(R.string.tier_probe_root_checking)
        val onboardingBtn = onboardingPage.findViewWithTag<Button>("onboarding-probe-root")
        assertNotNull("F-06: 引导页应存在次级胶囊探测按钮", onboardingBtn)
        assertTrue(
            "F-06: 引导页 root 探测不应伪装成带箭头跳转行",
            onboardingBtn.compoundDrawablesRelative.all { it == null } && onboardingBtn.compoundDrawables.all { it == null }
        )
        assertEquals(probeLabel, onboardingBtn.text.toString())
        assertTrue(onboardingBtn.isEnabled)

        val field = MainActivity::class.java.getDeclaredField("rootProbeInFlight").apply { isAccessible = true }
        field.setBoolean(activity, true)
        onboardingPage.renderTierCard(probing = true)
        assertFalse("F-06: 探测中引导页按钮应置灰禁用", onboardingBtn.isEnabled)
        assertEquals(checkingLabel, onboardingBtn.text.toString())

        activity.openPage("lab"); settle()
        val diagPage = livePage(activity).findViewById<DiagnosticsView>(R.id.diagnosticsView)
        assertNotNull("诊断页应展示健康评分环", diagPage.findViewWithTag<View>("diag-score-ring"))
        field.setBoolean(activity, false)
        onboardingPage.renderTierCard(probing = false)
        assertTrue(onboardingBtn.isEnabled)
        assertEquals(probeLabel, onboardingBtn.text.toString())
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-notnight-mdpi")
    fun mainActivityNavBarGrowsForExtraLargeFontAndExpandsBackTouchTarget() {
        RuntimeEnvironment.setFontScale(2.0f)
        val activity = launch(PolishControl())
        activity.openPage("sounds"); settle(); layout(activity, 320, 640)
        val navBar = activity.findViewById<ViewGroup>(R.id.navBar)
        val title = activity.findViewById<TextView>(R.id.tvNavTitle)
        val layout = requireNotNull(title.layout)
        assertTrue(
            "F-09: 2.0x 大字号下主页面顶栏标题纵向不可裁切",
            layout.height <= title.height - title.compoundPaddingTop - title.compoundPaddingBottom + 1
        )
        assertNotNull("F-09: 顶栏应为返回按钮挂载 48dp TouchDelegate 扩展热区", navBar.touchDelegate)
    }

    private fun renameErrorScenario(name: String, width: Int, height: Int, fontScale: Float) {
        RuntimeEnvironment.setFontScale(fontScale)
        val device = PolishControl()
        val activity = launch(device)
        activity.openPage("device"); settle()
        activity.openRenamePage(activity.findViewById(R.id.rowName)); settle()
        val input = descendants(livePage(activity)).filterIsInstance<EditText>().single()
        activity.window.decorView.dispatchWindowFocusChanged(true)
        input.requestFocus()
        input.setText("耳".repeat(22))
        input.onEditorAction(EditorInfo.IME_ACTION_DONE); settle(); layout(activity, width, height)
        assertEquals(activity.getString(R.string.inject_rename_too_long), input.error.toString())
        assertFalse(activity.findViewById<View>(R.id.btnNavAction).isEnabled)
        assertEquals(0, device.renameWrites)
        capture(activity, "rename-length-$name", width, height)
        captureRenameError(input, "rename-length-$name")

        input.setText("书房")
        device.address = "00:00:00:00:00:02"
        input.onEditorAction(EditorInfo.IME_ACTION_DONE); settle(); layout(activity, width, height)
        assertEquals(activity.getString(R.string.rename_target_changed), input.error.toString())
        assertEquals("书房", input.text.toString())
        assertEquals(0, device.renameWrites)
        capture(activity, "rename-target-$name", width, height)
        captureRenameError(input, "rename-target-$name")
    }

    /** EditText's actual framework error popup is a separate window, not in the Activity bitmap. */
    private fun captureRenameError(input: EditText, name: String) {
        val editor = org.robolectric.util.ReflectionHelpers.getField<Any>(input, "mEditor")
        val popup = org.robolectric.util.ReflectionHelpers.getField<PopupWindow>(editor, "mErrorPopup")
        assertTrue("输入错误必须有可见的原生提示", popup.isShowing)
        // PopupWindow.update changes its requested size; Robolectric does not traverse this
        // separate window automatically after the second setError, so lay out that exact size.
        val root = popup.contentView.rootView
        assertTrue(popup.width > 0 && popup.height > 0)
        root.measure(View.MeasureSpec.makeMeasureSpec(popup.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(popup.height, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, popup.width, popup.height)
        val content = popup.contentView
        assertTrue(content.width > 0 && content.height > 0)
        for (text in descendants(content).filterIsInstance<TextView>()) {
            val lines = requireNotNull(text.layout)
            for (line in 0 until lines.lineCount) {
                assertEquals("$name 提示被截断: ${text.text}", 0, lines.getEllipsisCount(line))
                // The framework sizes ErrorPopup using StaticLayout and omits the TextView's
                // last-line leading. Check actual glyph ink rather than that unused leading.
                val ink = android.graphics.Rect()
                text.paint.getTextBounds(text.text.toString(), lines.getLineStart(line), lines.getLineEnd(line), ink)
                assertTrue("$name 提示文字高度不足: ${text.text}", lines.getLineBaseline(line) + ink.bottom <=
                    text.height - text.compoundPaddingTop - text.compoundPaddingBottom + 1)
            }
        }
        val out = System.getenv("HP_RENDER_EVIDENCE_DIR")?.let { File(it).apply { mkdirs() } } ?: return
        val file = File(out, "$name-error-popup.png")
        assertFalse("Evidence must not overwrite an earlier run: $file", file.exists())
        val image = Bitmap.createBitmap(content.width, content.height, Bitmap.Config.ARGB_8888)
        try {
            content.draw(Canvas(image))
            file.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { image.recycle() }
    }

    private fun pageScenario(name: String, width: Int, height: Int, fontScale: Float) {
        RuntimeEnvironment.setFontScale(fontScale)
        val activity = launch(PolishControl().apply { number = "A3063" })
        for (key in listOf("eq", "find", "a11y", "hha", "hpp", "version", "about")) {
            activity.openPage(key); settle(); layout(activity, width, height)
            capture(activity, "$key-$name", width, height)
            if (key == "about" && width == 320) {
                val version = descendants(livePage(activity)).filterIsInstance<IosRow>()
                    .single { it.rowFeatureName() == "app_version" }
                assertEquals("大字体长版本值应移到标题下方，而不是把标题拆碎", android.widget.LinearLayout.VERTICAL, version.orientation)
            }
            for (text in descendants(livePage(activity)).filterIsInstance<TextView>().filter { it.isShown && it.text.isNotBlank() }) {
                val lines = text.layout ?: continue
                for (line in 0 until lines.lineCount) {
                    assertEquals("$key/$name 被截断: ${text.text}", 0, lines.getEllipsisCount(line))
                    assertTrue("$key/$name 超出文本高度: ${text.text}",
                        lines.getLineBottom(line) <= text.height - text.compoundPaddingTop - text.compoundPaddingBottom + 1)
                }
            }
        }
    }

    private fun volumeRow(activity: MainActivity) = descendants(livePage(activity)).filterIsInstance<IosRow>()
        .single { it.rowFeatureName() == "adaptive_volume" }

    private fun toneRow(activity: MainActivity): Pair<IosRow, SeekBar> {
        activity.openPage("a11y"); settle(); layout(activity, 400, 1400)
        val row = descendants(livePage(activity)).filterIsInstance<IosRow>()
            .single { it.rowFeatureName() == "chime_volume" }
        val bar = descendants(row).filterIsInstance<SeekBar>().single()
        assertTrue(row.isAttachedToWindow)
        assertTrue(bar.isEnabled)
        assertTrue(bar.width > 0)
        assertEquals(20, bar.progress)
        return row to bar
    }

    private fun startToneDrag(bar: SeekBar): Long {
        val down = SystemClock.uptimeMillis()
        touch(bar, MotionEvent.ACTION_DOWN, .2f, down)
        touch(bar, MotionEvent.ACTION_MOVE, .8f, down)
        assertTrue("必须实际拖动滑杆，不能靠直接改测试字段", bar.progress > 20)
        return down
    }

    private fun touch(bar: SeekBar, action: Int, fraction: Float, downTime: Long) {
        val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action,
            bar.width * fraction, bar.height / 2f, 0)
        try { bar.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    private fun diagnostics(activity: MainActivity) = MainActivity::class.java.getDeclaredMethod("getDiagnosticsModel")
        .apply { isAccessible = true }.invoke(activity) as DiagnosticsModel

    private fun awaitIdle(model: DiagnosticsModel) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (model.report.busy && System.nanoTime() < until) {
            Thread.sleep(10)
            shadowOf(Looper.getMainLooper()).idle()
        }
        assertFalse("异步检查必须完成", model.report.busy)
    }

    private fun launch(device: PolishControl): PolishActivity {
        PolishActivity.pending = device
        val controller = Robolectric.buildActivity(PolishActivity::class.java,
            Intent(RuntimeEnvironment.getApplication(), PolishActivity::class.java))
        controllers.add(controller)
        return controller.setup().get()
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)

    private fun livePage(activity: MainActivity): View {
        val container = activity.findViewById<ViewGroup>(R.id.pageContainer)
        assertEquals(1, container.childCount)
        return container.getChildAt(0)
    }

    private fun layout(activity: MainActivity, width: Int, height: Int) {
        val root = activity.findViewById<View>(R.id.appRoot)
        repeat(2) {
            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, width, height)
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
        }
    }

    private fun capture(activity: MainActivity, name: String, width: Int, height: Int) {
        val out = System.getenv("HP_RENDER_EVIDENCE_DIR")?.let { File(it).apply { mkdirs() } } ?: return
        fun write(view: View, w: Int, h: Int, suffix: String) {
            val file = File(out, "$name$suffix.png")
            assertFalse("Evidence must not overwrite an earlier run: $file", file.exists())
            val image = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(image)
                canvas.drawColor(activity.getColor(R.color.hp_grouped_bg))
                view.draw(canvas)
                file.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { image.recycle() }
        }
        write(activity.findViewById(R.id.appRoot), width, height, "")
        val content = (livePage(activity).findViewById<ViewGroup>(R.id.pageScroll)).getChildAt(0)
        write(content, content.width, content.height, "-full")
    }

    private fun descendants(view: View): List<View> = buildList {
        add(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) addAll(descendants(view.getChildAt(i)))
    }

    class PolishActivity : MainActivity() {
        private val fixture = requireNotNull(pending)
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_HyperPodsBridge)
            super.onCreate(savedInstanceState)
        }
        override fun previewControl(): IAirPodsControl = fixture
        override fun requestAppState(requestId: String) = Unit
        override fun startService(service: Intent): ComponentName = service.component ?: SERVICE
        override fun startForegroundService(service: Intent): ComponentName = service.component ?: SERVICE
        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int) = true
        override fun unbindService(conn: ServiceConnection) = Unit
        companion object {
            var pending: PolishControl? = null
            private val SERVICE = ComponentName("me.hyperpods.bridge", "me.hyperpods.bridge.service.AirPodsControlService")
        }
    }

    class PolishControl : IAirPodsControl.Default() {
        var physicalSession = 1L
        var settingOverrides: Map<String, String> = emptyMap()
        override fun getUiSnapshot(): Bundle {
            val fields = linkedMapOf("model_number" to number,
                "device_name" to name, "display_device_name" to name,
                "display_model_number" to number)
            fun reported(id: String, value: Any) {
                fields["setting_${id}_state"] = "confirmed"
                fields["setting_${id}_confirmed"] = value.toString()
            }
            reported("allow_off", true)
            reported("chime_volume", tone)
            if (mic >= 0) reported("mic_mode", mic)
            if (!failVolumeRead) reported("adaptive_volume", volume)
            if (!failEqReads) {
                reported("eq_enabled", custom)
                reported("eq_low", eqLow); reported("eq_mid", eqMid); reported("eq_high", eqHigh)
            }
            fields.putAll(settingOverrides)
            return me.hyperpods.bridge.backend.ControlUiSnapshotCodec.encode(
                me.hyperpods.bridge.backend.ControlUiSnapshot(physicalSession, SystemClock.elapsedRealtime(), address, connected,
                    if (connected) 0 else 2, textValues = fields))
        }
        var connected = true
        var number = "A3049"
        var failEqReads = false
        var failVolumeRead = false
        var volume = false
        var custom = true
        var eqWrites = 0
        var eqLow = 70
        var eqMid = 50
        var eqHigh = 35
        var eqBandsResult = 0
        val eqBandWrites = mutableListOf<Pair<String, List<Int>>>()
        val eqEdits = mutableListOf<me.hyperpods.bridge.backend.SharedEqEdit>()
        fun acceptEqReadback() {
            val value = eqEdits.last().target
            custom = value.enabled; eqLow = value.low; eqMid = value.mid; eqHigh = value.high
            settingOverrides = settingOverrides.filterKeys { !it.startsWith("setting_eq_") }
        }
        @Volatile var slowWrite: (() -> Int)? = null
    var volumeWrites = 0
        var tone = 20
        var toneWrites = 0
        var reconnectAtToneCommand = false
        private fun enterToneCommand() {
            if (reconnectAtToneCommand) { physicalSession++; reconnectAtToneCommand = false }
        }
        var mic = -1
        var name = "AirPods Pro 2"
        var address = "00:00:00:00:00:01"
        var renameResult = 0
        var renameWrites = 0
        var connectRequests = 0
        var connectResult = 0
        var grantFindRoute = false
        val routeActions = mutableListOf<me.hyperpods.bridge.backend.FindRouteLease.Action>()
        internal val choiceAttempts = mutableListOf<me.hyperpods.bridge.backend.ScopedChoiceEdit>()
        val choiceWrites = mutableListOf<Pair<String, Int>>()
        override fun setChoice(id: String, value: Int): Int { choiceWrites += id to value; return 0 }
        private val callbacks = mutableSetOf<IAirPodsCallback>()
        override fun registerCallback(cb: IAirPodsCallback) { callbacks.add(cb) }
        override fun unregisterCallback(cb: IAirPodsCallback) { callbacks.remove(cb) }
        fun publishState() = callbacks.toList().forEach {
            it.onStateChanged(connected, 3, 82, 79, 100, true, false, name, "")
            it.onLinkState(getLinkState())
        }
        override fun requestConnect(): Int { connectRequests++; return connectResult }
        private val localBinder: IBinder by lazy {
            Binder().apply { attachInterface(this@PolishControl, "me.hyperpods.bridge.IAirPodsControl") }
        }
        override fun asBinder(): IBinder = localBinder
        override fun isConnected() = connected
        override fun isCaseConnected() = connected
        override fun isBridgeStarted() = true
        override fun getLinkState() = if (connected) 0 else 2
        override fun getDeviceName() = name
        override fun setDeviceName(name: String): Int {
            renameWrites++
            if (renameResult == 0) this.name = name
            return renameResult
        }
        override fun getMicMode() = mic
        override fun setMicMode(mode: Int): Int { mic = mode; return 0 }
        override fun getToneVolume() = tone
        override fun setToneVolume(value: Int): Int {
            enterToneCommand()
            tone = value; toneWrites++; return 0
        }
        override fun getModelNumber() = if (connected) number else ""
        override fun getModelName() = if (connected) "AirPods Pro 2" else ""
        override fun getConnectedDeviceAddress() = if (connected) address else ""
        override fun getStatusMessage() = ""
        override fun getFirmwareVersion() = "9A348"
        override fun getSerialNumber() = "HYPERPODS01234"
        override fun getNoiseMode() = 3
        override fun getToggle(id: String) = id == "allow_off"
        override fun isCustomEqEnabled(): Boolean {
            if (failEqReads) throw IllegalStateException("fixture unread")
            return custom
        }
        override fun getCustomEqLow() = eqLow
        override fun getCustomEqMid() = eqMid
        override fun getCustomEqHigh() = eqHigh
        override fun setCustomEq(low: Int, mid: Int, high: Int): Int {
            eqBandWrites += address to listOf(low, mid, high)
            if (eqBandsResult == 0) { eqLow = low; eqMid = mid; eqHigh = high }
            return eqBandsResult
        }
        override fun setCustomEqEnabled(enabled: Boolean): Int { eqWrites++; custom = enabled; return 0 }
        override fun setExtendedConfigJson(json: String): Int {
            me.hyperpods.bridge.backend.ScopedRenameEdit.decode(json)?.let {
                if (it.address != address || it.sessionId != physicalSession) return -10
                return setDeviceName(it.name)
            }
            val route = me.hyperpods.bridge.backend.FindRouteLeaseCodec.decode(json)
            if (route is me.hyperpods.bridge.backend.FindRouteLeaseCodec.Decoded.Lease) {
                routeActions += route.value.action
                return if (grantFindRoute) 0 else me.hyperpods.bridge.AirPodsResult.ERR_NOT_READY
            }
            me.hyperpods.bridge.backend.ScopedChoiceEdit.decode(json)?.let {
                choiceAttempts += it
                if (it.address != address || it.sessionId != physicalSession) return -10
                return if (it.id == "mic_mode") setMicMode(it.index) else setChoice(it.id, it.index)
            }
            val operation = org.json.JSONObject(json)
        if (operation.optString("schema") == "hyperpods.boolean.v1") {
            if (operation.getString("address") != address || operation.getLong("session") != physicalSession) return -10
            check(operation.getString("id") == "adaptive_volume")
            return slowWrite?.invoke() ?: setAdaptiveVolumeEnabled(operation.getBoolean("target"))
        }
            if (operation.optString("schema") == "hyperpods.tone.v1") {
                enterToneCommand()
                if (operation.getString("address") != address ||
                    operation.getLong("session") != physicalSession) return -10
                tone = operation.getInt("target")
                toneWrites++
                return 0
            }
            val edit = (me.hyperpods.bridge.backend.SharedEqEditCodec.decode(json) as
                me.hyperpods.bridge.backend.SharedEqEditCodec.Decoded.Edit).value
            if (edit.address != address || edit.sessionId != physicalSession) return -10
            eqWrites++; eqEdits += edit
            if (eqBandsResult == 0) {
                val pending = linkedMapOf<String, String>()
                for ((id, value) in mapOf("eq_enabled" to edit.target.enabled, "eq_low" to edit.target.low,
                    "eq_mid" to edit.target.mid, "eq_high" to edit.target.high)) {
                    pending["setting_${id}_state"] = "requested"
                    pending["setting_${id}_target"] = value.toString()
                }
                settingOverrides = settingOverrides + pending
            }
            return eqBandsResult
        }
        override fun isAdaptiveVolumeEnabled(): Boolean {
            if (failVolumeRead) throw IllegalStateException("fixture unread")
            return volume
        }
        override fun setAdaptiveVolumeEnabled(enabled: Boolean): Int { volumeWrites++; volume = enabled; return 0 }
    }
}
