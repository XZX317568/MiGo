package me.hyperpods.bridge.head.comms

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Looper
import me.hyperpods.bridge.head.comms.HeadCallTestState.mode
import me.hyperpods.bridge.head.comms.HeadCallTestState.exposePermission
import me.hyperpods.bridge.head.comms.HeadCallTestState.commands
import me.hyperpods.bridge.head.comms.HeadCallTestState.grantEntered
import me.hyperpods.bridge.head.comms.HeadCallTestState.releaseGrant
import me.hyperpods.bridge.head.comms.HeadCallTestState.failNextRead
import android.widget.Button
import android.widget.TextView
import com.google.android.material.bottomsheet.BottomSheetDialog
import me.hyperpods.bridge.R
import me.hyperpods.bridge.head.HeadInteractionCoordinator
import me.hyperpods.bridge.protocol.HeadTrackingState
import me.hyperpods.bridge.ui.SystemEnhancementsView
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/** Runs the real permission methods and disk writes; both system boundaries are test-only shadows. */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35], manifest = Config.NONE, application = Application::class,
    shadows = [HeadCallTestRoot::class, HeadCallTestTelecom::class]
)
class HeadCallPermissionBaselineReplayTest {
    private val app get() = RuntimeEnvironment.getApplication()

    companion object {
        private const val PREFS = "head_calls_permission_private"
        private const val ORIGINAL = "original_mode"
    }

    @Before fun setup() {
        HeadCallTestState.resetUserScope()
        mode = "default"
        exposePermission = true
        commands.clear()
        grantEntered = null
        releaseGrant = null
        failNextRead = false
        app.getSharedPreferences("head_gestures", Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", false).putBoolean("calls", true).commit()
    }

    @Test fun explicitPrepareAfterExternalPolicyChangeRestoresTheLatestBaseline() {
        listOf("default" to "deny", "default" to "ignore",
            "default" to "foreground", "deny" to "default").forEach { (first, later) ->
            val disk = DiskFixture(app)
            val context = contextFor(disk)
            mode = first
            assertTrue(prepare(context).permissionGranted)
            assertEquals(first, disk.prefs.getString(ORIGINAL, null))
            mode = later // A subsequent choice made outside HyperPods.
            assertTrue(prepare(context).permissionGranted)
            val savedBaseline = disk.reopened().getString(ORIGINAL, null)
            assertTrue(restore(context))
            assertEquals("recovery must restore the user's later external choice", later, mode)
            assertEquals("the new explicit grant owns the latest observed baseline", later, savedBaseline)
            assertFalse(disk.reopened().contains(ORIGINAL))
            assertEquals("keep", disk.reopened().getString("unrelated", null))
        }
    }

    @Test fun retryWhileOurGrantRemainsDoesNotReplaceTheBaselineWithAllow() {
        val disk = DiskFixture(app)
        val context = contextFor(disk)
        assertTrue(prepare(context).permissionGranted)
        exposePermission = false // AppOp is ours, but Telecom has not exposed readiness yet.
        prepare(context)
        assertEquals("default", disk.reopened().getString(ORIGINAL, null))
        assertTrue(restore(context))
        assertEquals("default", mode)
    }

    @Test fun externalChangeWithoutAnotherPrepareRemainsUntouched() {
        val disk = DiskFixture(app)
        val context = contextFor(disk)
        assertTrue(prepare(context).permissionGranted)
        commands.clear()
        mode = "deny"
        assertTrue(restore(context))
        assertEquals("deny", mode)
        assertTrue(commands.none { " appops set " in it })
        assertFalse(disk.reopened().contains(ORIGINAL))
    }

    @Test fun failedInitialRecordNeverGrantsAndRetryMustPersistRecoveryFirst() {
        val disk = DiskFixture(app)
        val context = contextFor(disk)
        disk.failWrites()
        val first = prepare(context)
        val second = prepare(context)
        assertFalse(first.permissionGranted)
        assertFalse("retry must not trust a RAM-only recovery record", second.permissionGranted)
        assertTrue(commands.none { " appops set " in it })
        assertFalse(disk.prefs.contains(ORIGINAL))
        assertFalse(disk.reopened().contains(ORIGINAL))
        disk.recoverWrites()
        assertTrue(prepare(context).permissionGranted)
        assertEquals("default", disk.reopened().getString(ORIGINAL, null))
        assertEquals("keep", disk.reopened().getString("unrelated", null))
    }

    @Test fun failedBaselineReplacementPreservesExternalPolicyAndOnlyRollsBackItsRecord() {
        val disk = DiskFixture(app)
        val context = contextFor(disk)
        assertTrue(prepare(context).permissionGranted)
        mode = "deny"
        commands.clear()
        disk.failWrites()
        assertFalse(prepare(context).permissionGranted)
        assertFalse(prepare(context).permissionGranted)
        assertEquals("deny", mode)
        assertTrue(commands.none { " appops set " in it })
        assertEquals("default", disk.prefs.getString(ORIGINAL, null))
        assertEquals("default", disk.reopened().getString(ORIGINAL, null))
        assertEquals("keep", disk.prefs.getString("unrelated", null))
        disk.recoverWrites()
        assertTrue(prepare(context).permissionGranted)
        assertEquals("deny", disk.reopened().getString(ORIGINAL, null))
        assertTrue(restore(context))
        assertEquals("deny", mode)
        assertEquals("keep", disk.reopened().getString("unrelated", null))
    }

    @Test fun failedRecordRemovalAfterRestoringPermissionRetainsTheRetry() =
        failedRecordRemoval(current = "allow", expectedMode = "default", expectedWrites = 1)

    @Test fun failedRecordRemovalAfterAnExternalRestoreRetainsTheRetry() =
        failedRecordRemoval(current = "default", expectedMode = "default", expectedWrites = 0)

    @Test fun failedRecordRemovalAfterAnExternalPolicyChangeRetainsTheRetry() =
        failedRecordRemoval(current = "deny", expectedMode = "deny", expectedWrites = 0)

    private fun failedRecordRemoval(current: String, expectedMode: String, expectedWrites: Int) {
        val disk = DiskFixture(app)
        val context = contextFor(disk)
        assertTrue(prepare(context).permissionGranted)
        mode = current
        commands.clear()
        disk.failWrites()
        assertFalse(restore(context))
        assertEquals(expectedMode, mode)
        assertTrue("the recovery page must still have the record its error says was retained",
            HeadCallPermission.hasPendingRestore(context))
        assertEquals("default", disk.prefs.getString(ORIGINAL, null))
        assertEquals("default", disk.reopened().getString(ORIGINAL, null))
        assertFalse("another failed save must not become a false success", restore(context))
        assertEquals(expectedMode, mode)
        disk.recoverWrites()
        assertTrue("retry must durably complete the pending recovery", restore(context))
        assertFalse(HeadCallPermission.hasPendingRestore(context))
        assertFalse(disk.reopened().contains(ORIGINAL))
        assertEquals(expectedWrites, commands.count { " appops set " in it })
        assertEquals("keep", disk.reopened().getString("unrelated", null))
    }

    class RecoveryActivity : Activity() {
        var recoveryContext: Context? = null
        override fun getApplicationContext(): Context = recoveryContext ?: super.getApplicationContext()
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            if (name == PREFS && recoveryContext != null) recoveryContext!!.getSharedPreferences(name, mode)
            else super.getSharedPreferences(name, mode)
    }

    @Test fun actualRecoveryButtonRemainsAvailableAfterSaveFailureAndRetryFinishes() {
        val disk = DiskFixture(app)
        val context = contextFor(disk)
        assertTrue(prepare(context).permissionGranted)
        commands.clear()
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).setup()
        try {
            val activity = controller.get().apply {
                setTheme(R.style.Theme_HyperPodsBridge)
                recoveryContext = context
            }
            val page = SystemEnhancementsView(activity)
            activity.setContentView(page)
            controller.visible()
            shadowOf(Looper.getMainLooper()).idle()
            val action = page.findViewWithTag<Button>("enhancement-call-recovery")
            val detail = page.findViewWithTag<TextView>("enhancement-call-recovery-detail")
            assertTrue(action.isShown)
            disk.failWrites()
            submitRecovery(action)
            assertEquals(activity.getString(R.string.enhancement_call_restore_failed),
                ShadowToast.getTextOfLatestToast())
            assertEquals(activity.getString(R.string.enhancement_call_restore_failed), detail.text)
            assertTrue("the offered retry must remain visible after the actual failure callback", action.isShown)
            assertTrue(action.isEnabled)
            assertEquals("default", mode)
            disk.recoverWrites()
            submitRecovery(action)
            assertEquals(activity.getString(R.string.enhancement_call_restore_done),
                ShadowToast.getTextOfLatestToast())
            assertFalse(action.isShown)
            assertFalse(disk.reopened().contains(ORIGINAL))
            assertEquals("retry must not rewrite an already restored permission", 1,
                commands.count { " appops set " in it })
        } finally {
            ShadowDialog.getLatestDialog()?.dismiss()
            controller.close()
        }
    }

    @Test fun successfulPrepareReplacesThePreviousRecoveryFailureInTheAttachedPage() {
        val disk = DiskFixture(app)
        val context = contextFor(disk)
        assertTrue(prepare(context).permissionGranted)
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).setup()
        try {
            val activity = controller.get().apply {
                setTheme(R.style.Theme_HyperPodsBridge)
                recoveryContext = context
            }
            val page = SystemEnhancementsView(activity)
            activity.setContentView(page)
            controller.visible()
            shadowOf(Looper.getMainLooper()).idle()
            val action = page.findViewWithTag<Button>("enhancement-call-recovery")
            val detail = page.findViewWithTag<TextView>("enhancement-call-recovery-detail")
            disk.failWrites()
            submitRecovery(action)
            assertEquals(activity.getString(R.string.enhancement_call_restore_failed), detail.text)
            disk.recoverWrites()
            var prepared: HeadCallPermission.Status? = null
            HeadCallPermission.prepare(context) { prepared = it }
            awaitPermissionWorker()
            assertEquals(true, prepared?.permissionGranted)
            assertTrue("the new grant still needs its own later recovery", HeadCallPermission.hasPendingRestore(context))
            assertEquals("successful setup must withdraw the previous attempt's failure",
                activity.getString(R.string.enhancement_call_restore_pending), detail.text)
            assertTrue(action.isShown && action.isEnabled)
            submitRecovery(action)
            assertFalse(action.isShown)
            assertFalse(disk.reopened().contains(ORIGINAL))
        } finally {
            ShadowDialog.getLatestDialog()?.dismiss()
            controller.close()
        }
    }

    @Test fun successfulPrepareReplacesThePreviousRecoveryFailureInTheCoordinator() {
        val disk = DiskFixture(app)
        val context = contextFor(disk)
        assertTrue(prepare(context).permissionGranted)
        val published = mutableListOf<Bundle>()
        val coordinator = HeadInteractionCoordinator(context, { HeadTrackingState() }, { _, _ -> false },
            { published += Bundle(it) })
        try {
            disk.failWrites()
            coordinator.settingsChanged(userInitiated = true)
            awaitPermissionWorker()
            assertEquals(context.getString(R.string.enhancement_call_restore_failed),
                published.last().getString("call_status"))
            disk.recoverWrites()
            coordinator.prepare()
            awaitPermissionWorker()
            assertTrue(HeadCallPermission.status(context).permissionGranted)
            assertEquals("the current consumer must describe the new pending recovery",
                context.getString(R.string.enhancement_call_restore_pending), published.last().getString("call_status"))
            coordinator.settingsChanged(userInitiated = true)
            awaitPermissionWorker()
            assertFalse(HeadCallPermission.hasPendingRestore(context))
        } finally {
            coordinator.close()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun successfulRecoveryRemovesThePreviousSetupFailureFromTheCoordinator() {
        val disk = DiskFixture(app)
        val context = contextFor(disk)
        exposePermission = false
        val published = mutableListOf<Bundle>()
        val coordinator = HeadInteractionCoordinator(context, { HeadTrackingState() }, { _, _ -> false },
            { published += Bundle(it) })
        try {
            app.getSharedPreferences("head_gestures", Context.MODE_PRIVATE).edit()
                .putBoolean("enabled", true).commit()
            coordinator.prepare()
            awaitPermissionWorker()
            assertTrue(HeadCallPermission.hasPendingRestore(context))
            val setupFailure = published.last().getString("call_status")
            assertTrue(setupFailure.orEmpty().contains("Root"))
            app.getSharedPreferences("head_gestures", Context.MODE_PRIVATE).edit()
                .putBoolean("enabled", false).commit()
            coordinator.settingsChanged(userInitiated = true)
            awaitPermissionWorker()
            assertEquals("default", mode)
            assertFalse(HeadCallPermission.hasPendingRestore(context))
            assertEquals("successful restoration ends the old setup attempt",
                HeadCallPermission.status(context).reason, published.last().getString("call_status"))
            assertNotEquals(setupFailure, published.last().getString("call_status"))
        } finally {
            coordinator.close()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun successfulSupportPageRecoveryUpdatesTheCurrentCoordinatorAndReleasesItsObserver() {
        val disk = DiskFixture(app)
        val context = contextFor(disk)
        exposePermission = false
        val published = mutableListOf<Bundle>()
        val coordinator = HeadInteractionCoordinator(context, { HeadTrackingState() }, { _, _ -> false },
            { published += Bundle(it) })
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).setup()
        try {
            app.getSharedPreferences("head_gestures", Context.MODE_PRIVATE).edit()
                .putBoolean("enabled", true).commit()
            coordinator.prepare()
            awaitPermissionWorker()
            assertTrue(published.last().getString("call_status").orEmpty().contains("Root"))
            app.getSharedPreferences("head_gestures", Context.MODE_PRIVATE).edit()
                .putBoolean("enabled", false).commit()
            val activity = controller.get().apply {
                setTheme(R.style.Theme_HyperPodsBridge)
                recoveryContext = context
            }
            val page = SystemEnhancementsView(activity)
            activity.setContentView(page)
            controller.visible()
            shadowOf(Looper.getMainLooper()).idle()
            val action = page.findViewWithTag<Button>("enhancement-call-recovery")
            submitRecovery(action)
            assertFalse(HeadCallPermission.hasPendingRestore(context))
            assertEquals("the page completion must reach the live coordinator without its next poll",
                HeadCallPermission.status(context).reason, published.last().getString("call_status"))
            assertFalse(action.isShown)
            controller.close()
            assertTrue("only the live coordinator still observes recovery", HeadCallPermission.restoreState.hasObservers())
            coordinator.close()
            assertFalse("close releases the added observer", HeadCallPermission.restoreState.hasObservers())
            val afterClose = published.size
            exposePermission = true
            HeadCallPermission.prepare(context) {}
            awaitPermissionWorker()
            assertEquals("closed consumers receive no completion update", afterClose, published.size)
        } finally {
            ShadowDialog.getLatestDialog()?.dismiss()
            if (controller.get().isDestroyed.not()) controller.close()
            coordinator.close()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun completedRecoveryKeepsANewerPreparationInProgressUntilItsOwnResult() {
        val disk = DiskFixture(app)
        val context = contextFor(disk)
        assertTrue(prepare(context).permissionGranted)
        val published = mutableListOf<Bundle>()
        val coordinator = HeadInteractionCoordinator(context, { HeadTrackingState() }, { _, _ -> false },
            { published += Bundle(it) })
        try {
            coordinator.settingsChanged(userInitiated = true)
            awaitPermissionWorker(drainMain = false)
            assertFalse(HeadCallPermission.hasPendingRestore(context))
            app.getSharedPreferences("head_gestures", Context.MODE_PRIVATE).edit()
                .putBoolean("enabled", true).commit()
            grantEntered = CountDownLatch(1)
            releaseGrant = CountDownLatch(1)
            coordinator.prepare()
            assertTrue(grantEntered!!.await(5, TimeUnit.SECONDS))
            val inProgress = published.last().getString("call_status")
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("old recovery completion must not clear the current preparation",
                inProgress, published.last().getString("call_status"))
            assertTrue(inProgress.orEmpty().contains("正在"))
            releaseGrant!!.countDown()
            awaitPermissionWorker()
            assertTrue(HeadCallPermission.status(context).permissionGranted)
            assertEquals(HeadCallPermission.status(context).reason, published.last().getString("call_status"))
        } finally {
            releaseGrant?.countDown()
            awaitPermissionWorker()
            coordinator.close()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun unsuccessfulNewPreparationKeepsTheActualRecoveryFailure() {
        val disk = DiskFixture(app)
        val context = contextFor(disk)
        assertTrue(prepare(context).permissionGranted)
        disk.failWrites()
        var restored: Boolean? = null
        HeadCallPermission.restore(context) { restored = it }
        awaitPermissionWorker()
        assertEquals(false, restored)
        assertEquals(false, HeadCallPermission.restoreState.value?.result)
        var prepared: HeadCallPermission.Status? = null
        HeadCallPermission.prepare(context) { prepared = it }
        awaitPermissionWorker()
        assertEquals(false, prepared?.permissionGranted)
        assertEquals(false, HeadCallPermission.restoreState.value?.result)
        assertTrue(HeadCallPermission.hasPendingRestore(context))
        assertFalse(HeadCallPermission.isRestoring)
    }

    private fun submitRecovery(action: Button) {
        assertTrue(action.performClick())
        (ShadowDialog.getLatestDialog() as BottomSheetDialog)
            .window!!.decorView.findViewWithTag<Button>("floating-confirm-positive").performClick()
        // Dialog button messages submit the work on the main looper.
        shadowOf(Looper.getMainLooper()).idle()
        awaitPermissionWorker()
    }

    private fun awaitPermissionWorker(drainMain: Boolean = true) {
        val completed = CountDownLatch(1)
        val worker = HeadCallPermission::class.java.getDeclaredField("worker")
            .apply { isAccessible = true }.get(null) as ExecutorService
        worker.execute { completed.countDown() }
        assertTrue(completed.await(5, TimeUnit.SECONDS))
        if (drainMain) shadowOf(Looper.getMainLooper()).idle()
    }

    private fun prepare(context: Context): HeadCallPermission.Status =
        HeadCallPermission::class.java.getDeclaredMethod("prepareBlocking", Context::class.java)
            .apply { isAccessible = true }.invoke(HeadCallPermission, context) as HeadCallPermission.Status

    private fun restore(context: Context): Boolean =
        HeadCallPermission::class.java.getDeclaredMethod("restoreBlocking", Context::class.java)
            .apply { isAccessible = true }.invoke(HeadCallPermission, context) as Boolean

    private fun contextFor(disk: DiskFixture) = object : ContextWrapper(app) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            if (name == PREFS) disk.prefs else super.getSharedPreferences(name, mode)
    }

    private class DiskFixture(context: Context) {
        private val folder = Files.createTempDirectory(context.cacheDir.toPath(), "head-call-baseline-").toFile()
        private val file = File(folder, "$PREFS.xml")
        val prefs = open(file)
        private val badParent = File(folder, "not-a-directory").apply { writeText("block backup creation") }
        private val backupField = prefs.javaClass.getDeclaredField("mBackupFile").apply { isAccessible = true }
        private val originalBackup = backupField.get(prefs)
        init { check(prefs.edit().putString("unrelated", "keep").commit()) }
        fun failWrites() { backupField.set(prefs, File(badParent, "blocked.xml.bak")) }
        fun recoverWrites() { backupField.set(prefs, originalBackup) }
        fun reopened(): SharedPreferences = open(file)
        private fun open(file: File): SharedPreferences =
            Class.forName("android.app.SharedPreferencesImpl")
                .getDeclaredConstructor(File::class.java, Int::class.javaPrimitiveType)
                .apply { isAccessible = true }.newInstance(file, Context.MODE_PRIVATE) as SharedPreferences
    }
}
