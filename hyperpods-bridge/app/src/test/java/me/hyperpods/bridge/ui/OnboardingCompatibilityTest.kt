package me.hyperpods.bridge.ui

import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.ControlUiSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingCompatibilityTest {
    private val now = 20_000L

    private fun snapshot(
        texts: Map<String, String> = emptyMap(),
        ints: Map<String, Int> = emptyMap(),
        captured: Long = now
    ) = ControlUiSnapshot(1, captured, "", true, 0, texts, emptyMap(), ints)

    // Step 2 — connected headset detail -------------------------------------------------

    @Test fun hiddenConnectionShowsModelControlAndReadback() {
        val snap = snapshot(
            texts = mapOf(ControlUiSnapshot.MODEL_NUMBER to "A3049"),
            ints = mapOf("runtime_aacp_control_state" to 1, "runtime_aacp_read_state" to 1))
        val report = OnboardingCompatibility.connectedReport(
            ConnectionRecovery.State.HIDDEN, snap, nowElapsedMs = now)!!
        assertEquals(3, report.rows.size)
        assertEquals(OnboardingCompatibility.Pill.READY, report.rows[0].pill)
        assertTrue(report.rows[0].detailText!!.contains("A3049"))
        assertEquals(OnboardingCompatibility.Pill.READY, report.rows[1].pill)
        assertEquals(OnboardingCompatibility.Pill.READY, report.rows[2].pill)
    }

    @Test fun unknownModelStaysPendingWithoutAFallback() {
        val snap = snapshot(texts = mapOf(ControlUiSnapshot.MODEL_NUMBER to "XX"),
            ints = mapOf("runtime_aacp_control_state" to 2))
        val report = OnboardingCompatibility.connectedReport(
            ConnectionRecovery.State.HIDDEN, snap, nowElapsedMs = now)!!
        assertEquals(OnboardingCompatibility.Pill.PENDING, report.rows[0].pill)
        assertNull(report.rows[0].detailText)
        assertEquals(OnboardingCompatibility.Pill.UNAVAILABLE, report.rows[1].pill)
        assertEquals(OnboardingCompatibility.Pill.PENDING, report.rows[2].pill)
    }

    @Test fun fallbackModelCodeFillsAnEmptySnapshot() {
        val report = OnboardingCompatibility.connectedReport(
            ConnectionRecovery.State.HIDDEN, null, fallbackModelCode = "a3049",
            nowElapsedMs = now)!!
        assertEquals(OnboardingCompatibility.Pill.READY, report.rows[0].pill)
        // No fresh snapshot: control and readback remain honestly pending, not green.
        assertEquals(OnboardingCompatibility.Pill.PENDING, report.rows[1].pill)
        assertEquals(OnboardingCompatibility.Pill.PENDING, report.rows[2].pill)
    }

    @Test fun staleSnapshotReadsAsPending() {
        val stale = snapshot(
            texts = mapOf(ControlUiSnapshot.MODEL_NUMBER to "A3049"),
            ints = mapOf("runtime_aacp_control_state" to 1, "runtime_aacp_read_state" to 1),
            captured = 0)
        val report = OnboardingCompatibility.connectedReport(
            ConnectionRecovery.State.HIDDEN, stale, nowElapsedMs = now)!!
        assertEquals(OnboardingCompatibility.Pill.READY, report.rows[0].pill) // model text is metadata
        assertEquals(OnboardingCompatibility.Pill.PENDING, report.rows[1].pill)
        assertEquals(OnboardingCompatibility.Pill.PENDING, report.rows[2].pill)
    }

    @Test fun unsupportedRecoveryShowsOneHonestRow() {
        val report = OnboardingCompatibility.connectedReport(
            ConnectionRecovery.State.UNSUPPORTED, null, nowElapsedMs = now)!!
        assertEquals(1, report.rows.size)
        assertEquals(OnboardingCompatibility.Pill.UNSUPPORTED, report.rows[0].pill)
    }

    @Test fun unconnectedStatesShowNoDetailBlock() {
        for (state in listOf(ConnectionRecovery.State.PERMISSION, ConnectionRecovery.State.CONNECTING,
            ConnectionRecovery.State.RETRY, ConnectionRecovery.State.STANDBY,
            ConnectionRecovery.State.DISCONNECTED, ConnectionRecovery.State.SERVICE)) {
            assertNull("step $state must not paint a fake unknown block",
                OnboardingCompatibility.connectedReport(state, null, nowElapsedMs = now))
        }
    }

    // Step 3 — local environment pre-check ----------------------------------------------

    private fun hosts(vararg states: Pair<String, Boolean?>): Map<String, EnhancementSetupReader.Host> =
        states.associate { it.first to EnhancementSetupReader.Host(it.second, null) }

    @Test fun readyHostIsGreenWithoutEntitlement() {
        val report = OnboardingCompatibility.environmentReport("Xiaomi", "25053RT47C", "16",
            hosts("com.android.settings" to true, "com.milink.service" to true,
                "com.miui.securitycenter" to true),
            mapOf("native_settings" to 1), null, now, paused = false)
        val bluetooth = report.rows.single { it.titleRes == R.string.enhanced_setup_bluetooth }
        assertEquals(OnboardingCompatibility.Pill.READY, bluetooth.pill)
        assertEquals(1, report.summaryArg)
        assertEquals(R.string.onboarding_compat_summary_ready, report.summaryRes)
    }

    @Test fun installedHostsWithoutEvidenceReadAsSetupOptional() {
        val report = OnboardingCompatibility.environmentReport("Xiaomi", "25053RT47C", "16",
            hosts("com.android.settings" to true, "com.milink.service" to true,
                "com.miui.securitycenter" to true),
            emptyMap(), null, now, paused = false)
        val byTitle = report.rows.associateBy { it.titleRes }
        assertEquals(OnboardingCompatibility.Pill.SETUP_OPTIONAL,
            byTitle.getValue(R.string.enhanced_setup_bluetooth).pill)
        assertEquals(OnboardingCompatibility.Pill.SETUP_OPTIONAL,
            byTitle.getValue(R.string.enhanced_setup_hub).pill)
        assertEquals(OnboardingCompatibility.Pill.SETUP_OPTIONAL,
            byTitle.getValue(R.string.enhanced_setup_widget).pill)
        assertEquals(OnboardingCompatibility.Pill.ON_DEMAND,
            byTitle.getValue(R.string.enhanced_setup_island).pill)
        assertEquals(OnboardingCompatibility.Pill.ON_DEMAND,
            byTitle.getValue(R.string.enhanced_setup_multi).pill)
        assertEquals(R.string.onboarding_compat_summary_hosts_present, report.summaryRes)
    }

    @Test fun missingHostIsNotOnThisSystem() {
        val report = OnboardingCompatibility.environmentReport("Pixel", "9", "16",
            hosts("com.android.settings" to true, "com.milink.service" to false,
                "com.miui.securitycenter" to false),
            emptyMap(), null, now, paused = false)
        val byTitle = report.rows.associateBy { it.titleRes }
        assertEquals(OnboardingCompatibility.Pill.UNSUPPORTED,
            byTitle.getValue(R.string.enhanced_setup_hub).pill)
        assertEquals(OnboardingCompatibility.Pill.UNSUPPORTED,
            byTitle.getValue(R.string.enhanced_setup_widget).pill)
        assertEquals(R.string.onboarding_compat_summary_partial, report.summaryRes)
    }

    @Test fun pausedKeepsHostsConfigurableInsteadOfUnsupported() {
        val report = OnboardingCompatibility.environmentReport("Xiaomi", "25053RT47C", "16",
            hosts("com.android.settings" to true),
            mapOf("native_settings" to 2), null, now, paused = true)
        val bluetooth = report.rows.single { it.titleRes == R.string.enhanced_setup_bluetooth }
        assertEquals(OnboardingCompatibility.Pill.SETUP_OPTIONAL, bluetooth.pill)
    }

    @Test fun freshSnapshotOverridesLocalEvidence() {
        val snap = snapshot(
            ints = mapOf("runtime_native_settings_state" to 2),
            texts = mapOf("runtime_native_settings_reason" to "host_wiring_unavailable"))
        val report = OnboardingCompatibility.environmentReport("Xiaomi", "25053RT47C", "16",
            hosts("com.android.settings" to true), mapOf("native_settings" to 1),
            snap, now, paused = false)
        val bluetooth = report.rows.single { it.titleRes == R.string.enhanced_setup_bluetooth }
        assertEquals(OnboardingCompatibility.Pill.UNAVAILABLE, bluetooth.pill)
    }
}
