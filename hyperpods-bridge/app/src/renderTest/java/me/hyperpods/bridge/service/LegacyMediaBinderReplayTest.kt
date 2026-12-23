package me.hyperpods.bridge.service

import android.app.Application
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import java.lang.reflect.Proxy
import java.time.Duration
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.ModuleContract
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.backend.AirPodsBackend
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.protocol.HeadTrackingState
import me.hyperpods.bridge.protocol.ListeningModeReadback
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowBinder

/** Frozen legacy wire numbers, real service Stub/Parcel and main queue; protocol I/O is recorded. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class LegacyMediaBinderReplayTest {
    @After fun resetCaller() = ShadowBinder.reset()

    @Test fun oldSettingsModeAndStrengthTransactionsRemainFreeWhileUnactivatedAndPaused() {
        Fixture().use { f ->
            ShadowBinder.setCallingUid(1000) // Settings host, not the App's direct Stub shortcut.
            assertTrue(EnhancementAccess.active(f.service))
            assertEquals(0, f.integer(12) { writeInt(NoiseMode.TRANSPARENCY) })
            f.advance(1500)
            assertEquals(listOf("mode:1:2"), f.writes)
            assertEquals(0, f.integer(20) { writeInt(75) })
            assertEquals("strength:75", f.writes.last())

            f.service.getSharedPreferences("hyperpods_session", 0).edit()
                .putBoolean(ModuleContract.ENHANCEMENTS_PAUSED_KEY, true).commit()
            assertEquals(0, f.integer(72) {
                writeInt(NoiseMode.OFF); writeString("legacy-off"); writeInt(0)
            })
            f.advance(1500)
            assertEquals(listOf("mode:1:2", "strength:75", "permission:1", "mode:1:0"), f.writes)
        }
    }

    @Test fun oldModeAcceptedBeforeReconnectIsRetiredAndFreshLegacyClickStillWorks() {
        Fixture().use { f ->
            ShadowBinder.setCallingUid(1000)
            assertEquals(0, f.integer(12) { writeInt(NoiseMode.TRANSPARENCY) })
            f.session = 2
            f.advance(1500)
            assertTrue("a legacy intent must not write into the replacement connection", f.writes.isEmpty())
            assertEquals(0, f.integer(12) { writeInt(NoiseMode.NOISE_CANCELLATION) })
            f.advance(1500)
            assertEquals(listOf("mode:2:1"), f.writes)
        }
    }

    @Test fun oldFindAddressAndModeReadsRetainTheirWireTypes() {
        Fixture().use { f ->
            ShadowBinder.setCallingUid(1000)
            assertEquals(ADDRESS, f.transaction(65, {}, Parcel::readString))
            assertEquals(NoiseMode.NOISE_CANCELLATION, f.integer(11))
            assertEquals(55, f.integer(19))
            assertEquals(AirPodsResult.ERR_INVALID_ARG, f.integer(20) { writeInt(101) })
            assertTrue(f.writes.isEmpty())
        }
    }

    @Test fun legacyTakeoverUsesTheSeparateEnhancementGateAndRetainsItsAcceptedResult() {
        Fixture().use { f ->
            ShadowBinder.setCallingUid(1000)
            assertEquals(AirPodsResult.OK, f.integer(45))
            assertEquals(listOf("takeover"), f.writes)
            f.service.getSharedPreferences("hyperpods_session", 0).edit()
                .putBoolean(ModuleContract.ENHANCEMENTS_PAUSED_KEY, true).commit()
            assertEquals(AirPodsResult.ERR_NOT_READY, f.integer(45))
            assertEquals(listOf("takeover"), f.writes)
        }
    }

    private class Fixture : AutoCloseable {
        var session = 1L
        var allowOff = false
        val writes = mutableListOf<String>()
        val service = Robolectric.buildService(AirPodsControlService::class.java).get()
        private val api get() = field("binder") as IAirPodsControl
        private val backend = Proxy.newProxyInstance(AirPodsBackend::class.java.classLoader,
            arrayOf(AirPodsBackend::class.java)) { _, method, args ->
            when (method.name) {
                "uiSnapshot" -> ControlUiSnapshot(session, SystemClock.elapsedRealtime(), ADDRESS, true, 0,
                    mapOf("model_number" to "A3049", "status" to "Connected"))
                "isConnected", "isReady", "systemLinkUp" -> true
                "connectedDeviceAddress" -> ADDRESS
                "modelNumber" -> "A3049"
                "statusMessage" -> "Connected"
                "noiseMode" -> NoiseMode.NOISE_CANCELLATION
                "adaptiveAncStrength" -> 55
                "boolFeature" -> allowOff
                "headTrackingState" -> HeadTrackingState()
                "listeningModeReadback" -> ListeningModeReadback(sessionId = session)
                "setNoiseModeForSession" -> if (args!![1] != session || args[2] != ADDRESS)
                    AirPodsResult.ERR_NOT_READY
                    else { writes += "mode:$session:${args[0]}"; AirPodsResult.OK }
                "ensureOffModeForSession" -> if (args!![0] != session || args[1] != ADDRESS)
                    AirPodsResult.ERR_NOT_READY
                    else { if (!allowOff) writes += "permission:$session"; allowOff = true; AirPodsResult.OK }
                "setAdaptiveAncStrength" -> { writes += "strength:${args!![0]}"; AirPodsResult.OK }
                "takeOverAudio" -> { writes += "takeover"; AirPodsResult.OK }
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
            service.getSharedPreferences("entitlement", 0).edit().clear().commit()
            service.getSharedPreferences("hyperpods_session", 0).edit().clear().commit()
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
            assertTrue(api.isServiceReady)
            shadowOf(Looper.getMainLooper()).idle()
        }

        fun integer(number: Int, body: Parcel.() -> Unit = {}) = transaction(number, body, Parcel::readInt)
        fun <T> transaction(number: Int, body: Parcel.() -> Unit, result: Parcel.() -> T): T {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            return try {
                data.writeInterfaceToken("me.hyperpods.bridge.IAirPodsControl")
                data.body()
                assertTrue(api.asBinder().transact(IBinder.FIRST_CALL_TRANSACTION + number - 1, data, reply, 0))
                reply.readException()
                reply.result()
            } finally { data.recycle(); reply.recycle() }
        }
        fun advance(ms: Long) {
            shadowOf(Looper.getMainLooper()).idle()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        }
        fun field(name: String) = get(service, name)
        override fun close() {
            service.onDestroy()
            (field("stateHandler") as Handler).removeCallbacksAndMessages(null)
        }
        private fun get(owner: Any, name: String): Any? = owner.javaClass.getDeclaredField(name)
            .apply { isAccessible = true }.get(owner)
    }

    companion object { private const val ADDRESS = "02:11:22:33:44:55" }
}
