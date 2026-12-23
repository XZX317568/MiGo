package me.hyperpods.bridge.ui

import android.app.Application
import me.hyperpods.bridge.IAirPodsControl
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Real bus reads and invalidations; the service boundary controls only reply order. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class ConnectionReadOrderingReplayTest {
    private val now = AtomicLong(1_000L)
    private val originalClock = HpControlBus.monotonicMs
    private val reads = mutableListOf<PendingRead>()

    private class PendingRead {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val result = AtomicReference<Boolean?>()
        val failure = AtomicReference<Throwable?>()
        lateinit var thread: Thread
    }

    private class Control(@Volatile var connected: Boolean) : IAirPodsControl.Default() {
        val blocked = ConcurrentHashMap<String, PendingRead>()
        val queries = AtomicInteger()
        val writes = AtomicInteger()
        override fun isConnected(): Boolean {
            queries.incrementAndGet()
            val captured = connected
            blocked.remove(Thread.currentThread().name)?.let {
                it.entered.countDown()
                check(it.release.await(5, TimeUnit.SECONDS)) { "query was not released" }
            }
            return captured
        }
        override fun getConnectedDeviceAddress() = "AA:BB:CC:DD:EE:01"
        override fun getModelNumber() = "A3049"
        override fun getNoiseMode() = 3
        override fun getStatusMessage() = ""
        override fun setToggle(id: String, value: Boolean): Int { writes.incrementAndGet(); return 0 }
    }

    @Before fun setup() { HpControlBus.monotonicMs = { now.get() } }

    @After fun cleanup() {
        reads.forEach { it.release.countDown() }
        reads.forEach { it.thread.join(5_000); assertFalse("read must finish", it.thread.isAlive) }
        HpControlBus.attach(null)
        HpControlBus.monotonicMs = originalClock
    }

    private fun begin(control: Control): PendingRead {
        val pending = PendingRead()
        val name = "connection-replay-${reads.size}"
        control.blocked[name] = pending
        pending.thread = Thread({
            try { pending.result.set(HpControlBus.isConnected) }
            catch (failure: Throwable) { pending.failure.set(failure) }
        }, name)
        reads += pending
        pending.thread.start()
        assertTrue("worker must enter the service read", pending.entered.await(5, TimeUnit.SECONDS))
        return pending
    }

    private fun finish(pending: PendingRead): Boolean {
        pending.release.countDown()
        pending.thread.join(5_000)
        assertFalse("read must finish without holding the bus lock", pending.thread.isAlive)
        assertNull("worker failed", pending.failure.get())
        return requireNotNull(pending.result.get())
    }

    @Test fun oldConnectedReplyCannotReconnectAReplacedDisconnectedBinding() {
        val old = Control(true)
        HpControlBus.attach(old)
        val pending = begin(old)
        val replacement = Control(false)
        HpControlBus.attach(replacement)
        assertFalse(HpControlBus.isConnected)
        val afterReplacement = replacement.queries.get()
        val late = finish(pending)
        println("CONNECTION_REBIND late=$late current=${HpControlBus.isConnected}")
        assertFalse("old reply must use the replacement's accepted state", late)
        assertFalse(HpControlBus.isConnected)
        assertEquals("valid replacement cache is reused", afterReplacement, replacement.queries.get())
    }

    @Test fun oldDisconnectedReplyCannotDisableAReplacedConnectedBinding() {
        val old = Control(false)
        HpControlBus.attach(old)
        val pending = begin(old)
        HpControlBus.attach(Control(true))
        assertTrue(HpControlBus.isConnected)
        assertTrue("old reply must not erase current connectivity", finish(pending))
        assertTrue(HpControlBus.isConnected)
    }

    @Test fun aLaterCompletedReadWinsOnTheSameBindingInBothDirections() {
        for (before in listOf(false, true)) {
            val control = Control(before)
            HpControlBus.attach(control)
            val pending = begin(control)
            control.connected = !before
            assertEquals(!before, HpControlBus.isConnected)
            assertEquals("completion order cannot restore the older reading", !before, finish(pending))
            assertEquals(!before, HpControlBus.isConnected)
        }
    }

    @Test fun aStateEventRetiresAnInFlightReadWithoutCachingItsOldValue() {
        val control = Control(true)
        HpControlBus.attach(control)
        val pending = begin(control)
        control.connected = false
        HpControlBus.invalidateConnectionRead()
        assertFalse("an invalidated reply has no current connection evidence", finish(pending))
        val before = control.queries.get()
        assertFalse(HpControlBus.isConnected)
        assertEquals("the next read must obtain current evidence", before + 1, control.queries.get())
    }

    @Test fun explicitSessionInvalidationAlsoRetiresConnectionReads() {
        val control = Control(true)
        HpControlBus.attach(control)
        val pending = begin(control)
        control.connected = false
        HpControlBus.invalidateSession()
        assertFalse(finish(pending))
        assertFalse(HpControlBus.isConnected)
    }

    @Test fun anExpiredNewerValueDoesNotAllowAnOlderReplyToBecomeCurrentAgain() {
        val control = Control(true)
        HpControlBus.attach(control)
        val pending = begin(control)
        control.connected = false
        assertFalse(HpControlBus.isConnected)
        now.addAndGet(ConnectedReadCache.TTL_MS)
        assertFalse("expiry cannot restore a retired reply", finish(pending))
        val before = control.queries.get()
        assertFalse(HpControlBus.isConnected)
        assertEquals(before + 1, control.queries.get())
    }

    @Test fun aPendingNewerReadDoesNotHideACompletedObservation() {
        val control = Control(true)
        HpControlBus.attach(control)
        val earlier = begin(control)
        control.connected = false
        val later = begin(control)
        assertTrue("a pending read supplies no replacement evidence", finish(earlier))
        assertTrue(HpControlBus.isConnected)
        assertFalse(finish(later))
        assertFalse(HpControlBus.isConnected)
    }

    @Test fun commandsKeepTheirLiveConnectionCheckWhenTheDisplayCacheDisagrees() {
        val control = Control(true)
        HpControlBus.attach(control)
        assertTrue(HpControlBus.isConnected)
        control.connected = false
        assertEquals(-1, HpControlBus.write { it.setToggle("allow_off", true) })
        assertEquals(0, control.writes.get())
        HpControlBus.invalidateConnectionRead()
        assertFalse(HpControlBus.isConnected)
        control.connected = true
        assertEquals(0, HpControlBus.write { it.setToggle("allow_off", true) })
        assertEquals(1, control.writes.get())
    }
}
