package me.hyperpods.bridge.ui

import android.app.Application
import android.os.Bundle
import android.os.Looper
import me.hyperpods.bridge.IAirPodsControl
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration

/** Real session and main queue; replace only the service's state and command boundary. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class HeadGestureRefreshReplayTest {
    private val sessions = mutableListOf<HeadGestureUiSession>()
    private class Control : IAirPodsControl.Default() {
        val state = Bundle().apply {
            putBoolean("enabled", false); putBoolean("calls", true); putBoolean("notifications", true)
            putBoolean("reversed", false); putInt("lock_mode", 0); putStringArrayList("apps", arrayListOf())
        }
        var reads = 0
        var unavailable = false
        var rejectWrite = false
        override fun getHeadGestureState(): Bundle {
            reads++
            if (unavailable) throw android.os.DeadObjectException()
            return Bundle(state)
        }
        override fun configureHeadGestures(patch: Bundle?): Int {
            if (rejectWrite) return -4
            state.putAll(requireNotNull(patch))
            return 0
        }
    }

    @After fun cleanup() { sessions.forEach { it.stop() } }

    private fun session(control: Control, changed: (Bundle?) -> Unit = {},
                        failed: (Int?) -> Unit = { fail("unexpected failure: $it") }) =
        HeadGestureUiSession({ control }, changed, failed).also { sessions += it }

    private fun idle(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    @Test fun aFreshExplicitReadMovesOnlyTheNextPeriodicDeadline() {
        val control = Control()
        val session = session(control)
        session.start()
        idle(900)
        session.refresh()
        assertEquals("explicit refresh remains synchronous", 2, control.reads)
        idle(100)
        assertEquals("the old polling deadline must not reread fresh state", 2, control.reads)
        idle(899)
        assertEquals(2, control.reads)
        idle(1)
        assertEquals("polling resumes one second after the latest observation", 3, control.reads)
        idle(1_000)
        assertEquals(4, control.reads)
    }

    @Test fun frequentExplicitUpdatesKeepEveryObservationWithoutAdditionalTimerReads() {
        val control = Control()
        val observed = mutableListOf<Int>()
        val session = session(control, { observed += requireNotNull(it).getInt("revision") })
        session.start()
        repeat(60) {
            idle(500)
            control.state.putInt("revision", it + 1)
            session.refresh()
            assertEquals("each event is immediately visible", it + 1, observed.last())
        }
        println("HEAD_REFRESH events=60 elapsedMs=30000 reads=${control.reads} renders=${observed.size}")
        assertEquals("one initial observation plus all sixty events", (0..60).toList(), observed)
        assertEquals(61, control.reads)
        idle(1_000)
        assertEquals("periodic fallback returns when events stop", 62, control.reads)
    }

    @Test fun stopPreventsBackgroundReadsAndResumeImmediatelyReadsCurrentState() {
        val control = Control()
        var visible = true
        val session = session(control, { visible = requireNotNull(it).getBoolean("calls") })
        session.start()
        session.stop()
        control.state.putBoolean("calls", false)
        idle(10_000)
        assertEquals(1, control.reads)
        session.start()
        assertEquals(2, control.reads)
        assertFalse(visible)
        session.start()
        idle(1_000)
        assertEquals("duplicate starts do not add pollers", 3, control.reads)
    }

    @Test fun unavailableOrIncompleteStateStillRetriesAndRecoversOnTheNextPoll() {
        val control = Control().apply { unavailable = true }
        val observed = mutableListOf<Bundle?>()
        val session = session(control, observed::add)
        session.start()
        assertNull(observed.last())
        idle(1_000)
        assertEquals(2, control.reads)
        control.unavailable = false
        control.state.remove("apps")
        session.refresh()
        assertNull(observed.last())
        control.state.putStringArrayList("apps", arrayListOf("com.example.current"))
        idle(1_000)
        assertEquals(listOf("com.example.current"), observed.last()!!.getStringArrayList("apps"))
        assertEquals(4, control.reads)
    }

    @Test fun unchangedExplicitRefreshAndRejectedWritesStillRenderSynchronousReadback() {
        val control = Control()
        val observed = mutableListOf<Boolean>()
        val failures = mutableListOf<Int?>()
        val session = session(control, { observed += requireNotNull(it).getBoolean("calls") }, failures::add)
        session.start()
        session.refresh()
        assertEquals(listOf(true, true), observed)
        control.rejectWrite = true
        assertFalse(session.toggle("calls", false))
        assertEquals(listOf(-4), failures)
        assertEquals(listOf(true, true, true), observed)
        control.rejectWrite = false
        assertTrue(session.toggle("calls", false))
        assertEquals(listOf(true, true, true, false), observed)
        assertEquals(4, control.reads)
    }

    @Test fun restartingDuringDeliveryCannotCreateTwoPeriodicLoops() {
        val control = Control()
        var rendered = 0
        lateinit var session: HeadGestureUiSession
        session = session(control, {
            rendered++
            if (rendered == 2) { session.stop(); session.start() }
        })
        session.start()
        idle(1_000)
        assertEquals("initial, first tick and synchronous restart", 3, control.reads)
        idle(1_000)
        assertEquals("the old tick cannot add another polling loop", 4, control.reads)
        idle(1_000)
        assertEquals(5, control.reads)
    }
}
