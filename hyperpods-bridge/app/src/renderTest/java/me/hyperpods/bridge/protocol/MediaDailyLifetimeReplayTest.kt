package me.hyperpods.bridge.protocol

import android.app.Application
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.protocol.bluetooth.AACPManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Repeated actual coordinator work; worker queue, clock, wire and route endpoint are controlled. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class MediaDailyLifetimeReplayTest {
    private class Fixture {
        val f = SessionMediaCoordinatorTest.Fixture()
        val tasks = ArrayDeque<Pair<String, () -> Unit>>()
        val routeRequests = linkedSetOf<AudioReturnRouteRequest>()
        var launches = 0
        var routeBegins = 0
        var routeCancels = 0
        var sleeps = 0
        var afterSleep: () -> Unit = {}
        val routes = object : SessionMediaRoutes by f {
            override fun beginAudioReturn(request: AudioReturnRouteRequest) {
                assertTrue("previous route capability must be retired", routeRequests.isEmpty())
                routeBegins++
                routeRequests += request
            }
            override fun cancelAudioReturn(request: AudioReturnRouteRequest) {
                assertTrue("only the live return may own cancellation", routeRequests.remove(request))
                routeCancels++
            }
        }
        val coordinator = SessionMediaCoordinator(f.state, { f.prefs.api }, f, f, routes, f,
            now = { f.clock },
            launch = { name, action -> launches++; tasks += name to action; Thread({}, name) },
            sleep = { f.clock += it; sleeps++; afterSleep() })
        fun remote() {
            f.audioSource = AACPManager.Companion.AudioSource("11:22:33:44:55:66",
                AACPManager.Companion.AudioSourceType.MEDIA)
            coordinator.onAudioSourceReceived(byteArrayOf())
        }
        fun request(): Int = coordinator.returnAudio(f.deviceAddress!!, f.state.controlSessionId,
            f.state.peerAudio.generation)
        fun runOne(): String {
            val (name, action) = tasks.removeFirst()
            action()
            return name
        }
        fun requestWithFreshReply() {
            f.activeRoute = true
            afterSleep = {
                afterSleep = {}
                coordinator.onOwnershipChangeReceived(true)
            }
        }
    }

    @Test fun thirtySuccessfulReturnsConsumeTheirWorkerRouteAndDelayedPresentation() {
        val f = Fixture()
        repeat(30) {
            f.remote()
            assertEquals(AirPodsResult.OK, f.request())
            f.requestWithFreshReply()
            assertEquals("HyperPods-peer-return", f.runOne())
            assertEquals("confirmed", f.f.state.peerAudio.phase)
            assertTrue("confirmation retires the route request", f.routeRequests.isEmpty())
            assertEquals(1, f.tasks.size)
            assertEquals("HyperPods-peer-confirmed", f.runOne())
            assertEquals("idle", f.f.state.peerAudio.phase)
            assertTrue(f.tasks.isEmpty())
            assertTrue(f.routeRequests.isEmpty())
            f.f.clock += 1_000
        }
        assertEquals(60, f.launches)
        assertEquals(30, f.routeBegins)
        assertEquals(30, f.routeCancels)
        assertEquals(0, f.f.playCount)
    }

    @Test fun thirtyTimeoutAndCancelCyclesLeaveNoWorkerOrRouteOwnership() {
        val f = Fixture()
        repeat(30) { cycle ->
            f.remote()
            val beforeCommands = f.f.commands.size
            val beforeSleeps = f.sleeps
            assertEquals(AirPodsResult.OK, f.request())
            if (cycle % 2 == 0) f.coordinator.onPlaybackPaused()
            assertEquals("HyperPods-peer-return", f.runOne())
            assertEquals(if (cycle % 2 == 0) "idle" else "failed", f.f.state.peerAudio.phase)
            assertTrue(f.routeRequests.isEmpty())
            assertTrue("timeout/cancel cannot leave a completion timer", f.tasks.isEmpty())
            if (cycle % 2 == 0) {
                assertEquals(beforeCommands, f.f.commands.size)
                assertEquals(beforeSleeps, f.sleeps)
            } else {
                assertEquals("only the existing four bounded attempts", 4, f.f.commands.size - beforeCommands)
                assertEquals("20 seconds at the existing 500 ms observation rate", 40, f.sleeps - beforeSleeps)
            }
            f.f.clock += 1_000
        }
        assertEquals(30, f.launches)
        assertEquals(30, f.routeBegins)
        assertEquals(30, f.routeCancels)
        assertTrue(f.f.resumedTokens.isEmpty())
        assertEquals(0, f.f.playCount)
    }

    @Test fun previousCompletionTimerCannotRetireANewerReturn() {
        val f = Fixture()
        f.remote()
        assertEquals(AirPodsResult.OK, f.request())
        f.requestWithFreshReply()
        f.runOne()
        assertEquals("confirmed", f.f.state.peerAudio.phase)
        f.f.clock += 1_000
        f.remote()
        assertEquals(AirPodsResult.OK, f.request())
        val currentId = f.f.state.peerAudio.requestId
        val currentRoute = f.routeRequests.single()
        assertEquals("HyperPods-peer-confirmed", f.runOne())
        assertEquals("requesting", f.f.state.peerAudio.phase)
        assertEquals(currentId, f.f.state.peerAudio.requestId)
        assertEquals(setOf(currentRoute), f.routeRequests)
        f.coordinator.onPlaybackPaused()
        f.runOne()
        assertTrue(f.routeRequests.isEmpty())
        assertTrue(f.tasks.isEmpty())
    }
}
