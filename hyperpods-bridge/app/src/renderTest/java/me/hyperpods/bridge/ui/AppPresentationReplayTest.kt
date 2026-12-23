package me.hyperpods.bridge.ui

import android.app.Application
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Exercise real bus fan-out; the fake replaces only the service boundary. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class AppPresentationReplayTest {
    private val clients = mutableListOf<HpControlBus.Client>()
    @After fun cleanUp() {
        clients.forEach(HpControlBus::unregister)
        HpControlBus.attach(null)
    }

    private fun client(block: () -> Unit) {
        val client = object : HpControlBus.Client { override fun onHpStateChanged() = block() }
        clients.add(client)
        HpControlBus.register(client)
    }

    private class Control : IAirPodsControl.Default() {
        var connected = true
        var model = "A3049"
        var reads = 0
        var snapshots = 0
        var writes = 0
        var failure = false
        var snapshotAddress = "AA:BB:CC:DD:EE:01"
        override fun isConnected(): Boolean { reads++; return connected }
        override fun isCaseConnected(): Boolean { reads++; return connected }
        override fun getModelNumber(): String { reads++; return model }
        override fun getConnectedDeviceAddress(): String { reads++; return "AA:BB:CC:DD:EE:01" }
        override fun setToggle(id: String, value: Boolean): Int { writes++; return 0 }
        override fun getUiSnapshot(): android.os.Bundle {
            snapshots++
            if (failure) throw android.os.DeadObjectException()
            return ControlUiSnapshotCodec.encode(ControlUiSnapshot(1, 123, snapshotAddress, connected, 0,
                textValues = mapOf("model_number" to model, "setting_adaptive_strength_state" to "confirmed",
                    "setting_adaptive_strength_confirmed" to "75", "mode_operation_phase" to "idle",
                    "mode_operation_revision" to "0", "mode_operation_session" to "1",
                    "mode_operation_address" to "AA:BB:CC:DD:EE:01"),
                booleanValues = mapOf("case_connected" to connected), intValues = mapOf("noise_mode" to 3)))
        }
    }

    @Test fun fortyRowsShareOneCaptureAndDoNotPerformPerRowIdentityReads() {
        val control = Control()
        HpControlBus.attach(control)
        val observations = mutableListOf<String>()
        val states = mutableListOf<List<Any?>>()
        var renderReads = 0
        repeat(40) {
            client {
                val before = control.reads
                observations += HpControlBus.visibleModelNumber()
                states += listOf(HpControlBus.isConnected, HpControlBus.isCaseConnected,
                    HpControlBus.isModelKnown(), HpControlBus.supportsCapability("LISTENING_MODE"),
                    HpControlBus.supportsFeature("adaptive_strength"), HpControlBus.displayedNoiseMode(),
                    HpControlBus.displayedAdaptiveStrength().value)
                renderReads += control.reads - before
            }
        }
        val captures = control.snapshots
        HpControlBus.notifyChanged()
        assertEquals(40, observations.size)
        assertEquals(List(40) { listOf(true, true, true, true, true, 3, 75) }, states)
        assertEquals(1, control.snapshots - captures)
        println("APP_PRESENTATION rows=40 captures=${control.snapshots - captures} renderIdentityReads=$renderReads")
        assertEquals("Painting must consume the accepted frame", 0, renderReads)
    }

    @Test fun oneFanOutDoesNotMixModelsIfTheBackendChangesDuringPainting() {
        val control = Control()
        HpControlBus.attach(control)
        val models = mutableListOf<String>()
        client { models += HpControlBus.visibleModelNumber(); control.model = "A3063" }
        client { models += HpControlBus.visibleModelNumber() }
        HpControlBus.notifyChanged()
        assertEquals(listOf("A3049", "A3049"), models)
        models.clear()
        HpControlBus.notifyChanged()
        assertEquals(listOf("A3063", "A3063"), models)
    }

    @Test fun paintingCannotAuthorizeAWrittenCommandAfterDisconnection() {
        val control = Control()
        HpControlBus.attach(control)
        var result = 99
        client {
            control.connected = false
            result = HpControlBus.write { it.setToggle("allow_off", true) }
        }
        HpControlBus.notifyChanged()
        assertEquals(-1, result)
        assertEquals(0, control.writes)
        assertFalse(HpControlBus.supportsCapability("LISTENING_MODE"))
    }

    @Test fun failedAndWrongTargetCapturesCannotSupplyAPresentation() {
        val control = Control()
        HpControlBus.attach(control)
        var captured: ControlUiSnapshot? = null
        client { captured = HpControlBus.presentationSnapshot() }
        HpControlBus.notifyChanged()
        assertNotNull(captured)
        control.failure = true
        HpControlBus.notifyChanged()
        assertNull(captured)
        control.failure = false
        control.snapshotAddress = "AA:BB:CC:DD:EE:02"
        HpControlBus.notifyChanged()
        assertNull(captured)
        control.snapshotAddress = "AA:BB:CC:DD:EE:01"
        HpControlBus.notifyChanged()
        assertNotNull(captured)
    }

    @Test fun presentationIsNestedThreadLocalAndReleasedAfterAFailedClient() {
        val control = Control()
        HpControlBus.attach(control)
        var nested: ControlUiSnapshot? = null
        var frame: ControlUiSnapshot? = null
        val worker = java.util.concurrent.atomic.AtomicReference<ControlUiSnapshot?>()
        HpControlBus.withPresentation {
            frame = HpControlBus.presentationSnapshot()
            HpControlBus.withPresentation { nested = HpControlBus.presentationSnapshot() }
            Thread { worker.set(HpControlBus.presentationSnapshot()) }.apply { start(); join(5_000); assertFalse(isAlive) }
        }
        assertNotNull(frame)
        assertSame(frame, nested)
        assertNull(worker.get())
        assertNull(HpControlBus.presentationSnapshot())
        var later = 0
        client { error("broken row") }
        client { later++ }
        HpControlBus.notifyChanged()
        assertEquals(1, later)
        assertNull(HpControlBus.presentationSnapshot())
    }

    @Test fun anExplicitSessionInvalidationRevokesTheActivePresentation() {
        HpControlBus.attach(Control())
        HpControlBus.withPresentation {
            assertNotNull(HpControlBus.presentationSnapshot())
            HpControlBus.invalidateSession()
            assertNull(HpControlBus.presentationSnapshot())
        }
    }

    @Test fun oldServicesWithoutSnapshotsKeepTheirLiveGetterContract() {
        HpControlBus.attach(object : IAirPodsControl.Default() {
            override fun isConnected() = true
            override fun getModelNumber() = "A3049"
            override fun isCaseConnected() = true
        })
        var result: List<Any?> = emptyList()
        client { result = listOf(HpControlBus.visibleModelNumber(), HpControlBus.isCaseConnected,
            HpControlBus.supportsCapability("LISTENING_MODE"), HpControlBus.presentationSnapshot()) }
        HpControlBus.notifyChanged()
        assertEquals(listOf("A3049", true, true, null), result)
    }
}
