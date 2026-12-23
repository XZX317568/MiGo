package me.hyperpods.bridge.ui

import android.app.Application
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import com.google.android.material.bottomsheet.BottomSheetDialog
import java.util.Locale
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.R
import me.hyperpods.bridge.head.comms.HeadCallPermission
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
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast

/** A locale change takes the real Activity save/destroy/create path. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    qualifiers = "zh-rCN-w400dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EnhancementConfigurationReplayTest {
    class LanguageActivity : MainActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_HyperPodsBridge)
            super.onCreate(savedInstanceState)
        }
        override fun requestAppState(requestId: String) = Unit
        override fun previewControl() = object : IAirPodsControl.Default() {
            override fun isConnected() = false
            override fun getLinkState() = 2
            override fun getDeviceName() = ""
            override fun getConnectedDeviceAddress() = ""
        }
    }

    private lateinit var controller: ActivityController<LanguageActivity>
    private val app get() = RuntimeEnvironment.getApplication()

    @Before fun setup() {
        Settings.Secure.putString(app.contentResolver, Settings.Secure.ANDROID_ID, "aabbccddeeff0011")
        HpControlBus.attach(null)
        UiSessionRegistry.resetForTest()
        app.getSharedPreferences("hyperpods_settings", 0).edit()
            .putInt(OnboardingProgress.KEY, OnboardingProgress.COMPLETE).commit()
        controller = Robolectric.buildActivity(LanguageActivity::class.java).setup()
    }

    @After fun cleanup() {
        ShadowDialog.getLatestDialog()?.dismiss()
        controller.close()
        HpControlBus.attach(null)
        UiSessionRegistry.resetForTest()
    }

    @Test fun localeChangeRetranslatesSystemEnhancementsPage() {
        controller.get().openPage("system_enhancements")
        settle()
        val before = controller.get()
        val oldTitle = before.findViewById<TextView>(R.id.tvNavTitle).text.toString()
        changeToEnglish()
        val after = controller.get()
        assertNotSame("Locale changes must recreate this unhandled Activity", before, after)
        assertNotEquals("The resources must actually switch language", oldTitle, after.getString(R.string.system_enhancements_title))
        assertEquals("Restored setup route must use the current language",
            after.getString(R.string.system_enhancements_title),
            after.findViewById<TextView>(R.id.tvNavTitle).text.toString())
    }

    @Test fun pendingPermissionRecoveryKeepsItsDisabledActionAfterActivityRecreation() =
        recoveryAcrossRecreation(succeeds = true)

    @Test fun failedPermissionRecoveryReportsToTheRecreatedPageAndAllowsAnExplicitRetry() =
        recoveryAcrossRecreation(succeeds = false)

    @Test fun queuedRecoveryRechecksFeatureSettingsAndKeepsExistingCallerCallbacks() {
        val worker = HeadCallPermission::class.java.getDeclaredField("worker").apply { isAccessible = true }
            .get(null) as ExecutorService
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val completed = CountDownLatch(1)
        val prefs = app.getSharedPreferences("head_calls_permission_private", 0)
        val settings = app.getSharedPreferences("head_gestures", 0)
        val results = mutableListOf<Boolean>()
        prefs.edit().putString("original_mode", "default").commit()
        settings.edit().putBoolean("enabled", false).putBoolean("calls", true).commit()
        worker.execute { entered.countDown(); release.await(10, TimeUnit.SECONDS) }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        try {
            HeadCallPermission.restore(app) { results += it }
            HeadCallPermission.restore(app) { results += it }
            assertTrue(HeadCallPermission.isRestoring)
            // A later explicit setting takes ownership before either queued operation executes.
            settings.edit().putBoolean("enabled", true).commit()
            worker.execute { completed.countDown() }
            release.countDown()
            assertTrue(completed.await(2, TimeUnit.SECONDS))
            settle()
            assertEquals(listOf(false, false), results)
            assertFalse(HeadCallPermission.isRestoring)
            assertEquals("default", prefs.getString("original_mode", null))
        } finally {
            prefs.edit().remove("original_mode").commit()
            settings.edit().clear().commit()
            release.countDown()
            worker.execute { completed.countDown() }
            assertTrue(completed.await(2, TimeUnit.SECONDS))
            settle()
        }
    }

    private fun recoveryAcrossRecreation(succeeds: Boolean) {
        val worker = HeadCallPermission::class.java.getDeclaredField("worker").apply { isAccessible = true }
            .get(null) as ExecutorService
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val completed = CountDownLatch(1)
        worker.execute { entered.countDown(); release.await(10, TimeUnit.SECONDS) }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        val prefs = app.getSharedPreferences("head_calls_permission_private", 0)
        prefs.edit().putString("original_mode", "default").commit()
        ShadowToast.reset()
        try {
            controller.get().openPage("system_enhancements")
            settle()
            val action = support().findViewWithTag<Button>("enhancement-call-recovery")
            assertTrue(action.isShown)
            assertTrue(action.performClick())
            (ShadowDialog.getLatestDialog() as BottomSheetDialog)
                .window!!.decorView.findViewWithTag<Button>("floating-confirm-positive").performClick()
            settle()
            assertFalse("The explicitly submitted recovery is pending", action.isEnabled)
            assertRecoveryProgressIsAccessible(action)
            controller.recreate()
            settle()
            val restored = support().findViewWithTag<Button>("enhancement-call-recovery")
            assertTrue("The pending recovery is still visible", restored.isShown)
            assertFalse("Recreation must not offer a second submission while the first is pending",
                restored.isEnabled)
            assertRecoveryProgressIsAccessible(restored)
            // Complete the actual worker through a root-free branch after the old Activity is gone.
            if (succeeds) prefs.edit().remove("original_mode").commit()
            else prefs.edit().putString("original_mode", "invalid-fixture-mode").commit()
            worker.execute { completed.countDown() }
            release.countDown()
            assertTrue(completed.await(2, TimeUnit.SECONDS))
            settle()
            assertEquals("The destroyed page must not show completion feedback",
                0, ShadowToast.shownToastCount())
            if (succeeds) {
                assertFalse("The current page must remove the completed recovery action", restored.isShown)
            } else {
                assertTrue("A failed recovery remains available for an explicit retry", restored.isEnabled)
                assertNull("Retry must not keep the old in-progress state",
                    restored.createAccessibilityNodeInfo().stateDescription)
                val failureNode = support().findViewWithTag<TextView>("enhancement-call-recovery-detail")
                    .createAccessibilityNodeInfo()
                assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, failureNode.liveRegion)
                assertEquals(controller.get().getString(R.string.enhancement_call_restore_failed),
                    failureNode.text.toString())
                assertEquals(controller.get().getString(R.string.enhancement_call_restore_failed),
                    support().findViewWithTag<TextView>("enhancement-call-recovery-detail").text.toString())
                capture("recovery-failed-after-recreation")
            }
        } finally {
            // Let the real queued restore finish through its already-restored/no-root branch.
            prefs.edit().remove("original_mode").commit()
            worker.execute { completed.countDown() }
            release.countDown()
            assertTrue(completed.await(2, TimeUnit.SECONDS))
            settle()
        }
    }

    private fun assertRecoveryProgressIsAccessible(action: Button) {
        val expected = controller.get().getString(R.string.enhancement_call_restoring)
        val actionNode = action.createAccessibilityNodeInfo()
        assertFalse(actionNode.isEnabled)
        assertEquals("A disabled recovery button must explain that the request is in progress",
            expected, actionNode.stateDescription.toString())
        val statusNode = support().findViewWithTag<TextView>("enhancement-call-recovery-detail")
            .createAccessibilityNodeInfo()
        assertEquals(expected, statusNode.text.toString())
        assertEquals("Progress and failure must reach a reader whose focus stayed on the action",
            View.ACCESSIBILITY_LIVE_REGION_POLITE, statusNode.liveRegion)
    }

    private fun changeToEnglish() {
        controller.configurationChange(Configuration(controller.get().resources.configuration).apply {
            setLocale(Locale.US)
        })
        controller.visible()
        settle()
    }
    private fun support() = controller.get().findViewById<SystemEnhancementsView>(R.id.systemEnhancementsView)
    private fun capture(name: String) {
        val folder = System.getenv("HP_RENDER_EVIDENCE_DIR")?.let(::File) ?: return
        folder.mkdirs()
        val view = support()
        view.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        try {
            view.draw(Canvas(bitmap))
            File(folder, "$name.png").outputStream().use {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() }
    }
    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(450, TimeUnit.MILLISECONDS)
}
