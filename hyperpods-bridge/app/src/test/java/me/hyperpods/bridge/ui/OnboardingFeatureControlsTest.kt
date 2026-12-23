package me.hyperpods.bridge.ui

import java.lang.reflect.Proxy
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.backend.SharedSettingUi
import me.hyperpods.bridge.ui.OnboardingFeatureControls.Block
import me.hyperpods.bridge.ui.OnboardingFeatureControls.Feature
import me.hyperpods.bridge.ui.OnboardingFeatureControls.State
import me.hyperpods.bridge.ui.OnboardingFeatureControls.Status
import org.junit.Assert.*
import org.junit.Test

class OnboardingFeatureControlsTest {
    private fun phone(f: Feature, value: Boolean) = OnboardingFeatureControls.preference(f, value)
    private fun shared(value: SharedSettingUi, gate: Block = Block.NONE) =
        OnboardingFeatureControls.shared(Feature.CONVERSATION, value, gate)
    private fun confirmed(value: Boolean) = shared(SharedSettingUi(SharedSettingUi.Phase.CONFIRMED, confirmed = value.toString()))

    @Test fun sixStableFeatureIdsInGuideOrder() {
        assertEquals(listOf("adaptive_volume", "head_gestures", "lid_island_enabled", "lid_popup_enabled", "multi_device", "conversation"),
            Feature.entries.map { it.id })
    }

    @Test fun actualDeviceDispatchUsesOnlyThreeNamedSettersAndPassesBothBooleanValues() {
        val calls = mutableListOf<Pair<String, Boolean>>()
        val api = Proxy.newProxyInstance(IAirPodsControl::class.java.classLoader, arrayOf(IAirPodsControl::class.java)) { _, method, args ->
            calls += method.name to (requireNotNull(args).single() as Boolean)
            AirPodsResult.ERR_BUSY
        } as IAirPodsControl
        val methods = mapOf(Feature.ADAPTIVE_VOLUME to "setAdaptiveVolumeEnabled", Feature.CONVERSATION to "setConversationalAwarenessEnabled",
            Feature.MULTI_DEVICE to "setMultiDeviceEnabled")
        for ((f, name) in methods) for (v in listOf(false, true)) {
            assertEquals(AirPodsResult.ERR_BUSY, OnboardingFeatureControls.deviceWrite(api, f, v))
            assertEquals(name to v, calls.last())
        }
        for (f in Feature.entries - methods.keys) {
            assertEquals(AirPodsResult.ERR_INVALID_ARG, OnboardingFeatureControls.deviceWrite(api, f, true))
        }
        assertEquals(6, calls.size)
    }

    @Test fun enteringRefreshingAndSkippingEveryFeatureNeverSubmitsAnything() {
        val writes = mutableListOf<Feature>()
        val controls = OnboardingFeatureControls({ phone(it, false) }, { s, _ -> writes += s.feature; AirPodsResult.OK })
        for (feature in Feature.entries) {
            repeat(3) { controls.read(feature) }
            assertEquals(false, controls.apply(feature, null).value)
        }
        assertTrue(writes.isEmpty())
    }

    @Test fun sourceOfEachEarphoneValueIsPreservedAndHistoryIsNeverLiveConfirmation() {
        val phase = SharedSettingUi.Phase.RECALLED
        assertEquals(Status.UNREAD, shared(SharedSettingUi()).status)
        assertNull(shared(SharedSettingUi()).value)
        assertEquals(Status.DEVICE_CONFIRMED, confirmed(true).status)
        assertEquals(Status.LAST_READ, shared(SharedSettingUi(phase, confirmed = "false")).status)
        assertEquals(Status.LAST_SET, shared(SharedSettingUi(phase, confirmed = "true", recalledApplied = true)).status)
        assertEquals(Status.LOCAL_PROFILE, shared(SharedSettingUi(SharedSettingUi.Phase.LOCAL, local = "true")).status)
        assertEquals(Status.FAILED, shared(SharedSettingUi(phase, confirmed = "true", writeFailed = true)).status)
        val disconnected = shared(SharedSettingUi(phase, confirmed = "false"), Block.DISCONNECTED)
        assertEquals(Status.LAST_READ, disconnected.status)
        assertFalse(disconnected.canSet(true))
        assertNull(shared(SharedSettingUi(SharedSettingUi.Phase.CONFIRMED, confirmed = "true"), Block.DISCONNECTED).value)
    }

    @Test fun unknownUnsupportedDisconnectedAndPendingAreNotSwitchesAndDoNotWrite() {
        var writes = 0
        for (gate in listOf(Block.UNREAD, Block.MODEL_UNKNOWN, Block.UNSUPPORTED, Block.DISCONNECTED, Block.PENDING)) {
            val state = State(Feature.CONVERSATION, if (gate == Block.PENDING) Status.PENDING else Status.UNREAD, true, gate)
            val controls = OnboardingFeatureControls({ state }, { _, _ -> writes++; AirPodsResult.OK })
            assertEquals(gate, controls.apply(state.feature, false).block)
            assertFalse(state.canSet(true))
        }
        assertEquals(0, writes)
    }

    @Test fun missingServiceAndPhoneGatesNeverInventAnOffStateOrRequestAccess() {
        var writes = 0
        val unavailable = OnboardingFeatureControls({ throw IllegalStateException("unbound") }, { _, _ -> writes++; 0 })
        val state = unavailable.apply(Feature.ADAPTIVE_VOLUME, true)
        assertNull(state.value)
        assertEquals(Block.UNREAD, state.block)
        assertEquals(0, writes)
        val head = OnboardingFeatureControls.preference(Feature.HEAD_GESTURES, null)
        assertEquals(Status.UNREAD, head.status)
        assertEquals("head_gestures", head.detailPage)
        val sharing = OnboardingFeatureControls.preference(Feature.MULTI_DEVICE, false, Block.DISCONNECTED, enhancementActive = false)
        assertEquals(Block.DISCONNECTED, sharing.block)
        assertFalse(sharing.canSet(true))
    }

    @Test fun acceptedButStaleReadbackIsPendingAndConfirmedRefreshDoesNotResend() {
        var state = confirmed(false)
        var writes = 0
        val controls = OnboardingFeatureControls({ state }, { _, _ -> writes++; AirPodsResult.OK })
        val accepted = controls.apply(Feature.CONVERSATION, true)
        assertEquals(Status.PENDING, accepted.status)
        assertFalse(accepted.canSet(false))
        state = shared(SharedSettingUi(SharedSettingUi.Phase.REQUESTED, target = "true", confirmed = "false"))
        assertEquals(Status.PENDING, controls.apply(Feature.CONVERSATION, true).status)
        state = confirmed(true)
        assertEquals(Status.DEVICE_CONFIRMED, controls.read(Feature.CONVERSATION).status)
        controls.apply(Feature.CONVERSATION, true)
        assertEquals(1, writes)
    }

    @Test fun headMasterIsObservedOnReturnButSetupIsOnlyAvailableOnItsOwnPage() {
        var enabled = false
        var writes = 0
        val controls = OnboardingFeatureControls({ phone(it, enabled) }, { _, _ -> writes++; 0 })
        assertEquals("head_gestures", controls.apply(Feature.HEAD_GESTURES, true).detailPage)
        enabled = true
        assertEquals(true, controls.read(Feature.HEAD_GESTURES).value)
        assertEquals(Status.PHONE_PREFERENCE, controls.read(Feature.HEAD_GESTURES).status)
        assertEquals(0, writes)
    }

    @Test fun popupAndIslandStayIndependentAndInactiveEnhancementStillAllowsDisablingIsland() {
        val values = mutableMapOf(Feature.LID_ISLAND to true, Feature.LID_POPUP to false)
        val writes = mutableListOf<Pair<Feature, Boolean>>()
        val controls = OnboardingFeatureControls({ f -> OnboardingFeatureControls.preference(f, values.getValue(f),
            enhancementActive = false, popupEnabled = values[Feature.LID_POPUP] == true)
        }, { s, v -> writes += s.feature to v; values[s.feature] = v; AirPodsResult.OK })
        assertFalse(controls.read(Feature.LID_ISLAND).canSet(true))
        assertEquals("system_enhancements", controls.read(Feature.LID_ISLAND).detailPage)
        assertEquals(Status.PHONE_PREFERENCE, controls.apply(Feature.LID_POPUP, true).status)
        assertTrue(controls.read(Feature.LID_ISLAND).popupTakesPriority)
        assertEquals(true, values[Feature.LID_ISLAND])
        assertEquals(false, controls.apply(Feature.LID_ISLAND, false).value)
        controls.apply(Feature.LID_ISLAND, true)
        assertEquals(listOf(Feature.LID_POPUP to true, Feature.LID_ISLAND to false), writes)
    }

    @Test fun multiDeviceReadbackProvesOnlySharingPreferenceAndARejectedOrUnobservedWriteIsNotSuccess() {
        var value = false
        var code = AirPodsResult.ERR_ENHANCEMENT_NOT_ENABLED
        var returnPreference = false
        val controls = OnboardingFeatureControls({ f -> phone(f, value) }, { _, v ->
            if (code == AirPodsResult.OK && returnPreference) value = v
            code
        })
        val failed = controls.apply(Feature.MULTI_DEVICE, true)
        assertEquals(Status.FAILED, failed.status)
        assertEquals(AirPodsResult.ERR_ENHANCEMENT_NOT_ENABLED, failed.errorCode)
        assertEquals(false, failed.value)
        code = AirPodsResult.OK
        assertEquals(Status.UNREAD, controls.apply(Feature.MULTI_DEVICE, true).status)
        returnPreference = true
        val saved = controls.apply(Feature.MULTI_DEVICE, true)
        assertEquals(Status.PHONE_PREFERENCE, saved.status)
        assertEquals(true, saved.value)
    }
}
