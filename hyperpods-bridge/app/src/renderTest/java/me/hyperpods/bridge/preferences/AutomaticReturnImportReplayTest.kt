package me.hyperpods.bridge.preferences

import android.app.Application
import me.hyperpods.bridge.protocol.ProtocolSession
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** First-run import precedes the actual protocol owner's one-time legacy migration. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class AutomaticReturnImportReplayTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("hyperpods_session", 0)

    private fun importPhone(body: String) {
        val document = LocalPreferenceCodec.decode(
            """{"format":"hyperpods-local-preferences","version":1,"source_version":"old","phone":{$body}}""")
        val result = LocalPreferenceStore(app).apply(document, null)
        assertEquals(PreferenceWrite.SAVED, result.sections[PreferenceSection.PHONE])
        assertNull("import does not create a service", shadowOf(app).nextStartedService)
        assertTrue("import does not grant enhancement", app.getSharedPreferences("entitlement", 0).all.isEmpty())
    }

    private fun sessionPolicy(): Boolean {
        val session = ProtocolSession(app)
        return try { session.boolFeature("automatic_audio_return") }
        finally { session.stop() }
    }

    @Test fun freshInstallImportWithoutAutomaticChoiceStaysManualAfterFirstOwnerConstruction() {
        assertTrue(prefs.all.isEmpty())
        importPhone(""""multi_device":true""")
        assertTrue(prefs.getBoolean("multi_device", false))
        assertFalse("imported multipoint preference is not consent to automatic return", sessionPolicy())
        assertFalse(prefs.getBoolean("automatic_audio_return", true))
    }

    @Test fun repeatedLegacyImportsCannotTurnFreshManualDefaultIntoUpgradeConsent() {
        importPhone(""""multi_device":false""")
        importPhone(""""multi_device":true""")
        assertFalse(sessionPolicy())
    }

    @Test fun exportBeforeFirstControlConnectionDoesNotTurnItsDefaultIntoAutomaticReturnConsent() {
        val store = LocalPreferenceStore(app)
        val exported = LocalPreferenceCodec.decode(LocalPreferenceCodec.encode(store.snapshot()))
        assertEquals(true, exported.phone?.multiDevice)
        assertNull(exported.phone?.automaticAudioReturn)
        val result = store.apply(exported, null)
        assertEquals(PreferenceWrite.SAVED, result.sections[PreferenceSection.PHONE])
        assertNull(shadowOf(app).nextStartedService)
        assertFalse(sessionPolicy())
    }

    @Test fun existingExplicitAutomaticChoiceSurvivesOldImportAndOwnerConstruction() {
        for (choice in listOf(false, true)) {
            prefs.edit().clear().putBoolean("automatic_audio_return", choice).commit()
            importPhone(""""multi_device":${!choice}""")
            assertEquals(choice, sessionPolicy())
        }
    }

    @Test fun existingLegacyChoiceIsResolvedBeforeImportedMultipointPreferenceOverwritesIt() {
        for (choice in listOf(false, true)) {
            prefs.edit().clear().putBoolean("multi_device", choice).commit()
            importPhone(""""multi_device":${!choice}""")
            assertEquals("preserve the original old-user policy", choice, sessionPolicy())
        }
    }

    @Test fun legacySavedDeviceKeepsItsOldAutomaticDefaultAcrossImport() {
        prefs.edit().putString("device_mac", "AA:BB:CC:DD:EE:10").commit()
        importPhone(""""multi_device":false""")
        assertTrue(sessionPolicy())
    }

    @Test fun explicitImportedAutomaticChoiceTakesEffectWithoutGrantingAccessOrStartingService() {
        importPhone(""""multi_device":true,"automatic_audio_return":true""")
        assertTrue(sessionPolicy())
        importPhone(""""automatic_audio_return":false""")
        assertFalse(sessionPolicy())
    }
}
