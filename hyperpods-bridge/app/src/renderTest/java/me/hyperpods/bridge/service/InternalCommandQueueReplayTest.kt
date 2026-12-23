package me.hyperpods.bridge.service

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Looper
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Real command service/Looper. Only the still-pending binding and device transport are supplied. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class InternalCommandQueueReplayTest {
    @Test fun anotherNotificationClickDoesNotExtendTheOriginalBindingDeadline() = withWaitingService { service ->
        service.onStartCommand(mode(NoiseMode.NOISE_CANCELLATION), 0, 1)
        shadowOf(Looper.getMainLooper()).idleFor(7, TimeUnit.SECONDS)
        service.onStartCommand(mode(NoiseMode.ADAPTIVE), 0, 2)
        shadowOf(Looper.getMainLooper()).idleFor(1_001, TimeUnit.MILLISECONDS)
        assertTrue("8-second binding wait must finish from the first click", pending(service).isEmpty())
        assertFalse(field(service, "bound") as Boolean)
    }

    @Test fun waitingNotificationModesKeepOnlyTheLatestIntentAndRetainOtherCommands() = withWaitingService { service ->
        service.onStartCommand(mode(NoiseMode.NOISE_CANCELLATION), 0, 1)
        service.onStartCommand(Intent().putExtra("probe_cmd", "probe"), 0, 2)
        service.onStartCommand(mode(NoiseMode.TRANSPARENCY), 0, 3)
        service.onStartCommand(mode(NoiseMode.ADAPTIVE), 0, 4)
        assertEquals("one notification target plus the independent probe", 2, pending(service).size)
        val calls = mutableListOf<String>()
        connect(service, recordingControl(calls))
        assertEquals(listOf("probe", "mode:${NoiseMode.ADAPTIVE}"), calls)
        assertTrue(pending(service).isEmpty())
    }

    @Test fun mergingModesDoesNotDiscardOtherSessionsLegacyOrMixedCommands() = withWaitingService { service ->
        service.onStartCommand(mode(NoiseMode.NOISE_CANCELLATION), 0, 1)
        service.onStartCommand(Intent().putExtra("mode", 4), 0, 2)
        service.onStartCommand(mode(NoiseMode.NOISE_CANCELLATION, session = 2), 0, 3)
        service.onStartCommand(mode(NoiseMode.NOISE_CANCELLATION).putExtra("probe_cmd", "probe"), 0, 4)
        service.onStartCommand(mode(NoiseMode.ADAPTIVE), 0, 5)
        assertEquals(4, pending(service).size)
        val calls = mutableListOf<String>()
        connect(service, recordingControl(calls))
        assertEquals(listOf("mode:${NoiseMode.ADAPTIVE}", "mode:${NoiseMode.NOISE_CANCELLATION}",
            "mode:${NoiseMode.NOISE_CANCELLATION}", "probe", "mode:${NoiseMode.ADAPTIVE}"), calls)
    }

    @Test fun anOldPublisherCannotDisplaceTheCurrentNotificationsQueuedChoice() = withWaitingService { service ->
        service.onStartCommand(mode(NoiseMode.ADAPTIVE), 0, 1)
        service.onStartCommand(mode(NoiseMode.NOISE_CANCELLATION)
            .putExtra(NotificationCommandScope.EXTRA_PUBLISHER, "retired-process"), 0, 2)
        val calls = mutableListOf<String>()
        connect(service, object : IAirPodsControl.Default() {
            override fun isServiceReady() = true
            override fun setNoiseModeIntent(mode: Int, token: String?, retry: Boolean): Int {
                if (!NotificationCommandScope.matches(token.orEmpty(), 1, "AA:BB:CC:DD:EE:FF"))
                    return AirPodsResult.ERR_NOT_READY
                calls += "mode:$mode"
                return AirPodsResult.OK
            }
        })
        assertEquals(listOf("mode:${NoiseMode.ADAPTIVE}"), calls)
    }

    @Test fun malformedModeCannotDisplaceAValidPendingChoice() = withWaitingService { service ->
        service.onStartCommand(mode(NoiseMode.ADAPTIVE), 0, 1)
        service.onStartCommand(mode(999), 0, 2)
        val calls = mutableListOf<String>()
        connect(service, recordingControl(calls))
        assertEquals(listOf("mode:${NoiseMode.ADAPTIVE}"), calls)
    }

    @Test fun aLaterDisconnectedBindingGetsItsOwnDeadline() = withWaitingService { service ->
        val calls = mutableListOf<String>()
        service.onStartCommand(mode(NoiseMode.NOISE_CANCELLATION), 0, 1)
        shadowOf(Looper.getMainLooper()).idleFor(7, TimeUnit.SECONDS)
        connect(service, recordingControl(calls))
        connection(service).onServiceDisconnected(ComponentName(service, AirPodsControlService::class.java))
        service.onStartCommand(mode(NoiseMode.ADAPTIVE), 0, 2)
        shadowOf(Looper.getMainLooper()).idleFor(1_001, TimeUnit.MILLISECONDS)
        assertEquals("the earlier binding's timeout must have been removed", 1, pending(service).size)
        shadowOf(Looper.getMainLooper()).idleFor(7, TimeUnit.SECONDS)
        assertTrue(pending(service).isEmpty())
        assertEquals(listOf("mode:${NoiseMode.NOISE_CANCELLATION}"), calls)
    }

    private val address = "AA:BB:CC:DD:EE:FF"
    private fun peerReturn(generation: Long = 7L) = Intent(PeerIslandPublisher.RETURN_ACTION)
        .putExtra(NotificationCommandScope.EXTRA_PUBLISHER, NotificationCommandScope.publisher)
        .putExtra("address", address).putExtra("session", 1L).putExtra("generation", generation)
        .putExtra(InternalControlService.EXTRA_REQUIRE_FOREGROUND, true)

    @Test fun duplicateIslandTapsOnlyMergeTheSamePendingReturn() = withWaitingService { service ->
        service.onStartCommand(peerReturn(), 0, 1)
        service.onStartCommand(peerReturn(8), 0, 2)
        service.onStartCommand(peerReturn().putExtra("probe_cmd", "probe"), 0, 3)
        service.onStartCommand(peerReturn(), 0, 4)
        assertEquals(3, pending(service).size)
        assertTrue(pending(service).any { ((it as Pair<*, *>).second as Intent).hasExtra("probe_cmd") })
    }

    @Test fun busyIsSilentOnlyForTheExactReturnAlreadyInProgressOrConfirmed() = withWaitingService { service ->
        var phase = "requesting"
        var generation = "7"
        var result = AirPodsResult.OK
        val control = object : IAirPodsControl.Default() {
            override fun isServiceReady() = true
            override fun returnAudio(address: String?, sessionId: Long, occupancyGeneration: Long) = result
            override fun getUiSnapshot() = ControlUiSnapshotCodec.encode(ControlUiSnapshot(
                1, 100, address, true, 0, mapOf("peer_phase" to phase, "peer_generation" to generation)))
        }
        fun failure() = field(service, "commandFailureCode") as Int
        service.onStartCommand(peerReturn(), 0, 1)
        connect(service, control)
        assertEquals(0, failure())
        result = AirPodsResult.ERR_BUSY
        service.onStartCommand(peerReturn(), 0, 2)
        assertEquals(0, failure())
        phase = "confirmed"
        service.onStartCommand(peerReturn(), 0, 3)
        assertEquals(0, failure())
        phase = "idle"
        service.onStartCommand(peerReturn(), 0, 4)
        assertEquals(AirPodsResult.ERR_BUSY, failure())
        phase = "requesting"; generation = "8"
        service.onStartCommand(peerReturn(), 0, 5)
        assertEquals(AirPodsResult.ERR_BUSY, failure())
        result = AirPodsResult.ERR_PROTOCOL; generation = "7"
        service.onStartCommand(peerReturn(), 0, 6)
        assertEquals(AirPodsResult.ERR_PROTOCOL, failure())
    }

    private fun mode(value: Int, session: Long = 1L) = Intent()
        .putExtra("noise", value)
        .putExtra(NotificationCommandScope.EXTRA_SESSION, session)
        .putExtra(NotificationCommandScope.EXTRA_ADDRESS, "AA:BB:CC:DD:EE:FF")
        .putExtra(NotificationCommandScope.EXTRA_PUBLISHER, NotificationCommandScope.publisher)

    private fun recordingControl(calls: MutableList<String>) = object : IAirPodsControl.Default() {
        override fun isServiceReady() = true
        override fun setNoiseModeIntent(mode: Int, token: String?, retry: Boolean): Int {
            calls += "mode:$mode"
            return AirPodsResult.OK
        }
        override fun runDiagnosticProbe(command: String?, value: Int): Int {
            calls += "probe"
            return AirPodsResult.OK
        }
    }

    private fun withWaitingService(test: (InternalControlService) -> Unit) {
        val controller = Robolectric.buildService(InternalControlService::class.java).create()
        try {
            // Model Android accepting bindService while the remote onServiceConnected has not arrived.
            InternalControlService::class.java.getDeclaredField("bound").apply {
                isAccessible = true; set(controller.get(), true)
            }
            test(controller.get())
        } finally { controller.destroy() }
    }

    private fun connect(service: InternalControlService, api: IAirPodsControl) {
        val binder = Binder().apply { attachInterface(api, "me.hyperpods.bridge.IAirPodsControl") }
        connection(service).onServiceConnected(ComponentName(service, AirPodsControlService::class.java), binder)
    }

    private fun connection(service: InternalControlService) = field(service, "connection") as ServiceConnection
    private fun pending(service: InternalControlService) = field(service, "pending") as List<*>
    private fun field(service: InternalControlService, name: String): Any? =
        InternalControlService::class.java.getDeclaredField(name).apply { isAccessible = true }.get(service)
}
