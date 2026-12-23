package me.hyperpods.bridge.ui

import android.Manifest
import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    qualifiers = "zh-rCN-w400dp-h900dp-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class PeerAudioActionTest {
    class Fixture : MainActivity() {
        @Volatile var current = me.hyperpods.bridge.service.EnhancementAccess.State(paused = false).append(ControlUiSnapshot(7, 100, "AA:BB:CC:DD:EE:FF", true, 0,
            mapOf("device_name" to "旅行耳机", "model_number" to "A3049",
                "peer_occupancy" to "remote_media", "peer_phase" to "idle", "peer_generation" to "9"),
            mapOf("peer_can_return" to true, "automatic_audio_return" to false)))
        @Volatile var returned: Triple<String, Long, Long>? = null
        @Volatile var returnCalls = 0
        @Volatile var legacyCalls = 0
        @Volatile var returnOnMainThread = true
        var policyWrite: Pair<String, Boolean>? = null
        private val api = object : IAirPodsControl.Default() {
            override fun getUiSnapshot() = ControlUiSnapshotCodec.encode(current)
            override fun isConnected() = current.connected
            override fun isCaseConnected() = true
            override fun getLinkState() = 0
            override fun getDeviceName() = "旅行耳机"
            override fun getModelNumber() = "A3049"
            override fun getModelName() = "AirPods Pro 2"
            override fun getFirmwareVersion() = ""
            override fun getSerialNumber() = ""
            override fun getConnectedDeviceAddress() = current.deviceAddress
            override fun getStatusMessage() = ""
            override fun takeOverAudio(): Int { legacyCalls++; return AirPodsResult.OK }
            override fun returnAudio(address: String, sessionId: Long, occupancyGeneration: Long): Int {
                returnOnMainThread = Looper.myLooper() == Looper.getMainLooper()
                returnCalls++
                returned = Triple(address, sessionId, occupancyGeneration)
                current = current.copy(textValues = current.textValues + ("peer_phase" to "requesting"),
                    booleanValues = current.booleanValues + ("peer_can_return" to false))
                return AirPodsResult.OK
            }
            override fun setToggle(id: String, enabled: Boolean): Int {
                policyWrite = id to enabled
                current = current.copy(booleanValues = current.booleanValues + (id to enabled))
                return AirPodsResult.OK
            }
        }
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_HyperPodsBridge)
            super.onCreate(savedInstanceState)
        }
        override fun previewControl() = api
        override fun requestAppState(requestId: String) = Unit
    }

    @Before fun setup() {
        HpControlBus.attach(null)
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(
            Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
    }
    @After fun reset() { HpControlBus.attach(null) }

    @Test fun actualHomeActionUsesScopedIpcAndAcceptedIsStillPending() {
        me.hyperpods.bridge.service.PeerIslandPreferences.setEnabled(RuntimeEnvironment.getApplication(), false)
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            val card = activity.findViewById<PeerAudioCardView>(R.id.peerAudioCard)
            val button = descendants(card).filterIsInstance<Button>().single()
            assertTrue(button.performClick())
            await { activity.returned != null && button.visibility == View.GONE }
            assertEquals(Triple("AA:BB:CC:DD:EE:FF", 7L, 9L), activity.returned)
            assertEquals(0, activity.legacyCalls)
            assertFalse(activity.returnOnMainThread)
            val labels = descendants(card).filterIsInstance<TextView>().map { it.text.toString() }
            assertTrue(labels.contains(activity.getString(R.string.peer_audio_returning)))
            assertFalse(labels.contains(activity.getString(R.string.peer_audio_confirmed)))
            button.performClick()
            shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
            assertEquals("Requesting state cannot duplicate submission", 1, activity.returnCalls)
        } finally { controller.close() }
    }

    @Test fun aRenderedGenerationCannotWriteAfterTheEarphoneStateChanges() {
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            val button = descendants(activity.findViewById<PeerAudioCardView>(R.id.peerAudioCard))
                .filterIsInstance<Button>().single()
            activity.current = activity.current.copy(textValues = activity.current.textValues + ("peer_generation" to "10"))
            button.performClick()
            await { MainActivity::class.java.getDeclaredField("peerReturnDispatching")
                .apply { isAccessible = true }.get(activity) == null }
            assertNull(activity.returned)
            assertEquals(0, activity.legacyCalls)
        } finally { controller.close() }
    }

    @Test fun leavingThePageRetiresItsReturnAction() {
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            val oldButton = descendants(activity.findViewById<PeerAudioCardView>(R.id.peerAudioCard))
                .filterIsInstance<Button>().single()
            activity.openPage("sounds")
            shadowOf(Looper.getMainLooper()).idleFor(400, TimeUnit.MILLISECONDS)
            oldButton.performClick()
            assertNull(activity.returned)
            assertEquals(0, activity.legacyCalls)
        } finally { controller.close() }
    }

    @Test fun automaticReturnUsesTheLocalPolicySetterWithoutConnectingOrTakingOver() {
        me.hyperpods.bridge.service.PeerIslandPreferences.setEnabled(RuntimeEnvironment.getApplication(), false)
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            activity.openPage("connect")
            shadowOf(Looper.getMainLooper()).idleFor(400, TimeUnit.MILLISECONDS)
            val choices = descendants(activity.findViewById<AutomaticReturnView>(R.id.automaticReturnPolicy))
                .filterIsInstance<IosOptionRow>()
            choices[1].performClick()
            assertEquals("automatic_audio_return" to true, activity.policyWrite)
            assertNull(activity.returned)
            assertEquals(0, activity.legacyCalls)
            assertTrue(choices[1].isSelected)
        } finally { controller.close() }
    }

    @Test fun detachedPolicyCannotChangeThePhoneSettingAndAnUnreadValueCannotBeOverwritten() {
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            activity.openPage("connect")
            shadowOf(Looper.getMainLooper()).idleFor(400, TimeUnit.MILLISECONDS)
            val policy = activity.findViewById<AutomaticReturnView>(R.id.automaticReturnPolicy)
            val automatic = descendants(policy).filterIsInstance<IosOptionRow>()[1]
            assertTrue(automatic.isEnabled)
            val current = activity.current
            activity.current = current.copy(booleanValues = current.booleanValues - "automatic_audio_return")
            automatic.performClick()
            assertNull(activity.policyWrite)
            activity.current = current
            activity.openPage("sounds")
            shadowOf(Looper.getMainLooper()).idleFor(400, TimeUnit.MILLISECONDS)
            policy.onChoose?.invoke(true)
            assertNull(activity.policyWrite)
        } finally { controller.close() }
    }

    private fun await(predicate: () -> Boolean) {
        repeat(100) {
            shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
            if (predicate()) return
            Thread.sleep(5)
        }
        assertTrue("Asynchronous return result", predicate())
    }
    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
}
