package me.hyperpods.bridge.service

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import me.hyperpods.bridge.AirPodsResult
import org.junit.Assert.*
import org.junit.Test

class NoiseIntentRegistryTest {
    private val registry = NoiseIntentRegistry()
    private val writes = mutableListOf<Int>()

    private fun submit(mode: Int, token: String, retry: Boolean = false, result: Int = AirPodsResult.OK): Int =
        registry.submit(mode, token, retry) { writes += mode; result }

    @Test fun aNewClickFromAnotherSurfaceRevokesTheOldRetry() {
        submit(1, "hub-a", result = AirPodsResult.ERR_NOT_CONNECTED)
        submit(2, "app-b")
        assertEquals(AirPodsResult.ERR_NOT_READY, submit(1, "hub-a", retry = true))
        assertEquals(listOf(1, 2), writes)
    }

    @Test fun evenAnOfflineNewClickSupersedesTheOldIntent() {
        submit(1, "a", result = AirPodsResult.ERR_NOT_CONNECTED)
        submit(2, "b", result = AirPodsResult.ERR_NOT_CONNECTED)
        assertEquals(AirPodsResult.ERR_NOT_READY, submit(1, "a", retry = true))
        assertEquals(AirPodsResult.OK, submit(2, "b", retry = true))
        assertEquals(listOf(1, 2, 2), writes)
    }

    @Test fun explicitNotConnectedAllowsTheSameBoundedClientToRetry() {
        submit(1, "a", result = AirPodsResult.ERR_NOT_CONNECTED)
        submit(1, "a", retry = true, result = AirPodsResult.ERR_NOT_CONNECTED)
        submit(1, "a", retry = true)
        assertEquals(AirPodsResult.ERR_NOT_READY, submit(1, "a", retry = true))
        assertEquals(listOf(1, 1, 1), writes)
    }

    @Test fun acceptanceAndEveryOtherFailureRevokeRetryPermission() {
        for (code in intArrayOf(0, -2, -3, -4, -5, -6, -7)) {
            val token = "result-$code"
            submit(1, token, result = code)
            assertEquals(AirPodsResult.ERR_NOT_READY, submit(1, token, retry = true))
        }
        assertEquals(7, writes.size)
    }

    @Test fun anExceptionCannotBecomePermissionToReplay() {
        assertThrows(IllegalStateException::class.java) {
            registry.submit(1, "a", false) { throw IllegalStateException("uncertain delivery") }
        }
        assertEquals(AirPodsResult.ERR_NOT_READY, submit(1, "a", retry = true))
        assertTrue(writes.isEmpty())
    }

    @Test fun aDuplicateInitialIpcDoesNotWriteTwice() {
        submit(1, "a", result = AirPodsResult.ERR_NOT_CONNECTED)
        assertEquals(AirPodsResult.ERR_NOT_READY, submit(1, "a"))
        assertEquals(listOf(1), writes)
    }

    @Test fun aTokenCannotBeUsedToRetryADifferentMode() {
        submit(1, "a", result = AirPodsResult.ERR_NOT_CONNECTED)
        assertEquals(AirPodsResult.ERR_NOT_READY, submit(2, "a", retry = true))
        assertEquals(listOf(1), writes)
    }

    @Test fun invalidInputDoesNotCancelAValidIntent() {
        submit(1, "a", result = AirPodsResult.ERR_NOT_CONNECTED)
        for ((mode, token) in listOf(-1 to "b", 4 to "b", 1 to "", 1 to " ", 1 to "x".repeat(129))) {
            assertEquals(AirPodsResult.ERR_INVALID_ARG, registry.submit(mode, token, false) { fail(); 0 })
        }
        assertEquals(AirPodsResult.OK, submit(1, "a", retry = true))
    }

    @Test fun aRestartedServiceDoesNotRecognizeAnOldRetryToken() {
        submit(1, "a", result = AirPodsResult.ERR_NOT_CONNECTED)
        val restarted = NoiseIntentRegistry()
        assertEquals(AirPodsResult.ERR_NOT_READY, restarted.submit(1, "a", true) { fail(); 0 })
    }

    @Test fun clearRevokesBothRetriesAndAlreadyQueuedDispatch() {
        submit(1, "a", result = AirPodsResult.ERR_NOT_CONNECTED)
        registry.clear()
        assertEquals(AirPodsResult.ERR_NOT_READY, submit(1, "a", retry = true))
        assertNull(registry.withCurrent("a") { fail(); 0 })
    }

    @Test fun aQueuedOldDispatchIsDiscardedAfterAnotherAcceptedClick() {
        submit(1, "a")
        submit(2, "b")
        assertNull(registry.withCurrent("a") { writes += 1 })
        assertNotNull(registry.withCurrent("b") { writes += 2 })
        assertEquals(listOf(1, 2, 2), writes)
    }

    @Test fun anAlreadyDispatchedWriteAndANewClickHaveOneConsistentOrder() {
        submit(1, "a")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val secondDone = AtomicBoolean(false)
        val first = thread {
            registry.withCurrent("a") {
                entered.countDown()
                check(release.await(2, TimeUnit.SECONDS))
            }
        }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        val second = thread {
            secondStarted.countDown()
            registry.submit(2, "b", false) { secondDone.set(true); 0 }
        }
        try {
            assertTrue(secondStarted.await(2, TimeUnit.SECONDS))
            assertFalse(secondDone.get())
        } finally {
            release.countDown()
            first.join(2_000)
            second.join(2_000)
        }
        assertFalse(first.isAlive)
        assertFalse(second.isAlive)
        assertTrue(secondDone.get())
        assertFalse(registry.isCurrent("a"))
        assertTrue(registry.isCurrent("b"))
    }
}
