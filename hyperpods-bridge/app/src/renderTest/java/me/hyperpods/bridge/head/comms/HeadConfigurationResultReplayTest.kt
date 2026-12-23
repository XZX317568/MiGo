package me.hyperpods.bridge.head.comms

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.ScrollView
import java.io.File
import java.nio.file.Files
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.R
import me.hyperpods.bridge.head.HeadSettings
import me.hyperpods.bridge.ui.HeadGestureSettingsView
import me.hyperpods.bridge.ui.HeadGestureUiSession
import me.hyperpods.bridge.ui.HpControlBus
import me.hyperpods.bridge.ui.IosSwitch
import me.hyperpods.bridge.xposed.ModuleStrings
import me.hyperpods.bridge.xposed.NativeDialogFactory
import me.hyperpods.bridge.xposed.NativeEditorHost
import me.hyperpods.bridge.xposed.NativeHeadGestureEditor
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
import org.robolectric.shadows.ShadowToast

/** Real store, UI session and both views; the Binder boundary delegates to the real store. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    qualifiers = "w360dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class HeadConfigurationResultReplayTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @After fun finish() {
        HpControlBus.attach(null)
        ModuleStrings.resetForTest()
        idle()
    }

    @Test fun appFailureRefreshKeepsTheSavedSwitchAndDoesNotPrepareUntilRetrySucceeds() {
        val disk = DiskFixture(app)
        val control = Control(contextFor(disk))
        HpControlBus.attach(control)
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get().apply { setTheme(R.style.Theme_HyperPodsBridge) }
            val view = HeadGestureSettingsView(activity)
            activity.setContentView(ScrollView(activity).apply { addView(view) })
            idle()
            val toggle = descendants(view).filterIsInstance<IosSwitch>()
                .single { it.contentDescription == activity.getString(R.string.head_enable) }
            assertTrue(view.isAttachedToWindow && view.isShown)
            assertEquals(View.VISIBLE, view.windowVisibility)
            assertTrue(toggle.isEnabled)
            assertFalse(toggle.isChecked)
            disk.failWrites()
            toggle.performClick()
            idle()
            assertEquals(activity.getString(R.string.toast_set_failed, AirPodsResult.ERR_INVALID_ARG),
                ShadowToast.getTextOfLatestToast())
            assertFalse("the failure's following read must not display the RAM-only enable", toggle.isChecked)
            assertFalse(control.settings.enabled)
            assertFalse(disk.reopened().getBoolean("enabled", false))
            assertEquals(0, control.prepareCalls)
            disk.recoverWrites()
            toggle.performClick()
            idle()
            assertTrue(toggle.isChecked)
            assertTrue(disk.reopened().getBoolean("enabled", false))
            assertEquals(1, control.prepareCalls)
            assertEquals("keep", disk.prefs.getString("unrelated", null))
        } finally { controller.close() }
    }

    @Test fun nativeFailureKeepsCallPolicyAndOnlySuccessfulRetryAllowsRecovery() {
        val disk = DiskFixture(app)
        assertTrue(disk.prefs.edit().putBoolean("enabled", true).putBoolean("calls", true).commit())
        val control = Control(contextFor(disk))
        ModuleStrings.resetForTest()
        ModuleStrings::class.java.getDeclaredField("moduleContext").apply {
            isAccessible = true; set(null, app)
        }
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val host = Host(control)
        try {
            val activity = controller.get().apply { setTheme(android.R.style.Theme_Material_Light) }
            NativeHeadGestureEditor(host).show(activity, Any())
            idle()
            val root = ShadowAlertDialog.getLatestAlertDialog().window!!.decorView
            val toggle = descendants(root).filterIsInstance<CompoundButton>()
                .single { it.contentDescription == activity.getString(R.string.head_calls) }
            assertTrue(toggle.isAttachedToWindow && toggle.isShown)
            assertEquals(View.VISIBLE, toggle.windowVisibility)
            assertTrue(toggle.isEnabled)
            disk.failWrites()
            toggle.performClick()
            idle()
            assertEquals(ModuleStrings.resolve(activity, "inject_set_save_failed", AirPodsResult.ERR_INVALID_ARG),
                ShadowToast.getTextOfLatestToast())
            assertTrue("native refresh must preserve the persisted call policy after failure", toggle.isChecked)
            assertFalse(HeadCallRecoveryPolicy.mayRestore(true, control.settings.enabled, control.settings.calls))
            assertTrue(disk.reopened().getBoolean("calls", false))
            disk.recoverWrites()
            toggle.performClick()
            idle()
            assertFalse(toggle.isChecked)
            assertFalse(disk.reopened().getBoolean("calls", true))
            assertTrue(HeadCallRecoveryPolicy.mayRestore(true, control.settings.enabled, control.settings.calls))
            assertEquals("keep", disk.prefs.getString("unrelated", null))
        } finally {
            host.closeOpenNative()
            controller.close()
        }
    }

    @Test fun failedMultiFieldSaveRestoresOnlyItsFieldsAndRetryPersistsEveryField() {
        val disk = DiskFixture(app)
        val settings = HeadSettings(contextFor(disk))
        assertTrue(settings.update(Bundle().apply {
            putBoolean("enabled", true)
            putBoolean("calls", true)
            putBoolean("notifications", false)
            putInt("lock_mode", 1)
            putStringArrayList("apps", arrayListOf("com.example.first"))
        }))
        val before = disk.prefs.all
        val patch = Bundle().apply {
            putBoolean("enabled", false)
            putBoolean("calls", false)
            putBoolean("notifications", true)
            putBoolean("reversed", true)
            putInt("lock_mode", 2)
            putStringArrayList("apps", arrayListOf("com.example.second", "com.example.third"))
        }
        disk.failWrites()
        assertFalse(settings.update(patch))
        assertEquals("a rejected multi-field save must not leave a partial live policy", before, disk.prefs.all)
        assertEquals(before, disk.reopened().all)
        disk.recoverWrites()
        assertTrue(settings.update(patch))
        val durable = HeadSettings(contextFor(disk, reopened = true))
        assertFalse(durable.enabled)
        assertFalse(durable.calls)
        assertTrue(durable.notifications)
        assertTrue(durable.reversed)
        assertEquals(2, durable.lockMode)
        assertEquals(setOf("com.example.second", "com.example.third"), durable.apps)
        assertEquals("keep", disk.reopened().getString("unrelated", null))
    }

    @Test fun sharedSessionDoesNotTurnARejectedSaveIntoSuccessOnItsNextPoll() {
        val disk = DiskFixture(app)
        val control = Control(contextFor(disk))
        val failures = mutableListOf<Int?>()
        var visible: Bundle? = null
        val session = HeadGestureUiSession({ control }, { visible = it }, failures::add)
        session.start()
        try {
            disk.failWrites()
            assertFalse(session.toggle("calls", false))
            assertEquals(listOf(AirPodsResult.ERR_INVALID_ARG), failures)
            session.refresh()
            assertEquals(true, visible?.getBoolean("calls"))
            assertFalse(disk.prefs.contains("calls"))
            disk.recoverWrites()
            assertTrue(session.toggle("calls", false))
            assertEquals(false, visible?.getBoolean("calls"))
            assertFalse(disk.reopened().getBoolean("calls", true))
            assertEquals("one rejected attempt remains one failure", 1, failures.size)
        } finally { session.stop() }
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun descendants(root: View): List<View> = listOf(root) + if (root is ViewGroup)
        (0 until root.childCount).flatMap { descendants(root.getChildAt(it)) } else emptyList()

    private fun contextFor(disk: DiskFixture, reopened: Boolean = false) = object : ContextWrapper(app) {
        private val selected = if (reopened) disk.reopened() else disk.prefs
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            if (name == "head_gestures") selected else super.getSharedPreferences(name, mode)
    }

    /** Same return mapping as the actual service; records if the UI launches later setup. */
    private class Control(context: Context) : IAirPodsControl.Default() {
        val settings = HeadSettings(context)
        var prepareCalls = 0
        override fun getHeadGestureState(): Bundle = settings.read()
        override fun configureHeadGestures(value: Bundle?): Int =
            if (value != null && settings.update(value)) AirPodsResult.OK else AirPodsResult.ERR_INVALID_ARG
        override fun prepareHeadGestures(): Int { prepareCalls++; return AirPodsResult.OK }
    }

    private class DiskFixture(context: Context) {
        private val folder = Files.createTempDirectory(context.cacheDir.toPath(), "head-result-").toFile()
        private val file = File(folder, "head_gestures.xml")
        val prefs = open()
        private val badParent = File(folder, "not-a-directory").apply { writeText("blocked backup") }
        private val backupField = prefs.javaClass.getDeclaredField("mBackupFile").apply { isAccessible = true }
        private val originalBackup = backupField.get(prefs)
        init { check(prefs.edit().putString("unrelated", "keep").commit()) }
        fun failWrites() { backupField.set(prefs, File(badParent, "blocked.xml.bak")) }
        fun recoverWrites() { backupField.set(prefs, originalBackup) }
        fun reopened() = open()
        private fun open(): SharedPreferences = Class.forName("android.app.SharedPreferencesImpl")
            .getDeclaredConstructor(File::class.java, Int::class.javaPrimitiveType).apply { isAccessible = true }
            .newInstance(file, Context.MODE_PRIVATE) as SharedPreferences
    }

    private class Host(override val control: IAirPodsControl) : NativeEditorHost {
        private var dialog: NativeDialogFactory.HpDialog? = null
        override fun controlSession() = 0L to ""
        override fun controlOrRetry(ctx: Context, tag: String?, retry: () -> Unit): IAirPodsControl? =
            error("Local head settings have no device guard")
        override fun nativeEditGuard(ctx: Context, api: IAirPodsControl): () -> Boolean =
            { error("Local head settings have no device guard") }
        override fun announceControlUnavailable(ctx: Context, c: IAirPodsControl) = Unit
        override fun supportedModelCaps() = emptySet<String>()
        override fun showDialog(dialog: NativeDialogFactory.HpDialog) {
            closeOpenNative(); this.dialog = dialog; dialog.show()
        }
        override fun closeOpenNative() { dialog?.dismiss(); dialog = null }
        override fun refresh(screen: Any?) = Unit
    }
}
