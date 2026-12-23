package me.hyperpods.bridge.head.voice

import org.junit.Assert.*
import org.junit.Test

class HeadVoiceHookInstallationTest {
    @Test fun partialInstallationRollsBackInReverseOrderAndNeverActivatesCallbacks() {
        val installation = HeadVoiceHookInstallation()
        val removed = mutableListOf<Int>()
        val failure = IllegalStateException("missing native method")
        val actual = runCatching {
            installation.install {
                own { removed += 1 }
                assertFalse(ready)
                own { removed += 2 }
                throw failure
            }
        }.exceptionOrNull()
        assertSame(failure, actual)
        assertEquals(listOf(2, 1), removed)
        assertFalse(installation.ready)
    }

    @Test fun failedUnhookCannotLeaveOtherHooksActive() {
        val installation = HeadVoiceHookInstallation()
        var earlierRemoved = false
        runCatching {
            installation.install {
                own { earlierRemoved = true }
                own { throw IllegalStateException("unhook failed") }
                error("installation failed")
            }
        }
        assertTrue(earlierRemoved)
        assertFalse(installation.ready)
    }

    @Test fun rollbackDisablesCallbacksBeforeTouchingNativeHooksAndRunsOnlyOnce() {
        val installation = HeadVoiceHookInstallation()
        var removed = 0
        installation.install {
            own {
                assertFalse(ready)
                removed++
            }
            assertFalse(ready)
        }
        assertTrue(installation.ready)
        installation.rollback()
        installation.rollback()
        assertFalse(installation.ready)
        assertEquals(1, removed)
    }
}
