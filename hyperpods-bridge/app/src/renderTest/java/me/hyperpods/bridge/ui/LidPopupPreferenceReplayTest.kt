package me.hyperpods.bridge.ui

import android.app.Application
import android.content.pm.ProviderInfo
import android.database.ContentObserver
import android.net.Uri
import android.os.Looper
import me.hyperpods.bridge.ModuleContract
import me.hyperpods.bridge.protocol.CustomLidPopupContract
import me.hyperpods.bridge.preferences.LocalPreferenceCodec
import me.hyperpods.bridge.preferences.LocalPreferenceStore
import me.hyperpods.bridge.preferences.LocalPreferenceTransfer
import me.hyperpods.bridge.preferences.PhonePreferences
import me.hyperpods.bridge.preferences.PreferenceSection
import me.hyperpods.bridge.preferences.PreferenceWrite
import me.hyperpods.bridge.service.LidPopupPreferences
import me.hyperpods.bridge.service.VendorPrefProvider
import me.hyperpods.bridge.xposed.LidPopupSetting
import me.hyperpods.bridge.xposed.LidSettingFixture
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowContentResolver

/** The production preference/provider/cache chain; no duplicate preference implementation. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class LidPopupPreferenceReplayTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("hyperpods_session", 0)
    private lateinit var provider: VendorPrefProvider
    private val canonical = LidPopupPreferences.FEATURE_ID
    private val legacy = LidPopupPreferences.LEGACY_FEATURE_ID
    private val observers = mutableListOf<ContentObserver>()

    @Before fun setup() {
        prefs.edit().clear().commit()
        provider = VendorPrefProvider().apply {
            attachInfo(app, ProviderInfo().apply { authority = ModuleContract.VENDOR_AUTHORITY })
        }
        ShadowContentResolver.registerProviderInternal(ModuleContract.VENDOR_AUTHORITY, provider)
        LidSettingFixture.reset()
    }

    @After fun cleanup() {
        LidPopupSetting.resetForTest()
        LidSettingFixture.drain()
        observers.forEach { app.contentResolver.unregisterContentObserver(it) }
        provider.shutdown()
        prefs.edit().clear().commit()
    }

    private fun uri(key: String) = Uri.parse("content://${ModuleContract.VENDOR_AUTHORITY}/$key")
    private fun read(key: String): Boolean = app.contentResolver.query(uri(key), null, null, null, null)!!.use {
        assertTrue(it.moveToFirst())
        it.getString(0).toBoolean()
    }
    private fun assertChoice(value: Boolean) {
        assertEquals(value, LidPopupPreferences.enabled(app))
        assertEquals(value, read(canonical))
        assertEquals(value, read(legacy))
    }
    private fun observe(key: String, changed: () -> Unit) {
        val observer = object : ContentObserver(null) {
            override fun onChange(selfChange: Boolean) = changed()
        }
        observers += observer
        app.contentResolver.registerContentObserver(uri(key), false, observer)
    }

    @Test fun legacyOnlyMigratesWithoutOverridingAnExplicitCanonicalDisable() {
        assertEquals(canonical, CustomLidPopupContract.PREF_KEY)
        assertChoice(false)
        prefs.edit().putBoolean(legacy, true).commit()
        assertChoice(true)
        prefs.edit().putBoolean(canonical, false).commit()
        assertChoice(false)
        LidPopupPreferences.setEnabled(app, true)
        assertTrue(prefs.getBoolean(canonical, false))
        assertFalse("new writes retire the old stored key", prefs.contains(legacy))
        assertChoice(true)
        LidPopupPreferences.setEnabled(app, false)
        assertChoice(false)
    }

    @Test fun setterAndRealImportNotifyBothUrisAndTheCachedBluetoothChoice() {
        var canonicalChanges = 0
        var legacyChanges = 0
        observe(canonical) { canonicalChanges++ }
        observe(legacy) { legacyChanges++ }
        fun expectBothChanged(action: () -> Unit) {
            val beforeCanonical = canonicalChanges
            val beforeLegacy = legacyChanges
            action()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("canonical observer must invalidate", canonicalChanges > beforeCanonical)
            assertTrue("legacy process observer must invalidate too", legacyChanges > beforeLegacy)
        }
        expectBothChanged { LidPopupPreferences.setEnabled(app, true) }
        LidSettingFixture.warm(app)
        assertTrue(LidPopupSetting.enabled(app))
        expectBothChanged { LidPopupPreferences.setEnabled(app, false) }
        assertFalse("observer closes the cache before its queued provider read", LidPopupSetting.enabled(app))
        LidSettingFixture.drain()
        assertFalse(LidPopupSetting.enabled(app))
        fun importChoice(value: Boolean) {
            val document = LocalPreferenceCodec.decode(LocalPreferenceCodec.encode(
                LocalPreferenceTransfer("test", phone = PhonePreferences(lidPopup = value))))
            val result = LocalPreferenceStore(app).apply(document, null)
            assertEquals(PreferenceWrite.SAVED, result.sections[PreferenceSection.PHONE])
        }
        // Exercise the actual codec/store writer on API 29 and 35, not a guessed clear/reset path.
        expectBothChanged { importChoice(true) }
        LidSettingFixture.drain()
        assertChoice(true)
        assertTrue(LidPopupSetting.enabled(app))
        expectBothChanged { importChoice(false) }
        assertFalse(LidPopupSetting.enabled(app))
        LidSettingFixture.drain()
        assertChoice(false)
        assertFalse(LidPopupSetting.enabled(app))
    }

    @Test @Config(sdk = [35])
    fun sdk35ClearDefensivelyInvalidatesBothUrisButIsNotAProductionResetPath() {
        LidPopupPreferences.setEnabled(app, true)
        shadowOf(Looper.getMainLooper()).idle()
        LidSettingFixture.warm(app)
        assertTrue(LidPopupSetting.enabled(app))
        var canonicalChanges = 0
        var legacyChanges = 0
        observe(canonical) { canonicalChanges++ }
        observe(legacy) { legacyChanges++ }
        // Android R+ dispatches a null-key preference callback; API 29 does not promise this.
        prefs.edit().clear().commit()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(canonicalChanges > 0)
        assertTrue(legacyChanges > 0)
        assertFalse(LidPopupSetting.enabled(app))
        LidSettingFixture.drain()
        assertChoice(false)
        assertFalse(LidPopupSetting.enabled(app))
    }

    @Test fun aliasDoesNotExpandTheReadOnlyProviderWhitelist() {
        assertNull(app.contentResolver.query(uri("device_address"), null, null, null, null))
        assertThrows(UnsupportedOperationException::class.java) { provider.delete(uri(legacy), null, null) }
        assertChoice(false)
    }
}
