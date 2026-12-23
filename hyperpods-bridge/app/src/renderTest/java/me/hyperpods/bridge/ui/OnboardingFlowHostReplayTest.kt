package me.hyperpods.bridge.ui

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.os.SystemClock
import android.view.ContextThemeWrapper
import android.widget.TextView
import java.lang.reflect.Proxy
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec
import me.hyperpods.bridge.ui.OnboardingFeatureControls.Feature
import me.hyperpods.bridge.ui.OnboardingSetupFlow.Outcome
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Real guide coordinator, view and platform reads; only the remote headset is recorded. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class OnboardingFlowHostReplayTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var context: Context
    private lateinit var api: IAirPodsControl
    private lateinit var host: OnboardingFlowHost
    private lateinit var view: OnboardingView
    private var address = "AA:BB:CC:DD:EE:01"
    private var session = 1L
    private var connected = true
    private val values = mutableMapOf<String, String>()
    private val writes = mutableListOf<String>()
    private var publishRequest = true

    @Before fun prepare() {
        context = ContextThemeWrapper(app, R.style.Theme_HyperPodsBridge)
        for (f in listOf(Feature.ADAPTIVE_VOLUME, Feature.CONVERSATION)) report(f, "confirmed", false)
        api = Proxy.newProxyInstance(IAirPodsControl::class.java.classLoader,
            arrayOf(IAirPodsControl::class.java)) { _, method, args ->
            when (method.name) {
                "isConnected" -> connected
                "getConnectedDeviceAddress" -> address
                "getModelNumber" -> "A3049"
                "getUiSnapshot" -> ControlUiSnapshotCodec.encode(snapshot())
                "setExtendedConfigJson" -> {
                    val edit = (me.hyperpods.bridge.backend.ScopedBooleanEditCodec.decode(args!![0] as String)
                        as me.hyperpods.bridge.backend.ScopedBooleanEditCodec.Decoded.Edit).value
                    if (address != edit.address || session != edit.sessionId) return@newProxyInstance me.hyperpods.bridge.AirPodsResult.ERR_SUPERSEDED
                    val feature = if (edit.id == "adaptive_volume") Feature.ADAPTIVE_VOLUME else Feature.CONVERSATION
                    writes += feature.id
                    if (publishRequest) report(feature, "requested", false, edit.target)
                    0
                }
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    String::class.java -> ""
                    else -> null
                }
            }
        } as IAirPodsControl
        HpControlBus.attach(api)
        host = OnboardingFlowHost(context)
        view = OnboardingView(context)
    }

    @After fun release() { HpControlBus.attach(null) }

    private fun snapshot() = ControlUiSnapshot(session, SystemClock.elapsedRealtime(), address, connected, 0,
        textValues = values + (ControlUiSnapshot.MODEL_NUMBER to "A3049"))

    private fun report(feature: Feature, phase: String, confirmed: Boolean, target: Boolean? = null) {
        val prefix = "setting_${feature.id}_"
        values[prefix + "state"] = phase
        values[prefix + "confirmed"] = confirmed.toString()
        if (target == null) values.remove(prefix + "target") else values[prefix + "target"] = target.toString()
    }

    private fun show(step: Int) {
        view.showStep(step, false)
        host.render(view, step, snapshot(), address, true)
    }

    private fun button(tag: String) = view.findViewWithTag<TextView>(tag)

    private fun select(feature: Feature, enabled: Boolean) {
        view.onFeatureChoice = { host.choose(view, feature, it) }
        val choice = button(if (enabled) "setup-choice-on" else "setup-choice-off")
        assertTrue(choice.isEnabled)
        assertTrue(choice.performClick())
        assertTrue(choice.isSelected)
    }

    private fun assertNoWaitInstructions() {
        fun visibleText(node: android.view.View): String = when {
            node.visibility != android.view.View.VISIBLE -> ""
            node is TextView -> node.text.toString()
            node is android.view.ViewGroup -> (0 until node.childCount).joinToString("\n") { visibleText(node.getChildAt(it)) }
            else -> ""
        }
        val text = visibleText(view)
        for (old in listOf("已请求", "等待耳机确认", "请等待当前请求", "尚待确认", "Requested; waiting", "Wait for the current request")) {
            assertFalse("Unexpected waiting prompt: $text", text.contains(old))
        }
    }

    private fun advance(feature: Feature) {
        assertNoWaitInstructions()
        val primary = button("onboarding-primary")
        assertTrue(primary.isEnabled)
        var advanced = false
        view.onContinue = { advanced = host.keep(feature) }
        assertTrue(primary.performClick())
        assertTrue("Continue should not wait for headset readback", advanced)
    }

    private fun choose(feature: Feature) {
        show(OnboardingProgress.FIRST_FEATURE + feature.ordinal)
        val before = writes.size
        select(feature, true)
        assertEquals(before, writes.size)
        advance(feature)
        assertEquals(Outcome.PENDING_ON, host.flow.outcomes[feature])
    }

    @Test fun volumeCanBeChangedRepeatedlyUntilContinueAndOnlyFinalChoiceIsSubmitted() {
        val feature = Feature.ADAPTIVE_VOLUME
        val step = OnboardingProgress.FIRST_FEATURE + feature.ordinal
        show(step)
        select(feature, true)
        host.invalidate()
        host.render(view, step, snapshot(), address, true)
        assertTrue(button("setup-choice-on").isSelected)
        assertTrue(button("setup-choice-on").isEnabled)
        assertTrue(button("setup-choice-off").isEnabled)
        assertEquals(context.getString(R.string.onboarding_continue), button("onboarding-primary").text.toString())
        select(feature, false)
        assertFalse(button("setup-choice-on").isSelected)
        select(feature, true)
        assertNull(host.flow.outcomes[feature])
        assertTrue(writes.isEmpty())
        advance(feature)
        assertEquals(listOf(feature.id), writes)
        assertEquals(Outcome.PENDING_ON, host.flow.outcomes[feature])
        show(OnboardingProgress.SUMMARY)
        show(step)
        advance(feature)
        assertEquals(listOf(feature.id), writes)
        assertEquals(Outcome.PENDING_ON, host.flow.outcomes[feature])
    }

    @Test fun returningToTheConfirmedValueDoesNotSubmitAnEdit() {
        val feature = Feature.CONVERSATION
        show(OnboardingProgress.FIRST_FEATURE + feature.ordinal)
        select(feature, true)
        select(feature, false)
        advance(feature)
        assertTrue(writes.isEmpty())
        assertNull(host.flow.outcomes[feature]?.pendingValue)
    }

    @Test fun leavingWithoutContinueDiscardsTheDraft() {
        val feature = Feature.ADAPTIVE_VOLUME
        val step = OnboardingProgress.FIRST_FEATURE + feature.ordinal
        show(step)
        select(feature, true)
        show(OnboardingProgress.SUMMARY)
        show(step)
        assertTrue(button("setup-choice-off").isSelected)
        advance(feature)
        assertTrue(writes.isEmpty())
    }

    @Test fun sessionChangeBetweenSelectionAndContinueCannotWriteToTheReplacement() {
        val feature = Feature.ADAPTIVE_VOLUME
        show(OnboardingProgress.FIRST_FEATURE + feature.ordinal)
        select(feature, true)
        session++
        host.keep(feature)
        assertTrue(writes.isEmpty())
        assertNotEquals(Outcome.CONFIRMED_ON, host.flow.outcomes[feature])
        assertNull(host.flow.outcomes[feature]?.pendingValue)
    }

    @Test fun aCompetingRequestCannotBeClaimedAsThisDraftsWrite() {
        val feature = Feature.CONVERSATION
        val step = OnboardingProgress.FIRST_FEATURE + feature.ordinal
        show(step)
        select(feature, true)
        report(feature, "requested", false, false)
        host.keep(feature)
        assertNull(host.flow.outcomes[feature]?.pendingValue)
        show(step)
        advance(feature)
        assertTrue(writes.isEmpty())
        assertNotEquals(Outcome.CONFIRMED_ON, host.flow.outcomes[feature])
    }

    @Test fun alreadyPendingWhenOpeningThePageAllowsContinueWithoutAnotherWrite() {
        val feature = Feature.CONVERSATION
        report(feature, "requested", false, true)
        show(OnboardingProgress.FIRST_FEATURE + feature.ordinal)
        advance(feature)
        assertTrue(writes.isEmpty())
        assertNotEquals(Outcome.CONFIRMED_ON, host.flow.outcomes[feature])
    }

    @Test fun turningOffIsAlsoDeferredAndOnlyConfirmedByTheDevice() {
        val feature = Feature.CONVERSATION
        report(feature, "confirmed", true)
        show(OnboardingProgress.FIRST_FEATURE + feature.ordinal)
        select(feature, false)
        assertTrue(writes.isEmpty())
        assertTrue(button("setup-choice-on").isEnabled)
        advance(feature)
        assertEquals(Outcome.PENDING_OFF, host.flow.outcomes[feature])
        report(feature, "confirmed", false)
        show(OnboardingProgress.SUMMARY)
        assertEquals(Outcome.CONFIRMED_OFF, host.flow.outcomes[feature])
        assertEquals(listOf(feature.id), writes)
    }

    @Test fun resetNeverRestoresAnUnsubmittedChoice() {
        val feature = Feature.ADAPTIVE_VOLUME
        val step = OnboardingProgress.FIRST_FEATURE + feature.ordinal
        show(step)
        select(feature, true)
        host.reset(host.flow.tokens())
        show(step)
        assertTrue(button("setup-choice-off").isSelected)
        advance(feature)
        assertTrue(writes.isEmpty())
    }

    @Test fun summaryObservesAConfirmationAfterLeavingTheFeatureWithoutResending() {
        choose(Feature.ADAPTIVE_VOLUME)
        report(Feature.ADAPTIVE_VOLUME, "confirmed", true)
        show(OnboardingProgress.SUMMARY)
        assertEquals(Outcome.CONFIRMED_ON, host.flow.outcomes[Feature.ADAPTIVE_VOLUME])
        assertNotNull(view.findViewWithTag<android.view.View>("onboarding-summary-tier-badge"))
        assertEquals(listOf("adaptive_volume"), writes)
    }

    @Test fun bothHardwareChoicesKeepTheirOwnTargetAndSettleOnSummary() {
        choose(Feature.ADAPTIVE_VOLUME)
        choose(Feature.CONVERSATION)
        report(Feature.ADAPTIVE_VOLUME, "confirmed", true)
        report(Feature.CONVERSATION, "failed", false, true)
        show(OnboardingProgress.SUMMARY)
        assertEquals(Outcome.CONFIRMED_ON, host.flow.outcomes[Feature.ADAPTIVE_VOLUME])
        assertEquals(Outcome.FAILED, host.flow.outcomes[Feature.CONVERSATION])
        assertEquals(listOf("adaptive_volume", "conversation"), writes)
    }

    @Test fun lateConfirmationOnAnotherFeatureUpdatesTheEarlierChoice() {
        choose(Feature.ADAPTIVE_VOLUME)
        report(Feature.ADAPTIVE_VOLUME, "confirmed", true)
        show(OnboardingProgress.FIRST_FEATURE + Feature.HEAD_GESTURES.ordinal)
        assertEquals(Outcome.CONFIRMED_ON, host.flow.outcomes[Feature.ADAPTIVE_VOLUME])
        assertEquals(1, writes.size)
    }

    @Test fun aFreshContraryReadbackEndsWaitingAndLeavesTheActualSwitchUsable() {
        choose(Feature.CONVERSATION)
        report(Feature.CONVERSATION, "confirmed", false)
        show(OnboardingProgress.FIRST_FEATURE + Feature.CONVERSATION.ordinal)
        assertNotEquals(Outcome.PENDING_ON, host.flow.outcomes[Feature.CONVERSATION])
        val status = view.findViewWithTag<TextView>("setup-feature-status").text.toString()
        assertTrue(status, status.contains(context.getString(R.string.setup_s_2)))
        assertTrue(view.findViewWithTag<android.view.View>("setup-choice-on").isEnabled)
        assertEquals(1, writes.size)
    }

    @Test fun aNewPhysicalSessionCannotConfirmOrKeepWaitingForTheOldRequest() {
        choose(Feature.ADAPTIVE_VOLUME)
        session++
        report(Feature.ADAPTIVE_VOLUME, "confirmed", true)
        show(OnboardingProgress.SUMMARY)
        assertNotEquals(Outcome.CONFIRMED_ON, host.flow.outcomes[Feature.ADAPTIVE_VOLUME])
        assertNotEquals(Outcome.PENDING_ON, host.flow.outcomes[Feature.ADAPTIVE_VOLUME])
        assertEquals(1, writes.size)
    }

    @Test fun restoredChoicesDoNotRecreateLiveRequestsOrBorrowAnotherSessionsConfirmation() {
        choose(Feature.ADAPTIVE_VOLUME)
        val saved = host.flow.tokens()
        host = OnboardingFlowHost(context).also { it.reset(saved) }
        report(Feature.ADAPTIVE_VOLUME, "confirmed", true)
        show(OnboardingProgress.SUMMARY)
        assertNotEquals(Outcome.PENDING_ON, host.flow.outcomes[Feature.ADAPTIVE_VOLUME])
        assertNotEquals(Outcome.CONFIRMED_ON, host.flow.outcomes[Feature.ADAPTIVE_VOLUME])
        assertEquals(1, writes.size)
    }

    @Test fun delayedSentSnapshotReleasesChoicesAndStillTracksTheActualReply() {
        val feature = Feature.ADAPTIVE_VOLUME
        publishRequest = false
        choose(feature)
        report(feature, "remembered", true)
        values["setting_${feature.id}_recalled"] = "a"
        show(OnboardingProgress.FIRST_FEATURE + feature.ordinal)
        assertTrue(button("setup-choice-off").isEnabled)
        assertEquals(Outcome.SENT_ON, host.flow.outcomes[feature])
        show(OnboardingProgress.SUMMARY)
        assertEquals(Outcome.SENT_ON, host.flow.outcomes[feature])
        report(feature, "confirmed", true)
        show(OnboardingProgress.SUMMARY)
        assertEquals(Outcome.CONFIRMED_ON, host.flow.outcomes[feature])
        assertEquals(listOf(feature.id), writes)
    }

    @Test fun acceptedWriteWithAnOldReadbackStaysPendingUntilActualDeviceEvidence() {
        publishRequest = false
        choose(Feature.ADAPTIVE_VOLUME)
        show(OnboardingProgress.SUMMARY)
        assertEquals(Outcome.PENDING_ON, host.flow.outcomes[Feature.ADAPTIVE_VOLUME])
        report(Feature.ADAPTIVE_VOLUME, "confirmed", true)
        show(OnboardingProgress.SUMMARY)
        assertEquals(Outcome.CONFIRMED_ON, host.flow.outcomes[Feature.ADAPTIVE_VOLUME])
        assertEquals(1, writes.size)
    }

    @Test fun anUnavailablePostWriteResultIsRecordedWithoutInventingALiveRequest() {
        host.flow.chose(Feature.ADAPTIVE_VOLUME, true, OnboardingFeatureControls.State(Feature.ADAPTIVE_VOLUME))
        assertEquals(Outcome.UNCONFIRMED_ON, host.flow.outcomes[Feature.ADAPTIVE_VOLUME])
        assertTrue(writes.isEmpty())
    }

    @Test fun aSkippedPendingChoiceCannotBeReplacedByALateAcknowledgement() {
        choose(Feature.CONVERSATION)
        host.flow.outcomes[Feature.CONVERSATION] = Outcome.SKIPPED
        report(Feature.CONVERSATION, "confirmed", true)
        show(OnboardingProgress.SUMMARY)
        assertEquals(Outcome.SKIPPED, host.flow.outcomes[Feature.CONVERSATION])
        assertEquals(1, writes.size)
    }

    @Test fun aDifferentPendingTargetCannotLaterConfirmTheOriginalChoice() {
        choose(Feature.ADAPTIVE_VOLUME)
        report(Feature.ADAPTIVE_VOLUME, "requested", false, false)
        show(OnboardingProgress.SUMMARY)
        assertEquals(Outcome.UNCONFIRMED_ON, host.flow.outcomes[Feature.ADAPTIVE_VOLUME])
        report(Feature.ADAPTIVE_VOLUME, "confirmed", true)
        show(OnboardingProgress.SUMMARY)
        assertEquals(Outcome.UNCONFIRMED_ON, host.flow.outcomes[Feature.ADAPTIVE_VOLUME])
        assertEquals(1, writes.size)
    }

    @Test fun permissionLossOrAnotherSelectedHeadsetEndsWaitingWithoutAWrite() {
        choose(Feature.CONVERSATION)
        view.showStep(OnboardingProgress.SUMMARY, false)
        host.render(view, OnboardingProgress.SUMMARY, snapshot(), address, false)
        assertEquals(Outcome.UNCONFIRMED_ON, host.flow.outcomes[Feature.CONVERSATION])
        host.reset(emptySet())
        report(Feature.CONVERSATION, "confirmed", false)
        choose(Feature.CONVERSATION)
        host.render(view, OnboardingProgress.SUMMARY, snapshot(), "AA:BB:CC:DD:EE:02", true)
        assertEquals(Outcome.UNCONFIRMED_ON, host.flow.outcomes[Feature.CONVERSATION])
        assertEquals(2, writes.size)
    }

    @Test fun disconnectEndsTheWaitingRecordWithoutClaimingDeviceFailure() {
        choose(Feature.CONVERSATION)
        connected = false
        show(OnboardingProgress.SUMMARY)
        val outcome = host.flow.outcomes[Feature.CONVERSATION]
        assertNotEquals(Outcome.PENDING_ON, outcome)
        assertNotEquals(Outcome.FAILED, outcome)
        assertNotEquals(Outcome.CONFIRMED_ON, outcome)
    }

    @Test fun bluetoothChangesAreReadEvenWhenTheSelectedAddressAndPermissionAreUnchanged() {
        @Suppress("DEPRECATION") val adapter = BluetoothAdapter.getDefaultAdapter()
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        host.flow.beginChecks()
        assertEquals(OnboardingSetupChecks.Status.VERIFIED,
            host.checks(snapshot(), address, true)[OnboardingSetupChecks.Item.BLUETOOTH_POWER].status)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_OFF)
        assertEquals(OnboardingSetupChecks.Status.NEEDS_SETUP,
            host.checks(snapshot(), address, true)[OnboardingSetupChecks.Item.BLUETOOTH_POWER].status)
    }
}
