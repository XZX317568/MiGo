package me.hyperpods.bridge.ui

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Real Handler queue and bus fan-out; observations stay synchronous while painting is merged. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class NotificationQueueReplayTest {
    private val control = Control()
    private val clients = mutableListOf<HpControlBus.Client>()
    private val rendered = mutableListOf<Int>()
    private val main get() = shadowOf(Looper.getMainLooper())

    private class Control : IAirPodsControl.Default() {
        @Volatile var value = 0
        @Volatile var allowOff = true
        val captures = AtomicInteger()
        override fun isConnected() = true
        override fun getConnectedDeviceAddress() = ADDRESS
        override fun getNoiseMode() = 3
        override fun getStatusMessage() = ""
        override fun getUiSnapshot(): android.os.Bundle {
            captures.incrementAndGet()
            return ControlUiSnapshotCodec.encode(ControlUiSnapshot(1, SystemClock.elapsedRealtime(), ADDRESS,
                true, 0, textValues = mapOf("model_number" to "A3049",
                    "setting_allow_off_state" to "confirmed", "setting_allow_off_confirmed" to allowOff.toString(),
                    "mode_operation_phase" to "idle", "mode_operation_revision" to "0",
                    "mode_operation_session" to "1", "mode_operation_address" to ADDRESS),
                intValues = mapOf("paint" to value, "noise_mode" to 3)))
        }
    }

    @Before fun setup() {
        HpControlBus.attach(control)
        main.idle()
        control.captures.set(0)
        client {
            assertSame("all rendering runs on the main thread", Looper.getMainLooper().thread, Thread.currentThread())
            rendered += requireNotNull(HpControlBus.presentationSnapshot()).intValues.getValue("paint")
        }
    }

    @After fun cleanup() {
        clients.forEach(HpControlBus::unregister)
        HpControlBus.attach(null)
        main.idleFor(Duration.ofSeconds(1))
    }

    private fun client(block: () -> Unit): HpControlBus.Client =
        object : HpControlBus.Client { override fun onHpStateChanged() = block() }.also {
            clients += it
            HpControlBus.register(it)
        }

    private fun worker(block: () -> Unit) {
        val failure = AtomicReference<Throwable?>()
        val thread = Thread({ try { block() } catch (error: Throwable) { failure.set(error) } }, "notification-replay")
        thread.start()
        thread.join(5_000)
        assertFalse("worker must not wait for UI delivery", thread.isAlive)
        failure.get()?.let { throw AssertionError("worker failed", it) }
    }

    @Test fun overdueDelayedRequestsStillOwnOnlyOnePendingPaint() {
        repeat(24) {
            control.value = it + 1
            HpControlBus.notifyChangedSoon()
            ShadowSystemClock.advanceBy(Duration.ofMillis(NotifyCoalescer.WINDOW_MS))
        }
        assertTrue("the paused UI has not rendered", rendered.isEmpty())
        assertEquals("observations remain synchronous", 24, control.captures.get())
        main.idle()
        println("NOTIFY_OVERDUE events=24 paints=${rendered.size} values=$rendered")
        assertEquals(listOf(24), rendered)
        main.idleFor(Duration.ofMillis(NotifyCoalescer.WINDOW_MS))
        assertEquals(listOf(24), rendered)
    }

    @Test fun aWorkerBurstQueuesOnePaintOfItsLatestObservedState() {
        worker {
            repeat(24) { control.value = it + 1; HpControlBus.notifyChanged() }
        }
        assertTrue(rendered.isEmpty())
        assertEquals(24, control.captures.get())
        main.idle()
        println("NOTIFY_WORKER events=24 paints=${rendered.size} values=$rendered")
        assertEquals(listOf(24), rendered)
    }

    @Test fun mainThreadRefreshSupersedesAnAlreadyQueuedWorkerPaint() {
        worker { control.value = 1; HpControlBus.notifyChanged() }
        control.value = 2
        HpControlBus.notifyChanged()
        assertEquals(listOf(2), rendered)
        main.idleFor(Duration.ofMillis(2 * NotifyCoalescer.WINDOW_MS))
        assertEquals("the already painted observation needs no second delivery", listOf(2), rendered)
    }

    @Test fun delayedRequestsCannotAddAPaintBehindAnAlreadyQueuedImmediateOne() {
        worker { HpControlBus.notifyChanged() }
        control.value = 1
        HpControlBus.notifyChangedSoon()
        main.idle()
        assertEquals(listOf(1), rendered)
        main.idleFor(Duration.ofMillis(2 * NotifyCoalescer.WINDOW_MS))
        assertEquals(listOf(1), rendered)
    }

    @Test fun aWorkerImmediateRefreshPromotesThePendingDelayedPaint() {
        HpControlBus.notifyChangedSoon()
        worker { control.value = 1; HpControlBus.notifyChanged() }
        assertTrue(rendered.isEmpty())
        main.idle()
        assertEquals("immediate update must not wait for the delayed deadline", listOf(1), rendered)
        main.idleFor(Duration.ofMillis(2 * NotifyCoalescer.WINDOW_MS))
        assertEquals(listOf(1), rendered)
    }

    @Test fun aNormalBurstKeepsTheFirstDeadlineAndUpdatesFeedbackSynchronously() {
        HpControlBus.notifyChangedSoon()
        assertEquals(true, HpControlBus.allowOffOrNull())
        main.idleFor(Duration.ofMillis(NotifyCoalescer.WINDOW_MS - 1))
        control.value = 1
        control.allowOff = false
        HpControlBus.notifyChangedSoon()
        assertEquals("feedback must be current before any queued paint", false, HpControlBus.allowOffOrNull())
        assertTrue(rendered.isEmpty())
        main.idleFor(Duration.ofMillis(1))
        assertEquals(listOf(1), rendered)
        assertEquals(2, control.captures.get())
    }

    @Test fun aNotificationDuringPaintingGetsItsOwnNextDelivery() {
        var requested = false
        val second = mutableListOf<Int>()
        client {
            if (!requested) {
                requested = true
                control.value = 2
                HpControlBus.notifyChangedSoon()
            }
        }
        client { second += requireNotNull(HpControlBus.presentationSnapshot()).intValues.getValue("paint") }
        control.value = 1
        HpControlBus.notifyChangedSoon()
        main.idleFor(Duration.ofMillis(NotifyCoalescer.WINDOW_MS))
        assertEquals(listOf(1), rendered)
        assertEquals("the active paint retains its own observation", listOf(1), second)
        main.idleFor(Duration.ofMillis(NotifyCoalescer.WINDOW_MS))
        assertEquals(listOf(1, 2), rendered)
        assertEquals(listOf(1, 2), second)
    }

    @Test fun concurrentWorkerNotificationsShareOneMainThreadDelivery() {
        val ready = CountDownLatch(8)
        val start = CountDownLatch(1)
        val errors = AtomicReference<Throwable?>()
        val threads = List(8) { index -> Thread({
            try {
                ready.countDown()
                check(start.await(5, TimeUnit.SECONDS))
                HpControlBus.notifyChanged()
            } catch (error: Throwable) { errors.compareAndSet(null, error) }
        }, "notification-concurrent-$index") }
        threads.forEach(Thread::start)
        try { assertTrue(ready.await(5, TimeUnit.SECONDS)) }
        finally { start.countDown(); threads.forEach { it.join(5_000) } }
        assertTrue(threads.none { it.isAlive })
        errors.get()?.let { throw AssertionError("concurrent worker failed", it) }
        assertTrue(rendered.isEmpty())
        main.idle()
        assertEquals(listOf(0), rendered)
    }

    @Test fun unregisterAndFailingClientDoNotLoseTheOtherClientsDelivery() {
        var retired = 0
        val old = client { retired++ }
        client { error("broken view") }
        var valid = 0
        client { valid++ }
        HpControlBus.notifyChangedSoon()
        HpControlBus.unregister(old)
        main.idleFor(Duration.ofMillis(NotifyCoalescer.WINDOW_MS))
        assertEquals(0, retired)
        assertEquals(1, valid)
        assertEquals(listOf(0), rendered)
    }

    companion object { private const val ADDRESS = "AA:BB:CC:DD:EE:01" }
}
