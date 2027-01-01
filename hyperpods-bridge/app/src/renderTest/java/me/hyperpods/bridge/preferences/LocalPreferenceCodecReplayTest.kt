package me.hyperpods.bridge.preferences

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class LocalPreferenceCodecReplayTest {
    @Test fun deviceBackupDoesNotMixTwoRevisionsDuringAnImport() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val address = "AA:BB:CC:DD:EE:10"
        val adapter = BluetoothAdapter.getDefaultAdapter()
        val device = adapter.getRemoteDevice(address)
        shadowOf(device).setBondState(BluetoothDevice.BOND_BONDED)
        shadowOf(adapter).setBondedDevices(setOf(device))

        val profileName = "hyperpods_session_device_${address.replace(':', '_')}"
        val profile = app.getSharedPreferences(profileName, 0)
        assertTrue(profile.edit().putBoolean("automatic_connection", false).putInt("stem_double", 0).commit())
        assertTrue(app.getSharedPreferences("hyperpods_session", 0).edit()
            .putString("device_mac", address).putInt("stem_single", 1).putInt("stem_double", 4).commit())
        val before = DevicePreferences(automaticConnection = false, single = 1, double = 0)
        val after = DevicePreferences(automaticConnection = true, single = 2, double = 3, triple = 4)

        // Publish one complete import just after the export captures the old profile.
        val store = LocalPreferenceStore(app)
        val intercepted = object : SharedPreferences by profile {
            var imported = false
            override fun getAll(): Map<String, *> {
                val captured = profile.all
                if (!imported) {
                    imported = true
                    val result = store.apply(LocalPreferenceTransfer("test", device = after), address)
                    assertEquals(PreferenceWrite.SAVED, result.sections[PreferenceSection.DEVICE])
                }
                return captured
            }
        }
        val exporting = object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                if (name == profileName) intercepted else super.getSharedPreferences(name, mode)
        }

        val preview = LocalPreferenceStore(exporting).snapshot(address)
        assertEquals(after, store.snapshot(address).device)
        assertEquals(before, preview.device)
        val saved = "\uFEFF" + LocalPreferenceCodec.encode(preview).replace("\n", "\r\n")
        assertEquals(preview, LocalPreferenceCodec.read(saved.byteInputStream()))
        assertEquals(preview, LocalPreferenceCodec.decode(saved))
    }
}
