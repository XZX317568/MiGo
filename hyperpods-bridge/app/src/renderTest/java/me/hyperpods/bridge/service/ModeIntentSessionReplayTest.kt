package me.hyperpods.bridge.service

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.lang.reflect.Proxy
import java.time.Duration
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.backend.AirPodsBackend
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.protocol.HeadTrackingState
import me.hyperpods.bridge.protocol.ListeningModeReadback
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock

/** Real Binder, state callback and main queue; only the protocol backend is recorded. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class ModeIntentSessionReplayTest {
    @Test fun displayedModeScopeIsRejectedBeforeAdmissionOnSameAddressReconnect() {
        Fixture().use { f ->
            val old = scopedMode(f.session, NoiseMode.OFF, "old-page")
            f.session++
            f.allowOff = false
            assertEquals(AirPodsResult.ERR_NOT_READY, f.binder.setExtendedConfigJson(old))
            f.advance(1500)
            assertTrue("stale Off must not change permission or schedule a mode", f.writes.isEmpty())
            assertEquals(AirPodsResult.OK, f.binder.setExtendedConfigJson(
                scopedMode(f.session, NoiseMode.OFF, "new-page")))
            f.advance(1500)
            assertEquals(listOf("permission:2", "mode:2:0"), f.writes)
        }
    }

    @Test fun scopedModeKeepsSchedulerCancellationAndDoesNotReplayAcceptedClicks() {
        Fixture().use { f ->
            val command = scopedMode(f.session, NoiseMode.TRANSPARENCY, "scoped")
            assertEquals(AirPodsResult.OK, f.binder.setExtendedConfigJson(command))
            assertEquals(AirPodsResult.ERR_NOT_READY, f.binder.setExtendedConfigJson(command))
            f.idle()
            f.session++
            f.advance(1500)
            assertTrue(f.writes.isEmpty())
            assertEquals(AirPodsResult.ERR_NOT_READY, f.binder.setExtendedConfigJson(
                scopedMode(1, NoiseMode.TRANSPARENCY, "scoped", retry = true)))
            assertTrue(f.writes.isEmpty())
        }
    }

    @Test fun oldScopedPageCannotCancelANewerValidModeIntent() {
        Fixture().use { f ->
            f.session = 2
            assertEquals(AirPodsResult.OK, f.binder.setExtendedConfigJson(
                scopedMode(2, NoiseMode.NOISE_CANCELLATION, "current")))
            assertEquals(AirPodsResult.ERR_NOT_READY, f.binder.setExtendedConfigJson(
                scopedMode(1, NoiseMode.TRANSPARENCY, "stale")))
            f.advance(1500)
            assertEquals(listOf("mode:2:1"), f.writes)
        }
    }

    @Test fun malformedScopedModeCannotBecomeALegacyOrBackendCommand() {
        Fixture().use { f ->
            val valid = scopedMode(1, NoiseMode.TRANSPARENCY, "valid")
            for (invalid in listOf(
                valid.replace("\"session\":1", "\"session\":0"),
                valid.replace("\"mode\":2", "\"mode\":4"),
                valid.replace("\"mode\":2", "\"mode\":\"2\""),
                valid.replace("\"retry\":false", "\"retry\":0"),
                valid.replace("\"token\":\"valid\"", "\"token\":\"\""),
                valid.replace("\"mode\":2", "\"mode\":2,\"unknown\":true"),
                valid + "tail"
            )) assertEquals(AirPodsResult.ERR_INVALID_ARG, f.binder.setExtendedConfigJson(invalid))
            f.advance(1500)
            assertTrue(f.writes.isEmpty())
        }
    }

    @Test fun overdueTickCannotWriteIntoSameAddressReconnectBeforeDisconnectCallbackDrains() {
        Fixture().use { f ->
            f.request(NoiseMode.TRANSPARENCY, "old")
            f.idle()
            ShadowSystemClock.advanceBy(Duration.ofMillis(121))
            f.reconnect() // The overdue tick precedes the queued disconnect cleanup.
            f.idle()
            assertTrue("old click reached the new physical session: ${f.writes}", f.writes.isEmpty())
            f.request(NoiseMode.NOISE_CANCELLATION, "new")
            f.advance(1500)
            assertEquals(listOf("mode:2:1"), f.writes)
        }
    }

    @Test fun sessionChangeWithoutDisconnectDeliveryStillRevokesQueuedMode() {
        Fixture().use { f ->
            f.request(NoiseMode.TRANSPARENCY, "old")
            f.idle()
            f.session++
            f.advance(121)
            assertTrue(f.writes.isEmpty())
        }
    }

    @Test fun reconnectBetweenLastCheckAndModeWriteIsRejectedByBackendIdentity() {
        Fixture().use { f ->
            f.request(NoiseMode.TRANSPARENCY, "old")
            f.idle()
            f.beforeModeWrite = { f.session++ }
            f.advance(121)
            assertTrue("the writer must check the captured identity", f.writes.isEmpty())
        }
    }

    @Test fun offPermissionCannotBeWrittenIntoAReplacementSession() {
        Fixture().use { f ->
            f.allowOff = false
            f.beforePermissionWrite = { f.session++ }
            assertNotEquals(AirPodsResult.OK, f.binder.setNoiseModeIntent(NoiseMode.OFF, "off", false))
            f.advance(1500)
            assertTrue("permission write escaped its accepting session: ${f.writes}", f.writes.isEmpty())
        }
    }

    @Test fun rejectedReplacementClearsOldPendingAndFailurePresentation() {
        Fixture().use { f ->
            f.request(NoiseMode.TRANSPARENCY, "a")
            f.idle()
            assertTrue(f.binder.statusMessage.startsWith("Changing noise mode"))
            f.allowOff = false
            f.permissionResult = AirPodsResult.ERR_PROTOCOL
            assertEquals(AirPodsResult.ERR_PROTOCOL, f.binder.setNoiseModeIntent(NoiseMode.OFF, "b", false))
            f.advance(1500)
            assertNull(f.scheduler.pendingMode)
            assertFalse("cancelled request kept its pending label", f.binder.statusMessage.startsWith("Changing noise mode"))
            assertEquals(0L, (f.field("modeState") as ServiceModeState).failureUntilMs)
            f.request(NoiseMode.NOISE_CANCELLATION, "c")
            f.advance(1500)
            assertEquals(listOf("mode:1:1"), f.writes)
        }
    }

    @Test fun currentOffRequestRestoresPermissionOnceAndUsesCurrentSession() {
        Fixture().use { f ->
            f.allowOff = false
            f.request(NoiseMode.OFF, "off")
            f.advance(1500)
            assertEquals(listOf("permission:1", "mode:1:0"), f.writes)
        }
    }

    private class Fixture : AutoCloseable {
        var session = 1L
        var connected = true
        var allowOff = true
        var permissionResult = AirPodsResult.OK
        var beforeModeWrite: (() -> Unit)? = null
        var beforePermissionWrite: (() -> Unit)? = null
        val writes = mutableListOf<String>()
        private var changed: (() -> Unit)? = null
        val service = Robolectric.buildService(AirPodsControlService::class.java).get()
        val binder get() = field("binder") as IAirPodsControl
        val scheduler get() = field("modeScheduler") as NoiseModeScheduler
        private val backend = Proxy.newProxyInstance(AirPodsBackend::class.java.classLoader,
            arrayOf(AirPodsBackend::class.java)) { _, method, args ->
            when (method.name) {
                "uiSnapshot" -> ControlUiSnapshot(session, SystemClock.elapsedRealtime(), ADDRESS, connected, 0,
                    mapOf("model_number" to "A3049", "status" to "Connected"))
                "isConnected", "isReady", "systemLinkUp" -> connected
                "connectedDeviceAddress" -> ADDRESS
                "modelNumber" -> "A3049"
                "statusMessage" -> "Connected"
                "boolFeature" -> allowOff
                "headTrackingState" -> HeadTrackingState()
                "caseBatteryObservation" -> null
                "listeningModeReadback" -> ListeningModeReadback(sessionId = session)
                "setOnStateChanged" -> { @Suppress("UNCHECKED_CAST")
                    changed = args!![0] as (() -> Unit)?; Unit }
                "setNoiseMode", "setNoiseModeForSession" -> {
                    beforeModeWrite?.also { beforeModeWrite = null; it() }
                    if (method.name == "setNoiseModeForSession" && (args!![1] != session || args[2] != ADDRESS))
                        AirPodsResult.ERR_NOT_READY
                    else { writes += "mode:$session:${args!![0]}"; AirPodsResult.OK }
                }
                "setBoolFeature", "ensureOffModeForSession" -> {
                    beforePermissionWrite?.also { beforePermissionWrite = null; it() }
                    if (method.name == "ensureOffModeForSession" && (args!![0] != session || args[1] != ADDRESS))
                        AirPodsResult.ERR_NOT_READY
                    else if (permissionResult != AirPodsResult.OK) permissionResult
                    else { if (!allowOff) writes += "permission:$session"; allowOff = true; AirPodsResult.OK }
                }
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    String::class.java -> ""
                    else -> null
                }
            }
        } as AirPodsBackend

        init {
            // Keep the actual backend start/stop closures (including its state listener).
            // Replace only the lazy factory, before the real Binder first realizes it.
            val gate = field("backendHolder")!!
            val holder = get(gate, "holder")!!
            val initializer = get(holder, "initializer")!!
            @Suppress("UNCHECKED_CAST")
            val start = initializer.javaClass.declaredFields.single {
                it.type == kotlin.jvm.functions.Function1::class.java
            }.apply { isAccessible = true }.get(initializer) as (AirPodsBackend) -> Unit
            @Suppress("UNCHECKED_CAST")
            val stop = get(gate, "stop") as (AirPodsBackend) -> Unit
            service.javaClass.getDeclaredField("backendHolder").apply { isAccessible = true }
                .set(service, BackendLifecycleGate(create = { backend }, start = start, stop = stop))
            assertTrue(binder.isServiceReady)
            idle()
        }

        fun reconnect() {
            connected = false
            checkNotNull(changed).invoke()
            session++
            connected = true
            checkNotNull(changed).invoke()
        }
        fun request(mode: Int, token: String) {
            assertEquals(AirPodsResult.OK, binder.setNoiseModeIntent(mode, token, false))
        }
        fun idle() = shadowOf(Looper.getMainLooper()).idle()
        fun advance(ms: Long) { idle(); shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms)) }
        fun field(name: String) = get(service, name)
        override fun close() {
            service.onDestroy()
            (field("stateHandler") as Handler).removeCallbacksAndMessages(null)
        }
        private fun get(owner: Any, name: String): Any? = owner.javaClass.getDeclaredField(name)
            .apply { isAccessible = true }.get(owner)
    }

    companion object {
        private const val ADDRESS = "02:11:22:33:44:55"
        private fun scopedMode(session: Long, mode: Int, token: String, retry: Boolean = false) =
            org.json.JSONObject().put("schema", "hyperpods.mode.v1").put("address", ADDRESS)
                .put("session", session).put("mode", mode).put("token", token).put("retry", retry).toString()
    }
}
