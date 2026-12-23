package me.hyperpods.bridge.xposed

import org.junit.Assert.assertEquals
import org.junit.Test

class SuccessfulRegistrationTest {
    @Test
    fun failedHookCanRetryWithoutReinstallingSuccessfulHooks() {
        val registrations = SuccessfulRegistration<String>()
        var firstCalls = 0
        var secondCalls = 0
        registrations.install("first") { firstCalls++ }
        runCatching {
            registrations.install("second") {
                secondCalls++
                error("plugin method not available yet")
            }
        }
        registrations.install("first") { firstCalls++ }
        registrations.install("second") { secondCalls++ }
        registrations.install("second") { secondCalls++ }
        assertEquals(1, firstCalls)
        assertEquals(2, secondCalls)
    }

    @Test
    fun differentPluginClassLoadersMayRegisterTheSameMethodName() {
        val registrations = SuccessfulRegistration<Pair<Any, String>>()
        val oldLoader = Any()
        val newLoader = Any()
        var calls = 0
        registrations.install(oldLoader to "onResume") { calls++ }
        registrations.install(newLoader to "onResume") { calls++ }
        registrations.install(newLoader to "onResume") { calls++ }
        assertEquals(2, calls)
    }
}
