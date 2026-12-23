package me.hyperpods.bridge.xposed

import android.app.Activity
import android.app.Application
import android.app.AlertDialog
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.CheckBox
import android.widget.RadioButton
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.time.Duration
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.R
import me.hyperpods.bridge.head.comms.HeadCommsProtocol
import me.hyperpods.bridge.head.comms.HeadCommunicationReadiness
import me.hyperpods.bridge.head.comms.HeadDedicatedComms
import me.hyperpods.bridge.head.comms.HeadModernCallStatus
import me.hyperpods.bridge.head.comms.IHeadCommsAuthorization
import me.hyperpods.bridge.head.comms.IHeadCommsHost
import me.hyperpods.bridge.head.comms.IHeadCommsResult
import me.hyperpods.bridge.ui.HeadGestureSettingsView
import me.hyperpods.bridge.ui.HeadGestureUiSession
import me.hyperpods.bridge.ui.HpControlBus
import me.hyperpods.bridge.ui.IosOptionRow
import me.hyperpods.bridge.ui.IosSwitch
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
import org.robolectric.shadows.ShadowAlertDialog

/** Uses both production surfaces; only the remote service and native host are replaced. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    qualifiers = "zh-rCN-w400dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class HeadGestureUiReplayTest {
    @After fun reset() {
        HpControlBus.attach(null)
        ModuleStrings.resetForTest()
        RuntimeEnvironment.setFontScale(1f)
    }

    @Test fun openingAndOfflineEditingNeverEnableOrPrepareImplicitly() {
        val api = Control()
        withApp(api) { activity, view ->
            assertFalse(api.state.getBoolean("enabled"))
            assertEquals(0, api.prepareCalls)
            assertEquals(0, api.trialStarts)
            val reversed = descendants(view).filterIsInstance<IosOptionRow>()
                .single { it.contentDescription == activity.getString(R.string.head_mapping_reversed) }
            assertTrue(reversed.performClick())
            assertTrue(api.state.getBoolean("reversed"))
            assertFalse(api.isConnected)
            assertFalse(api.state.getBoolean("enabled"))
            assertEquals(0, api.prepareCalls)
            val enable = descendants(view).filterIsInstance<IosSwitch>()
                .single { it.contentDescription == activity.getString(R.string.head_enable) }
            enable.performClick()
            assertTrue(api.state.getBoolean("enabled"))
            assertEquals(1, api.prepareCalls)
        }
    }

    @Test fun missingServiceHasNoInventedDefaultOrEnabledActions() {
        withApp(null) { _, view ->
            assertTrue(descendants(view).filterIsInstance<IosSwitch>().all { !it.isEnabled })
            assertTrue(descendants(view).filterIsInstance<IosOptionRow>().all { !it.isSelected && !it.isEnabled })
        }
    }

    @Test fun managerOnlyOpensOnExplicitClickAndStopsTrialOnBothSurfaces() {
        val api = Control()
        withApp(api) { activity, view ->
            assertEquals(0, api.scopeRequests)
            click(view, activity.getString(R.string.head_trial_start))
            click(view, activity.getString(R.string.head_scope_open))
            assertEquals(1, api.scopeRequests)
            assertEquals(1, api.trialStops)
            assertFalse(api.state.getBoolean("enabled"))
            assertEquals(0, api.prepareCalls)
        }
        withNative(api) { activity, root, _ ->
            assertEquals(1, api.scopeRequests)
            click(root, activity.getString(R.string.head_trial_start))
            click(root, activity.getString(R.string.head_trial_begin))
            nativeBack(root)
            click(root, activity.getString(R.string.head_setup))
            click(root, activity.getString(R.string.head_scope_title))
            click(root, activity.getString(R.string.head_scope_open))
            assertEquals(2, api.scopeRequests)
            assertEquals(2, api.trialStops)
            assertFalse(api.state.getBoolean("enabled"))
            assertEquals(0, api.prepareCalls)
        }
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    fun scopeSetupFitsBothNarrowLargeSurfaces() = scopeSetupScreens("scope-setup-zh-narrow-large")

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-night-mdpi")
    fun scopeSetupFitsBothDarkNarrowLargeSurfaces() = scopeSetupScreens("scope-setup-zh-dark-narrow-large")

    private fun scopeSetupScreens(name: String) = screenshots(name, 320, 1.8f) {
        state.putString("scope_setup_status", RuntimeEnvironment.getApplication().getString(R.string.head_scope_requested))
    }

    @Test fun trialWorksWhileDisabledAndStopsOnLeaving() {
        val api = Control()
        withApp(api) { activity, view ->
            click(view, activity.getString(R.string.head_trial_start))
            assertEquals(1, api.trialStarts)
            assertFalse(api.state.getBoolean("enabled"))
            activity.setContentView(TextView(activity))
            assertEquals(1, api.trialStops)
        }
    }

    @Test fun trialTimeoutAndCrossSurfaceSettingsRefresh() {
        val api = Control()
        var visible: Bundle? = null
        val session = HeadGestureUiSession({ api }, { visible = it }) { fail("unexpected service failure") }
        session.start()
        try {
            assertTrue(session.startTrial())
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(29))
            assertEquals(0, api.trialStops)
            api.state.putInt("lock_mode", 2)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            assertEquals(1, api.trialStops)
            assertEquals(2, visible!!.getInt("lock_mode"))
        } finally { session.stop() }
    }

    @Test fun hiddenAppAncestorStopsReadsAndTrialUntilItActuallyBecomesVisible() {
        val api = Control()
        withApp(api) { activity, view ->
            click(view, activity.getString(R.string.head_trial_start))
            assertEquals(1, api.trialStarts)
            val parent = view.parent as View
            parent.visibility = View.GONE
            assertTrue("the page remains attached to the visible window", view.isAttachedToWindow)
            assertEquals(View.VISIBLE, view.windowVisibility)
            assertFalse(view.isShown)
            val before = api.stateReads
            api.state.putBoolean("calls", false)
            repeat(3) {
                HpControlBus.notifyChanged()
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            }
            println("HEAD_HIDDEN_APP seconds=3 events=3 reads=${api.stateReads - before} stops=${api.trialStops}")
            assertEquals("hidden App pages must neither poll nor read bus events", before, api.stateReads)
            assertEquals("hiding cancels this page's trial immediately", 1, api.trialStops)
            view.visibility = View.INVISIBLE
            view.visibility = View.VISIBLE
            assertEquals("a visible child cannot resume inside a hidden ancestor", before, api.stateReads)
            parent.visibility = View.VISIBLE
            assertEquals("showing reads fresh state immediately", before + 1, api.stateReads)
            assertFalse(descendants(view).filterIsInstance<IosSwitch>().single {
                it.contentDescription == activity.getString(R.string.head_calls)
            }.isChecked)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            assertEquals("one resumed periodic reader", before + 2, api.stateReads)
            assertEquals(1, api.trialStarts)
            capture(view, "app-visible-after-hidden", 400)
        }
    }

    @Test fun hiddenNativeAncestorStopsReadsAndTrialUntilItActuallyBecomesVisible() {
        val api = Control()
        withNative(api) { activity, root, _ ->
            click(root, activity.getString(R.string.head_trial_start))
            click(root, activity.getString(R.string.head_trial_begin))
            val parent = root.findViewById<ViewGroup>(android.R.id.custom)
            parent.visibility = View.INVISIBLE
            val before = api.stateReads
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
            println("HEAD_HIDDEN_NATIVE seconds=3 reads=${api.stateReads - before} stops=${api.trialStops}")
            assertEquals("hidden native pages must not poll", before, api.stateReads)
            assertEquals("hiding cancels the native trial", 1, api.trialStops)
            parent.visibility = View.VISIBLE
            assertEquals(before + 1, api.stateReads)
            assertTrue(descendants(root).filterIsInstance<TextView>().any {
                it.text.toString() == activity.getString(R.string.head_trial_idle)
            })
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            assertEquals(before + 2, api.stateReads)
            assertEquals("resuming must not restart a trial", 1, api.trialStarts)
        }
    }

    @Test fun anInitiallyHiddenAppPageDoesNotReadUntilItsAncestorIsShown() {
        val api = Control()
        HpControlBus.attach(api)
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get().apply { setTheme(R.style.Theme_HyperPodsBridge) }
            val parent = ScrollView(activity).apply { visibility = View.GONE }
            val view = HeadGestureSettingsView(activity)
            parent.addView(view)
            activity.setContentView(parent)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
            assertTrue(view.isAttachedToWindow)
            assertFalse(view.isShown)
            assertEquals("attachment is not visible-page permission to poll", 0, api.stateReads)
            HpControlBus.notifyChanged()
            assertEquals(0, api.stateReads)
            parent.visibility = View.VISIBLE
            assertEquals(1, api.stateReads)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            assertEquals(2, api.stateReads)
        } finally { controller.close(); HpControlBus.attach(null) }
    }

    @Test fun nativeChildVisibilityDoesNotResumeWhileItsAncestorRemainsHidden() {
        val api = Control()
        withNative(api) { _, root, _ ->
            val parent = root.findViewById<ViewGroup>(android.R.id.custom)
            val content = descendants(parent).filterIsInstance<ScrollView>().single().getChildAt(0)
            parent.visibility = View.GONE
            val before = api.stateReads
            content.visibility = View.INVISIBLE
            content.visibility = View.VISIBLE
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
            assertEquals(before, api.stateReads)
            parent.visibility = View.VISIBLE
            assertEquals(before + 1, api.stateReads)
            content.visibility = View.GONE
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
            assertEquals(before + 1, api.stateReads)
            content.visibility = View.VISIBLE
            assertEquals(before + 2, api.stateReads)
        }
    }

    @Test fun removingAndReattachingAnAppPageRestoresOneReaderWithoutRestartingTrial() {
        val api = Control()
        withApp(api) { activity, view ->
            val parent = view.parent as ViewGroup
            click(view, activity.getString(R.string.head_trial_start))
            parent.removeView(view)
            val before = api.stateReads
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
            assertEquals(before, api.stateReads)
            assertEquals(1, api.trialStops)
            parent.addView(view)
            assertEquals(before + 1, api.stateReads)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
            assertEquals(before + 3, api.stateReads)
            assertEquals(1, api.trialStarts)
        }
    }

    @Test fun nativeUsesOfflineServiceAndDismissCancelsTrial() {
        val api = Control()
        withNative(api) { activity, root, host ->
            assertEquals(0, api.prepareCalls)
            val toggle = descendants(root).filterIsInstance<CompoundButton>()
                .single { it.contentDescription == activity.getString(R.string.head_notifications) }
            toggle.performClick()
            assertFalse(api.state.getBoolean("notifications"))
            click(root, activity.getString(R.string.head_trial_start))
            assertEquals(0, api.trialStarts)
            click(root, activity.getString(R.string.head_trial_begin))
            host.closeOpenNative()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, api.trialStops)
        }
    }

    @Test fun asyncTrialAcceptanceStillCancelsWhenPageLeavesBeforeAcknowledgement() {
        val api = Control().apply { deferTrialStart = true }
        val session = HeadGestureUiSession({ api }, {}) { fail("unexpected service failure") }
        session.start()
        try {
            assertTrue(session.startTrial())
            assertTrue(session.ownsTrial)
            session.stop()
            api.pendingTrialStarts.forEach { it() }
            assertEquals(1, api.trialStops)
            assertFalse(api.state.getBoolean("trial"))
        } finally { session.stop() }
    }

    @Test fun oldSurfaceCannotStopNewSurfaceTrial() {
        val api = Control()
        val old = HeadGestureUiSession({ api }, {}) { fail("unexpected service failure") }
        val next = HeadGestureUiSession({ api }, {}) { fail("unexpected service failure") }
        old.start(); next.start()
        try {
            old.startTrial(); next.startTrial(); old.stop()
            assertTrue(api.state.getBoolean("trial")); assertEquals(0, api.trialStops)
            next.stop(); assertEquals(1, api.trialStops)
        } finally { old.stop(); next.stop() }
    }

    @Test fun lightScreens() = screenshots("light", 400, 1f)
    @Test @Config(qualifiers = "zh-rCN-w400dp-h800dp-night-mdpi")
    fun darkScreens() = screenshots("dark", 400, 1f)
    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    fun narrowLargeScreens() = screenshots("narrow-large", 320, 1.8f)

    @Test @Config(qualifiers = "en-rUS-w320dp-h640dp-night-mdpi")
    fun englishNarrowLargeScreens() = screenshots("en-dark-narrow-large", 320, 1.8f)

    @Test fun nativeHomeKeepsDailyControlsAndMovesDetailsIntoFocusedScreens() {
        val api = Control()
        withNative(api) { activity, root, _ ->
            assertEquals(3, descendants(root).filterIsInstance<CompoundButton>().size)
            for (resource in listOf(R.string.head_scope_help, R.string.head_reply_flow,
                R.string.head_lock_source, R.string.head_prepare)) {
                assertFalse(descendants(root).filterIsInstance<TextView>().any {
                    it.text.toString() == activity.getString(resource)
                })
            }
            click(root, activity.getString(R.string.head_mapping))
            val choices = descendants(root).filterIsInstance<RadioButton>()
            assertEquals(2, choices.size)
            choices[1].performClick()
            assertTrue(api.state.getBoolean("reversed"))
            nativeBack(root)
            assertTrue(descendants(root).filterIsInstance<TextView>().any {
                it.text.toString() == activity.getString(R.string.head_mapping_reversed_short)
            })
            click(root, activity.getString(R.string.head_message_settings))
            click(root, activity.getString(R.string.head_lock_screen))
            descendants(root).filterIsInstance<RadioButton>()[2].performClick()
            assertEquals(2, api.state.getInt("lock_mode"))
            nativeBack(root)
            click(root, activity.getString(R.string.head_apps))
            val filter = descendants(root).filterIsInstance<EditText>().single()
            filter.setText("com.tencent.mm")
            val check = descendants(root).filterIsInstance<CheckBox>().single()
            check.performClick()
            assertFalse(api.state.getStringArrayList("apps")!!.contains("com.tencent.mm"))
            assertTrue(api.state.getStringArrayList("apps")!!.contains("com.tencent.mobileqq"))
            nativeBack(root)
            nativeBack(root)
            assertFalse(api.state.getBoolean("enabled"))
            assertEquals(0, api.prepareCalls)
            assertEquals(0, api.scopeRequests)
            assertEquals(0, api.trialStarts)
        }
    }

    @Test fun nativeEnablePreparesOnceAndOpensSetupAndTrialStopsOnBack() {
        val api = Control()
        withNative(api) { activity, root, _ ->
            descendants(root).filterIsInstance<CompoundButton>().single {
                it.contentDescription == activity.getString(R.string.head_enable)
            }.performClick()
            assertEquals(1, api.prepareCalls)
            assertTrue(api.state.getBoolean("enabled"))
            assertTrue(descendants(root).filterIsInstance<TextView>().any {
                it.text.toString() == activity.getString(R.string.head_prepare)
            })
            nativeBack(root)
            click(root, activity.getString(R.string.head_trial_start))
            click(root, activity.getString(R.string.head_trial_begin))
            assertEquals(1, api.trialStarts)
            nativeBack(root)
            assertEquals(1, api.trialStops)
            assertEquals(1, api.prepareCalls)
        }
    }

    @Test fun appTrialShowsOnlyCurrentRequestFeedback() {
        val api = Control().apply {
            deferTrialStart = true
            state.putString("interaction_status", "锁屏状态已变化")
            state.putString("trial_request_token", "previous-surface")
        }
        withApp(api) { activity, view ->
            fun shows(value: String) = descendants(view).filterIsInstance<TextView>()
                .any { it.text.toString() == value }
            val idle = activity.getString(R.string.head_trial_idle)
            assertTrue(shows(idle))
            assertFalse(shows("锁屏状态已变化"))
            click(view, activity.getString(R.string.head_trial_start))
            assertTrue(shows(idle))
            api.pendingTrialStarts.single().invoke()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            assertTrue(shows("请点头或摇头"))
            api.state.putString("interaction_status", "识别到点头")
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            assertTrue(shows("识别到点头"))
            api.state.putString("trial_token", "")
            api.state.putBoolean("trial", false)
            api.state.putString("interaction_status", "体验已结束")
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            assertTrue(shows("体验已结束"))
            api.state.putString("interaction_status", "锁屏状态已变化")
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            assertTrue(shows("体验已结束"))
            assertFalse(shows("锁屏状态已变化"))
            capture(view, "app-trial-scoped", 400)
            view.stopTrial()
            assertTrue(shows(idle))
            assertFalse(shows("体验已结束"))
            assertFalse(api.state.getBoolean("enabled"))
            assertEquals(0, api.prepareCalls)
        }
    }

    @Test fun appTrialKeepsRejectedRequestReason() {
        val api = Control().apply { rejectTrialStart = true }
        withApp(api) { activity, view ->
            click(view, activity.getString(R.string.head_trial_start))
            val labels = descendants(view).filterIsInstance<TextView>().map { it.text.toString() }
            assertTrue(labels.contains("耳机追踪尚未就绪"))
            assertTrue(labels.contains(activity.getString(R.string.head_trial_start)))
            assertFalse(labels.contains(activity.getString(R.string.head_trial_stop)))
            assertFalse(api.state.getBoolean("enabled"))
        }
    }

    @Test fun nativeTrialShowsOnlyCurrentRequestFeedback() {
        val api = Control().apply {
            deferTrialStart = true
            state.putString("interaction_status", "锁屏状态已变化")
            state.putString("trial_request_token", "previous-surface")
        }
        withNative(api) { activity, root, _ ->
            fun shows(value: String) = descendants(root).filterIsInstance<TextView>()
                .any { it.text.toString() == value }
            val idle = activity.getString(R.string.head_trial_idle)
            click(root, activity.getString(R.string.head_trial_start))
            assertTrue(shows(idle))
            assertFalse(shows("锁屏状态已变化"))
            click(root, activity.getString(R.string.head_trial_begin))
            assertTrue(shows(idle))
            assertFalse(shows("锁屏状态已变化"))
            api.pendingTrialStarts.single().invoke()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            assertTrue(shows("请点头或摇头"))
            api.state.putString("interaction_status", "识别到点头")
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            assertTrue(shows("识别到点头"))
            api.state.putString("trial_token", "")
            api.state.putBoolean("trial", false)
            api.state.putString("interaction_status", "体验已结束")
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            assertTrue(shows("体验已结束"))
            api.state.putString("interaction_status", "锁屏状态已变化")
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            assertTrue(shows("体验已结束"))
            assertFalse(shows("锁屏状态已变化"))
            nativeBack(root)
            click(root, activity.getString(R.string.head_trial_start))
            assertTrue(shows(idle))
            assertFalse(shows("体验已结束"))
            assertFalse(api.state.getBoolean("enabled"))
            assertEquals(0, api.prepareCalls)
        }
    }

    @Test fun nativeTrialKeepsRejectedRequestReason() {
        val api = Control().apply { rejectTrialStart = true }
        withNative(api) { activity, root, _ ->
            click(root, activity.getString(R.string.head_trial_start))
            click(root, activity.getString(R.string.head_trial_begin))
            val labels = descendants(root).filterIsInstance<TextView>().map { it.text.toString() }
            assertTrue(labels.contains("耳机追踪尚未就绪"))
            assertTrue(labels.contains(activity.getString(R.string.head_trial_begin)))
            assertFalse(labels.contains(activity.getString(R.string.head_trial_stop)))
            assertFalse(api.state.getBoolean("enabled"))
        }
    }

    @Test fun nativeMissingServiceLeavesHelpReachableAndSettingsDisabled() {
        withNative(null) { activity, root, _ ->
            assertTrue(descendants(root).filterIsInstance<CompoundButton>().all { !it.isEnabled })
            click(root, activity.getString(R.string.head_mapping))
            assertTrue(descendants(root).filterIsInstance<RadioButton>().all { !it.isEnabled && !it.isChecked })
            nativeBack(root)
            click(root, activity.getString(R.string.head_setup))
            assertFalse(descendants(root).filterIsInstance<TextView>()
                .single { it.text.toString() == activity.getString(R.string.head_prepare) }.isEnabled)
            assertTrue(descendants(root).filterIsInstance<TextView>()
                .single { it.text.toString() == activity.getString(R.string.head_notification_access) }.isEnabled)
        }
    }

    @Test fun systemBackReturnsWithinEditorBeforeClosing() {
        val api = Control()
        withNative(api) { activity, root, _ ->
            click(root, activity.getString(R.string.head_trial_start))
            click(root, activity.getString(R.string.head_trial_begin))
            val dialog = ShadowAlertDialog.getLatestAlertDialog()
            dialog.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_BACK))
            dialog.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_BACK))
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(dialog.isShowing)
            assertEquals(1, api.trialStops)
            assertTrue(descendants(root).filterIsInstance<CompoundButton>().any {
                it.contentDescription == activity.getString(R.string.head_enable)
            })
        }
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    fun replyReadinessFitsBothNarrowLargeSurfaces() = replyReadinessScreens("reply-readiness-narrow-large")

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-night-mdpi")
    fun replyReadinessFitsBothDarkNarrowLargeSurfaces() = replyReadinessScreens("reply-readiness-dark-narrow-large")

    private fun replyReadinessScreens(name: String) {
        screenshots(name, 320, 1.8f) {
            state.putString("adapter_status", "微信：普通消息回复桥接已连接；以本条通知真实会话为准，实际发送待验\n" +
                "QQ：QQ 专用文本回复已连接；缺少通知快捷回复时使用，原应用授权与实际发送待验\n" +
                "短信：定向回复已连接，普通短信发送待验；私密短信需在原应用解锁，进入会话后原通知失效，暂不支持口述；RCS／米信仅报告已提交")
        }
    }

    private fun screenshots(name: String, width: Int, fontScale: Float, setup: Control.() -> Unit = {}) {
        RuntimeEnvironment.setFontScale(fontScale)
        withApp(Control().apply(setup)) { _, view -> capture(view, "app-$name", width) }
        withNative(Control().apply(setup)) { activity, root, _ ->
            captureNative(root, "native-$name-home")
            click(root, activity.getString(R.string.head_mapping))
            captureNative(root, "native-$name-mapping", choices = true)
            nativeBack(root)
            click(root, activity.getString(R.string.head_message_settings))
            captureNative(root, "native-$name-messages")
            click(root, activity.getString(R.string.head_lock_screen))
            captureNative(root, "native-$name-lock", choices = true)
            nativeBack(root); nativeBack(root)
            click(root, activity.getString(R.string.head_setup))
            captureNative(root, "native-$name-setup")
            click(root, activity.getString(R.string.head_scope_title))
            captureNative(root, "native-$name-scope")
            nativeBack(root)
            click(root, activity.getString(R.string.head_connection_status))
            captureNative(root, "native-$name-status")
            click(root, activity.getString(R.string.head_status_adapter))
            captureNative(root, "native-$name-adapter")
            nativeBack(root); nativeBack(root); nativeBack(root)
            click(root, activity.getString(R.string.head_trial_start))
            captureNative(root, "native-$name-trial")
        }
    }

    @Test @Config(qualifiers = "w320dp-h640dp-mdpi")
    fun ordinaryCallReadinessFitsBothNarrowLargeSurfaces() = ordinaryCallScreens("ordinary-call-narrow-large")

    @Test @Config(qualifiers = "w320dp-h640dp-night-mdpi")
    fun ordinaryCallReadinessFitsBothDarkNarrowLargeSurfaces() = ordinaryCallScreens("ordinary-call-dark-narrow-large")

    private fun ordinaryCallScreens(name: String) = screenshots(name, 320, 1.8f) {
        state.putString("adapter_status", "微信：普通语音／视频来电桥接已连接；需原来电页面可操作，实际接听／拒绝待验；现代通话路径未就绪\n" +
            "QQ：QQ 来电动作已暂停：原生延迟回调和通话引擎尚未验证来电代次绑定与旧动作撤销\n" +
            "短信：定向回复已连接，普通短信发送待验；私密短信需在原应用解锁，进入会话后原通知失效，暂不支持口述；RCS／米信仅报告已提交")
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    fun modernCallReadinessFitsBothNarrowLargeSurfaces() = modernCallScreens("modern-call-zh-narrow-large")

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-night-mdpi")
    fun modernCallReadinessFitsBothDarkNarrowLargeSurfaces() = modernCallScreens("modern-call-zh-dark-narrow-large")

    private fun modernCallScreens(name: String) {
        val app = RuntimeEnvironment.getApplication()
        val pkg = "com.tencent.mm"
        val expected = HeadCommsProtocol.versions.getValue(pkg)
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = pkg
            applicationInfo = ApplicationInfo().apply { packageName = pkg; uid = 12002 }
            versionName = expected.first; setLongVersionCode(expected.second)
        })
        HeadDedicatedComms.clear()
        val host = object : IHeadCommsHost.Stub() {
            override fun configure(settings: Bundle) = Unit
            override fun isValid(target: String) = true
            override fun prepareReply(target: String, result: IHeadCommsAuthorization) = Unit
            override fun perform(target: String, action: Int, text: String?, result: IHeadCommsResult) = Unit
            override fun cancel(target: String) = Unit
        }
        try {
            val connection = HeadDedicatedComms.register(app, pkg, host)
            HeadDedicatedComms.capabilities(connection, HeadCommsProtocol.CAP_CALLS or
                HeadCommsProtocol.CAP_ORDINARY_CALLS or HeadCommsProtocol.CAP_MODERN_CALLS)
            for ((label, phase, reason) in listOf(Triple("ready", HeadModernCallStatus.READY, 0),
                Triple("failed", HeadModernCallStatus.FAILED, 5))) {
                HeadDedicatedComms.modernCallState(connection, phase, reason)
                val status = HeadCommunicationReadiness.apps(app).single { it.packageName == pkg }
                screenshots("$name-$label", 320, 1.8f) {
                    state.putString("adapter_status", "微信：${status.callReason}")
                }
            }
        } finally { HeadDedicatedComms.clear() }
    }

    private fun capture(view: View, name: String, width: Int) {
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        assertTrue("$name content must have a measured height", view.measuredHeight > 0)
        view.layout(0, 0, width, view.measuredHeight)
        descendants(view).filterIsInstance<TextView>().filter { it.visibility == View.VISIBLE && it.width > 0 }.forEach {
            val layout = it.layout ?: return@forEach
            for (line in 0 until layout.lineCount) assertEquals("$name clipped text: ${it.text}", 0, layout.getEllipsisCount(line))
        }
        val bitmap = Bitmap.createBitmap(width, view.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(if (name.contains("dark")) 0xFF111111.toInt() else 0xFFF2F2F7.toInt())
        view.draw(canvas)
        val file = evidenceFile(name)
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private fun captureNative(root: View, name: String, choices: Boolean = false) {
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        repeat(5) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32)) }
        assertTrue(root.width > 0 && root.height > 0)
        val custom = root.findViewById<ViewGroup>(android.R.id.custom)
        val scroll = descendants(custom).filterIsInstance<ScrollView>().single()
        val content = scroll.getChildAt(0)
        val labels = descendants(content).filterIsInstance<TextView>().filter { it.isShown }
        labels.forEach { text ->
            val layout = requireNotNull(text.layout) { "$name missing text layout: ${text.text}" }
            assertTrue("$name text height clipped: ${text.text}",
                layout.height <= text.height - text.compoundPaddingTop - text.compoundPaddingBottom)
            for (line in 0 until layout.lineCount) {
                assertEquals("$name ellipsized: ${text.text}", 0, layout.getEllipsisCount(line))
                assertTrue("$name text exceeds width: ${text.text}",
                    layout.getLineMax(line) <= layout.width + 1f)
            }
        }
        val done = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
        val visible = Rect()
        assertTrue("$name navigation button hidden", done.getGlobalVisibleRect(visible))
        assertEquals("$name navigation button clipped", done.height, visible.height())
        if (choices) {
            val rows = descendants(content).filterIsInstance<RadioButton>()
            assertTrue(rows.size in 2..3)
            // Verify every choice can be fully reached in the actual constrained dialog.
            rows.forEach { row ->
                scroll.scrollTo(0, row.top)
                repeat(3) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32)) }
                assertTrue("$name choice unreachable: ${row.text}", row.getGlobalVisibleRect(visible))
                assertEquals("$name choice clipped: ${row.text}", row.height, visible.height())
            }
            scroll.scrollTo(0, 0)
        }
        repeat(3) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32)) }
        writeBitmap(root, name)
        if (content.height > scroll.height) {
            scroll.scrollTo(0, content.height)
            repeat(3) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32)) }
            val group = content as ViewGroup
            val last = (0 until group.childCount).map(group::getChildAt).last { it.isShown && it.height > 0 }
            assertTrue("$name bottom content unreachable", last.getGlobalVisibleRect(visible))
            assertTrue("$name bottom content behind button", visible.bottom <=
                IntArray(2).also { done.getLocationOnScreen(it) }[1])
            writeBitmap(root, "$name-bottom")
        }
    }

    private fun writeBitmap(view: View, name: String) {
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        evidenceFile(name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private fun evidenceFile(name: String) = File(
        System.getenv("HP_RENDER_EVIDENCE_DIR") ?: "build/ui-render/head-gestures", "$name.png")
        .apply { parentFile.mkdirs() }

    private fun nativeBack(root: View) {
        root.findViewById<TextView>(android.R.id.button2).performClick()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun withApp(api: Control?, block: (Activity, HeadGestureSettingsView) -> Unit) {
        HpControlBus.attach(api)
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get().apply { setTheme(R.style.Theme_HyperPodsBridge) }
            val view = HeadGestureSettingsView(activity)
            activity.setContentView(ScrollView(activity).apply { addView(view) })
            shadowOf(Looper.getMainLooper()).idle()
            block(activity, view)
        } finally { controller.close(); HpControlBus.attach(null) }
    }

    private fun withNative(api: Control?, block: (Activity, View, Host) -> Unit) {
        ModuleStrings.resetForTest()
        ModuleStrings::class.java.getDeclaredField("moduleContext").apply {
            isAccessible = true; set(null, RuntimeEnvironment.getApplication())
        }
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val host = Host(api)
        try {
            val activity = controller.get().apply {
                val night = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
                    android.content.res.Configuration.UI_MODE_NIGHT_YES
                (getSystemService(Context.UI_MODE_SERVICE) as android.app.UiModeManager).nightMode =
                    if (night) android.app.UiModeManager.MODE_NIGHT_YES else android.app.UiModeManager.MODE_NIGHT_NO
                setTheme(if (night) android.R.style.Theme_Material else android.R.style.Theme_Material_Light)
            }
            NativeHeadGestureEditor(host).show(activity, Any())
            shadowOf(Looper.getMainLooper()).idle()
            val dialog = ShadowAlertDialog.getLatestAlertDialog()
            assertNotNull(dialog)
            block(activity, dialog.window!!.decorView, host)
        } finally { host.closeOpenNative(); controller.close() }
    }

    private fun click(root: View, label: String) {
        val text = descendants(root).filterIsInstance<TextView>().single { it.text.toString() == label }
        var target: View = text
        while (!target.isClickable && target.parent is View) target = target.parent as View
        assertTrue("no clickable view found for $label", target.isClickable)
        assertTrue(target.performClick())
    }
    private fun descendants(root: View): List<View> = listOf(root) + if (root is ViewGroup)
        (0 until root.childCount).flatMap { descendants(root.getChildAt(it)) } else emptyList()

    private class Control : IAirPodsControl.Default() {
        val state = Bundle().apply {
            putBoolean("enabled", false); putBoolean("calls", true); putBoolean("notifications", true)
            putBoolean("reversed", false); putInt("lock_mode", 0)
            putStringArrayList("apps", arrayListOf("com.tencent.mm", "com.tencent.mobileqq", "com.android.mms"))
            putString("headset_status", "未连接耳机")
            putString("voice_status", "小爱未连接，请检查作用域")
            putString("notification_status", "未授权通知使用权")
            putString("call_status", "等待准备通话权限")
            putString("adapter_status", "微信、QQ 与短信适配状态待核实")
        }
        var prepareCalls = 0
        var scopeRequests = 0
        var trialStarts = 0
        var trialStops = 0
        var deferTrialStart = false
        var rejectTrialStart = false
        val pendingTrialStarts = mutableListOf<() -> Unit>()
        var stateReads = 0
        override fun getHeadGestureState(): Bundle { stateReads++; return Bundle(state) }
        override fun configureHeadGestures(settings: Bundle?): Int { state.putAll(settings!!); return 0 }
        override fun prepareHeadGestures(): Int { prepareCalls++; return 0 }
        override fun openHeadGestureScopeManager(): Int { scopeRequests++; return 0 }
        override fun setHeadGestureTrial(token: String?, enabled: Boolean): Int {
            val update: () -> Unit = {
                if (enabled) {
                    trialStarts++
                    state.putString("trial_request_token", token)
                    state.putString("trial_token", if (rejectTrialStart) "" else token)
                    state.putBoolean("trial", !rejectTrialStart)
                    state.putString("interaction_status", if (rejectTrialStart) "耳机追踪尚未就绪" else "请点头或摇头")
                } else if (state.getString("trial_token") == token) {
                    trialStops++
                    state.putString("trial_token", "")
                    state.putBoolean("trial", false)
                }
            }
            if (deferTrialStart) pendingTrialStarts += update else update()
            return 0
        }
    }

    private class Host(override val control: IAirPodsControl?) : NativeEditorHost {
        private var dialog: NativeDialogFactory.HpDialog? = null
        override fun controlSession() = 0L to ""
        override fun controlOrRetry(ctx: Context, tag: String?, retry: () -> Unit): IAirPodsControl? =
            error("Head gesture settings must remain editable offline")
        override fun nativeEditGuard(ctx: Context, api: IAirPodsControl): () -> Boolean = { error("No headset guard for local settings") }
        override fun announceControlUnavailable(ctx: Context, c: IAirPodsControl) = Unit
        override fun supportedModelCaps() = emptySet<String>()
        override fun showDialog(dialog: NativeDialogFactory.HpDialog) { closeOpenNative(); this.dialog = dialog; dialog.show() }
        override fun closeOpenNative() { dialog?.dismiss(); dialog = null }
        override fun refresh(screen: Any?) = Unit
    }
}
