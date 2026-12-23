package me.hyperpods.bridge.service

import android.app.Application
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import java.lang.reflect.Proxy
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.backend.AirPodsBackend
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowBinder

/** Uses the service's real Stub/Parcel dispatch, including the remote authentication wrapper. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class PassiveBinderLifecycleReplayTest {
    @Test fun localAndRemoteStartedReadsBothLeaveAnUninitializedBridgeCold() {
        Fixture().use { f ->
            assertFalse(f.api.isBridgeStarted)
            assertEquals(0, f.integer(75))
            f.assertCold()
        }
    }

    @Test fun localForegroundHealthReadsPreserveTheColdBackendAndStoredResult() =
        assertPassiveForegroundHealth(remote = false)

    @Test fun remoteForegroundHealthReadsPreserveTheColdBackendAndStoredResult() =
        assertPassiveForegroundHealth(remote = true)

    private fun assertPassiveForegroundHealth(remote: Boolean) {
        Fixture().use { f ->
            val prefs = f.service.getSharedPreferences(ForegroundServiceHealth.PREFS_NAME, 0)
            val now = System.currentTimeMillis()
            prefs.edit().clear().putLong(ForegroundServiceHealth.KEY_FAILED_AT, now).commit()
            assertEquals("a recent foreground failure remains visible", 1,
                if (remote) f.integer(71) else f.api.foregroundState)
            f.assertCold()
            prefs.edit().putLong(ForegroundServiceHealth.KEY_OK_AT, now + 1).commit()
            assertEquals("a later successful foreground promotion clears the failure", 0,
                if (remote) f.integer(71) else f.api.foregroundState)
            f.assertCold()
        }
    }

    @Test fun remoteUiHideAndOwnedUiHideCannotStartAStoppedBridge() {
        Fixture().use { f ->
            f.transaction(70, { writeInt(0) }) {}
            f.assertCold()
            f.transaction(73, { writeStrongBinder(null); writeInt(0) }) {}
            shadowOf(Looper.getMainLooper()).idle()
            f.assertCold()
        }
    }

    @Test fun remoteHostReportStoresHealthWithoutStartingProtocolWork() {
        Fixture().use { f ->
            shadowOf(f.service.packageManager).installPackage(PackageInfo().apply {
                packageName = "com.android.settings"
                versionCode = 1
                applicationInfo = ApplicationInfo().apply {
                    packageName = "com.android.settings"
                    uid = 1000
                    // A real preinstalled settings host is a system app; the service resolves it
                    // through SystemHostIdentity, which refuses a bare package name.
                    flags = ApplicationInfo.FLAG_SYSTEM
                }
            })
            assertEquals(1, f.integer(74) { writeInt(1); writeString("fragment wired") })
            assertTrue(f.service.getSharedPreferences(HostWiringHealth.PREFS_NAME, 0)
                .getBoolean(HostWiringHealth.KEY_WIRED, false))
            f.assertCold()
        }
    }

    @Test fun sameUidSettingsPackageWithoutSystemFlagCannotReportHostHealth() {
        Fixture().use { f ->
            shadowOf(f.service.packageManager).installPackage(PackageInfo().apply {
                packageName = "com.android.settings"
                versionCode = 1
                applicationInfo = ApplicationInfo().apply {
                    packageName = "com.android.settings"
                    uid = 1000 // same uid as the trusted caller, but not a system package
                }
            })
            assertEquals("a same-uid non-system package must not become a host",
                0, f.integer(74) { writeInt(1); writeString("fragment wired") })
            assertFalse(f.service.getSharedPreferences(HostWiringHealth.PREFS_NAME, 0)
                .getBoolean(HostWiringHealth.KEY_WIRED, false))
            f.assertCold()
        }
    }

    @Test fun descriptorAndUnknownTransactionsCannotInitializeTheBackend() {
        Fixture().use { f ->
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                assertTrue(f.api.asBinder().transact(IBinder.INTERFACE_TRANSACTION, data, reply, 0))
                assertEquals(DESCRIPTOR, reply.readString())
            } finally { data.recycle(); reply.recycle() }
            f.assertCold()
            val unknownData = Parcel.obtain()
            val unknownReply = Parcel.obtain()
            try {
                unknownData.writeInterfaceToken(DESCRIPTOR)
                assertFalse(f.api.asBinder().transact(IBinder.FIRST_CALL_TRANSACTION + 999,
                    unknownData, unknownReply, 0))
            } finally { unknownData.recycle(); unknownReply.recycle() }
            f.assertCold()
        }
    }

    @Test fun stickyRecreationWithoutHostRestartsOnlyAPreviouslyTrustedLoop() {
        Fixture().use { cold ->
            val app = shadowOf(cold.service.application)
            assertEquals(android.app.Service.START_STICKY, cold.service.onStartCommand(null, 0, 1))
            assertEquals(null, app.nextStartedService)
            cold.assertCold()
            assertTrue(cold.api.isServiceReady)
            assertEquals(1, cold.starts)
            // Process loss skips onDestroy. The new service shares only private preferences.
            Fixture().use { restored ->
                val external = android.content.Intent().putExtra("active", true)
                restored.service.onStartCommand(external, 0, 2)
                restored.service.onBind(external)
                assertEquals(null, app.nextStartedService)
                restored.assertCold()
                restored.service.onStartCommand(null, 0, 3)
                val command = requireNotNull(app.nextStartedService)
                assertEquals(InternalControlService::class.java.name, command.component?.className)
                restored.assertCold()
                val relay = Robolectric.buildService(InternalControlService::class.java).get()
                relay.javaClass.getDeclaredField("api").apply { isAccessible = true }.set(relay, restored.api)
                try { relay.onStartCommand(command, 0, 1) } finally { relay.onDestroy() }
                assertTrue(restored.api.isBridgeStarted)
                assertEquals(1, restored.starts)
            }
        }
        Fixture().use { stopped ->
            stopped.service.onStartCommand(null, 0, 1)
            assertEquals(null, shadowOf(stopped.service.application).nextStartedService)
            stopped.assertCold()
        }
    }

    @Test fun existingBackendGettersStillInitializeOnceAndStartedStatusBecomesTrue() {
        Fixture().use { f ->
            assertEquals(NoiseMode.NOISE_CANCELLATION, f.integer(11))
            assertEquals(NoiseMode.NOISE_CANCELLATION, f.integer(11))
            assertEquals(1, f.integer(75))
            assertTrue(f.api.isBridgeStarted)
            assertEquals(1, f.creates)
            assertEquals(1, f.starts)
            assertEquals(0, f.stops)
        }
    }

    @Test fun untrustedCallerCannotStartTheBackendOrReadAControlValue() {
        Fixture().use { f ->
            ShadowBinder.setCallingUid(32123)
            val failure = runCatching { f.integer(11) }.exceptionOrNull()
            assertTrue(failure is SecurityException)
            f.assertCold()
        }
    }

    @Test fun anActiveControlTransactionRetainsItsLeaseUntilDispatchReturns() {
        Fixture().use { f ->
            f.onNoiseRead = {
                f.gate.close()
                assertEquals("shutdown must not stop the backend during a leased call", 0, f.stops)
            }
            assertEquals(NoiseMode.NOISE_CANCELLATION, f.integer(11))
            assertEquals(1, f.stops)
            assertFalse(f.api.isBridgeStarted)
        }
    }

    @Test fun throwingControlReadReleasesItsLeaseAndThreadContext() {
        Fixture().use { f ->
            f.onNoiseRead = { throw IllegalStateException("read failed") }
            assertTrue(runCatching { f.integer(11) }.exceptionOrNull() is IllegalStateException)
            f.onNoiseRead = null
            assertEquals(NoiseMode.NOISE_CANCELLATION, f.integer(11))
            assertEquals(1, f.creates)
            f.gate.close()
            assertEquals("both exceptional and successful transactions released their leases", 1, f.stops)
        }
    }

    private class Fixture : AutoCloseable {
        val service = Robolectric.buildService(AirPodsControlService::class.java).get()
        val api get() = field("binder") as IAirPodsControl
        var creates = 0
        var starts = 0
        var stops = 0
        var onNoiseRead: (() -> Unit)? = null
        private val backend = Proxy.newProxyInstance(AirPodsBackend::class.java.classLoader,
            arrayOf(AirPodsBackend::class.java)) { _, method, _ ->
            when (method.name) {
                "isReady" -> true
                "noiseMode" -> { onNoiseRead?.invoke(); NoiseMode.NOISE_CANCELLATION }
                else -> throw AssertionError("unexpected backend call: ${method.name}")
            }
        } as AirPodsBackend
        val gate = BackendLifecycleGate(
            create = { creates++; backend }, start = { starts++ }, stop = { stops++ })

        init {
            ShadowBinder.setCallingUid(1000)
            service.getSharedPreferences("hyperpods_session", 0).edit().clear().commit()
            service.getSharedPreferences(HostWiringHealth.PREFS_NAME, 0).edit().clear().commit()
            service.getSharedPreferences(ForegroundServiceHealth.PREFS_NAME, 0).edit().clear().commit()
            service.javaClass.getDeclaredField("backendHolder").apply { isAccessible = true }
                .set(service, gate)
            assertCold()
        }

        fun assertCold() {
            assertEquals("passive transaction created a backend", 0, creates)
            assertEquals("passive transaction started protocol lifecycle", 0, starts)
            assertFalse(gate.isInitialized())
        }
        fun integer(number: Int, body: Parcel.() -> Unit = {}) = transaction(number, body, Parcel::readInt)
        fun <T> transaction(number: Int, body: Parcel.() -> Unit, result: Parcel.() -> T): T {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            return try {
                data.writeInterfaceToken(DESCRIPTOR)
                data.body()
                assertTrue(api.asBinder().transact(IBinder.FIRST_CALL_TRANSACTION + number - 1,
                    data, reply, 0))
                reply.readException()
                reply.result()
            } finally { data.recycle(); reply.recycle() }
        }
        private fun field(name: String) = service.javaClass.getDeclaredField(name)
            .apply { isAccessible = true }.get(service)
        override fun close() {
            service.onDestroy()
            (field("stateHandler") as Handler).removeCallbacksAndMessages(null)
            ShadowBinder.setCallingUid(android.os.Process.myUid())
        }
    }

    companion object { private const val DESCRIPTOR = "me.hyperpods.bridge.IAirPodsControl" }
}
