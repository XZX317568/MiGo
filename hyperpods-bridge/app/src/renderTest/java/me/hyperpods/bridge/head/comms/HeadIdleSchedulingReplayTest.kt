package me.hyperpods.bridge.head.comms

import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Looper
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.backend.AirPodsBackend
import me.hyperpods.bridge.head.HeadInteractionCoordinator
import me.hyperpods.bridge.protocol.HeadTrackingState
import me.hyperpods.bridge.service.AirPodsControlService
import me.hyperpods.bridge.service.BackendLifecycleGate
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers
import java.lang.reflect.Proxy
import java.time.Duration

/** Advances the coordinator's real Handler; no repeated broadcasts or direct tick calls. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    shadows = [HeadCallTestRoot::class, HeadCallTestTelecom::class])
@LooperMode(LooperMode.Mode.PAUSED)
class HeadIdleSchedulingReplayTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val looper get() = shadowOf(Looper.getMainLooper())

    @Before fun reset() {
        HeadCallTestState.resetUserScope()
        HeadCallTestState.mode = "default"
        HeadCallTestState.exposePermission = true
        HeadCallTestState.commands.clear()
        HeadCallTestState.grantEntered = null
        HeadCallTestState.releaseGrant = null
        HeadCallTestState.failNextRead = false
        app.getSharedPreferences("head_calls_permission_private", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("head_gestures", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test fun disabledIdleCoordinatorDoesNotKeepReadingAndPublishingWithoutAnEvent() {
        checkIdle(enabled = false)
    }

    @Test fun enabledButIdleCoordinatorDoesNotKeepReadingAndPublishingWithoutAnEvent() {
        checkIdle(enabled = true)
    }

    private fun checkIdle(enabled: Boolean) {
        app.getSharedPreferences("head_gestures", Context.MODE_PRIVATE).edit().putBoolean("enabled", enabled).commit()
        Fixture().use { fixture ->
            looper.idle()
            val reads = fixture.stateReads
            val publications = fixture.published.size
            looper.idleFor(Duration.ofSeconds(5))
            assertEquals("idle time must not create another state/permission/adapter refresh", reads, fixture.stateReads)
            assertEquals(publications, fixture.published.size)
            assertTrue("ordinary observation must never grant or restore AppOps", HeadCallTestState.commands.isEmpty())
        }
    }

    @Test fun activeTrialKeepsItsOriginalDeadlineThenRetiresTheTimer() {
        Fixture(ready = true).use { fixture ->
            fixture.coordinator.trial(10, "first", true)
            assertTrue(fixture.published.last().getBoolean("trial"))
            looper.idleFor(Duration.ofSeconds(29))
            assertTrue("periodic validation must not end the trial early", fixture.published.last().getBoolean("trial"))
            fixture.coordinator.onBackendState()
            looper.idleFor(Duration.ofMillis(1500))
            assertFalse("an unrelated state refresh must not extend the original deadline",
                fixture.published.last().getBoolean("trial"))
            assertEquals(listOf(true, false), fixture.tracking)
            val reads = fixture.stateReads
            looper.idleFor(Duration.ofSeconds(5))
            assertEquals("expired trial leaves no periodic work", reads, fixture.stateReads)
        }
    }

    @Test fun cancellationRetiresChecksAndANewExplicitTrialCanStillStart() {
        Fixture(ready = true).use { fixture ->
            fixture.coordinator.trial(10, "first", true)
            looper.idleFor(Duration.ofMillis(700))
            fixture.coordinator.trial(10, "first", false)
            val reads = fixture.stateReads
            looper.idleFor(Duration.ofSeconds(2))
            assertEquals("cancel must remove the old timer", reads, fixture.stateReads)
            fixture.coordinator.trial(10, "second", true)
            assertTrue(fixture.published.last().getBoolean("trial"))
            looper.idleFor(Duration.ofSeconds(31))
            assertFalse(fixture.published.last().getBoolean("trial"))
            assertEquals(listOf(true, false, true, false), fixture.tracking)
        }
    }

    @Test fun realHeadStateReadsRequestOneCurrentRefreshWithoutStartingAnIdleLoop() {
        val service = Robolectric.buildService(AirPodsControlService::class.java).get()
        val backend = Proxy.newProxyInstance(AirPodsBackend::class.java.classLoader,
            arrayOf(AirPodsBackend::class.java)) { _, method, _ ->
            when (method.returnType) {
                java.lang.Boolean.TYPE -> false
                java.lang.Integer.TYPE -> 0
                java.lang.Long.TYPE -> 0L
                String::class.java -> ""
                else -> null
            }
        } as AirPodsBackend
        val gate = BackendLifecycleGate(create = { backend }, start = {}, stop = {})
        gate.acquire().close()
        ReflectionHelpers.setField(service, "backendHolder", gate)
        val api: IAirPodsControl = ReflectionHelpers.getField(service, "binder")
        Fixture(publish = { ReflectionHelpers.setField(service, "headState", Bundle(it)) }).use { fixture ->
            ReflectionHelpers.setField(service, "headCoordinator", fixture.coordinator)
            looper.idle()
            assertTrue(api.headGestureState.getString("call_status").orEmpty().contains("尚未就绪"))
            looper.idle()
            HeadCallTestState.mode = "allow"
            val before = fixture.published.size
            repeat(5) { api.headGestureState }
            looper.idle()
            assertEquals("coincident visible readers share one posted refresh", before + 1, fixture.published.size)
            assertEquals(HeadCallPermission.status(app).reason, api.headGestureState.getString("call_status"))
            looper.idle()
            val reads = fixture.stateReads
            looper.idleFor(Duration.ofSeconds(5))
            assertEquals("a page read must not leave autonomous polling behind", reads, fixture.stateReads)
        }
        gate.close()
    }

    @Test fun ringingCallReplayedDuringConstructionOwnsAndRetiresItsTimer() {
        app.getSharedPreferences("head_gestures", Context.MODE_PRIVATE).edit().putBoolean("enabled", true).commit()
        val incoming = object : HeadInteractionTarget {
            override val id = "idle-replay-ringing-call"
            override val packageName = app.packageName
            override val sourceLabel = "电话"
            override val title = ""
            override val body = ""
            override val kind = HeadTargetKind.CALL
            override val canReply = false
            override val requiresUnlock = false
            override fun isValid() = true
            override fun perform(action: HeadTargetAction, text: String?, callback: (HeadActionOutcome) -> Unit) {
                fail("idle replay must not answer or reject a call")
            }
        }
        HeadCommunicationHub.offer(incoming)
        try {
            Fixture(ready = true).use { fixture ->
                assertTrue("the real Hub may replay a ringing call from inside subscribe", fixture.tracking.contains(true))
                val before = fixture.stateReads
                looper.idleFor(Duration.ofMillis(700))
                assertTrue("that active interaction still needs its watchdog", fixture.stateReads > before)
                HeadCommunicationHub.remove(incoming.id)
                val retired = fixture.stateReads
                looper.idleFor(Duration.ofSeconds(2))
                assertEquals("removing the replayed call retires its watchdog", retired, fixture.stateReads)
                assertFalse(fixture.tracking.last())
            }
        } finally {
            HeadCommunicationHub.remove(incoming.id)
        }
    }

    private inner class Fixture(
        ready: Boolean = false,
        publish: (Bundle) -> Unit = {}
    ) : AutoCloseable {
        var stateReads = 0
        val published = mutableListOf<Bundle>()
        val tracking = mutableListOf<Boolean>()
        val current = if (ready) HeadTrackingState(
            address = "10:20:30:40:50:60", sessionId = 1, ready = true,
            worn = true, localAudio = true, support = true, wearGeneration = 1
        ) else HeadTrackingState()
        val coordinator = HeadInteractionCoordinator(app,
            { stateReads++; current },
            { _, enabled -> tracking += enabled; true },
            { published += Bundle(it); publish(it) })

        override fun close() {
            coordinator.close()
            looper.idle()
        }
    }
}
