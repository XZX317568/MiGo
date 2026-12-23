package me.hyperpods.bridge.head.comms

import android.app.Application
import android.content.Context
import android.os.Looper
import me.hyperpods.bridge.head.comms.HeadCallTestState.mode
import me.hyperpods.bridge.head.comms.HeadCallTestState.exposePermission
import me.hyperpods.bridge.head.comms.HeadCallTestState.commands
import me.hyperpods.bridge.head.comms.HeadCallTestState.grantEntered
import me.hyperpods.bridge.head.comms.HeadCallTestState.releaseGrant
import me.hyperpods.bridge.head.comms.HeadCallTestState.failNextRead
import me.hyperpods.bridge.head.HeadInteractionCoordinator
import me.hyperpods.bridge.protocol.HeadTrackingState
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/** Actual coordinator/permission work; the AppOp shell and Telecom boundaries are test shadows. */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35], manifest = Config.NONE, application = Application::class,
    shadows = [HeadCallTestRoot::class, HeadCallTestTelecom::class]
)
class HeadCallWorkCoalescingReplayTest {
    private val app get() = RuntimeEnvironment.getApplication()

    companion object {
        private const val PREFS = "head_calls_permission_private"
    }

    @Before fun setup() {
        HeadCallTestState.resetUserScope()
        mode = "default"
        exposePermission = false
        commands.clear()
        grantEntered = null
        releaseGrant = null
        failNextRead = false
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        settings(enabled = true)
    }

    @Test fun repeatedVisibleSetupDoesNotQueueRepeatedRootGrantsAheadOfRecovery() {
        val coordinator = HeadInteractionCoordinator(app, { HeadTrackingState() }, { _, _ -> false }, {})
        grantEntered = CountDownLatch(1)
        releaseGrant = CountDownLatch(1)
        try {
            coordinator.prepare()
            assertTrue(grantEntered!!.await(5, TimeUnit.SECONDS))
            // Both App and native setup buttons call this same service-owned coordinator.
            repeat(3) { coordinator.prepare() }
            settings(enabled = false)
            coordinator.settingsChanged(userInitiated = true)
            assertTrue(HeadCallPermission.isRestoring)
            releaseGrant!!.countDown()
            awaitWorker()
            assertFalse(HeadCallPermission.isRestoring)
            assertFalse(HeadCallPermission.hasPendingRestore(app))
            assertEquals("default", mode)
            assertEquals("one active setup, regardless of repeated setup clicks", 1, grants())
            assertEquals("recovery follows that one grant without duplicate setup work", listOf("allow", "default"),
                commands.filter { " appops set " in it }.map { it.substringAfterLast(' ') })
            val pending = HeadInteractionCoordinator::class.java.getDeclaredField("callPreparations")
                .apply { isAccessible = true }.getInt(coordinator)
            assertEquals("each joined caller still receives its completion", 0, pending)
        } finally {
            releaseGrant?.countDown()
            awaitWorker()
            coordinator.close()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun joinedPreparationDeliversEveryCallbackAndAllowsAnExplicitRetry() {
        grantEntered = CountDownLatch(1)
        releaseGrant = CountDownLatch(1)
        val completions = mutableListOf<Int>()
        try {
            HeadCallPermission.prepare(app) { completions += 0 }
            assertTrue(grantEntered!!.await(5, TimeUnit.SECONDS))
            (1..3).forEach { index -> HeadCallPermission.prepare(app) { completions += index } }
            releaseGrant!!.countDown()
            awaitWorker()
            assertEquals(listOf(0, 1, 2, 3), completions)
            assertEquals("in-flight retry requests share the actual work", 1, grants())
            HeadCallPermission.prepare(app) { completions += 4 }
            awaitWorker()
            assertEquals(listOf(0, 1, 2, 3, 4), completions)
            assertEquals("a click after completion performs a new check", 2, grants())
        } finally {
            releaseGrant?.countDown()
            awaitWorker()
        }
    }

    @Test fun preparationAfterQueuedRecoveryDoesNotJoinTheOlderGrant() {
        settings(enabled = false)
        grantEntered = CountDownLatch(1)
        releaseGrant = CountDownLatch(1)
        val completions = mutableListOf<String>()
        try {
            HeadCallPermission.prepare(app) { completions += "before" }
            assertTrue(grantEntered!!.await(5, TimeUnit.SECONDS))
            HeadCallPermission.restore(app) { restored ->
                assertTrue(restored)
                completions += "restore"
            }
            HeadCallPermission.prepare(app) { completions += "after" }
            releaseGrant!!.countDown()
            awaitWorker()
            assertEquals(listOf("before", "restore", "after"), completions)
            assertEquals(listOf("allow", "default", "allow"),
                commands.filter { " appops set " in it }.map { it.substringAfterLast(' ') })
            assertEquals("default", app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString("original_mode", null))
            assertTrue("the later explicit grant keeps its own recovery record", HeadCallPermission.hasPendingRestore(app))
            assertFalse(HeadCallPermission.isRestoring)
        } finally {
            releaseGrant?.countDown()
            awaitWorker()
        }
    }

    @Test fun exceptionalPreparationFinishesJoinedCallersAndDoesNotBlockRetry() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        worker().execute {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        failNextRead = true
        val results = mutableListOf<HeadCallPermission.Status>()
        try {
            repeat(2) { HeadCallPermission.prepare(app) { results += it } }
            release.countDown()
            awaitWorker()
            assertEquals("unexpected worker failure still completes every waiting caller", 2, results.size)
            assertTrue(results.all { !it.permissionGranted && it.reason.contains("重试") })
            HeadCallPermission.prepare(app) { results += it }
            awaitWorker()
            assertEquals(3, results.size)
            assertEquals(1, grants())
        } finally {
            release.countDown()
            awaitWorker()
        }
    }

    private fun settings(enabled: Boolean) {
        app.getSharedPreferences("head_gestures", Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", enabled).putBoolean("calls", true).commit()
    }

    private fun grants() = commands.count { it.endsWith("MANAGE_ONGOING_CALLS allow") }

    private fun worker() = HeadCallPermission::class.java.getDeclaredField("worker")
        .apply { isAccessible = true }.get(null) as ExecutorService

    private fun awaitWorker() {
        val completed = CountDownLatch(1)
        worker().execute { completed.countDown() }
        assertTrue(completed.await(5, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
    }
}
