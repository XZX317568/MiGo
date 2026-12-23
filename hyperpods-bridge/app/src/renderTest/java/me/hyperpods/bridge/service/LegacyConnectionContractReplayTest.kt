package me.hyperpods.bridge.service

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothManager
import android.os.IBinder
import android.os.Parcel
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.ModuleContract
import me.hyperpods.bridge.backend.AirPodsBackend
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/** Old transaction numbers and payloads must retain their ordinary, free connection contract. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35], manifest = Config.NONE, application = Application::class)
class LegacyConnectionContractReplayTest {
    private fun oldTransaction(code: Int, address: String? = null): Pair<Int, List<String>> {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("entitlement", 0).edit().clear().commit()
        app.getSharedPreferences("hyperpods_session", 0).edit()
            .putBoolean(ModuleContract.ENHANCEMENTS_PAUSED_KEY, true).commit()
        assertFalse(EnhancementAccess.active(app))
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.ACCESS_FINE_LOCATION)
        val service = Robolectric.buildService(AirPodsControlService::class.java).get()
        val adapter = service.getSystemService(BluetoothManager::class.java).adapter
        shadowOf(adapter).setEnabled(true)
        shadowOf(adapter).setBondedDevices(setOf(adapter.getRemoteDevice("AA:BB:CC:DD:EE:01")))
        val calls = mutableListOf<String>()
        val backend = Proxy.newProxyInstance(AirPodsBackend::class.java.classLoader,
            arrayOf(AirPodsBackend::class.java)) { _, method, args ->
            when (method.name) {
                "requestConnect" -> { calls += method.name; AirPodsResult.ERR_BUSY }
                "requestConnectDevice" -> {
                    calls += "${method.name}:${args!![0]}"
                    AirPodsResult.ERR_BUSY
                }
                else -> throw AssertionError("unexpected backend call: ${method.name}")
            }
        } as AirPodsBackend
        val gate = BackendLifecycleGate({ backend }, {}, {})
        service.javaClass.getDeclaredField("backendHolder").apply {
            isAccessible = true; set(service, gate)
        }
        val binder = service.javaClass.getDeclaredField("binder").let {
            it.isAccessible = true; (it.get(service) as IAirPodsControl).asBinder()
        }
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken("me.hyperpods.bridge.IAirPodsControl")
            if (address != null) data.writeString(address)
            assertTrue("the historical transaction is still implemented", binder.transact(code, data, reply, 0))
            reply.readException()
            return reply.readInt() to calls
        } finally {
            data.recycle(); reply.recycle(); gate.close()
        }
    }

    @Test fun legacyReconnectStillReachesTheFreeBackendWhileEnhancementsArePaused() {
        // The archived P7 AIDL assigns requestConnect transaction 60.
        val (result, calls) = oldTransaction(IBinder.FIRST_CALL_TRANSACTION + 59)
        assertEquals(AirPodsResult.ERR_BUSY, result)
        assertEquals(listOf("requestConnect"), calls)
    }

    @Test fun legacySelectionKeepsItsAddressPayloadAndFreeAccess() {
        val (result, calls) = oldTransaction(IBinder.FIRST_CALL_TRANSACTION + 77, " aa:bb:cc:dd:ee:01 ")
        assertEquals(AirPodsResult.ERR_BUSY, result)
        assertEquals(listOf("requestConnectDevice:AA:BB:CC:DD:EE:01"), calls)
    }
}
