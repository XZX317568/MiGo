package me.hyperpods.bridge.preferences

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import me.hyperpods.bridge.service.LidPopupPreferences
import org.junit.Assert.*
import org.junit.Before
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
class LocalPreferenceTransferReplayTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val address = "AA:BB:CC:DD:EE:10"
    private val other = "AA:BB:CC:DD:EE:11"
    private fun prefs(name: String) = app.getSharedPreferences(name, 0)
    private fun profile(mac: String) = prefs("hyperpods_session_device_${mac.replace(':', '_')}")
    private fun document(body: String) =
        """{"format":"hyperpods-local-preferences","version":1,"source_version":"test-1",$body}"""
    private fun rejected(action: () -> Unit) { assertTrue(runCatching(action).isFailure) }

    @Before fun paired() {
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val adapter = BluetoothAdapter.getDefaultAdapter()
        val device = adapter.getRemoteDevice(address)
        shadowOf(device).setBondState(BluetoothDevice.BOND_BONDED)
        shadowOf(adapter).setBondedDevices(setOf(device))
    }

    @Test fun allSupportedChoicesRoundTripIncludingFalseZeroAndEmptyAppSelection() {
        val expected = LocalPreferenceTransfer("test+1", PhonePreferences(false, true, false, true, false, false),
            HeadPreferences(false, true, false, 0, emptySet()), DevicePreferences(false, 0, 3, 4))
        assertEquals(expected, LocalPreferenceCodec.read(LocalPreferenceCodec.encode(expected).byteInputStream()))
        val partial = LocalPreferenceCodec.decode(document(""""device":{"stem_single":0}"""))
        assertEquals(DevicePreferences(single = 0), partial.device)
        assertNull(partial.phone)
        assertNull(partial.head)
    }

    @Test fun automaticReturnPreferenceTransfersWithoutGrantingEnhancementOrStartingService() {
        val store = LocalPreferenceStore(app)
        val old = LocalPreferenceCodec.decode(document(""""phone":{"multi_device":true}"""))
        prefs("hyperpods_session").edit().putBoolean("automatic_audio_return", false).commit()
        store.apply(old, null)
        assertFalse(prefs("hyperpods_session").getBoolean("automatic_audio_return", true))
        val imported = LocalPreferenceCodec.decode(document(""""phone":{"automatic_audio_return":true}"""))
        val result = store.apply(imported, null)
        assertEquals(PreferenceWrite.SAVED, result.sections[PreferenceSection.PHONE])
        assertEquals(true, store.snapshot().phone?.automaticAudioReturn)
        assertTrue(prefs("entitlement").all.isEmpty())
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun peerIslandChoiceTransfersIndependentlyAndOldDocumentsPreserveIt() {
        val store = LocalPreferenceStore(app)
        val preference = me.hyperpods.bridge.service.PeerIslandPreferences
        assertTrue(preference.enabled(app))
        val initial = prefs("hyperpods_session").all
        val imported = LocalPreferenceCodec.decode(document(""""phone":{"peer_island":false}"""))
        val result = store.apply(imported, null)
        assertEquals(PreferenceWrite.SAVED, result.sections[PreferenceSection.PHONE])
        assertFalse(preference.enabled(app))
        assertEquals(false, store.snapshot().phone?.peerIsland)
        assertEquals(initial + (preference.FEATURE_ID to false), prefs("hyperpods_session").all)
        store.apply(LocalPreferenceCodec.decode(document(""""phone":{"lid_popup":true}""")), null)
        assertFalse(preference.enabled(app))
        assertTrue(prefs("entitlement").all.isEmpty())
        assertNull(shadowOf(app).nextStartedService)
        val exported = LocalPreferenceCodec.decode(LocalPreferenceCodec.encode(store.snapshot()))
        preference.setEnabled(app, true)
        store.apply(exported, null)
        assertFalse(preference.enabled(app))
    }

    @Test fun rejectsUnsupportedTypesVersionsSecretsDuplicatesAndRangesBeforeImport() {
        val bad = listOf(
            document(""""device":{"stem_single":5}"""),
            document(""""device":{"stem_single":1.0}"""),
            document(""""device":{"stem_single":"1"}"""),
            document(""""phone":{"lid_popup":null}"""),
            document(""""phone":{"lid_popup":true,"lid_popup":false}"""),
            document(""""phone":{}"""),
            document(""""head":{"enabled":true}"""),
            document(""""head":{"lock_mode":3}"""),
            document(""""head":{"apps":["com.test.one","com.test.one"]}"""),
            document(""""head":{"apps":["bad/package"]}"""),
            document(""""device":{"device_mac":"AA:BB:CC:DD:EE:10"}"""),
            document(""""device":{"adaptive_strength":50}"""),
            document(""""phone":{"lid_popup":false},"irk":"private""""),
            document(""""phone":{"lid_popup":true}""").replace("\"version\":1", "\"version\":2"),
            document(""""phone":{"lid_popup":true}""") + "{}",
            "[]", "", "null"
        )
        bad.forEach { json -> rejected { LocalPreferenceCodec.decode(json) } }
        assertTrue(prefs("hyperpods_session").all.isEmpty())
    }

    @Test fun rejectsInvalidUtf8AndStopsReadingAtTheSizeLimit() {
        rejected { LocalPreferenceCodec.read(byteArrayOf(0xC3.toByte(), 0x28).inputStream()) }
        var count = 0
        val source = object : java.io.InputStream() {
            override fun read(): Int { count++; return ' '.code }
        }
        rejected { LocalPreferenceCodec.read(source) }
        assertEquals(LocalPreferenceCodec.MAX_BYTES + 1, count)
        rejected { LocalPreferenceCodec.decode(" ".repeat(LocalPreferenceCodec.MAX_BYTES + 1)) }
    }

    @Test fun exportUsesOnlyLocalFieldsAndDoesNotMigrateOrBorrowAnotherProfile() {
        prefs("hyperpods_session").edit().putString("device_mac", address)
            .putString("device_name", "Private headphone name").putString("irk", "private-key")
            .putBoolean("automatic_connection", false).putInt("stem_single", 3)
            .putInt("adaptive_strength", 87).putInt("mic_mode", 2).commit()
        val store = LocalPreferenceStore(app)
        assertNull(store.readDevice(other))
        val before = profile(address).all
        val exported = store.snapshot(address)
        assertEquals(DevicePreferences(false, 3), exported.device)
        assertEquals(before, profile(address).all)
        val json = LocalPreferenceCodec.encode(exported)
        for (privateValue in listOf(address, "Private headphone name", "private-key", "mic_mode", "adaptive_strength"))
            assertFalse(privateValue, json.contains(privateValue))
        profile(address).edit().putBoolean("profile_initialized", true).putInt("stem_double", 4).commit()
        assertEquals(DevicePreferences(double = 4), store.readDevice(address))
    }

    @Test fun importsOnlyPresentFieldsAndDisablesHeadGesturesWithoutRestoringAuthority() {
        val phone = prefs("hyperpods_session")
        phone.edit().putBoolean("multi_device", false).putBoolean("vendor_id_spoof", false)
            .putInt("mic_mode", 2).putString("device_mac", other).commit()
        val head = prefs("head_gestures")
        head.edit().putBoolean("enabled", true).putBoolean("calls", true).putInt("lock_mode", 2).commit()
        profile(address).edit().putInt("stem_double", 2).putInt("adaptive_strength", 75).commit()
        val result = LocalPreferenceStore(app).apply(LocalPreferenceTransfer("test",
            PhonePreferences(lidPopup = false, multiDevice = true),
            HeadPreferences(notifications = false), DevicePreferences(automaticConnection = true, single = 4)), address)
        assertTrue(result.sections.values.all { it == PreferenceWrite.SAVED })
        assertTrue(result.headChanged)
        assertTrue(result.connectionPreferencesDeferred)
        assertFalse(head.getBoolean("enabled", true))
        assertTrue(head.getBoolean("calls", false))
        assertEquals(2, head.getInt("lock_mode", -1))
        assertFalse(phone.getBoolean("vendor_id_spoof", true))
        assertEquals(other, phone.getString("device_mac", null))
        assertEquals(2, phone.getInt("mic_mode", -1))
        assertEquals(2, profile(address).getInt("stem_double", -1))
        assertEquals(75, profile(address).getInt("adaptive_strength", -1))
        assertTrue(profile(address).getBoolean(LocalPreferenceStore.CONNECTION_PENDING, false))
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun invalidOrUnpairedExplicitTargetCannotPartiallyApplyPhoneSettings() {
        val transfer = LocalPreferenceTransfer("test", PhonePreferences(lidPopup = true), device = DevicePreferences(single = 1))
        rejected { LocalPreferenceStore(app).apply(transfer, other) }
        assertTrue(prefs("hyperpods_session").all.isEmpty())
        rejected { LocalPreferenceStore(app).apply(transfer.copy(device = DevicePreferences(single = 8)), address) }
        assertTrue(prefs("hyperpods_session").all.isEmpty())
        shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        rejected { LocalPreferenceStore(app).apply(transfer, address) }
        assertTrue(prefs("hyperpods_session").all.isEmpty())
    }

    @Test fun noTargetSkipsDeviceButGeneralChoicesRemainUsableWithoutBluetoothPermission() {
        shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val result = LocalPreferenceStore(app).apply(LocalPreferenceTransfer("test",
            PhonePreferences(lidPopup = false), device = DevicePreferences(single = 4)), null)
        assertEquals(PreferenceWrite.SAVED, result.sections[PreferenceSection.PHONE])
        assertEquals(PreferenceWrite.SKIPPED, result.sections[PreferenceSection.DEVICE])
        assertTrue(profile(address).all.isEmpty())
    }

    @Test fun aLaterCommitFailureRetainsEarlierResultsAndDoesNotPretendToRollbackMemory() {
        var commits = 0
        val store = LocalPreferenceStore(app) { editor ->
            editor.commit()
            ++commits != 2
        }
        val result = store.apply(LocalPreferenceTransfer("test",
            PhonePreferences(lidPopup = true, caseAlert = false), HeadPreferences(calls = false)), null)
        assertEquals(PreferenceWrite.SAVED, result.sections[PreferenceSection.PHONE])
        assertEquals(PreferenceWrite.NOT_PERSISTED, result.sections[PreferenceSection.CASE_ALERT])
        assertEquals(PreferenceWrite.SAVED, result.sections[PreferenceSection.HEAD])
        assertFalse(prefs("hyperpods_case_battery_alert").getBoolean("enabled", true))
    }

    @Test fun preferenceFileFailureStillReportsAndRefreshesTheOtherSavedSections() {
        val brokenHead = object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                if (name == "head_gestures") throw IllegalStateException("storage unavailable")
                return super.getSharedPreferences(name, mode)
            }
        }
        val result = LocalPreferenceStore(brokenHead).apply(LocalPreferenceTransfer("test",
            PhonePreferences(lidPopup = true), HeadPreferences(calls = false)), null)
        assertEquals(PreferenceWrite.SAVED, result.sections[PreferenceSection.PHONE])
        assertEquals(PreferenceWrite.NOT_PERSISTED, result.sections[PreferenceSection.HEAD])
        assertTrue(result.headChanged)
        assertTrue(prefs("hyperpods_session").getBoolean(LidPopupPreferences.FEATURE_ID, false))
    }

    @Test fun bondLossBetweenFilesIsReportedWithoutLosingThePhoneResult() {
        val store = LocalPreferenceStore(app) { editor ->
            editor.commit().also {
                shadowOf(BluetoothAdapter.getDefaultAdapter()).setBondedDevices(emptySet())
            }
        }
        val result = store.apply(LocalPreferenceTransfer("test", PhonePreferences(lidPopup = true),
            device = DevicePreferences(single = 4)), address)
        assertEquals(PreferenceWrite.SAVED, result.sections[PreferenceSection.PHONE])
        assertEquals(PreferenceWrite.NOT_PERSISTED, result.sections[PreferenceSection.DEVICE])
        assertTrue(profile(address).all.isEmpty())
    }
}
