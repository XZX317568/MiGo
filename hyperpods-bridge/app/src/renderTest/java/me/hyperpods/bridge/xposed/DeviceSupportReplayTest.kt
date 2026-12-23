package me.hyperpods.bridge.xposed

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Intent
import android.os.Binder
import android.os.SystemClock
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class DeviceSupportReplayTest {
    private val address = "00:11:22:33:44:55"
    private val other = "00:11:22:33:44:66"
    class Owner(@JvmField val mDevice: BluetoothDevice, @JvmField val mAddress: String)

    @org.junit.Before fun enabledEnhancements() {
        SystemEnhancementGateFixture.enable(org.robolectric.RuntimeEnvironment.getApplication())
    }

    @Test fun hostTargetMustBeExplicitAndUnambiguous() {
        SupportLeaseFixture.grant(address)
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(address)
        assertEquals(address, DeviceSupport.target(Owner(device, address.lowercase())))
        assertNull(DeviceSupport.target(Owner(device, other)))
        assertFalse(DeviceSupport.owns(Any()))
        assertFalse(DeviceSupport.owns(Intent().putExtra("name", "AirPods Pro")))
        assertEquals(address, DeviceSupport.address(Intent().putExtra("device", device)))
        assertNull(DeviceSupport.address(Intent().putExtra("device", device).putExtra("address", other)))
        assertFalse(DeviceSupport.owns(Intent().putExtra("address", "00:00:00:00:00:00")))
    }

    @Test fun oneSnapshotMustMatchAddressModelAndSession() {
        val lease = SupportLeaseFixture.grant(address)
        val api = Api(address)
        assertNotNull(DeviceSupport.snapshot(api, lease))
        api.session = 6
        assertNull(DeviceSupport.snapshot(api, lease))
        api.session = 7; api.address = other
        assertNull(DeviceSupport.snapshot(api, lease))
        api.address = address; api.model = "A3184"
        assertNull(DeviceSupport.snapshot(api, lease))
        api.model = "A3049"; api.connected = false
        assertNull(DeviceSupport.snapshot(api, lease))
        api.connected = true
        assertNotNull(DeviceSupport.snapshot(api, lease))
    }

    @Test fun registryGrantCannotEnablePausedEnhancements() {
        val initial = SupportLeaseFixture.grant(address)
        assertTrue(DeviceSupport.isCurrent(initial))
        SystemEnhancementGateFixture.setPaused(true)
        val renewed = SupportLeaseFixture.grant(address)
        assertFalse(SystemEnhancementGate.enabled())
        assertNull(DeviceSupport.lease(address))
        assertFalse(DeviceSupport.isCurrent(renewed))
        assertNull(DeviceSupport.snapshot(Api(address), renewed))
    }

    @Test fun registryGrantCannotEnableUnknownEnhancements() {
        SystemEnhancementGateFixture.setPaused(null)
        val lease = SupportLeaseFixture.grant(address)
        assertFalse(SystemEnhancementGate.enabled())
        assertNull(DeviceSupport.lease(address))
        assertFalse(DeviceSupport.isCurrent(lease))
        assertNull(DeviceSupport.snapshot(Api(address), lease))
        SystemEnhancementGateFixture.setPaused(false)
        assertTrue(DeviceSupport.isCurrent(lease))
        assertNotNull(DeviceSupport.snapshot(Api(address), lease))
    }

    @Test fun replacementDuringBinderReadDiscardsTheCapturedSnapshot() {
        val old = SupportLeaseFixture.grant(address)
        val api = Api(address)
        api.onRead = { SupportLeaseFixture.grant(address, session = 8) }
        assertNull(DeviceSupport.snapshot(api, old))
        assertFalse(DeviceSupport.isCurrent(old))
        val current = requireNotNull(DeviceSupport.lease(address))
        val late = Intent().putExtra("support_publisher", old.publisher).putExtra("support_session", old.session)
        assertFalse(DeviceSupport.matches(late, current))
        late.putExtra("support_publisher", current.publisher).putExtra("support_session", current.session)
        assertTrue(DeviceSupport.matches(late, current))
    }

    private class Api(var address: String) : IAirPodsControl.Default() {
        var model = "A3049"
        var session = 7L
        var connected = true
        var onRead: () -> Unit = {}
        private val binder by lazy { Binder().apply {
            attachInterface(this@Api, "me.hyperpods.bridge.IAirPodsControl")
        } }
        override fun asBinder() = binder
        override fun getUiSnapshot(): android.os.Bundle {
            val result = ControlUiSnapshotCodec.encode(ControlUiSnapshot(session,
                SystemClock.elapsedRealtime(), address, connected, 0, mapOf("model_number" to model)))
            onRead()
            return result
        }
    }
}
