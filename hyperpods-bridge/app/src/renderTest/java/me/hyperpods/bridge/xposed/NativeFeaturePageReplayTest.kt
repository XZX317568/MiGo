package me.hyperpods.bridge.xposed

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ProviderInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Binder
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.preference.CheckBoxPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceManager
import androidx.preference.PreferenceScreen
import androidx.preference.PreferenceGroupAdapter
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentLinkedQueue
import me.hyperpods.bridge.ModuleContract
import me.hyperpods.bridge.IAirPodsCallback
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.service.VendorPrefProvider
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
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowContentResolver

/** Runs the extracted owners and real AndroidX Preferences through recording IPC boundaries. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    qualifiers = "zh-rCN-w360dp-h720dp-notnight-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NativeFeaturePageReplayTest {
    private val activityController = Robolectric.buildActivity(Activity::class.java)
    private lateinit var page: NativeFeaturePageSession
    private lateinit var host: Context
    private lateinit var fragment: HostFragment
    private lateinit var services: Services
    private val api = Control()
    private lateinit var lease: DeviceSupportRegistry.Lease

    class HostFragment(val activity: Activity, val context: Context) {
        var mAddress = ADDRESS
        var view: View = FrameLayout(context)
        val preferenceManager = PreferenceManager(context)
        var preferenceScreen: PreferenceScreen = preferenceManager.createPreferenceScreen(context)
    }

    @Before fun setUp() {
        SupportLeaseFixture.resetHost()
        DeviceSupport::class.java.getDeclaredField("installed").apply { isAccessible = true }.setBoolean(DeviceSupport, false)
        DeviceSupport::class.java.getDeclaredField("lastActive").apply { isAccessible = true }.set(DeviceSupport, null)
        lease = SupportLeaseFixture.grant(ADDRESS, session = SESSION)
        val activity = activityController.setup().visible().get()
        activity.intent = Intent().putExtra("address", ADDRESS)
        activity.setTheme(androidx.appcompat.R.style.Theme_AppCompat_Light)
        services = Services(activity.applicationContext)
        host = object : ContextWrapper(activity) {
            override fun getApplicationContext(): Context = services
        }
        SystemEnhancementGate.install(services)
        setEnhancementState(false, notify = false)
        fragment = HostFragment(activity, host)
        activity.setContentView(fragment.view)
        page = NativeFeaturePageSession(snapshotReader = ReplaySnapshotReader.create())
        ModuleStrings.resetForTest()
        ModuleStrings::class.java.getDeclaredField("moduleContext").apply {
            isAccessible = true
            set(null, RuntimeEnvironment.getApplication())
        }
    }

    @After fun tearDown() {
        RuntimeEnvironment.setFontScale(1f)
        page.releasePage()
        awaitSubscriptions()
        SettingsInjector.releasePageForActivity(activityController.get())
        activityController.close()
        ModuleStrings.resetForTest()
    }

    class NullableTitle {
        var current: CharSequence? = "initial"
        fun setTitle(value: Int) { error("null cannot select a resource id overload: $value") }
        fun setTitle(value: CharSequence?) { current = value }
    }

    @Test fun recordingXposedBoundaryNeverPassesNullToAPrimitiveOverload() {
        val call = Class.forName("de.robv.android.xposed.XposedHelpers").getMethod(
            "callMethod", Any::class.java, String::class.java, Array<Any>::class.java)
        val target = NullableTitle()
        call.invoke(null, target, "setTitle", arrayOf<Any?>(null))
        assertNull(target.current)
        call.invoke(null, target, "setTitle", arrayOf<Any?>("visible"))
        assertEquals("visible", target.current)
    }

    private fun startPage() {
        page.onFragmentUi(fragment)
        services.deliver(api)
        idle(1_100)
        assertNotNull("实际装配应创建原生导航: " + org.robolectric.shadows.ShadowLog.getLogs()
            .filter { it.tag.startsWith("HyperPods/") }.joinToString("\n") { it.msg }, page.nativeNavigator)
    }

    /** Supply the already authenticated gate result; invalidate any older provider read. */
    private fun setEnhancementState(paused: Boolean?, notify: Boolean = true) {
        val state = SystemEnhancementGate::class.java.getDeclaredField("state")
            .apply { isAccessible = true }.get(SystemEnhancementGate) as EnhancementGateState
        if (paused == null) state.acceptRead(state.beginRead(), null) else state.acceptUserState(paused)
        if (notify) DeviceSupport::class.java.getDeclaredMethod("notifyChanged", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(DeviceSupport, true)
    }

    private var supportSequence = 1L
    private fun support(active: Boolean, session: Long = api.session, invalidated: Boolean = false) {
        val now = android.os.SystemClock.elapsedRealtime()
        RuntimeEnvironment.getApplication().sendBroadcast(Intent(me.hyperpods.bridge.protocol.DeviceSupportChannel.ACTION)
            .putExtra("address", ADDRESS).putExtra("model", api.model).putExtra("session", session)
            .putExtra("active", active).putExtra("invalidate", invalidated)
            .putExtra("publisher", lease.publisher).putExtra("sequence", ++supportSequence)
            .putExtra("sent", now).putExtra("lease_at", now), me.hyperpods.bridge.protocol.DeviceSupportChannel.PERMISSION)
        idle(1)
    }

    private fun row(key: String): Preference = requireNotNull(page.nativeNavigator?.find(key) as? Preference)
    private fun idle(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)

    private fun awaitSubscriptions() {
        val worker = NativeFeaturePageSession::class.java.getDeclaredField("callbackWorker")
            .apply { isAccessible = true }.get(page) as java.util.concurrent.ExecutorService
        worker.submit {}.get(5, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun aHundredRealPreferencePaintsNeverReadTheRemoteServiceOnMain() {
        startPage()
        val navigator = requireNotNull(page.nativeNavigator)
        // Conversation is a tone detail. Materialize the real row before measuring repaints.
        navigator.open("tone"); idle(100)
        assertTrue(row(KEY_CONVERSATION).isEnabled)
        api.mainReads.clear()
        val reads = api.snapshotReads
        repeat(100) {
            page.renderer.syncPreferenceStates(navigator.currentScreen)
            page.refreshListeningPresentation()
        }
        idle(1)
        assertTrue("presentation called remote getters: ${api.mainReads}", api.mainReads.isEmpty())
        assertEquals("ordinary presentation refresh does not request another capture", reads, api.snapshotReads)
        assertTrue(row(KEY_CONVERSATION).isEnabled)
        assertTrue(api.writes.isEmpty())
    }

    @Test fun aRenderCapturesOneImmutableValueForVisibilityAndAllRows() {
        val screen = fragment.preferenceScreen
        val row = CheckBoxPreference(host).apply { key = KEY_CONVERSATION }
        screen.addPreference(row)
        val values = NativeUiValues(sharedReadbackFixture(me.hyperpods.bridge.backend.ControlUiSnapshot(
            SESSION, 1, ADDRESS, true, 0, mapOf("model_number" to "A3049"),
            booleanValues = mapOf("conversation" to true))))
        var captures = 0
        val renderer = NativeFeatureStateRenderer({ captures++; values },
            { root, key -> (root as PreferenceScreen).findPreference<Preference>(key) }, {})
        renderer.syncPreferenceStates(screen)
        assertEquals(1, captures)
        assertTrue(row.isVisible)
        assertTrue(row.isEnabled)
    }

    @Test fun aHundredOfflinePaintsRetainSameDeviceHistoryWithoutRemoteReadsOrWriteAuthority() {
        api.snapshotOverride = me.hyperpods.bridge.backend.ControlUiSnapshot(
            SESSION, 1, ADDRESS, true, 0, textValues = mapOf(
                "model_number" to "A3049", "model_name" to "AirPods Pro 2",
                "setting_conversation_state" to "confirmed",
                "setting_conversation_confirmed" to "true"))
        startPage()
        val conversation = row(KEY_CONVERSATION)
        val widget = conversation.widgetLayoutResource
        val oldGuard = page.nativeEditGuard(host, api)
        api.snapshotOverride = requireNotNull(api.snapshotOverride).copy(connected = false)
        api.push(false); idle(1)
        support(active = false)
        idle(100) // Finish the one capture requested by the disconnect/lease transition.
        api.mainReads.clear()
        val reads = api.snapshotReads
        repeat(100) {
            page.renderer.syncPreferenceStates(fragment.preferenceScreen)
            page.refreshListeningPresentation()
        }
        idle(100) // Include the reader window so a paint-triggered capture would be observable.
        assertTrue("offline history called remote getters: ${api.mainReads}", api.mainReads.isEmpty())
        assertEquals(reads, api.snapshotReads)
        assertSame(conversation, row(KEY_CONVERSATION))
        assertEquals(widget, conversation.widgetLayoutResource)
        assertTrue(conversation.javaClass.getMethod("isChecked").invoke(conversation) as Boolean)
        assertEquals(ModuleStrings.resolve(host, "row_conversation_sub") + " · " +
            ModuleStrings.resolve(host, "setting_value_recalled"), conversation.summary)
        assertFalse(conversation.isEnabled)
        assertFalse(oldGuard())
        assertFalse(conversation.callChangeListener(false))
        assertNull(page.settingValues())
        assertTrue(api.writes.isEmpty())
    }

    @Test fun slowCallbackRegistrationCannotBlockThePageOrReviveAReleasedBinding() {
        page.onFragmentUi(fragment)
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        api.registerEntered = entered
        api.registerRelease = release
        services.deliver(api, await = false)
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            var responded = false
            android.os.Handler(Looper.getMainLooper()).post { responded = true }
            idle(100)
            assertTrue(responded)
            assertNotNull(page.nativeNavigator)
            page.releasePage()
        } finally { release.countDown() }
        awaitSubscriptions()
        assertNull(api.callback)
        assertNull(page.control)
        assertNull(page.nativeNavigator)
        assertFalse("subscription IPC runs on the worker", api.registrationOnMain)
    }

    @Test fun releasingBeforeTheSubscriptionWorkerStartsNeverRegistersTheOldPage() {
        val worker = NativeFeaturePageSession::class.java.getDeclaredField("callbackWorker")
            .apply { isAccessible = true }.get(page) as java.util.concurrent.ExecutorService
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        worker.execute { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        try {
            page.onFragmentUi(fragment)
            services.deliver(api, await = false)
            page.releasePage()
        } finally { release.countDown() }
        awaitSubscriptions()
        assertEquals(0, api.subscriptions)
        assertNull(api.callback)
        assertNull(page.control)
    }

    @Test fun pausingCancelsAnAlreadyQueuedPresentationRefresh() {
        startPage()
        val preference = row(KEY_CONVERSATION)
        preference.summary = "unchanged while hidden"
        page.refreshListeningPresentation()
        page.pause()
        idle(500)
        assertEquals("unchanged while hidden", preference.summary)
    }

    @Test fun revocationWithdrawsAPausedPageAndReactivationWaitsForItsResume() {
        startPage()
        val formerRow = row(KEY_CONVERSATION)
        val formerGuard = page.nativeEditGuard(host, api)
        page.pause()
        SystemEnhancementGateFixture.setPaused(true)
        SystemEnhancementGate::class.java.getDeclaredMethod("changed").apply { isAccessible = true }
            .invoke(SystemEnhancementGate)
        idle(100)
        assertNull(page.nativeNavigator)
        assertSame(fragment, page.activeFragment)
        assertFalse(formerRow.callChangeListener(true))
        SystemEnhancementGateFixture.setPaused(false)
        SystemEnhancementGate::class.java.getDeclaredMethod("changed").apply { isAccessible = true }
            .invoke(SystemEnhancementGate)
        idle(100)
        assertNull("a valid support record does not resume a hidden page", page.nativeNavigator)
        assertFalse(formerGuard())
        page.onFragmentUi(fragment)
        idle(1_100)
        assertNotNull(page.nativeNavigator)
        assertTrue(row(KEY_CONVERSATION).isEnabled)
        assertEquals(1, services.binds)
        assertTrue(api.writes.isEmpty())
    }

    @Test fun pauseCancelsAnEditorRetryEvenIfTheServiceArrivesBeforeResume() {
        // Exercise the pending-initialization window, before a visible page can build navigation.
        activityController.get().setContentView(FrameLayout(host))
        page.onFragmentUi(fragment)
        assertNull(page.nativeNavigator)
        var retries = 0
        assertNull(page.controlOrRetry(host, "pause replay") { retries++ })
        page.pause()
        services.deliver(api)
        idle(1_100)
        assertEquals(0, retries)
        assertNull(page.nativeNavigator)
        activityController.get().setContentView(fragment.view)
        page.onFragmentUi(fragment)
        idle(1_100)
        assertNotNull(page.nativeNavigator)
        assertEquals("resume refreshes the page, not the former editor request", 0, retries)
    }

    @Test fun preferenceTypeRemembersOnlySuccessfulMatchesForTheRequestingLoader() {
        class Loader : ClassLoader(Preference::class.java.classLoader) {
            var misses = 0
            override fun loadClass(name: String): Class<*> {
                if (name == "host.Absent") {
                    misses++
                    throw ClassNotFoundException(name)
                }
                return super.loadClass(name)
            }
        }
        val first = Loader()
        val next = Loader()
        val type = NativePreferenceType("host.Absent", Preference::class.java.name)
        repeat(4) { assertSame(Preference::class.java, type.resolve(first)) }
        assertEquals(1, first.misses)
        assertNull(type.cached(next))
        assertSame(Preference::class.java, type.resolve(next))
        assertEquals(1, next.misses)
        val unavailable = NativePreferenceType("host.Absent")
        repeat(2) { assertNull(unavailable.resolve(next)) }
        assertEquals(3, next.misses)
    }

    @Test fun firstAttachmentBuildsTheDirectoryBeforeTheDelayedRetryAndOnlyOnce() {
        val activity = activityController.get()
        activity.setContentView(FrameLayout(activity))
        page.onFragmentUi(fragment)
        assertNull(page.nativeNavigator)
        activity.setContentView(fragment.view)
        assertNull("Do not build the preference tree in the host traversal", page.nativeNavigator)
        idle(1)
        val navigator = requireNotNull(page.nativeNavigator)
        assertNotNull(navigator.find("hyperpods_page_entry_tone"))
        assertNull(navigator.find(KEY_GRP_LISTEN))
        assertNull(navigator.find(KEY_MIC))
        services.deliver(api)
        idle(1100)
        assertSame(navigator, page.nativeNavigator)
        assertEquals(1, services.binds)
        assertTrue(api.writes.isEmpty())
    }

    @Test fun attachedNestedHostRowsRetainTheirOriginalStateOnRelease() {
        val parent = PreferenceCategory(host).apply { key = "native_parent" }
        fragment.preferenceScreen.addPreference(parent)
        val leaf = Preference(host).apply { key = "native_name"; title = "重命名"; summary = "before" }
        parent.addPreference(leaf)
        assertEquals(1, NativePreferenceAccess.groupSize(parent))
        assertNull(NativePreferenceAccess.groupSize(leaf))
        startPage()
        assertEquals("名称", leaf.title)
        page.releasePage()
        assertSame(parent, leaf.parent)
        assertEquals("重命名", leaf.title)
        assertEquals("before", leaf.summary)
        assertTrue(api.writes.isEmpty())
    }

    @Test fun pauseCancelsQueuedDirectoryAfterAttach() {
        val activity = activityController.get()
        activity.setContentView(FrameLayout(activity))
        page.onFragmentUi(fragment)
        activity.setContentView(fragment.view)
        page.pause()
        idle(1100)
        assertNull(page.nativeNavigator)
        assertEquals(0, services.binds)
        assertTrue(api.writes.isEmpty())
    }

    @Test fun pausedBeforeFirstAttachDoesNotBuildOrSubscribe() {
        val activity = activityController.get()
        activity.setContentView(FrameLayout(activity))
        page.onFragmentUi(fragment)
        page.pause()
        activity.setContentView(fragment.view)
        idle(1100)
        assertNull(page.nativeNavigator)
        assertEquals(0, services.binds)
        assertTrue(api.writes.isEmpty())
    }

    @Test fun appleHierarchyKeepsCoreCareAndNamedExtensionsInSeparateNativeCards() {
        startPage()
        fun entries(key: String): List<String> {
            val category = requireNotNull(fragment.preferenceScreen.findPreference<PreferenceCategory>(key))
            return (0 until category.preferenceCount).map { category.getPreference(it).key }
        }
        assertEquals(listOf("hyperpods_page_entry_tone", "hyperpods_page_entry_control", "hyperpods_page_entry_a11y"),
            entries("hyperpods_navigation"))
        assertEquals(listOf("hyperpods_page_entry_adv", "hyperpods_page_entry_find"),
            entries("hyperpods_navigation_care"))
        assertEquals(listOf("hyperpods_page_entry_connect", "hyperpods_page_entry_call", "hyperpods_page_entry_presentation",
            "hyperpods_page_entry_experiments"), entries("hyperpods_navigation_extensions"))
        assertEquals("音频与路径", row("hyperpods_page_entry_tone").title.toString())
        assertTrue(api.writes.isEmpty())
    }

    @Test fun gestureCardOpensActionsAndOneSharedModeListOnTheFirstTap() {
        startPage()
        val navigator = requireNotNull(page.nativeNavigator)
        navigator.open("control"); idle(100)
        val group = requireNotNull((navigator.currentScreen as PreferenceScreen)
            .findPreference<PreferenceCategory>(groupKeyOf(SEC_CONTROL)))
        assertEquals(listOf(KEY_CONTROLS_GESTURES, KEY_HOLD_RIGHT, KEY_HOLD_MODES),
            (0 until group.preferenceCount).map { group.getPreference(it).key })
        for (key in listOf(KEY_CONTROLS_GESTURES, KEY_HOLD_RIGHT, KEY_HOLD_MODES)) {
            val pref = row(key)
            assertTrue(pref.isEnabled && pref.isVisible)
            assertTrue(pref.onPreferenceClickListener!!.onPreferenceClick(pref))
            idle(20)
            val dialog = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
            assertTrue(dialog.isShowing)
            if (key == KEY_HOLD_MODES) {
                assertEquals(android.widget.ListView.CHOICE_MODE_MULTIPLE, dialog.listView.choiceMode)
            } else {
                val options = (0 until dialog.listView.count).map { dialog.listView.adapter.getItem(it).toString() }
                assertTrue(options.any { it.contains(ModuleStrings.resolve(host, "inject_hold_action_assistant")) })
                assertTrue(options.any { it.contains(ModuleStrings.resolve(host, "inject_hold_action_listening")) })
            }
            dialog.cancel(); idle(20)
            assertSame(pref, navigator.find(key))
        }
        assertTrue(api.writes.isEmpty())
    }

    @Test fun appleHierarchyMovesExistingAudioBatteryAndDisplayControlsWithoutWriting() {
        startPage()
        val navigator = requireNotNull(page.nativeNavigator)
        fun screen(key: String): PreferenceScreen {
            navigator.open(key); idle(100)
            return navigator.currentScreen as PreferenceScreen
        }
        val sound = screen("tone")
        for (key in listOf(KEY_ADAPTIVE_VOLUME, KEY_CONVERSATION, KEY_EQUALIZER, KEY_EAR_DETECTION, KEY_MIC, KEY_IN_CASE_TONE)) {
            assertNotNull("Audio & Routing must contain $key", sound.findPreference<Preference>(key))
        }
        assertNull(sound.findPreference<Preference>(KEY_CASE_ALERT))
        val battery = screen("adv")
        assertNotNull(battery.findPreference<Preference>(KEY_CASE_ALERT))
        assertNotNull(battery.findPreference<Preference>("hyperpods_toggle_dynamic_end_of_charge"))
        for (key in listOf(KEY_MIC, KEY_IN_CASE_TONE, KEY_LID_POPUP, KEY_LID_ISLAND)) {
            assertNull("Battery must not retain unrelated $key", battery.findPreference<Preference>(key))
        }
        val presentation = screen("presentation")
        assertSame(row(KEY_LID_POPUP), presentation.findPreference<Preference>(KEY_LID_POPUP))
        assertSame(row(KEY_LID_ISLAND), presentation.findPreference<Preference>(KEY_LID_ISLAND))
        assertNull(screen("call").findPreference<Preference>(KEY_MIC))
        assertTrue("opening and moving settings must not send commands", api.writes.isEmpty())
        navigator.open("home"); idle(100)
        page.onFragmentUi(fragment); idle(1100)
        assertSame(presentation.findPreference<Preference>(KEY_LID_POPUP), row(KEY_LID_POPUP))
        assertEquals(1, services.binds)
    }

    @Test fun appleHierarchyKeepsHostAudioAfterEarphoneSettingsAndRestoresItsOriginalOrder() {
        val hostAudio = PreferenceCategory(host).apply { key = "switchConfig"; title = "original audio"; order = 1 }
        fragment.preferenceScreen.addPreference(hostAudio)
        hostAudio.addPreference(Preference(host).apply { key = "audio_share_volume_pre"; title = "original volume" })
        startPage()
        val navigator = requireNotNull(page.nativeNavigator)
        navigator.open("tone"); idle(100)
        val screen = navigator.currentScreen as PreferenceScreen
        assertEquals("本机音频", hostAudio.title.toString())
        assertSame(hostAudio, screen.getPreference(screen.preferenceCount - 1))
        assertNotNull(screen.findPreference<Preference>("audio_share_volume_pre"))
        page.releasePage()
        assertSame(fragment.preferenceScreen, hostAudio.parent)
        assertEquals("original audio", hostAudio.title.toString())
        assertEquals(1, hostAudio.order)
        assertTrue(api.writes.isEmpty())
    }

    @Test fun appleHierarchyMovesNativeConnectionHelpAndRestoresItsListenerParentAndOrder() {
        val deviceGroup = PreferenceCategory(host).apply { key = "native_devices" }
        fragment.preferenceScreen.addPreference(deviceGroup)
        deviceGroup.addPreference(Preference(host).apply { key = "RenameDevice"; title = "名称" })
        var opens = 0
        val help = Preference(host).apply {
            key = HostAnchors.AUTO_CONNECT_HELP; title = "自动连接帮助"; order = 7
            setOnPreferenceClickListener { opens++; true }
        }
        deviceGroup.addPreference(help)
        val originalListener = help.onPreferenceClickListener
        startPage()
        val navigator = requireNotNull(page.nativeNavigator)
        navigator.open("connect"); idle(100)
        val screen = navigator.currentScreen as PreferenceScreen
        assertSame(help, screen.findPreference<Preference>(HostAnchors.AUTO_CONNECT_HELP))
        assertEquals(groupKeyOf(SEC_CONNECT), help.parent?.key)
        assertEquals(102, help.order)
        help.performClick()
        assertEquals("原生帮助listener没有被换成设备写入", 1, opens)
        assertTrue(api.writes.isEmpty())
        page.releasePage()
        assertSame(deviceGroup, help.parent)
        assertEquals(7, help.order)
        assertSame("restore listener flags enabled=${help.isEnabled} selectable=${help.isSelectable} visible=${help.isVisible} parent=${help.parent?.isEnabled}",
            originalListener, help.onPreferenceClickListener)
        help.performClick()
        assertEquals("restored flags enabled=${help.isEnabled} selectable=${help.isSelectable} visible=${help.isVisible} parent=${help.parent?.isEnabled}", 2, opens)
    }

    @Test fun nativeHelpResumeRecoversARetainedNavigatorAfterTheHostViewBecomesVisible() {
        startPage()
        val navigator = requireNotNull(page.nativeNavigator)
        navigator.open("connect"); idle(100)
        assertTrue(row(KEY_AUTO_CONNECT).isEnabled)
        assertTrue(row(KEY_MULTI_DEVICE).isEnabled)
        val oldGuard = page.nativeEditGuard(host, api)
        page.pause()
        fragment.view.visibility = View.GONE
        page.onFragmentUi(fragment)
        assertSame("resume keeps the existing page and rows", navigator, page.nativeNavigator)
        assertFalse("an invisible view cannot authorize writes", oldGuard())
        fragment.view.visibility = View.VISIBLE
        page.refresh(navigator.currentScreen)
        idle(1100)
        assertTrue("resume must reactivate snapshot reading after the host view reappears", row(KEY_AUTO_CONNECT).isEnabled)
        assertTrue(row(KEY_MULTI_DEVICE).isEnabled)
        assertNotNull(page.settingValues())
        assertTrue(api.writes.isEmpty())
        assertEquals(1, services.binds)
    }

    @Test fun nativeHelpResumeRetryCannotReactivateARepausedRetainedPage() {
        startPage()
        val navigator = requireNotNull(page.nativeNavigator)
        page.pause()
        fragment.view.visibility = View.GONE
        page.onFragmentUi(fragment)
        page.pause()
        fragment.view.visibility = View.VISIBLE
        idle(1100)
        assertSame(navigator, page.nativeNavigator)
        assertNull("a newer pause cancels the older resume retry", page.settingValues())
        assertTrue(api.writes.isEmpty())
        assertEquals(1, services.binds)
    }

    @Test fun nativeHelpResumeRetryCannotReviveADestroyedPage() {
        startPage()
        page.pause()
        fragment.view.visibility = View.GONE
        page.onFragmentUi(fragment)
        page.releasePage()
        fragment.view.visibility = View.VISIBLE
        idle(1100)
        assertNull(page.nativeNavigator)
        assertNull(page.settingValues())
        assertTrue(api.writes.isEmpty())
        assertEquals(1, services.binds)
    }

    @Test fun nativeHelpKeepsManagerTreeClickDispatchWithTheHostsFalseRowListener() {
        val hostCard = PreferenceCategory(host).apply { key = "native_devices" }
        fragment.preferenceScreen.addPreference(hostCard)
        hostCard.addPreference(Preference(host).apply { key = "RenameDevice"; title = "名称" })
        var rowCalls = 0
        var treeCalls = 0
        val help = Preference(host).apply {
            key = HostAnchors.AUTO_CONNECT_HELP; title = "自动连接帮助"; order = 7
            setOnPreferenceClickListener { rowCalls++; false }
        }
        hostCard.addPreference(help)
        val rowListener = help.onPreferenceClickListener
        fragment.preferenceManager.onPreferenceTreeClickListener = PreferenceManager.OnPreferenceTreeClickListener { actual ->
            assertSame(help, actual)
            treeCalls++
            true
        }
        startPage()
        val nav = requireNotNull(page.nativeNavigator)
        nav.open("connect"); idle(100)
        assertSame(fragment.preferenceManager, help.preferenceManager)
        assertTrue(help.isEnabled && help.isSelectable)
        help.performClick()
        assertEquals(1, rowCalls); assertEquals(1, treeCalls)
        page.releasePage()
        assertSame(hostCard, help.parent)
        assertEquals(7, help.order)
        assertSame(rowListener, help.onPreferenceClickListener)
        assertTrue(help.isEnabled && help.isSelectable)
        help.performClick()
        assertEquals(2, rowCalls); assertEquals(2, treeCalls)
        help.isEnabled = false
        help.performClick()
        assertEquals("disabled native help must not dispatch", 2, treeCalls)
        assertTrue(api.writes.isEmpty())
    }

    @Test fun nativeHelpReleaseKeepsTheHostsLateListenersOnWarmEntry() {
        val hostCard = PreferenceCategory(host).apply { key = "native_devices" }
        fragment.preferenceScreen.addPreference(hostCard)
        val help = Preference(host).apply { key = HostAnchors.AUTO_CONNECT_HELP; order = 7 }
        val rename = Preference(host).apply { key = "RenameDevice"; title = "重命名" }
        hostCard.addPreference(help)
        hostCard.addPreference(rename)
        startPage()
        requireNotNull(page.nativeNavigator).open("connect")
        idle(100)
        var opens = 0
        val hostClick = Preference.OnPreferenceClickListener { opens++; true }
        val hostChange = Preference.OnPreferenceChangeListener { _, _ -> false }
        // The host can finish binding, or replace a binding, after injection.
        help.onPreferenceClickListener = hostClick
        help.onPreferenceChangeListener = hostChange
        rename.onPreferenceClickListener = hostClick
        page.releasePage()
        assertSame(hostClick, help.onPreferenceClickListener)
        assertSame(hostChange, help.onPreferenceChangeListener)
        assertSame(hostClick, rename.onPreferenceClickListener)
        assertSame(hostCard, help.parent)
        assertEquals(7, help.order)
        startPage()
        requireNotNull(page.nativeNavigator).open("connect")
        idle(100)
        help.performClick()
        assertEquals(1, opens)
        assertTrue(api.writes.isEmpty())
    }

    @Test fun nativeHierarchyReleasePreservesAnExplicitlyDisabledHostCategory() {
        val category = PreferenceCategory(host).apply { key = "host_disabled"; isEnabled = false }
        fragment.preferenceScreen.addPreference(category)
        val child = Preference(host).apply { key = "host_disabled_child"; title = "Disabled host action" }
        category.addPreference(child)
        assertTrue(category.shouldDisableDependents())
        assertFalse(child.isEnabled)
        startPage()
        page.releasePage()
        assertSame(category, fragment.preferenceScreen.findPreference<Preference>(category.key))
        assertTrue("restore must not enable an intentionally disabled group", category.shouldDisableDependents())
        assertFalse(child.isEnabled)
        assertTrue(api.writes.isEmpty())
    }

    @Test fun repeatedHostEntriesKeepOneRowAndPreserveEveryPlacement() {
        startPage()
        // The shipped release deliberately has no validated case-finding entry.
        val expectedKeys = ROW_LAYOUT.keys - KEY_FIND_CASE
        assertNull(page.nativeNavigator?.find(KEY_FIND_CASE))
        val original = expectedKeys.associateWith { row(it) }
        page.onFragmentUi(fragment)
        idle(1_100)
        for ((key, spec) in ROW_LAYOUT) {
            if (key == KEY_FIND_CASE) continue
            val actual = row(key)
            assertSame("重入不能新建第二份 $key", original.getValue(key), actual)
            assertEquals(key, spec.second, actual.order)
            assertEquals(key, groupKeyOf(spec.first), actual.parent?.key)
        }
        assertEquals(1, services.binds)
        assertEquals(1, api.subscriptions)
    }

    @Test fun pausedNativeSetterKeepsPageScopeAndNeverFallsBackToLegacyWrite() {
        startPage()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        api.mainReads.clear()
        api.beforeSubmit = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        try {
            assertFalse(row(KEY_CONVERSATION).callChangeListener(true))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(api.mainReads.toString(), api.mainReads.isEmpty())
            api.session++
            api.push(false)
        } finally { release.countDown() }
        awaitSubscriptions()
        assertEquals(SESSION, api.submitted?.sessionId)
        assertEquals(ADDRESS, api.submitted?.address)
        assertTrue(api.writes.isEmpty())
        assertFalse(row(KEY_CONVERSATION).isEnabled)
    }

    @Test fun actualPreferenceListenersRejectFailuresAndRetainDisabledRowsOnDisconnect() {
        val original = Preference(host).apply { key = "host_original" }
        fragment.preferenceScreen.addPreference(original)
        startPage()
        api.result = -5
        assertFalse(row(KEY_CONVERSATION).callChangeListener(true))
        awaitSubscriptions()
        assertEquals(listOf("conversation" to true), api.writes)
        assertFalse(row("hyperpods_toggle_volume_swipe").callChangeListener(true))
        awaitSubscriptions()
        assertEquals("volume_swipe" to true, api.writes.last())
        api.result = 0
        assertFalse(row(KEY_CASE_ALERT).callChangeListener(true))
        awaitSubscriptions()
        assertEquals(LOCAL_CASE_ALERT_ID to true, api.writes.last())
        assertFalse(row(KEY_LID_POPUP).callChangeListener(true))
        awaitSubscriptions()
        assertEquals(LOCAL_LID_POPUP_ID to true, api.writes.last())
        assertFalse(row(KEY_LID_ISLAND).callChangeListener(false))
        awaitSubscriptions()
        assertEquals(LOCAL_LID_ISLAND_ID to false, api.writes.last())
        val oldRows = listOf(KEY_CASE_ALERT, KEY_LID_POPUP, KEY_LID_ISLAND, KEY_CONVERSATION).map(::row)
        val oldWidgets = oldRows.associate { it.key to it.widgetLayoutResource }
        val count = api.writes.size
        api.push(false); idle(1)
        oldRows.forEach { assertFalse(it.callChangeListener(false)) }
        val now = android.os.SystemClock.elapsedRealtime()
        RuntimeEnvironment.getApplication().sendBroadcast(Intent(me.hyperpods.bridge.protocol.DeviceSupportChannel.ACTION)
            .putExtra("address", ADDRESS).putExtra("model", "A3049").putExtra("session", SESSION)
            .putExtra("active", false).putExtra("publisher", lease.publisher).putExtra("sequence", 2L)
            .putExtra("sent", now).putExtra("lease_at", now), me.hyperpods.bridge.protocol.DeviceSupportChannel.PERMISSION)
        idle(1)
        assertNull(DeviceSupport.lease(ADDRESS))
        assertNotNull(page.nativeNavigator)
        assertSame(original, fragment.preferenceScreen.findPreference<Preference>("host_original"))
        oldRows.forEach {
            assertSame(it, row(it.key))
            assertTrue(it.isVisible)
            assertFalse(it.isEnabled)
            assertEquals("same-device history preserves ${it.key}", oldWidgets[it.key], it.widgetLayoutResource)
            assertFalse(it.callChangeListener(false))
        }
        assertEquals("A3049", row(KEY_ABOUT_MODEL).summary)
        assertEquals("AirPods Pro 2", row(KEY_ABOUT_NAME).summary)
        assertEquals("fixture", row(KEY_ABOUT_FIRMWARE).summary)
        assertEquals(count, api.writes.size)
    }

    @Test fun knownOfflinePageHasEntriesWithoutAuthorizingAnyControlOrOldValues() {
        DeviceSupport.install(services)
        api.connected = false
        support(active = false)
        assertNull(DeviceSupport.lease(ADDRESS))
        startPage()
        assertTrue(row(KEY_CONVERSATION).isVisible)
        assertFalse(row(KEY_CONVERSATION).isEnabled)
        assertFalse(row(KEY_FIND).isEnabled)
        assertFalse(row(KEY_MIC).isEnabled)
        assertFalse(row(KEY_LID_ISLAND).isEnabled)
        assertEquals("A3049", row(KEY_ABOUT_MODEL).summary)
        assertNull(page.settingValues())
        assertTrue(page.supportedModelCaps().isEmpty())
        assertFalse(row(KEY_CONVERSATION).callChangeListener(true))
        page.performAction(KEY_FIND, host, fragment.preferenceScreen)
        assertTrue(api.writes.isEmpty())
        assertEquals(0, api.connectRequests)
        assertFalse(page.owns(fragment))
    }

    @Test fun sameTargetReconnectKeepsEntriesButNeverRevivesAnOldEditorScope() {
        startPage()
        val oldGuard = page.nativeEditGuard(host, api)
        val navigator = page.nativeNavigator
        val conversation = row(KEY_CONVERSATION)
        val originalWidget = conversation.widgetLayoutResource
        page.audioEditors.showMicModeDialog(host, fragment.preferenceScreen)
        val oldDialog = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
        api.push(false); idle(1)
        support(active = false)
        assertFalse(oldDialog.isShowing)
        assertFalse(oldGuard())
        assertSame(navigator, page.nativeNavigator)
        assertFalse(conversation.isEnabled)
        api.session++
        support(active = true)
        assertFalse("a fresh lease cannot reuse the former snapshot", conversation.isEnabled)
        api.push(true); idle(100)
        assertSame(navigator, page.nativeNavigator)
        assertSame(conversation, row(KEY_CONVERSATION))
        assertFalse("even an identical model/address has a new write scope", oldGuard())
        assertTrue(page.nativeEditGuard(host, api)())
        assertTrue(conversation.isEnabled)
        assertEquals(originalWidget, conversation.widgetLayoutResource)
        assertFalse(conversation.callChangeListener(true))
        awaitSubscriptions()
        assertEquals(listOf("conversation" to true), api.writes)
    }

    @Test fun gatePauseAndUnknownWithdrawEvenWhenTheModelRemainsRecognized() {
        startPage()
        val old = row(KEY_CONVERSATION)
        setEnhancementState(true)
        assertTrue(DeviceSupport.isSupported(ADDRESS))
        assertNull(page.nativeNavigator)
        assertFalse(old.callChangeListener(true))
        setEnhancementState(false)
        idle(100)
        assertNotNull(page.nativeNavigator)
        setEnhancementState(null)
        assertNull(page.nativeNavigator)
        assertTrue(api.writes.isEmpty())
    }

    @Test fun identityInvalidationWithdrawsInsteadOfRetainingTheLastModel() {
        startPage()
        val old = row(KEY_CONVERSATION)
        support(active = false, invalidated = true)
        assertFalse(DeviceSupport.isSupported(ADDRESS))
        assertNull(page.nativeNavigator)
        assertFalse(old.callChangeListener(true))
        assertTrue(api.writes.isEmpty())
    }

    @Test fun expiredAuthorityKeepsIdentityButDisablesAnOtherwiseConnectedSnapshot() {
        startPage()
        support(active = true)
        val conversation = row(KEY_CONVERSATION)
        val oldGuard = page.nativeEditGuard(host, api)
        idle(DeviceSupportRegistry.LEASE_MS + 1)
        assertTrue(api.connected)
        assertNull(DeviceSupport.lease(ADDRESS))
        assertSame(conversation, row(KEY_CONVERSATION))
        assertTrue(conversation.isVisible)
        assertFalse(conversation.isEnabled)
        assertFalse(oldGuard())
        assertNull(page.settingValues())
        assertFalse(conversation.callChangeListener(true))
        assertTrue(api.writes.isEmpty())
    }

    @Test fun aChangedHostTargetWithdrawsItsOldPresentationAndRestoresHostRows() {
        val original = Preference(host).apply { key = "host_original"; summary = "host state" }
        fragment.preferenceScreen.addPreference(original)
        startPage()
        val old = row(KEY_CONVERSATION)
        fragment.mAddress = "00:11:22:33:44:66"
        page.onFragmentUi(fragment)
        assertNull(page.nativeNavigator)
        assertNull(page.activeFragment)
        assertSame(original, fragment.preferenceScreen.findPreference<Preference>("host_original"))
        assertEquals("host state", original.summary)
        assertFalse(old.callChangeListener(true))
        assertTrue(api.writes.isEmpty())
    }

    @Test fun adoptedHostRenameIsDisabledOfflineAndRestoredOnPageRelease() {
        val original = Preference(host).apply { key = "host_rename"; title = "重命名"; summary = "host rename" }
        val originalClick = Preference.OnPreferenceClickListener { true }
        original.onPreferenceClickListener = originalClick
        fragment.preferenceScreen.addPreference(original)
        startPage()
        assertNotSame(originalClick, original.onPreferenceClickListener)
        api.push(false); idle(1)
        support(active = false)
        assertFalse(original.isEnabled)
        assertEquals(UiCopy.controlDisconnected(host), original.summary)
        page.releasePage()
        assertTrue(original.isEnabled)
        assertEquals("host rename", original.summary)
        assertEquals("重命名", original.title)
        assertEquals("host_rename", original.key)
        assertSame(originalClick, original.onPreferenceClickListener)
    }

    @Test fun allNineClickableRowsRecoverEnabledAfterOfflineCacheAndWithdrawRebuildAndDisableWhenHalfReady() {
        val nineKeys = listOf(
            KEY_RENAME,
            KEY_EQUALIZER,
            KEY_MIC,
            KEY_STEM_ACTIONS,
            KEY_HEAD_GESTURES,
            choiceKey("double_click_interval"),
            choiceKey("click_hold_interval"),
            KEY_CHIME_VOLUME,
            KEY_FIND
        )
        // 1) 离线且有缓存 -> 所有 9 行必须为 disabled
        startPage()
        api.push(false); idle(1)
        support(active = false)
        for (key in nineKeys) {
            assertFalse("offline cached state must disable $key", row(key).isEnabled)
        }
        // 2) 在线恢复（live = true） -> 全部 9 行必须恢复为 enabled
        api.session++
        support(active = true)
        api.push(true); idle(100)
        for (key in nineKeys) {
            assertTrue("reconnected live state must re-enable $key", row(key).isEnabled)
        }
        // 3) 模拟经过 withdrawPreferences() 重建（关闭再开系统增强开关）-> 先离线/清空恢复表，再恢复在线
        setEnhancementState(true)
        assertNull(page.nativeNavigator)
        api.connected = false
        support(active = false)
        setEnhancementState(false)
        idle(100)
        assertNotNull(page.nativeNavigator)
        for (key in nineKeys) {
            assertFalse("rebuilt while offline must disable $key", row(key).isEnabled)
        }
        api.session++
        support(active = true)
        api.push(true); idle(100)
        for (key in nineKeys) {
            assertTrue("after withdrawPreferences rebuild and online recovery $key must be enabled", row(key).isEnabled)
        }
        // 4) 半就绪态（isConnected = true, sessionId = 0） -> 全部 9 行必须为 false（消除假可点）
        val halfReady = me.hyperpods.bridge.backend.ControlUiSnapshot(
            0L, 1, ADDRESS, true, 0,
            textValues = mapOf(
                "model_number" to "A3049",
                "model_name" to "AirPods Pro 2",
                "setting_mic_mode_state" to "confirmed",
                "setting_mic_mode_confirmed" to "0",
                "setting_eq_enabled_state" to "confirmed",
                "setting_eq_enabled_confirmed" to "false"
            ),
            booleanValues = mapOf("case_connected" to true)
        )
        val halfReadyRenderer = NativeFeatureStateRenderer(
            { NativeUiValues(halfReady) },
            { screen, key -> NativePreferenceAccess.findAny(screen, key) ?: page.nativeNavigator?.find(key) },
            {},
            { me.hyperpods.bridge.protocol.AirPodsModels.of("A3049").capabilities.map { it.name }.toSet() }
        )
        halfReadyRenderer.syncPreferenceStates(fragment.preferenceScreen)
        for (key in nineKeys) {
            assertFalse("half-ready state (connected=true, sessionId=0) must disable $key", row(key).isEnabled)
        }
        assertTrue("pure sync must not send writes", api.writes.isEmpty())
    }

    @Test fun missingHostTargetImmediatelyWithdrawsItsFormerPresentation() {
        startPage()
        fragment.mAddress = ""
        page.onFragmentUi(fragment)
        assertNull(page.nativeNavigator)
        assertNull(page.activeFragment)
        assertTrue(api.writes.isEmpty())
    }

    @Test fun unknownReadbacksNeverPresentDefaultChoicesAsCurrentAndRestoreReports() {
        val manager = fragment.preferenceManager
        val screen = manager.createPreferenceScreen(host)
        val toggle = CheckBoxPreference(host).apply { key = "hyperpods_toggle_volume_swipe"; isChecked = true }
        val originalWidget = toggle.widgetLayoutResource
        assertNotEquals(0, originalWidget)
        val choice = Preference(host).apply { key = "hyperpods_choice_double_click_interval" }
        val tone = Preference(host).apply { key = KEY_CHIME_VOLUME }
        val eq = Preference(host).apply { key = KEY_EQUALIZER }
        listOf(toggle, choice, tone, eq).forEach { screen.addPreference(it) }
        api.unread = true
        val renderer = NativeFeatureStateRenderer({ NativeUiValues(me.hyperpods.bridge.backend.ControlUiSnapshot(
            SESSION, 0, ADDRESS, true, 0, textValues = mapOf("model_number" to "A3049"))) },
            { root, key -> (root as PreferenceScreen).findPreference<Preference>(key) }, {}, { emptySet() })
        renderer.syncPreferenceStates(screen)
        assertTrue(toggle.isChecked)
        assertEquals("defaults must restore the host switch widget", originalWidget, toggle.widgetLayoutResource)
        assertTrue("defaulted toggle stays operable", toggle.isEnabled)
        val unread = ModuleStrings.resolve(host, "device_info_unread")
        listOf(toggle, choice, tone, eq).forEach {
            assertEquals("no invented current value for " + it.key, unread, it.summary.toString())
        }
        assertTrue(api.writes.isEmpty())
        val reported = me.hyperpods.bridge.backend.ControlUiSnapshot(SESSION, 1, ADDRESS, true, 0,
            mapOf("model_number" to "A3049", "setting_volume_swipe_state" to "confirmed",
                "setting_volume_swipe_confirmed" to "false"))
        NativeFeatureStateRenderer({ NativeUiValues(reported) },
            { root, key -> (root as PreferenceScreen).findPreference<Preference>(key) }, {}, { emptySet() })
            .syncPreferenceStates(screen)
        assertEquals(originalWidget, toggle.widgetLayoutResource)
        assertFalse(toggle.isChecked)
        assertTrue(toggle.isEnabled)
    }

    @Test fun unreadCaseToneOffersAnExplicitChoiceWithoutSendingOnOpen() {
        api.snapshotOverride = me.hyperpods.bridge.backend.ControlUiSnapshot(
            SESSION, 1, ADDRESS, true, 0,
            textValues = mapOf("model_number" to "A3049", "model_name" to "AirPods Pro 2",
                "setting_in_case_tone_state" to "unknown"),
            booleanValues = mapOf("case_connected" to true))
        startPage()
        val tone = row(KEY_IN_CASE_TONE)
        assertTrue(tone.isEnabled)
        assertFalse("default must replace unread summary: ${tone.summary}",
            tone.summary.toString() == ModuleStrings.resolve(host, "device_info_unread"))
        assertFalse("unknown must not toggle straight from the row", tone.callChangeListener(true))
        val dialog = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
        assertEquals(-1, dialog.listView.checkedItemPosition)
        assertTrue(api.writes.isEmpty())
        dialog.listView.performItemClick(null, 1, 1)
        awaitSubscriptions()
        assertEquals(listOf("in_case_tone" to false), api.writes)
        assertFalse(dialog.isShowing)
    }

    @Test fun defaultedToggleShowsDefaultAndCannotApplyAfterConnectionIsLost() {
        api.snapshotOverride = me.hyperpods.bridge.backend.ControlUiSnapshot(
            SESSION, 1, ADDRESS, true, 0,
            textValues = mapOf("model_number" to "A3049", "setting_software_mute_state" to "unknown"))
        startPage()
        val toggle = row("hyperpods_toggle_software_mute")
        assertTrue(toggle.isEnabled)
        assertFalse("default must replace unread summary: ${toggle.summary}",
            toggle.summary.toString() == ModuleStrings.resolve(host, "device_info_unread"))
        api.push(false); idle(1)
        assertFalse(toggle.callChangeListener(true))
        assertTrue(api.writes.isEmpty())
    }

    @Test fun acceptedToggleShowsSentUntilReadbackAndFailureRestoresConfirmedValue() {
        val screen = fragment.preferenceManager.createPreferenceScreen(host)
        val toggle = CheckBoxPreference(host).apply { key = KEY_CONVERSATION }
        screen.addPreference(toggle)
        var state = me.hyperpods.bridge.backend.ControlUiSnapshot(SESSION, 1, ADDRESS, true, 0,
            mapOf("model_number" to "A3049", "setting_conversation_state" to "requested",
                "setting_conversation_target" to "true", "setting_conversation_confirmed" to "false"))
        val renderer = NativeFeatureStateRenderer({ NativeUiValues(state) },
            { root, key -> (root as PreferenceScreen).findPreference<Preference>(key) }, {}, { emptySet() })
        renderer.syncPreferenceStates(screen)
        assertTrue(toggle.isChecked)
        assertEquals(ModuleStrings.resolve(host, "row_conversation_sub") + " · " +
            ModuleStrings.resolve(host, "setting_value_sent"), toggle.summary)
        state = state.copy(textValues = state.textValues + ("setting_conversation_state" to "failed"))
        renderer.syncPreferenceStates(screen)
        assertFalse(toggle.isChecked)
        assertEquals(ModuleStrings.resolve(host, "row_conversation_sub") + " · " +
            ModuleStrings.resolve(host, "setting_value_failed"), toggle.summary)
        state = state.copy(textValues = (state.textValues - "setting_conversation_target") +
            ("setting_conversation_state" to "confirmed") + ("setting_conversation_confirmed" to "true"))
        renderer.syncPreferenceStates(screen)
        assertTrue(toggle.isChecked)
        assertEquals(ModuleStrings.resolve(host, "row_conversation_sub"), toggle.summary)
    }

    @Test fun modelVisibilityIsReversibleAndDoesNotDisableWholeCards() {
        startPage()
        val toggle = row("hyperpods_toggle_volume_swipe")
        var snapshot = me.hyperpods.bridge.backend.ControlUiSnapshot(SESSION, 0, ADDRESS, true, 0,
            textValues = mapOf("model_number" to "A3049"), toggles = mapOf(LOCAL_LID_POPUP_ID to true))
        val renderer = NativeFeatureStateRenderer({ NativeUiValues(snapshot) },
            { _, key -> page.nativeNavigator?.find(key) }, {}, {
                if (snapshot.connected) me.hyperpods.bridge.protocol.AirPodsModels.of(snapshot.textValues["model_number"].orEmpty())
                    .capabilities.map { it.name }.toSet() else emptySet()
            })
        fun render(model: String?, connected: Boolean = true) {
            snapshot = me.hyperpods.bridge.backend.ControlUiSnapshot(SESSION, 0, ADDRESS, connected, if (connected) 0 else 2,
                textValues = model?.let { mapOf("model_number" to it) } ?: emptyMap(),
                toggles = mapOf(LOCAL_LID_POPUP_ID to true))
            renderer.syncPreferenceStates(fragment.preferenceScreen)
        }
        assertTrue(toggle.isVisible)
        render(null)
        assertFalse("missing model is unknown, not the previous model's capabilities", toggle.isVisible)
        render("unknown")
        assertFalse(toggle.isVisible)
        render("A3049")
        assertTrue(toggle.isVisible)
        render("A3049", connected = false)
        assertTrue(row(KEY_CASE_ALERT).isVisible)
        assertTrue(row(KEY_LID_POPUP).isVisible)
        assertFalse(row(KEY_LID_POPUP).isEnabled)
        assertFalse(toggle.isEnabled)
        assertEquals(UiCopy.controlDisconnected(host), toggle.summary)
        // AndroidX PreferenceCategory.isEnabled() is always false: the header is not clickable.
        // shouldDisableDependents() reads the superclass enabled flag that setEnabled changes.
        assertFalse((row(KEY_CONVERSATION).parent as PreferenceCategory).shouldDisableDependents())
    }

    @Test fun pushBurstsKeepThe80msWindowAndDisconnectClosesBeforeTheRefresh() {
        startPage()
        api.snapshotReads = 0
        page.refresh(); idle(80)
        assertEquals(1, api.snapshotReads)
        api.snapshotReads = 0
        repeat(5) {
            api.snapshotOverride = me.hyperpods.bridge.backend.ControlUiSnapshot(SESSION, 1, ADDRESS, true, 0,
                mapOf("model_number" to "A3049", "setting_conversation_state" to "confirmed",
                    "setting_conversation_confirmed" to (it == 4).toString()))
            api.push(true); idle(10)
        }
        idle(29)
        assertEquals(0, api.snapshotReads)
        idle(1)
        assertEquals(1, api.snapshotReads)
        assertTrue("the coalesced render uses the last push", row(KEY_CONVERSATION).javaClass.getMethod("isChecked").invoke(row(KEY_CONVERSATION)) == true)

        page.audioEditors.showMicModeDialog(host, fragment.preferenceScreen)
        val dialog = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
        api.push(false)
        idle(1)
        assertFalse("断连关闭不能等待80ms", dialog.isShowing)
    }

    @Test fun releaseContinuesAfterThrowingDismissAndUnregisterAndIsIdempotent() {
        startPage()
        val handle = NativeDialogFactory.HpDialogBuilder.of(host)
            .setOnDismissListener { error("host dismiss cleanup") }.create()
        page.showDialog(handle)
        api.throwUnregister = true
        page.releasePage()
        awaitSubscriptions()
        idle(2_000)
        assertEquals(1, services.unbinds)
        assertNull(page.control)
        assertNull(page.activeFragment)
        assertNull(page.nativeNavigator)
        assertFalse(page.ownsDialog(handle))
        assertEquals(1, api.unsubscriptions)
        page.releasePage()
        assertEquals(1, services.unbinds)
        assertEquals(1, api.unsubscriptions)
        services.deliver(api)
        assertNull("释放后迟到的绑定不能接回旧页面", page.control)
    }

    @Test fun dismissingAnOldDialogDoesNotClearItsReplacement() {
        val old = NativeDialogFactory.HpDialogBuilder.of(host).create()
        val current = NativeDialogFactory.HpDialogBuilder.of(host).create()
        page.showDialog(old)
        page.showDialog(current)
        idle(1)
        old.dismiss()
        idle(1)
        assertTrue(page.ownsDialog(current))
        current.dismiss()
        idle(1)
        assertFalse(page.ownsDialog(current))
    }

    @Test fun droppedServiceUnbindsTheOldRegistrationAndRebindsOnlyWhileThePageLives() {
        startPage()
        val conversation = row(KEY_CONVERSATION)
        services.disconnect()
        awaitSubscriptions()
        assertNull(page.control)
        assertSame(conversation, row(KEY_CONVERSATION))
        assertTrue(conversation.isVisible)
        assertFalse(conversation.isEnabled)
        assertEquals(1, services.unbinds)
        assertEquals(1, api.unsubscriptions)
        idle(499)
        assertEquals(1, services.binds)
        idle(1)
        assertEquals(2, services.binds)
        val replacement = Control()
        services.deliver(replacement)
        assertSame(replacement, page.control)
        assertEquals(1, replacement.subscriptions)
        services.disconnect()
        page.releasePage()
        idle(2_000)
        assertEquals("离开页面不允许旧重试重绑", 2, services.binds)
    }

    @Test fun terminalBindingDeathRetiresTheSnapshotAndRejectsTheFormerRegistration() {
        startPage()
        val old = requireNotNull(services.connection)
        old.onBindingDied(null)
        assertNull(page.control)
        assertFalse(row(KEY_CONVERSATION).isEnabled)
        assertEquals(1, services.unbinds)
        idle(500)
        assertEquals(2, services.binds)
        val replacement = Control()
        services.deliver(replacement)
        idle(100)
        assertSame(replacement, page.control)
        assertTrue(row(KEY_CONVERSATION).isEnabled)
        old.onServiceConnected(null, api.asBinder())
        old.onBindingDied(null)
        idle(1500)
        assertSame("old callbacks cannot replace or clear the fresh binding", replacement, page.control)
        assertEquals(2, services.binds)
        assertEquals(1, services.unbinds)
    }

    @Test fun nullBindingsRetryTwiceAndLeavingThePageCancelsRecovery() {
        page.onFragmentUi(fragment)
        requireNotNull(services.connection).onNullBinding(null)
        assertEquals(1, services.unbinds)
        idle(500)
        assertEquals(2, services.binds)
        requireNotNull(services.connection).onNullBinding(null)
        idle(1000)
        assertEquals(3, services.binds)
        requireNotNull(services.connection).onNullBinding(null)
        idle(10_000)
        assertEquals(3, services.binds)
        assertEquals(3, services.unbinds)

        page.pause()
        page.onFragmentUi(fragment)
        assertEquals("a fresh foreground entry can recover after the bounded attempt window", 4, services.binds)
        services.deliver(api)
        idle(100)
        requireNotNull(services.connection).onBindingDied(null)
        page.releasePage()
        idle(2000)
        assertEquals("a destroyed page must not retry", 4, services.binds)
    }

    @Test fun pausingThePageStopsSnapshotReadsAndResumeLoadsFreshValues() {
        startPage()
        api.snapshotReads = 0
        page.pause()
        repeat(10) { api.push(true); idle(160) }
        assertEquals("a hidden page has no snapshot consumer", 0, api.snapshotReads)
        assertNull(page.settingValues())
        page.onFragmentUi(fragment)
        idle(100)
        assertTrue("resume captures current service state", api.snapshotReads > 0)
        assertNotNull(page.settingValues())
        assertTrue(api.writes.isEmpty())
    }

    @Test fun aServiceArrivingWhilePausedWaitsForResumeBeforeReading() {
        page.onFragmentUi(fragment)
        page.pause()
        services.deliver(api)
        idle(1000)
        assertEquals(0, api.snapshotReads)
        assertNull(page.settingValues())
        page.onFragmentUi(fragment)
        idle(100)
        assertTrue(api.snapshotReads > 0)
        assertNotNull(page.settingValues())
    }

    @Test fun dispatchedEditorsExplainStandbyButRevokedRowsCannotRequestControl() {
        startPage()
        api.connected = false
        api.link = 1
        page.audioEditors.showMicModeDialog(host, fragment.preferenceScreen)
        assertEquals(1, api.connectRequests)
        assertEquals(UiCopy.controlStandby(host), org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
        page.gestureEditors.showStemPressPicker(host, fragment.preferenceScreen, 0)
        assertEquals(2, api.connectRequests)
        assertFalse(row(KEY_CONVERSATION).callChangeListener(true))
        assertEquals(2, api.connectRequests)
        api.foreground = 1
        assertFalse(row("hyperpods_toggle_volume_swipe").callChangeListener(true))
        assertEquals(2, api.connectRequests)
        page.audioEditors.showMicModeDialog(host, fragment.preferenceScreen)
        assertEquals(3, api.connectRequests)
        assertEquals(UiCopy.foregroundNotRunning(host), org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
        assertTrue(api.writes.isEmpty())
    }

    @Test fun refusedRecoveryExplainsTheActualCauseInsteadOfAnnouncingTakeover() {
        startPage()
        api.connected = false
        api.link = 1
        val failures = mapOf(
            me.hyperpods.bridge.AirPodsResult.ERR_PERMISSION to "connection_permission_open_app_detail",
            me.hyperpods.bridge.AirPodsResult.ERR_NOT_CONNECTED to "connect_no_paired",
            me.hyperpods.bridge.AirPodsResult.ERR_NOT_READY to "connect_bluetooth_off",
            me.hyperpods.bridge.AirPodsResult.ERR_PROTOCOL to "connection_service_detail"
        )
        for ((code, key) in failures) {
            api.connectResult = code
            val before = api.connectRequests
            page.audioEditors.showMicModeDialog(host, fragment.preferenceScreen)
            assertEquals(before + 1, api.connectRequests)
            assertEquals(ModuleStrings.resolve(host, key),
                org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
            assertFalse(ShadowAlertDialog.getLatestAlertDialog()?.isShowing == true)
            idle(1500)
            assertEquals("a rejected dispatch must not be replayed by an editor", before + 1, api.connectRequests)
            assertTrue(api.writes.isEmpty())
        }
    }

    @Test fun aDeadRecoveryBinderGivesARecoveryActionWithoutClaimingAcceptance() {
        startPage()
        api.connected = false
        api.link = 1
        api.throwConnect = true
        page.gestureEditors.showStemPressPicker(host, fragment.preferenceScreen, 0)
        assertEquals(1, api.connectRequests)
        assertEquals(ModuleStrings.resolve(host, "connection_service_detail"),
            org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
        idle(2000)
        assertEquals(1, api.connectRequests)
        assertTrue(api.writes.isEmpty())
        assertFalse(ShadowAlertDialog.getLatestAlertDialog()?.isShowing == true)
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-notnight-mdpi")
    fun nativeOfflineChineseLargeText() = renderNativeCase(320, 2f, "native-offline-zh-large", offline = true)
    @Test @Config(qualifiers = "en-w320dp-h640dp-night-mdpi")
    fun nativeOfflineEnglishLargeText() = renderNativeCase(320, 2f, "native-offline-en-large-dark", offline = true)

    @Test fun nativeHierarchyChineseLight() = renderNativeHierarchy(360, 1f, "native-hierarchy-zh")

    @Test @Config(qualifiers = "en-w320dp-h640dp-night-mdpi")
    fun nativeHierarchyEnglishLarge() = renderNativeHierarchy(320, 1.8f, "native-hierarchy-en-large")

    private fun renderNativeHierarchy(width: Int, fontScale: Float, name: String) {
        RuntimeEnvironment.setFontScale(fontScale)
        val activity = activityController.get()
        val night = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        activity.setTheme(if (night) androidx.appcompat.R.style.Theme_AppCompat else androidx.appcompat.R.style.Theme_AppCompat_Light)
        activity.theme.applyStyle(androidx.preference.R.style.PreferenceThemeOverlay, true)
        startPage()
        val navigator = requireNotNull(page.nativeNavigator)
        val screens = linkedMapOf("home" to fragment.preferenceScreen)
        for (key in PAGE_CONTENTS.keys) {
            navigator.open(key); idle(100)
            screens[key] = navigator.currentScreen as PreferenceScreen
        }
        val container = FrameLayout(host)
        fragment.view = container
        activity.setContentView(container)
        val out = File(System.getenv("HP_RENDER_EVIDENCE_DIR")
            ?: "build/render-evidence/NativeFeaturePageReplayTest", name).apply { mkdirs() }
        for ((key, screen) in screens) {
            val adapter = PreferenceGroupAdapter(screen)
            val list = RecyclerView(host).apply {
                layoutManager = LinearLayoutManager(host)
                this.adapter = adapter
                itemAnimator = null
                setBackgroundColor(if (night) Color.rgb(24, 24, 24) else Color.WHITE)
            }
            container.removeAllViews(); container.addView(list)
            val height = (adapter.itemCount * 150 * fontScale).toInt().coerceAtLeast(720)
            fun fit() {
                container.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                container.layout(0, 0, width, height)
            }
            fit(); idle(100); fit()
            assertTrue("$key page has actual preferences", adapter.itemCount > 0)
            val last = requireNotNull(list.findViewHolderForAdapterPosition(adapter.itemCount - 1)).itemView
            assertTrue("$key last row is fully laid out", last.bottom <= height)
            for (position in 0 until adapter.itemCount) {
                val rowView = requireNotNull(list.findViewHolderForAdapterPosition(position)).itemView
                for (id in listOf(android.R.id.title, android.R.id.summary)) {
                    val text = rowView.findViewById<TextView>(id) ?: continue
                    if (!text.isShown || text.text.isBlank()) continue
                    val layout = requireNotNull(text.layout)
                    for (line in 0 until layout.lineCount) {
                        assertEquals("$key text is truncated: ${text.text}", 0, layout.getEllipsisCount(line))
                        assertTrue("$key text exceeds row width: ${text.text}", layout.getLineMax(line) <=
                            text.width - text.compoundPaddingLeft - text.compoundPaddingRight + 1f)
                    }
                    assertTrue("$key text exceeds row height: ${text.text}", layout.height <=
                        text.height - text.compoundPaddingTop - text.compoundPaddingBottom)
                }
            }
            val contentHeight = last.bottom.coerceAtLeast(1)
            val bitmap = Bitmap.createBitmap(width, contentHeight, Bitmap.Config.ARGB_8888)
            try {
                list.draw(Canvas(bitmap))
                File(out, "$key.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { bitmap.recycle() }
            list.adapter = null
        }
        assertTrue("pure navigation/render must not write settings", api.writes.isEmpty())
    }

    @Test fun nativeCaseChineseLight() = renderNativeCase(360, 1f, "native-zh-light")
    @Test @Config(qualifiers = "zh-rCN-w360dp-h720dp-night-mdpi")
    fun nativeCaseChineseDark() = renderNativeCase(360, 1f, "native-zh-dark")
    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-notnight-mdpi")
    fun nativeCaseChineseLargeText() = renderNativeCase(320, 2f, "native-zh-large")
    @Test @Config(qualifiers = "en-w360dp-h720dp-notnight-mdpi")
    fun nativeCaseEnglishLight() = renderNativeCase(360, 1f, "native-en-light")
    @Test @Config(qualifiers = "en-w360dp-h720dp-night-mdpi")
    fun nativeCaseEnglishDark() = renderNativeCase(360, 1f, "native-en-dark")
    @Test @Config(qualifiers = "en-w320dp-h640dp-night-mdpi")
    fun nativeCaseEnglishLargeText() = renderNativeCase(320, 2f, "native-en-large-dark")

    private fun renderNativeCase(width: Int, fontScale: Float, name: String, offline: Boolean = false) {
        RuntimeEnvironment.setFontScale(fontScale)
        val activity = activityController.get()
        val night = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES
        activity.setTheme(if (night) androidx.appcompat.R.style.Theme_AppCompat
            else androidx.appcompat.R.style.Theme_AppCompat_Light)
        activity.theme.applyStyle(androidx.preference.R.style.PreferenceThemeOverlay, true)
        startPage()
        val navigator = requireNotNull(page.nativeNavigator)
        if (offline) { api.push(false); idle(1); support(active = false) }
        navigator.open("presentation")
        idle(100)
        val screen = navigator.currentScreen as PreferenceScreen
        val island = row(KEY_LID_ISLAND)
        assertSame(island, screen.findPreference<Preference>(KEY_LID_ISLAND))
        assertEquals(groupKeyOf(SEC_PRESENTATION), island.parent?.key)
        assertTrue(island.isVisible)
        assertEquals(!offline, island.isEnabled)
        val adapter = PreferenceGroupAdapter(screen)
        val list = RecyclerView(host).apply {
            layoutManager = LinearLayoutManager(host)
            this.adapter = adapter
            itemAnimator = null
            setBackgroundColor(if (night) Color.rgb(24, 24, 24) else Color.WHITE)
        }
        fragment.view = list
        activity.setContentView(list)
        val height = if (width == 320) 640 else 720
        fun layoutList() {
            list.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            list.layout(0, 0, width, height)
        }
        layoutList(); idle(100); layoutList()
        val position = adapter.getPreferenceAdapterPosition(island)
        assertTrue("超级岛开关必须出现在实际 adapter 中", position >= 0)
        list.scrollToPosition(position)
        idle(100); layoutList()
        val rowView = requireNotNull(list.findViewHolderForAdapterPosition(position)).itemView
        val switch = rowView.findViewById<androidx.appcompat.widget.SwitchCompat>(androidx.preference.R.id.switchWidget)
        // 离线仍显示开关状态（灰掉），但不能是可点的开关：没有控制租约时点击无处可去。
        if (offline) assertTrue("offline value must not offer a usable On/Off switch", switch == null || !switch.isEnabled)
        else {
            val visibleSwitch = requireNotNull(switch)
            assertTrue("actual AndroidX switch must be shown", visibleSwitch.isShown)
            assertTrue(visibleSwitch.isChecked)
        }
        val title = rowView.findViewById<TextView>(android.R.id.title)
        val summary = rowView.findViewById<TextView>(android.R.id.summary)
        assertEquals(ModuleStrings.resolve(host, "row_lid_island"), title.text.toString())
        // 离线也照实显示这一行自己的值和说明；开关灰掉，不再整行改写成「控制通道未连接」。
        assertEquals(ModuleStrings.resolve(host, "row_lid_island_sub"), summary.text.toString())
        if (name == "native-en-large-dark") assertTrue(title.lineCount > 1)
        assertEquals(fontScale, activity.resources.configuration.fontScale, 0.01f)
        for (text in listOf(title, summary)) {
            assertTrue(text.isShown)
            val textLayout = requireNotNull(text.layout)
            for (line in 0 until textLayout.lineCount) {
                assertEquals("文案不得省略：${text.text}", 0, textLayout.getEllipsisCount(line))
                assertTrue("文案不得横向越界：${text.text}; line=$line width=${textLayout.getLineWidth(line)} visible=${textLayout.getLineMax(line)} available=${text.width - text.compoundPaddingLeft - text.compoundPaddingRight}", textLayout.getLineMax(line) <=
                    text.width - text.compoundPaddingLeft - text.compoundPaddingRight + 1f)
            }
            assertTrue("文案不得纵向截断：${text.text}", textLayout.height <=
                text.height - text.compoundPaddingTop - text.compoundPaddingBottom)
        }
        val out = File(System.getenv("HP_RENDER_EVIDENCE_DIR") ?: "../work/popupisland1-evidence", name).apply { mkdirs() }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        list.draw(Canvas(bitmap))
        File(out, "native-case-androidx.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private inner class Services(base: Context) : ContextWrapper(base) {
        var binds = 0
        var unbinds = 0
        var connection: ServiceConnection? = null
        override fun startForegroundService(intent: Intent): ComponentName? = intent.component
        override fun bindService(intent: Intent, conn: ServiceConnection, flags: Int): Boolean {
            binds++; connection = conn; return true
        }
        override fun unbindService(conn: ServiceConnection) { unbinds++ }
        fun deliver(control: Control, await: Boolean = true) {
            connection?.onServiceConnected(null, control.asBinder())
            if (await) awaitSubscriptions()
        }
        fun disconnect() { connection?.onServiceDisconnected(null) }
    }

    private class Control : IAirPodsControl.Default() {
        var snapshotOverride: me.hyperpods.bridge.backend.ControlUiSnapshot? = null
        var snapshotReads = 0
        val mainReads = java.util.concurrent.CopyOnWriteArrayList<String>()
        private fun read(name: String) { if (Looper.myLooper() == Looper.getMainLooper()) mainReads.add(name) }
        var session = SESSION
        override fun getUiSnapshot(): android.os.Bundle {
            read("snapshot")
            snapshotReads++
            val s = snapshotOverride ?: NativeLegacyUiSnapshot.read(this).let {
                sharedReadbackFixture(me.hyperpods.bridge.backend.ControlUiSnapshot(session, it.capturedAtElapsedMs, it.deviceAddress,
                    it.connected, it.linkState, it.textValues, it.booleanValues, it.intValues, it.toggles, it.choices))
            }
            return me.hyperpods.bridge.backend.ControlUiSnapshotCodec.encode(s)
        }
        var connected = true
        var model = "A3049"
        var modelReads = 0
        var result = 0
        var unread = false
        var subscriptions = 0
        var unsubscriptions = 0
        var throwUnregister = false
        var link = 0
        var foreground = 0
        var connectRequests = 0
        var connectResult = 0
        var throwConnect = false
        var callback: IAirPodsCallback? = null
        var registerEntered: java.util.concurrent.CountDownLatch? = null
        var registerRelease: java.util.concurrent.CountDownLatch? = null
        var registrationOnMain = false
        val writes = mutableListOf<Pair<String, Boolean>>()
        private val binder = Binder().apply { attachInterface(this@Control, "me.hyperpods.bridge.IAirPodsControl") }
        override fun asBinder() = binder
        override fun isConnected(): Boolean { read("connected"); return connected }
        override fun getLinkState() = link
        override fun getForegroundState() = foreground
        override fun requestConnect(): Int {
            connectRequests++
            if (throwConnect) throw android.os.RemoteException("service died during recovery")
            return connectResult
        }
        override fun getConnectedDeviceAddress(): String { read("address"); return ADDRESS }
        override fun getModelNumber(): String { read("model"); modelReads++; return model }
        override fun getDeviceName() = "AirPods Pro 2"
        override fun getModelName() = "AirPods Pro 2"
        override fun getFirmwareVersion() = "fixture"
        override fun getSerialNumber() = "fixture"
        override fun getToggle(id: String): Boolean { if (unread) error("unread"); return id == LOCAL_LID_ISLAND_ID }
        override fun getChoice(id: String) = -1
        override fun getToneVolume() = -1
        override fun isCustomEqEnabled(): Boolean { if (unread) error("unread"); return false }
        var beforeSubmit: (() -> Unit)? = null
        var submitted: me.hyperpods.bridge.backend.ScopedBooleanEdit? = null
        override fun setExtendedConfigJson(json: String): Int {
            beforeSubmit?.invoke()
            val edit = (me.hyperpods.bridge.backend.ScopedBooleanEditCodec.decode(json) as
                me.hyperpods.bridge.backend.ScopedBooleanEditCodec.Decoded.Edit).value
            submitted = edit
            if (!connected || edit.address != ADDRESS || edit.sessionId != session) return -10
            writes += edit.id to edit.target
            return result
        }
        override fun setConversationalAwarenessEnabled(value: Boolean): Int { writes += "conversation" to value; return result }
        override fun setInCaseToneEnabled(value: Boolean): Int { writes += "in_case_tone" to value; return result }
        override fun setToggle(id: String, value: Boolean): Int { writes += id to value; return result }
        override fun registerCallback(value: IAirPodsCallback?) {
            registrationOnMain = Looper.myLooper() == Looper.getMainLooper()
            registerEntered?.countDown()
            check(registerRelease?.await(5, TimeUnit.SECONDS) != false)
            subscriptions++
            callback = value
        }
        override fun unregisterCallback(value: IAirPodsCallback?) {
            unsubscriptions++
            if (throwUnregister) error("dead service")
            callback = null
        }
        fun push(online: Boolean) {
            connected = online
            callback?.onStateChanged(online, 0, -1, -1, -1, false, false, "AirPods Pro 2", "fixture")
        }
    }
    companion object {
        private const val ADDRESS = "00:11:22:33:44:55"
        private const val SESSION = 7L
    }
}
