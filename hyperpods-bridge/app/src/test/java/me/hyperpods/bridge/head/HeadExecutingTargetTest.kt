package me.hyperpods.bridge.head

import org.junit.Assert.*
import org.junit.Test

class HeadExecutingTargetTest {
    @Test fun removedInventoryStillRevokesExactExecutingObjectOnce() {
        val revoked = mutableListOf<Any>()
        val pending = HeadExecutingTarget<Any> { revoked += it }
        val exact = Any()
        val inventory = mutableMapOf("old" to exact)
        pending.track("token", "old", inventory.getValue("old"))
        inventory.remove("old")
        inventory["new"] = Any()
        assertTrue(pending.cancel("old"))
        assertFalse(pending.cancel("old"))
        assertSame(exact, revoked.single())
        assertEquals(1, inventory.size)
    }

    @Test fun staleCompletionCannotReleaseNewCallCancellationHandle() {
        val revoked = mutableListOf<Any>()
        val pending = HeadExecutingTarget<Any> { revoked += it }
        val old = Any(); val call = Any()
        pending.track("reply", "message", old)
        pending.cancel("message")
        pending.track("accept", "call", call)
        pending.completed("reply")
        assertTrue(pending.cancel("call"))
        assertEquals(listOf(old, call), revoked)
    }

    @Test fun normalCompletionDropsHandleWithoutCancellingNativeWork() {
        var cancellations = 0
        val pending = HeadExecutingTarget<Any> { cancellations++ }
        pending.track("token", "id", Any())
        pending.completed("token")
        assertFalse(pending.cancel("id")); assertEquals(0, cancellations)
    }

    @Test fun unrelatedTargetDoesNotRevokeCurrentAction() {
        var cancellations = 0
        val pending = HeadExecutingTarget<Any> { cancellations++ }
        pending.track("token", "id", Any())
        assertFalse(pending.cancel("other"))
        assertEquals(0, cancellations)
        assertTrue(pending.cancel("id")); assertEquals(1, cancellations)
    }
}
