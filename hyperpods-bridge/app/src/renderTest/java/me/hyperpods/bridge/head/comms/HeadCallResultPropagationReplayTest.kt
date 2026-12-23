package me.hyperpods.bridge.head.comms

import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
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

/** Actual setup callbacks and coordinator output; shell/Telecom use the shared boundary shadows. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    shadows = [HeadCallTestRoot::class, HeadCallTestTelecom::class])
class HeadCallResultPropagationReplayTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Before fun reset() {
        HeadCallTestState.resetUserScope()
        HeadCallTestState.mode = "default"
        HeadCallTestState.exposePermission = false
        HeadCallTestState.commands.clear()
        HeadCallTestState.grantEntered = null
        HeadCallTestState.releaseGrant = null
        HeadCallTestState.failNextRead = false
        app.getSharedPreferences("head_calls_permission_private", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("head_gestures", Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", true).putBoolean("calls", true).commit()
    }

    @Test fun delayedTelecomReadinessReplacesTheCompletedSetupFailureWithoutAnotherRootRequest() {
        val published = mutableListOf<Bundle>()
        val coordinator = coordinator(published)
        try {
            coordinator.prepare()
            awaitWorker()
            assertTrue(published.last().getString("call_status").orEmpty().contains("Root"))
            assertEquals("allow", HeadCallTestState.mode)
            val commands = HeadCallTestState.commands.toList()
            HeadCallTestState.exposePermission = true
            coordinator.onBackendState()
            assertEquals("current permission readiness must replace the earlier unconfirmed result",
                HeadCallPermission.status(app).reason, published.last().getString("call_status"))
            assertEquals("observing the current result must not request Root again", commands, HeadCallTestState.commands)
            assertTrue("the successful grant still retains its recovery record", HeadCallPermission.hasPendingRestore(app))
            HeadCallTestState.exposePermission = false
            coordinator.onBackendState()
            assertEquals("later permission loss must use its current reason, not resurrect old setup failure",
                HeadCallPermission.status(app).reason, published.last().getString("call_status"))
        } finally { coordinator.close(); idle() }
    }

    @Test fun externalPermissionRecoveryReplacesAnEarlierCheckFailureOnTheLiveCoordinator() {
        val published = mutableListOf<Bundle>()
        val coordinator = coordinator(published)
        try {
            HeadCallTestState.failNextRead = true
            coordinator.prepare()
            awaitWorker()
            assertTrue(published.last().getString("call_status").orEmpty().contains("重试"))
            assertFalse(HeadCallPermission.hasPendingRestore(app))
            val commands = HeadCallTestState.commands.toList()
            HeadCallTestState.mode = "allow"
            HeadCallTestState.exposePermission = true
            coordinator.onBackendState()
            assertEquals(HeadCallPermission.status(app).reason, published.last().getString("call_status"))
            assertEquals(commands, HeadCallTestState.commands)
            assertFalse("an external grant must not invent a HyperPods restoration claim", HeadCallPermission.hasPendingRestore(app))
        } finally { coordinator.close(); idle() }
    }

    private fun coordinator(published: MutableList<Bundle>) =
        HeadInteractionCoordinator(app, { HeadTrackingState() }, { _, _ -> false }, { published += Bundle(it) })

    private fun awaitWorker() {
        val complete = CountDownLatch(1)
        val worker = HeadCallPermission::class.java.getDeclaredField("worker")
            .apply { isAccessible = true }.get(null) as ExecutorService
        worker.execute { complete.countDown() }
        assertTrue(complete.await(5, TimeUnit.SECONDS))
        idle()
    }
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
}
