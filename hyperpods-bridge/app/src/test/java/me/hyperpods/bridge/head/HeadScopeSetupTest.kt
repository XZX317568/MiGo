package me.hyperpods.bridge.head

import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import org.junit.Assert.*
import org.junit.Test

class HeadScopeSetupTest {
    @Test fun explicitRequestRunsOnceOffCallerAndCoalescesPendingClicks() {
        val queued = mutableListOf<Runnable>()
        val commands = mutableListOf<String>()
        val setup = HeadScopeSetup({ commands += it; "code=0\nBroadcast completed: result=0" }, Executor { queued += it })
        assertEquals(HeadScopeSetup.Status.IDLE, setup.status)
        assertTrue(commands.isEmpty())
        setup.open(); setup.open()
        assertEquals(HeadScopeSetup.Status.OPENING, setup.status)
        assertTrue(commands.isEmpty())
        assertEquals(1, queued.size)
        queued.single().run()
        assertEquals(listOf(HeadScopeSetup.COMMAND), commands)
        assertEquals(HeadScopeSetup.Status.REQUESTED, setup.status)
    }

    @Test fun successfulShellWithoutCompletedBroadcastIsFailure() {
        assertResult("code=0\nBroadcasting: Intent", HeadScopeSetup.Status.FAILED)
    }

    @Test fun deniedBroadcastCannotLookLikeSuccess() {
        assertResult("code=1\nBroadcast completed: result=0", HeadScopeSetup.Status.FAILED)
    }

    @Test fun missingOrDisabledModuleHasDistinctStatus() {
        assertResult("code=23\nhyperpods_lsposed_unavailable", HeadScopeSetup.Status.UNAVAILABLE)
    }

    @Test fun deniedRootDoesNotAutomaticallyRetry() {
        var calls = 0
        val setup = HeadScopeSetup({ calls++; "su_failed: denied" }, Executor { it.run() })
        setup.open()
        assertEquals(HeadScopeSetup.Status.FAILED, setup.status)
        assertEquals(1, calls)
        setup.open() // Only another explicit user request retries.
        assertEquals(2, calls)
    }

    @Test fun workerOrExecutionFailureLeavesVisibleFailure() {
        val workerFailed = HeadScopeSetup({ error("must not run") }, Executor { throw RejectedExecutionException() })
        workerFailed.open()
        assertEquals(HeadScopeSetup.Status.FAILED, workerFailed.status)
        val executionFailed = HeadScopeSetup({ error("root unavailable") }, Executor { it.run() })
        executionFailed.open()
        assertEquals(HeadScopeSetup.Status.FAILED, executionFailed.status)
    }

    private fun assertResult(output: String, expected: HeadScopeSetup.Status) {
        val setup = HeadScopeSetup({ output }, Executor { it.run() })
        setup.open()
        assertEquals(expected, setup.status)
    }
}
