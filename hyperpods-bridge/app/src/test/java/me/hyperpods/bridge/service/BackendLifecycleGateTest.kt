package me.hyperpods.bridge.service

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test

class BackendLifecycleGateTest {
    private class Owner
    private fun rejected(action: () -> Unit) {
        try {
            action()
            fail("a closed service accepted new work")
        } catch (_: IllegalStateException) {}
    }

    @Test fun passiveAccessAndClosingAnUnusedGateDoNotInitialize() {
        var creates = 0
        var stops = 0
        val gate = BackendLifecycleGate({ creates++; Owner() }, {}, { stops++ })
        assertNull(gate.acquireExisting())
        assertFalse(gate.isInitialized())
        gate.close()
        gate.close()
        rejected { gate.acquire() }
        assertNull(gate.tryAcquire())
        assertNull(gate.acquireExisting())
        assertEquals(0, creates)
        assertEquals(0, stops)
    }

    @Test fun oneBackendIsSharedAndClosedExactlyOnce() {
        var creates = 0
        var starts = 0
        var stops = 0
        val gate = BackendLifecycleGate({ creates++; Owner() }, { starts++ }, { stops++ })
        val first = gate.acquire()
        val second = gate.acquireExisting()!!
        assertSame(first.backend, second.backend)
        assertTrue(gate.isInitialized())
        first.close()
        first.close()
        assertEquals(0, stops)
        second.close()
        gate.close()
        gate.close()
        assertEquals(1, creates)
        assertEquals(1, starts)
        assertEquals(1, stops)
        assertFalse(gate.isInitialized())
    }

    @Test fun destroyDoesNotWaitForAnEnteredBackendCall() {
        var stops = 0
        val gate = BackendLifecycleGate({ Owner() }, {}, { stops++ })
        val first = gate.acquire()
        val second = gate.acquire()
        gate.close()
        rejected { gate.acquire() }
        assertEquals(0, stops)
        first.close()
        assertEquals(0, stops)
        second.close()
        assertEquals(1, stops)
    }

    @Test fun firstInitializationCrossingDestroyIsStillStopped() {
        val starting = CountDownLatch(1)
        val continueStart = CountDownLatch(1)
        val stops = AtomicInteger()
        val error = AtomicReference<Throwable?>()
        val gate = BackendLifecycleGate({ Owner() }, {
            starting.countDown()
            check(continueStart.await(2, TimeUnit.SECONDS))
        }, { stops.incrementAndGet() })
        val worker = Thread {
            try { gate.acquire().close() } catch (failure: Throwable) { error.set(failure) }
        }
        worker.start()
        assertTrue(starting.await(2, TimeUnit.SECONDS))
        assertFalse(gate.isInitialized())
        gate.close() // Must not wait for continueStart or the holder's initialization lock.
        assertEquals(0, stops.get())
        continueStart.countDown()
        worker.join(2_000)
        assertFalse(worker.isAlive)
        assertNull(error.get())
        assertEquals(1, stops.get())
        rejected { gate.acquire() }
    }

    @Test fun concurrentFirstCallsOnlyStartOneOwner() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val creates = AtomicInteger()
        val stops = AtomicInteger()
        val gate = BackendLifecycleGate({ creates.incrementAndGet(); Owner() }, {
            entered.countDown(); check(release.await(2, TimeUnit.SECONDS))
        }, { stops.incrementAndGet() })
        val owners = java.util.Collections.synchronizedList(mutableListOf<Owner>())
        val workers = (1..2).map { Thread { gate.acquire().use { owners += it.backend } } }
        workers.forEach(Thread::start)
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        release.countDown()
        workers.forEach { it.join(2_000); assertFalse(it.isAlive) }
        gate.close()
        assertEquals(1, creates.get())
        assertEquals(2, owners.size)
        assertSame(owners[0], owners[1])
        assertEquals(1, stops.get())
    }

    @Test fun exceptionalCallsStillReleaseTheirLease() {
        var stops = 0
        val gate = BackendLifecycleGate({ Owner() }, {}, { stops++ })
        val lease = gate.acquire()
        gate.close()
        try { lease.use { error("operation failed") } } catch (_: IllegalStateException) {}
        assertEquals(1, stops)
    }

    @Test fun failedStartupDisposesItsPartialOwnerWithoutPoisoningTheNextAttempt() {
        var starts = 0
        var stops = 0
        val gate = BackendLifecycleGate({ Owner() }, { if (++starts == 1) error("start failed") }, { stops++ })
        rejected { gate.acquire() }
        assertFalse(gate.isInitialized())
        assertEquals(1, stops)
        gate.acquire().close()
        gate.close()
        assertEquals(2, starts)
        assertEquals(2, stops)
    }

    @Test fun stopRunsOutsideTheGateLockAndCannotReopenIt() {
        val acquired = CountDownLatch(1)
        lateinit var gate: BackendLifecycleGate<Owner>
        gate = BackendLifecycleGate({ Owner() }, {}, {
            val other = Thread {
                assertNull(gate.tryAcquire())
                assertNull(gate.acquireExisting())
                gate.close()
                acquired.countDown()
            }
            other.start()
            assertTrue("stop held the gate lock", acquired.await(2, TimeUnit.SECONDS))
            other.join(2_000)
        })
        gate.acquire().close()
        gate.close()
    }
}
