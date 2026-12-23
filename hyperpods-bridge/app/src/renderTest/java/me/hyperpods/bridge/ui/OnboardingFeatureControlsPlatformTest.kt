package me.hyperpods.bridge.ui

import android.app.Application
import android.os.Bundle
import android.os.SystemClock
import java.lang.reflect.Proxy
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec
import me.hyperpods.bridge.head.HeadSettings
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

/** Uses the real platform adapter. Only the already-bound service is replaced. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class OnboardingFeatureControlsPlatformTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val a = "AA:BB:CC:DD:EE:01"
    private val b = "AA:BB:CC:DD:EE:02"
    private lateinit var controls: OnboardingFeatureControls
    private lateinit var api: IAirPodsControl
    private val calls = mutableListOf<String>()
    private val writes = mutableListOf<Pair<String, String>>()
    private var live = a
    private var reported = a
    private var session = 1L
    private var enabled = true
    private var sample = 0
    private var onSample: (Int) -> Unit = {}
    private var afterWrite: () -> Unit = {}

    @Before fun bindService() {
        app.getSharedPreferences("head_gestures", 0).edit().clear().commit()
        api = Proxy.newProxyInstance(IAirPodsControl::class.java.classLoader, arrayOf(IAirPodsControl::class.java)) { _, method, args ->
            calls += method.name
            when (method.name) {
                "isConnected" -> true
                "getConnectedDeviceAddress" -> live
                "getModelNumber" -> "A3049"
                "getUiSnapshot" -> {
                    onSample(++sample)
                    val values = mutableMapOf(ControlUiSnapshot.MODEL_NUMBER to "A3049")
                    for (feature in listOf(Feature.ADAPTIVE_VOLUME, Feature.CONVERSATION)) {
                        values["setting_${feature.id}_state"] = "confirmed"
                        values["setting_${feature.id}_confirmed"] = enabled.toString()
                    }
                    ControlUiSnapshotCodec.encode(ControlUiSnapshot(session, SystemClock.elapsedRealtime(), reported, true, 0, textValues = values))
                }
                "setExtendedConfigJson" -> {
                    val edit = (me.hyperpods.bridge.backend.ScopedBooleanEditCodec.decode(requireNotNull(args).single() as String)
                        as me.hyperpods.bridge.backend.ScopedBooleanEditCodec.Decoded.Edit).value
                    if (!live.equals(edit.address, true) || session != edit.sessionId) return@newProxyInstance AirPodsResult.ERR_SUPERSEDED
                    writes += live to if (edit.id == "adaptive_volume") "setAdaptiveVolumeEnabled" else "setConversationalAwarenessEnabled"
                    enabled = edit.target
                    afterWrite()
                    AirPodsResult.OK
                }
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    java.lang.Float.TYPE -> 0f
                    String::class.java -> ""
                    else -> null
                }
            }
        } as IAirPodsControl
        HpControlBus.attach(api)
        controls = OnboardingFeatureControls(app)
        sample = 0
        calls.clear()
    }

    @After fun detach() {
        HpControlBus.attach(null)
        app.getSharedPreferences("head_gestures", 0).edit().clear().commit()
    }

    @Test fun headReturnsActualLocalMasterOnEntryReturnAndSkipWithoutEvenOneBinderRead() {
        val head = Feature.HEAD_GESTURES
        assertEquals(false, controls.read(head).value)
        assertTrue(HeadSettings(app).update(Bundle().apply { putBoolean("enabled", true) }))
        val saved = controls.read(head)
        assertEquals(Status.PHONE_PREFERENCE, saved.status)
        assertEquals(true, saved.value)
        assertEquals(true, controls.apply(head, null).value)
        assertEquals("head_gestures", controls.apply(head, false).detailPage)
        assertTrue(HeadSettings(app).enabled)
        assertTrue(calls.toString(), calls.isEmpty())
    }

    @Test fun staleAConfirmationDoesNotConsumeExplicitChoiceForBOnEitherHardwareFeature() {
        for (f in listOf(Feature.ADAPTIVE_VOLUME, Feature.CONVERSATION)) {
            live = a; reported = a; session = 1; enabled = true
            HpControlBus.notifyChanged()
            assertEquals(true, HpControlBus.setting(f.id).confirmedBoolean())
            live = b; reported = b; session = 2; enabled = false // intentionally no bus notification
            assertEquals(true, HpControlBus.setting(f.id).confirmedBoolean())
            assertEquals(false, controls.read(f).value)
            assertEquals(Status.DEVICE_CONFIRMED, controls.apply(f, true).status)
        }
        assertEquals(listOf(b to "setAdaptiveVolumeEnabled", b to "setConversationalAwarenessEnabled"), writes)
    }

    @Test fun mismatchedAddressMissingAddressAndMissingPhysicalSessionAreNotReadOrWritten() {
        val feature = Feature.ADAPTIVE_VOLUME
        for ((address, sid) in listOf(b to 1L, "" to 1L, a to 0L)) {
            live = address; session = sid; reported = a
            val state = controls.apply(feature, false)
            assertEquals(Status.UNREAD, state.status)
            assertNull(state.value)
            assertFalse(state.canSet(false))
        }
        assertTrue(writes.isEmpty())
    }

    @Test fun sameAddressReconnectBetweenSamplesCannotSettleThePreviousSession() {
        onSample = { if (it == 2) session = 2L }
        assertEquals(Status.UNREAD, controls.apply(Feature.CONVERSATION, false).status)
        assertTrue(writes.isEmpty())
    }

    @Test fun targetSwitchBeforeSetterDoesNotWriteTheNewOrOldHeadset() {
        onSample = { if (it == 3) { live = b; reported = b; session = 2L } }
        val result = controls.apply(Feature.CONVERSATION, false)
        assertEquals(Status.UNREAD, result.status)
        assertTrue(writes.isEmpty())
    }

    @Test fun matchingValueFromAnotherHeadsetAfterSubmissionIsNotConfirmation() {
        afterWrite = { live = b; reported = b; session = 2L }
        val result = controls.apply(Feature.ADAPTIVE_VOLUME, false)
        assertEquals(listOf(a to "setAdaptiveVolumeEnabled"), writes)
        assertEquals(Status.UNREAD, result.status)
        assertNull(result.value)
    }

    @Test fun theDisplayedTargetIsRecheckedAtApplyEntryBeforeAnySetter() {
        val feature = Feature.ADAPTIVE_VOLUME
        val displayed = controls.read(feature)
        live = b; reported = b; session = 2L
        val result = controls.apply(feature, false, expected = displayed.target)
        assertEquals(Status.UNREAD, result.status)
        assertTrue(writes.isEmpty())
    }
}
