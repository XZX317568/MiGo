package me.hyperpods.bridge.head.comms

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class HeadActionGateTest {
    @Test fun duplicateConfirmationCannotSendAgain() {
        val gate = HeadActionGate()
        assertTrue(gate.claim())
        assertFalse(gate.claim())
        assertFalse(gate.available())
    }

    @Test fun removedOrReplacedTargetCannotAct() {
        val old = HeadActionGate()
        old.invalidate()
        val replacement = HeadActionGate()
        assertFalse(old.claim())
        assertTrue(replacement.claim())
    }

    @Test fun unknownResultRemainsConsumed() {
        val gate = HeadActionGate()
        assertTrue(gate.claim())
        // No reset operation exists: an uncertain remote result cannot authorize a retry.
        assertFalse(gate.claim())
    }

    @Test fun binderCancellationBeforeQueuedPerformPreventsAdmission() {
        val gate = HeadActionGate()
        val queuedPerform = { gate.claim() && gate.tryCommit() }
        gate.invalidate() // Binder revokes before its later host-main cleanup.
        assertFalse(queuedPerform())
        assertTrue(gate.revoked())
    }

    @Test fun serviceQueuedAfterRequestClaimIsStillRevocable() {
        val gate = HeadActionGate()
        assertTrue(gate.claim()) // startService is not the native SMS commit point.
        gate.invalidate()
        assertFalse(gate.tryCommit())
        assertFalse(gate.claim())
    }

    @Test(timeout = 3000) fun cancellationWinsEvenAfterWorkerOwnershipCheck() {
        val gate = HeadActionGate()
        assertTrue(gate.claim())
        val checked = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val worker = FutureTask<Boolean> {
            val ownedBeforeCancellation = !gate.revoked()
            checked.countDown()
            check(resume.await(2, TimeUnit.SECONDS))
            ownedBeforeCancellation && gate.tryCommit()
        }
        Thread(worker, "head-sms-commit-test").start()
        try {
            assertTrue(checked.await(2, TimeUnit.SECONDS))
            gate.invalidate()
        } finally { resume.countDown() }
        assertFalse(worker.get(2, TimeUnit.SECONDS))
    }

    @Test(timeout = 3000) fun commitWinnerKeepsNativeBodyAndResultAfterCancellation() {
        val gate = HeadActionGate()
        assertTrue(gate.claim())
        val entered = CountDownLatch(1)
        val nativeResult = CountDownLatch(1)
        val worker = FutureTask<String> {
            check(gate.tryCommit())
            entered.countDown()
            check(nativeResult.await(2, TimeUnit.SECONDS))
            "confirmed" // The original owned result observer remains active after commit.
        }
        Thread(worker, "head-native-result-test").start()
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            gate.invalidate() // Must not wait for native execution or turn it into a retry.
            assertFalse(gate.tryCommit()); assertFalse(gate.claim())
        } finally { nativeResult.countDown() }
        assertEquals("confirmed", worker.get(2, TimeUnit.SECONDS))
    }

    @Test fun neitherDuplicateCommitNorCommitWithoutClaimCanEnterNativeCode() {
        val gate = HeadActionGate()
        assertFalse(gate.tryCommit())
        assertTrue(gate.claim()); assertTrue(gate.tryCommit())
        assertFalse(gate.tryCommit()); assertFalse(gate.claim())
        gate.invalidate(); gate.invalidate()
        assertFalse(gate.tryCommit())
    }
}
