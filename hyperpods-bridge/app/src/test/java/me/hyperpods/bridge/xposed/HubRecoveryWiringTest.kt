package me.hyperpods.bridge.xposed

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** Default delivery gate also guards the opt-in production lifecycle replay and its entry wiring. */
class HubRecoveryWiringTest {
    private val module = generateSequence(File(System.getProperty("user.dir") ?: ".")) { it.parentFile }
        .first { File(it, "src/main/AndroidManifest.xml").isFile }
    private fun main(name: String) = File(module, "src/main/java/me/hyperpods/bridge/xposed/$name.kt").readText()

    @Test fun eachRootOwnsRecoveryWithoutAProcessWideAttachLatchOrPermanentStop() {
        val injector = main("CirculateInjector")
        assertTrue(injector.contains("WeakHashMap<View, HubRowRecovery>"))
        assertFalse(injector.contains("pendingAttach"))
        assertFalse(injector.contains("MAX_ATTACH_ATTEMPTS"))
        val recovery = main("HubRowRecovery")
        assertTrue(recovery.contains("WeakReference(root)"))
        assertTrue(recovery.contains("FAST_MS = 250L"))
        assertTrue(recovery.contains("RECOVERY_MS = 5_000L"))
        assertTrue(recovery.contains("handler.removeCallbacks(this)"))
    }

    @Test fun recoveryNeverBypassesTheSharedEntitlementGate() {
        val attach = main("CirculateInjector").substringAfter("private fun attachTo(").substringBefore("private fun restyleCells(")
        assertTrue(attach.indexOf("EntitlementGate.isUnlocked(context)") < attach.indexOf("ensureFallbackSection(root"))
        assertTrue(main("CirculateInjector").contains("onMiss = { reportRootMiss(root, it) }"))
    }

    @Test fun productionReplayIncludesLifecycleCommandsAndExternalSynchronization() {
        val replay = File(module, "src/renderTest/java/me/hyperpods/bridge/xposed/HubRecoveryReplayTest.kt").readText()
        for (path in listOf("ensureWatcher", "attachTo", "mirrorOnce", "pushState()", "performClick()", "idle(5000)", "twoActualWindows")) {
            assertTrue("missing replay path $path", replay.contains(path))
        }
    }
}
