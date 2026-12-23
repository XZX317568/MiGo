package me.hyperpods.bridge.head.voice

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class NativeTtsDrainTest {
    @Test fun revokedHostLeaseBlocksAnOwnerCreatedAfterExternalEntry() {
        val current = AtomicBoolean(true)
        current.set(false) // Native entry occurred before the component published current.
        val gate = NativeTtsOutputGate(current::get)
        var submitted = false
        assertNull(gate.withOutput { submitted = true })
        assertFalse(submitted)
        assertFalse(gate.isLive())
        assertTrue(gate.beginCleanup())
    }

    @Test fun preemptBeforeQueuedPlayBlocksPlayAndStillAllowsExactlyOneCleanup() {
        val gate = NativeTtsOutputGate { true }
        var pauses = 0
        gate.invalidate { pauses++ }
        assertNull(gate.withOutput { error("late native play") })
        assertEquals(1, pauses)
        assertTrue(gate.beginCleanup())
        assertFalse(gate.beginCleanup())
    }

    @Test fun preemptReturnsOnlyAfterInflightOutputEndsAndCannotBeUndoneByLatePlay() {
        val current = AtomicBoolean(true)
        val gate = NativeTtsOutputGate(current::get)
        val inWrite = CountDownLatch(1)
        val leaveWrite = CountDownLatch(1)
        val preemptEntered = CountDownLatch(1)
        val stopped = AtomicBoolean(false)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val write = executor.submit {
                gate.withOutput {
                    inWrite.countDown()
                    check(leaveWrite.await(1, TimeUnit.SECONDS))
                }
            }
            assertTrue(inWrite.await(1, TimeUnit.SECONDS))
            current.set(false) // Host revokes before component preemption.
            val preempt = executor.submit {
                preemptEntered.countDown()
                gate.invalidate { stopped.set(true) }
            }
            assertTrue(preemptEntered.await(1, TimeUnit.SECONDS))
            assertFalse(stopped.get()) // Output lock is still held by the in-flight write.
            assertFalse(gate.isLive())
            leaveWrite.countDown()
            write.get(1, TimeUnit.SECONDS)
            preempt.get(1, TimeUnit.SECONDS)
            assertTrue(stopped.get())
            assertNull(gate.withOutput { error("late play/write") })
            assertTrue(gate.beginCleanup())
        } finally { leaveWrite.countDown(); executor.shutdownNow() }
    }

    @Test fun queueFinishedIsNotAudibleCompletion() {
        val drain = NativeTtsDrain(16000)
        drain.write(32000, 32000)
        drain.transmissionEnded(true)
        drain.nativeFinished()
        assertEquals(NativeTtsDrain.Result.WAITING, drain.observe(15999))
        assertEquals(NativeTtsDrain.Result.DRAINED, drain.observe(16000))
    }

    @Test fun nativeQueueTimeoutCannotReportSuccessEvenIfEverythingWrittenWasPlayed() {
        val drain = NativeTtsDrain(16000)
        drain.write(800, 800)
        drain.nativeFinished() // The native player also emits this on its 6-second queue timeout.
        assertEquals(NativeTtsDrain.Result.FAILED, drain.observe(400))
        drain.transmissionEnded(true) // A late network callback cannot rescue the failed utterance.
        assertEquals(NativeTtsDrain.Result.FAILED, drain.observe(400))
    }

    @Test fun shortOrFailedWritesNeverCountAsWholeBuffers() {
        listOf(0, -3, 798, 799).forEach { accepted ->
            val drain = NativeTtsDrain(16000)
            drain.write(800, accepted)
            drain.transmissionEnded(true)
            drain.nativeFinished()
            assertEquals(NativeTtsDrain.Result.FAILED, drain.observe(400))
        }
    }

    @Test fun cancellationWinsAgainstLateTransmitWriteAndCompletion() {
        val drain = NativeTtsDrain(16000)
        drain.write(32000, 32000)
        drain.cancel()
        drain.transmissionEnded(true)
        drain.write(32000, 32000)
        drain.nativeFinished()
        assertEquals(NativeTtsDrain.Result.CANCELLED, drain.observe(32000))
        assertFalse(drain.isLive())
    }

    @Test fun cancellationOnAnotherThreadWinsWhileDrainIsWaiting() {
        val drain = NativeTtsDrain(16000)
        drain.write(32000, 32000)
        drain.transmissionEnded(true)
        drain.nativeFinished()
        val observedWaiting = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<NativeTtsDrain.Result> {
                assertEquals(NativeTtsDrain.Result.WAITING, drain.observe(1000))
                observedWaiting.countDown()
                check(cancelled.await(1, TimeUnit.SECONDS))
                drain.observe(16000)
            }
            assertTrue(observedWaiting.await(1, TimeUnit.SECONDS))
            drain.cancel()
            cancelled.countDown()
            assertEquals(NativeTtsDrain.Result.CANCELLED, result.get(1, TimeUnit.SECONDS))
        } finally { executor.shutdownNow() }
    }

    @Test fun aResetPlaybackHeadIsFailureRatherThanASecondClock() {
        val drain = NativeTtsDrain(16000)
        drain.write(32000, 32000)
        assertEquals(NativeTtsDrain.Result.WAITING, drain.observe(1000))
        assertEquals(NativeTtsDrain.Result.FAILED, drain.observe(0))
    }

    @Test fun unsignedHeadWrapIsNotMistakenForFlush() {
        val drain = NativeTtsDrain(16000)
        assertEquals(NativeTtsDrain.Result.WAITING, drain.observe(-2))
        assertEquals(NativeTtsDrain.Result.WAITING, drain.observe(3))
        assertTrue(drain.isLive())
    }

    @Test fun emptySynthesisIsNotSuccessfulSpeech() {
        val drain = NativeTtsDrain(16000)
        drain.transmissionEnded(true)
        drain.nativeFinished()
        assertEquals(NativeTtsDrain.Result.FAILED, drain.observe(0))
    }

    @Test fun delayedFailureRevokesAReadyCompletion() {
        val drain = NativeTtsDrain(16000)
        drain.write(320, 320)
        drain.transmissionEnded(true)
        drain.nativeFinished()
        assertEquals(NativeTtsDrain.Result.DRAINED, drain.observe(160))
        drain.fail()
        assertFalse(drain.isLive()) // Main-thread delivery rechecks this after a worker posts success.
    }

    @Test fun bindingsDistinguishEqualObjectsAndOldFromNewPlayers() {
        data class NativeObject(val name: String)
        val first = NativeObject("pcm")
        val equalButDifferent = NativeObject("pcm")
        val oldOwner = Any()
        val newOwner = Any()
        val bindings = NativeTtsBindings<Any>()
        bindings.bind(first, oldOwner)
        assertFalse(bindings.lookup(equalButDifferent).owned)
        bindings.bind(equalButDifferent, newOwner)
        assertSame(oldOwner, bindings.lookup(first).value)
        assertSame(newOwner, bindings.lookup(equalButDifferent).value)
        assertFalse(bindings.lookup(Any()).owned)
    }
}
