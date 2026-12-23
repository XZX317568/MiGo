package me.hyperpods.bridge.ui

import me.hyperpods.bridge.backend.ControlUiSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EnhancementSetupChecklistTest {
    private val now = 20_000L
    private fun snapshot(
        states: Map<String, Int> = emptyMap(),
        reasons: Map<String, String> = emptyMap(),
        captured: Long = now,
        entitled: Boolean = false
    ) = ControlUiSnapshot(1, captured, "", false, 0, reasons,
        mapOf("enhancement_entitled" to entitled), states)

    @Test fun activationByItselfNeverTurnsUnobservedHostsGreen() {
        for (entitled in listOf(false, true)) {
            val result = EnhancementSetupChecklist.evaluate(snapshot(entitled = entitled), now)
            assertTrue(result.none { it.state == EnhancementSetupChecklist.State.AVAILABLE })
            assertEquals("an unobserved, non-failing island is configure-on-demand",
                EnhancementSetupChecklist.State.ON_DEMAND,
                result.single { it.surface == EnhancementSetupChecklist.Surface.ISLAND }.state)
        }
    }

    @Test fun eachHostNeedsItsOwnFreshEvidence() {
        val result = EnhancementSetupChecklist.evaluate(
            snapshot(mapOf("runtime_native_settings_state" to 1)), now)
        assertEquals(listOf(EnhancementSetupChecklist.Surface.BLUETOOTH),
            result.filter { it.environmentReady }.map { it.surface })
        assertEquals("a live-ready host is usable without extra verification",
            EnhancementSetupChecklist.State.AVAILABLE,
            result.single { it.surface == EnhancementSetupChecklist.Surface.BLUETOOTH }.state)
    }

    @Test fun freeEnvironmentEvidenceRemainsIndependentOfActivation() {
        val states = mapOf("runtime_multi_device_state" to 1)
        val inactive = EnhancementSetupChecklist.evaluate(snapshot(states, entitled = false), now)
        val active = EnhancementSetupChecklist.evaluate(snapshot(states, entitled = true), now)
        assertEquals(inactive, active)
        assertEquals(EnhancementSetupChecklist.State.AVAILABLE,
            inactive.single { it.surface == EnhancementSetupChecklist.Surface.MULTI_DEVICE }.state)
    }

    @Test fun expiredAndFutureSnapshotsCannotClaimAvailability() {
        for (captured in listOf(1L, now + 1)) {
            val result = EnhancementSetupChecklist.evaluate(
                snapshot(mapOf("runtime_native_hub_state" to 1), captured = captured), now)
            assertTrue(result.none { it.environmentReady })
            assertEquals(EnhancementSetupChecklist.State.UNCONFIRMED,
                result.single { it.surface == EnhancementSetupChecklist.Surface.HUB }.state)
        }
    }

    @Test fun missingHostIsUnsupportedButMissingObservationIsUnconfirmed() {
        val result = EnhancementSetupChecklist.evaluate(null, now, mapOf("com.milink.service" to false))
        assertEquals(EnhancementSetupChecklist.State.UNSUPPORTED,
            result.single { it.surface == EnhancementSetupChecklist.Surface.HUB }.state)
        assertEquals(EnhancementSetupChecklist.State.UNCONFIRMED,
            result.single { it.surface == EnhancementSetupChecklist.Surface.WIDGET }.state)
    }

    @Test fun userPauseOrAccessGateIsNotAHardwareFailure() {
        for (reason in listOf("system_enhancements_paused", "enhancement_not_enabled", "entitlement_required")) {
            val result = EnhancementSetupChecklist.evaluate(snapshot(
                mapOf("runtime_multi_device_state" to 2),
                mapOf("runtime_multi_device_reason" to reason)), now)
            assertEquals(if (reason == "system_enhancements_paused") EnhancementSetupChecklist.State.PAUSED
                else EnhancementSetupChecklist.State.NEEDS_SETUP,
                result.single { it.surface == EnhancementSetupChecklist.Surface.MULTI_DEVICE }.state)
        }
    }

    @Test fun localPauseTakesPrecedenceOverPreviouslyReadyEvidence() {
        val items = EnhancementSetupChecklist.evaluate(snapshot(mapOf("runtime_native_hub_state" to 1)), now, paused = true)
        assertTrue(items.all { it.state == EnhancementSetupChecklist.State.PAUSED && !it.environmentReady })
    }

    @Test fun explicitlyUnavailableHostDoesNotBecomeJustUnverified() {
        val result = EnhancementSetupChecklist.evaluate(
            snapshot(mapOf("runtime_official_widget_state" to 2)), now)
        assertEquals(EnhancementSetupChecklist.State.UNSUPPORTED,
            result.single { it.surface == EnhancementSetupChecklist.Surface.WIDGET }.state)
    }
}
