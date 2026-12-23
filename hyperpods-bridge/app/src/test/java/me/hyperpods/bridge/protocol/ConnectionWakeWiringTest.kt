package me.hyperpods.bridge.protocol

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Platform entry points complement the executable retained-signal/deadline tests. */
class ConnectionWakeWiringTest {
    private fun source(name: String) =
        File("src/main/java/me/hyperpods/bridge/protocol/$name.kt").readText()

    @Test fun approvedRequestsAndVisibilityWakeTheExistingWorker() {
        val source = source("ProtocolSession")
        val request = source.substringAfter("fun requestImmediateAttempt()")
            .substringBefore("fun requestConnectDevice(")
        assertTrue(request.contains("connectionWake.signal(state.connectLoopGeneration)"))
        val ui = source.substringAfter("fun notifyUiSurface(").substringBefore("private fun isSurfaceInUse()")
        assertTrue(ui.contains("val becameVisible = visible && !externalUiVisible"))
        assertTrue(ui.contains("connectionWake.signalChanged(state.connectLoopGeneration, \"external-ui\", visible)"))
        val probe = source.substringAfter("fun requestBatteryProbe(").substringBefore("private data class OpeningRefresh")
        assertTrue(probe.substringAfter("if (accepted)").contains("connectionWake.signal(state.connectLoopGeneration)"))
    }

    @Test fun bluetoothHintsAreTargetFilteredAndNeverSubmitControl() {
        val source = source("ProtocolSession")
        val hints = source.substringAfter("private fun observeBluetoothConnectionHint(")
            .substringBefore("private fun observePairingChanges(")
        assertTrue(hints.contains("state.selectedAddress"))
        assertTrue(hints.contains("!address.equals(target, true)"))
        assertTrue(hints.contains("connectionWake.signalChanged("))
        assertFalse(hints.contains("requestImmediateAttempt("))
        assertFalse(hints.contains("connectionPolicy.request("))
        assertFalse(hints.contains("aacp."))
        val receiver = source.substringAfter("private fun observePairingChanges(")
            .substringBefore("private val mediaCoordinator")
        assertTrue(receiver.contains("pairingReceiver !== this"))
        assertTrue(receiver.contains("observeBluetoothConnectionHint(intent)"))
        assertTrue(receiver.contains("addAction(BluetoothDevice.ACTION_ACL_CONNECTED)"))
        assertTrue(receiver.contains("addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)"))
        assertTrue(receiver.contains("addAction(android.bluetooth.BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)"))
    }

    @Test fun playbackUsesTheExistingCallbackBeforeReclaimAndCallEarlyReturns() {
        val playback = source("MediaActions").substringAfter("override fun onPlaybackConfigChanged(")
            .substringBefore("private fun requestMusicReclaim(")
        assertTrue(playback.indexOf("onPlaybackActivityChanged?.invoke(isActive)") >= 0)
        assertTrue(playback.indexOf("onPlaybackActivityChanged?.invoke(isActive)") <
            playback.indexOf("if (isCommunicationBlocked())"))
        assertTrue(playback.contains("onMediaStreamingChanged?.invoke(musicActive)"))
    }

    @Test fun lifecycleRetiresBothObserversAndTheOldWait() {
        val source = source("ProtocolSession")
        val start = source.substringAfter("private fun startLoop(").substringBefore("fun stop()")
        assertTrue(start.contains("connectionWake.start(generation)"))
        assertTrue(start.contains("UiSessionRegistry.observeVisibility {"))
        assertTrue(start.contains("signalChanged(generation, \"playback\", active)"))
        assertTrue(start.contains("stopConnectionWakeups(loopGeneration)"))
        val release = source.substringAfter("private fun stopConnectionWakeups(").substringBefore("fun stop()")
        assertTrue(release.contains("connectionWake.stop(loopGeneration)"))
        assertTrue(release.contains("localUiWakeObserver?.close()"))
        assertTrue(release.contains("mediaActions.onPlaybackActivityChanged = null"))
        val stop = source.substringAfter("fun stop()").substringBefore("fun setNoiseModeForSession(")
        assertTrue(stop.indexOf("stopConnectionWakeups(state.connectLoopGeneration)") <
            stop.indexOf("state.connectLoopGeneration++"))
    }

    @Test fun waitCheckpointPrecedesThePlatformReads() {
        val loop = source("ProtocolSession").substringAfter("private fun tryConnectLoop(")
            .substringBefore("private fun awaitIdleConnectionEvent(")
        assertTrue(loop.indexOf("connectionWake.checkpoint(loopGeneration)") <
            loop.indexOf("findAirPodsDevice()"))
        assertTrue(loop.contains("ConnectionWaitPolicy.nextWaitMs(idleMs - slept, connected, probeBudget)"))
        assertFalse(loop.contains("Thread.sleep("))
    }
}
