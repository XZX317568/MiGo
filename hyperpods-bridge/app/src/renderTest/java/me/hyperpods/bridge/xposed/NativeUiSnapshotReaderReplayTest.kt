package me.hyperpods.bridge.xposed

import android.app.Application
import android.os.Binder
import android.os.Bundle
import android.os.DeadObjectException
import android.os.Looper
import android.os.Parcel
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeUiSnapshotReaderReplayTest {
    @Test fun versionMetadataIsOptionalForOldServicesAndSurvivesEnrichment() {
        val version = me.hyperpods.bridge.backend.ControlSnapshotVersion("service", 7)
        val current = snapshot().copy(version = version).serviceValues("sent", false)
        val wire = ControlUiSnapshotCodec.encode(current)
        assertEquals(1, wire.getInt("schemaVersion"))
        assertEquals(version, ControlUiSnapshotCodec.decode(wire).version)
        wire.remove("captureOwner"); wire.remove("captureSequence")
        assertNull(ControlUiSnapshotCodec.decode(wire).version)
        wire.putString("captureOwner", "service")
        try { ControlUiSnapshotCodec.decode(wire); fail("partial metadata") } catch (_: IllegalArgumentException) {}
        wire.putInt("captureSequence", 7)
        try { ControlUiSnapshotCodec.decode(wire); fail("wrong type") } catch (_: IllegalArgumentException) {}
        wire.putLong("captureSequence", 0)
        try { ControlUiSnapshotCodec.decode(wire); fail("invalid sequence") } catch (_: IllegalArgumentException) {}
    }

    @Test fun olderPublicationCannotReplaceLatestValueButANewBindingCanRestartSequence() {
        fun versioned(sequence: Long, value: Int, owner: String = "one") = snapshot(strength = value)
            .copy(version = me.hyperpods.bridge.backend.ControlSnapshotVersion(owner, sequence))
        var state = versioned(7, 75)
        val received = mutableListOf<ControlUiSnapshot?>()
        val h = Harness({ state })
        val old = h.reader.subscribe(Api(), received::add)
        h.cycle()
        state = versioned(6, 25)
        old.request(); h.cycle()
        assertEquals(1, received.size)
        assertEquals(75, old.snapshot!!.intValues["adaptive_strength"])
        state = snapshot(strength = 0)
        old.request(); h.cycle()
        assertEquals(1, received.size)
        state = versioned(8, 100)
        old.request(); h.cycle()
        assertEquals(100, old.snapshot!!.intValues["adaptive_strength"])
        old.close()
        state = versioned(1, 50, "two")
        val current = h.reader.subscribe(Api(), received::add)
        h.cycle()
        assertEquals(50, current.snapshot!!.intValues["adaptive_strength"])
    }

    private fun snapshot(session: Long = 1, address: String = "A", strength: Int = -1) = ControlUiSnapshot(
        session, 123, address, true, 0, mapOf("model_number" to "A3049", "status" to "ready"),
        mapOf("conversation" to true), mapOf("adaptive_strength" to strength), mapOf("allow_off" to false))

    private class Api : IAirPodsControl.Default() {
        private val binder = Binder().apply { attachInterface(this@Api, NativeUiSnapshotTransaction.DESCRIPTOR) }
        override fun asBinder() = binder
    }
    private class Harness(load: (IAirPodsControl) -> ControlUiSnapshot,
                          legacy: (IAirPodsControl) -> ControlUiSnapshot = { error("unexpected legacy") }) {
        val timers = ArrayDeque<Runnable>()
        val workers = ArrayDeque<Runnable>()
        val ui = ArrayDeque<Runnable>()
        val errors = mutableListOf<Throwable>()
        val reader = NativeUiSnapshotReader({ task, delay -> assertEquals(80L, delay); timers.add(task) },
            { workers.add(it) }, { ui.add(it) }, load, legacy, { errors.add(it) })
        fun begin() = timers.removeFirst().run()
        fun work() { Thread(workers.removeFirst(), "snapshot-test-worker").apply { start(); join(5_000); assertFalse(isAlive) } }
        fun deliver() { while (ui.isNotEmpty()) ui.removeFirst().run() }
        fun cycle() { begin(); work(); deliver() }
    }

    @Test fun codecRoundTripKeepsMissingValuesUnknownAndPreservesSentinels() {
        val original = snapshot(strength = -1)
        val decoded = ControlUiSnapshotCodec.decode(ControlUiSnapshotCodec.encode(original))
        assertEquals(1L, decoded.sessionId)
        assertEquals(123L, decoded.capturedAtElapsedMs)
        assertEquals(original.textValues, decoded.textValues)
        assertEquals(original.booleanValues, decoded.booleanValues)
        assertEquals(-1, decoded.intValues["adaptive_strength"])
        assertFalse(decoded.booleanValues.containsKey("ear_detection"))
        assertFalse(decoded.choices.containsKey("volume_swipe_interval"))
        assertEquals(false, decoded.toggles["allow_off"])
        val mutable = linkedMapOf("value" to 9)
        val immutable = ControlUiSnapshot(1, 0, "", false, 2, intValues = mutable)
        mutable["value"] = 0
        assertEquals(9, immutable.intValues["value"])
        try { (immutable.intValues as MutableMap)["value"] = 2; fail() } catch (_: UnsupportedOperationException) {}
    }

    @Test fun codecRejectsUnsupportedSchemaAndWrongTypesInsteadOfFalseOrZero() {
        val bundle = ControlUiSnapshotCodec.encode(snapshot())
        bundle.putInt("schemaVersion", 2)
        try { ControlUiSnapshotCodec.decode(bundle); fail() } catch (_: IllegalArgumentException) {}
        bundle.putInt("schemaVersion", 1)
        bundle.putBundle("booleanValues", Bundle().apply { putInt("conversation", 0) })
        try { ControlUiSnapshotCodec.decode(bundle); fail() } catch (_: IllegalArgumentException) {}
        bundle.remove("connected")
        try { ControlUiSnapshotCodec.decode(bundle); fail() } catch (_: IllegalArgumentException) {}
    }

    @Test fun twoPagesShareOneCallAndUnchangedCapturesDoNotRequireRemoteGetterReads() {
        var calls = 0
        val h = Harness({ assertNotSame(Looper.getMainLooper(), Looper.myLooper()); calls++; snapshot() })
        val api = Api()
        val received = mutableListOf<ControlUiSnapshot?>()
        val one = h.reader.subscribe(api, received::add)
        val two = h.reader.subscribe(api, received::add)
        repeat(100) { one.request(); two.request() }
        assertEquals(1, h.timers.size)
        h.cycle()
        assertEquals(1, calls)
        assertEquals(2, received.size)
        assertSame(one.snapshot, two.snapshot)
        assertEquals(0, h.timers.size)
    }

    @Test fun arbitrarilyManyCallbacksDuringAReadCreateOnlyOneFollowUp() {
        var calls = 0
        val h = Harness({ calls++; snapshot() })
        val page = h.reader.subscribe(Api()) {}
        h.begin()
        repeat(10_000) { page.request() }
        assertEquals(1, h.workers.size)
        assertTrue(h.timers.isEmpty())
        h.work(); h.deliver()
        assertEquals(1, h.timers.size)
        h.cycle()
        assertEquals(2, calls)
        assertTrue(h.timers.isEmpty())
    }

    @Test fun disconnectAndTargetChangesRevokeBothQueuedAndAlreadyCompletedResults() {
        val h = Harness({ snapshot() })
        val received = mutableListOf<ControlUiSnapshot?>()
        val page = h.reader.subscribe(Api(), received::add)
        h.begin(); h.work()
        page.invalidate(); page.request()
        h.deliver()
        assertTrue(received.isEmpty())
        assertNull(page.snapshot)
        h.cycle()
        assertEquals(1, received.size)
    }

    @Test fun closingAndRebindingTheSameBinderDoesNotCreateConcurrentReadersOrReviveThePage() {
        var calls = 0
        val h = Harness({ calls++; snapshot() })
        val api = Api()
        var oldReceives = 0
        val old = h.reader.subscribe(api) { oldReceives++ }
        h.begin()
        old.close()
        var newReceives = 0
        val current = h.reader.subscribe(api) { newReceives++ }
        assertEquals(1, h.workers.size)
        assertTrue(h.timers.isEmpty())
        h.work(); h.deliver()
        assertEquals(0, oldReceives)
        assertEquals(0, newReceives)
        h.cycle()
        assertEquals(1, newReceives)
        assertEquals(2, calls)
        current.close()
    }

    @Test fun replacingTheBinderCannotDeliverOldStateToANewBinding() {
        val h = Harness({ snapshot() })
        var old = 0
        val before = h.reader.subscribe(Api()) { old++ }
        h.begin()
        before.close()
        var current = 0
        h.reader.subscribe(Api()) { current++ }
        h.work(); h.deliver()
        assertEquals(0, old)
        h.cycle()
        assertEquals(1, current)
    }

    @Test fun physicalSessionAndLocalOperationTokensProtectSameAddressReconnectAndOptimism() {
        var session = 1L
        val h = Harness({ snapshot(session) })
        val received = mutableListOf<ControlUiSnapshot?>()
        val page = h.reader.subscribe(Api(), received::add)
        h.cycle()
        page.request(); h.begin(); h.work()
        page.changed(); page.request()
        h.deliver()
        assertEquals(1, received.size)
        assertEquals(1L, page.snapshot!!.sessionId) // displayed state retained during the operation
        session = 2
        h.cycle()
        assertEquals("same address, different physical generation", 2L, page.snapshot!!.sessionId)
        assertEquals("A", page.snapshot!!.deviceAddress)
    }

    @Test fun onlyExplicitUnsupportedProbesOncePerBinderAndSurvivesPageRecreation() {
        var probes = 0
        var legacyReads = 0
        val h = Harness({ probes++; throw NativeUiSnapshotTransaction.Unsupported() }, { legacyReads++; snapshot() })
        val api = Api()
        val page = h.reader.subscribe(api) {}
        h.cycle(); page.request(); h.cycle(); page.close()
        h.reader.subscribe(api) {}; h.cycle()
        assertEquals(1, probes)
        assertEquals(3, legacyReads)
        assertTrue(h.errors.isEmpty())
    }

    @Test fun deathPermissionAndDecodeErrorsNeverEnableLegacyReads() {
        listOf(DeadObjectException(), SecurityException("refused"), IllegalArgumentException("bad schema")).forEach { failure ->
            var legacy = 0
            val h = Harness({ throw failure }, { legacy++; snapshot() })
            val page = h.reader.subscribe(Api()) {}
            h.cycle(); page.request(); h.cycle()
            assertNull(page.snapshot)
            assertEquals(0, legacy)
            assertEquals(listOf(failure, failure), h.errors)
        }
    }

    @Test fun realBinderReturnFalseIsTheOnlyUnknownTransactionSignal() {
        var calls = 0
        val remote = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                assertEquals(NativeUiSnapshotTransaction.CODE, code)
                data.enforceInterface(NativeUiSnapshotTransaction.DESCRIPTOR)
                calls++
                return false
            }
        }
        val api = IAirPodsControl.Stub.asInterface(remote)
        try { NativeUiSnapshotTransaction.read(api); fail() } catch (_: NativeUiSnapshotTransaction.Unsupported) {}
        assertEquals(1, calls)
    }

    @Test fun synchronousHostCallbacksCanInvalidateWithoutWaitingForTheReaderMonitor() {
        val h = Harness({ snapshot() })
        lateinit var page: NativeUiSnapshotReader.Subscription
        var rendered = 0
        page = h.reader.subscribe(Api()) {
            val completed = java.util.concurrent.CountDownLatch(1)
            Thread { page.changed(); completed.countDown() }.start()
            assertTrue("host callback must not be trapped behind the render monitor",
                completed.await(2, java.util.concurrent.TimeUnit.SECONDS))
            rendered++
        }
        h.cycle()
        assertEquals(1, rendered)
        assertTrue(h.errors.isEmpty())
    }

    @Test fun aPausedOnlyConsumerCancelsScheduledReadsAndResumeRequestsFreshState() {
        var calls = 0
        val h = Harness({ calls++; snapshot() })
        val page = h.reader.subscribe(Api()) {}
        page.setActive(false)
        h.begin()
        assertTrue(h.workers.isEmpty())
        repeat(100) { page.changed(); page.request() }
        assertTrue(h.timers.isEmpty())
        assertNull(page.snapshot)
        page.setActive(true)
        h.cycle()
        assertEquals(1, calls)
        assertNotNull(page.snapshot)
    }

    @Test fun pausingOnePageDoesNotSuspendAnotherConsumerOfTheSameBinder() {
        var calls = 0
        val h = Harness({ calls++; snapshot() })
        val api = Api()
        var hiddenReceives = 0
        var visibleReceives = 0
        val hidden = h.reader.subscribe(api) { hiddenReceives++ }
        val visible = h.reader.subscribe(api) { visibleReceives++ }
        hidden.setActive(false)
        h.cycle()
        assertEquals(0, hiddenReceives)
        assertEquals(1, visibleReceives)
        visible.close()
        repeat(100) { hidden.request() }
        assertTrue(h.timers.isEmpty())
        hidden.setActive(true)
        h.cycle()
        assertEquals(1, hiddenReceives)
        assertEquals(2, calls)
        hidden.close()
        assertTrue(h.timers.isEmpty())
    }

    @Test fun pauseAndResumeCannotConsumeThePreviouslyCompletedCapture() {
        var session = 1L
        val h = Harness({ snapshot(session) })
        val received = mutableListOf<ControlUiSnapshot?>()
        val page = h.reader.subscribe(Api(), received::add)
        h.begin(); h.work()
        page.setActive(false)
        page.setActive(true)
        h.deliver()
        assertTrue(received.isEmpty())
        assertNull(page.snapshot)
        session = 2
        h.cycle()
        assertEquals(listOf(2L), received.map { it!!.sessionId })
        page.close()
    }
}
