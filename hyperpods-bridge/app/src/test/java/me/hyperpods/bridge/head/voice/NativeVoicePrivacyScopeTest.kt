package me.hyperpods.bridge.head.voice

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class NativeVoicePrivacyScopeTest {
    @Test fun privateReceiverRestoresCallerScopeAfterAnException() {
        val scope = NativeVoicePrivacyScope()
        val previous = scope.enter(true)
        try {
            assertTrue(scope.active())
            throw IllegalStateException("native callback")
        } catch (_: IllegalStateException) {
            // Xposed afterHookedMethod runs for a throwing original too.
        } finally { scope.leave(previous) }
        assertFalse(scope.active())
    }

    @Test fun reentrantOrdinaryEngineCanLogWhilePrivateCallerRemainsPrivate() {
        val scope = NativeVoicePrivacyScope()
        val outer = scope.enter(true)
        val ordinary = scope.enter(false)
        assertFalse(scope.active())
        val nestedPrivate = scope.enter(true)
        assertTrue(scope.active())
        scope.leave(nestedPrivate)
        assertFalse(scope.active())
        scope.leave(ordinary)
        assertTrue(scope.active())
        scope.leave(outer)
        assertFalse(scope.active())
    }

    @Test fun privateScopeDoesNotLeakToAnotherThreadOrItsNextCallback() {
        val scope = NativeVoicePrivacyScope()
        val outer = scope.enter(true)
        val executor = Executors.newSingleThreadExecutor()
        try {
            assertFalse(executor.submit<Boolean> { scope.active() }.get(1, TimeUnit.SECONDS))
            assertFalse(executor.submit<Boolean> {
                val previous = scope.enter(true)
                try { assertTrue(scope.active()) } finally { scope.leave(previous) }
                scope.active()
            }.get(1, TimeUnit.SECONDS))
            assertTrue(scope.active())
        } finally { scope.leave(outer); executor.shutdownNow() }
    }

    @Test fun privateConfigIdentityDoesNotCaptureAnEqualOrdinaryConfig() {
        data class Config(val value: String)
        val owned = Config("same settings")
        val ordinary = Config("same settings")
        val keys = NativeVoicePrivateObjects()
        keys.add(owned)
        keys.add(owned)
        assertTrue(keys.contains(owned))
        assertFalse(keys.contains(ordinary))
        assertFalse(keys.contains(null))
    }
}
