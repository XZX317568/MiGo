package me.hyperpods.bridge.ui

import android.app.Application
import android.os.SystemClock
import java.lang.reflect.Proxy
import java.time.Duration
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec
import me.hyperpods.bridge.protocol.SessionSettingsControllerTest
import me.hyperpods.bridge.protocol.bluetooth.AACPManager
import me.hyperpods.bridge.ui.OnboardingFeatureControls.Feature
import me.hyperpods.bridge.ui.OnboardingFeatureControls.Status
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock

/** Real guide adapter and real settings controller; only Binder and wire I/O are recorded. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class BoundaryOnboardingReplayTest {
    private val fixture = SessionSettingsControllerTest.Fixture()
    private val a = "AA:BB:CC:DD:EE:01"
    private val b = "AA:BB:CC:DD:EE:02"
    private val writes = mutableListOf<Pair<String, Long>>()
    private var samples = 0
    private var replaceAfterFinalRead = false
    private var replaceWithSameAddress = false
    private var switchOnNextAddressRead = false
    private lateinit var controls: OnboardingFeatureControls

    @Before fun prepare() {
        fixture.deviceAddress = a
        fixture.settingsAddress = a
        report(false)
        val api = Proxy.newProxyInstance(IAirPodsControl::class.java.classLoader,
            arrayOf(IAirPodsControl::class.java)) { _, method, args ->
            when (method.name) {
                "isConnected" -> fixture.connected
                "getConnectedDeviceAddress" -> {
                    val result = fixture.deviceAddress
                    if (switchOnNextAddressRead) {
                        switchOnNextAddressRead = false
                        fixture.deviceAddress = if (replaceWithSameAddress) a else b
                        fixture.settingsAddress = fixture.deviceAddress
                        fixture.sessionId++
                        report(false)
                    }
                    result
                }
                "getModelNumber" -> fixture.modelNumber
                "getUiSnapshot" -> {
                    if (++samples == 3 && replaceAfterFinalRead) switchOnNextAddressRead = true
                    ControlUiSnapshotCodec.encode(ControlUiSnapshot(fixture.sessionId,
                        SystemClock.elapsedRealtime(), fixture.deviceAddress, fixture.connected, 0,
                        textValues = fixture.controller.settingStatusFields() +
                            (ControlUiSnapshot.MODEL_NUMBER to fixture.modelNumber)))
                }
                "setAdaptiveVolumeEnabled" -> {
                    writes += fixture.deviceAddress to fixture.sessionId
                    fixture.controller.setAdaptiveVolume(args!![0] as Boolean)
                }
                "setExtendedConfigJson" -> {
                    val edit = (me.hyperpods.bridge.backend.ScopedBooleanEditCodec.decode(args!![0] as String)
                        as me.hyperpods.bridge.backend.ScopedBooleanEditCodec.Decoded.Edit).value
                    val before = fixture.wire.commands.size
                    val result = fixture.controller.applyScopedBooleanEdit(edit)
                    if (fixture.wire.commands.size > before) writes += fixture.deviceAddress to fixture.sessionId
                    result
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
        controls = OnboardingFeatureControls(RuntimeEnvironment.getApplication())
        samples = 0
    }

    private fun report(value: Boolean) = fixture.report(
        AACPManager.Companion.ControlCommandIdentifiers.ADAPTIVE_VOLUME_CONFIG.value.toInt(),
        if (value) 1 else 2)

    @After fun release() { HpControlBus.attach(null) }

    private fun checkGuideReply(reply: Boolean?) {
        val context = android.view.ContextThemeWrapper(RuntimeEnvironment.getApplication(),
            me.hyperpods.bridge.R.style.Theme_HyperPodsBridge)
        val view = OnboardingView(context)
        val host = OnboardingFlowHost(context)
        val feature = Feature.ADAPTIVE_VOLUME
        fun show(step: Int) {
            view.showStep(step, false)
            host.render(view, step, ControlUiSnapshotCodec.decode(HpControlBus.api!!.uiSnapshot!!), a, true)
        }
        show(OnboardingProgress.FIRST_FEATURE + feature.ordinal)
        view.onFeatureChoice = { host.choose(view, feature, it) }
        view.onContinue = { if (host.keep(feature)) show(OnboardingProgress.SUMMARY) }
        assertTrue(view.findViewWithTag<android.view.View>("setup-choice-on").performClick())
        assertTrue(writes.isEmpty())
        assertTrue(view.findViewWithTag<android.view.View>("onboarding-primary").performClick())
        assertEquals(OnboardingSetupFlow.Outcome.SENT_ON, host.flow.outcomes[feature])
        assertNotNull(view.findViewWithTag<android.view.View>("onboarding-summary-tier-badge"))
        if (reply == null) ShadowSystemClock.advanceBy(Duration.ofSeconds(16)) else report(reply)
        show(OnboardingProgress.SUMMARY)
        val expected = when (reply) {
            true -> OnboardingSetupFlow.Outcome.CONFIRMED_ON
            false, null -> OnboardingSetupFlow.Outcome.UNCONFIRMED_ON
        }
        assertEquals(expected, host.flow.outcomes[feature])
        assertEquals(listOf(0x26 to listOf(1)), fixture.wire.commands)
        assertEquals(1, fixture.wire.notifications)
        show(OnboardingProgress.FIRST_FEATURE + feature.ordinal)
        assertTrue(view.findViewWithTag<android.view.View>("setup-choice-off").isEnabled)
        assertTrue(view.findViewWithTag<android.view.View>("setup-choice-on").isEnabled)
        assertEquals(1, writes.size)
    }

    @Test fun guideConfirmsOnlyAfterMatchingReport() = checkGuideReply(true)
    @Test fun guideRemainsUsableWhenDeviceReportsOff() = checkGuideReply(false)
    @Test fun guideDoesNotClaimSuccessOrReplayOnSilence() = checkGuideReply(null)

    @Test fun normalWriteAndActualReadbackRemainUsable() {
        assertEquals(Status.LAST_SET, controls.apply(Feature.ADAPTIVE_VOLUME, true).status)
        assertEquals(listOf(a to 17L), writes)
        report(true)
        assertEquals(Status.DEVICE_CONFIRMED, controls.read(Feature.ADAPTIVE_VOLUME).status)
        assertTrue(controls.read(Feature.ADAPTIVE_VOLUME).canSet(false))
    }

    @Test fun replacementAfterLastAddressReadMustNotReceiveOldChoice() {
        replaceAfterFinalRead = true
        val result = controls.apply(Feature.ADAPTIVE_VOLUME, true)
        println("AUDIT target-switch writes=$writes result=${result.status} wire=${fixture.wire.commands}")
        assertTrue("Old choice reached replacement headset: $writes", writes.isEmpty())
    }

    @Test fun sameAddressReconnectAfterLastAddressReadMustNotReceiveOldChoice() {
        replaceAfterFinalRead = true
        replaceWithSameAddress = true
        val result = controls.apply(Feature.ADAPTIVE_VOLUME, true)
        println("AUDIT same-address writes=$writes result=${result.status}")
        assertTrue("Old choice reached replacement physical session: $writes", writes.isEmpty())
    }

    @Test fun missingReadbackMustEventuallyReleaseGuideControls() {
        assertEquals(Status.LAST_SET, controls.apply(Feature.ADAPTIVE_VOLUME, true).status)
        ShadowSystemClock.advanceBy(Duration.ofMinutes(30))
        val later = controls.read(Feature.ADAPTIVE_VOLUME)
        println("AUDIT no-readback after30min=${later.status} block=${later.block} " +
            "on=${later.canSet(true)} off=${later.canSet(false)} state=${fixture.controller.settingStatusFields()["setting_adaptive_volume_state"]}")
        assertNotEquals("Still indefinitely pending after 30 minutes", Status.PENDING, later.status)
        assertEquals(Status.LAST_SET, later.status)
        assertTrue(later.canSet(true)); assertTrue(later.canSet(false))
        assertEquals("Timeout must not replay a write", 1, writes.size)
        assertEquals(Status.LAST_SET, controls.apply(Feature.ADAPTIVE_VOLUME, false).status)
        assertEquals(2, writes.size)
    }
}
