package me.hyperpods.bridge.preferences

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import me.hyperpods.bridge.protocol.ProtocolSession
import org.junit.Assert.*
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
class AutomaticReturnExportReplayTest {
    private val app get() = RuntimeEnvironment.getApplication()

    private fun installation(name: String) = object : ContextWrapper(app) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(candidate: String, mode: Int): SharedPreferences =
            super.getSharedPreferences("${name}_$candidate", mode)
    }

    private fun phone(context: Context) = context.getSharedPreferences("hyperpods_session", 0)

    private fun sessionPolicy(context: Context): Boolean {
        val session = ProtocolSession(context)
        return try { session.boolFeature("automatic_audio_return") }
        finally { session.stop() }
    }

    private fun export(context: Context): LocalPreferenceTransfer {
        val before = phone(context).all
        val document = LocalPreferenceCodec.read(
            LocalPreferenceCodec.encode(LocalPreferenceStore(context).snapshot()).byteInputStream())
        assertEquals("export must not migrate source preferences", before, phone(context).all)
        assertNull("export must not start a service", shadowOf(app).nextStartedService)
        return document
    }

    @Test fun legacyAutomaticChoiceSurvivesOwnBackupRestoredToAFreshInstall() {
        val source = installation("legacy_automatic")
        assertTrue(phone(source).edit().putBoolean("multi_device", true).commit())
        val document = export(source) // No protocol owner has migrated the old choice yet.
        assertTrue("the real source owner resolves the old setting as automatic", sessionPolicy(source))

        val target = installation("fresh_target")
        assertTrue(phone(target).all.isEmpty())
        val result = LocalPreferenceStore(target).apply(document, null)
        assertEquals(PreferenceWrite.SAVED, result.sections[PreferenceSection.PHONE])
        val actual = sessionPolicy(target)
        println("legacy automatic backup: expected=true, restored=$actual, exported=${document.phone?.automaticAudioReturn}")
        assertTrue("a successful restore must keep the source automatic-return choice", actual)
        assertTrue(target.getSharedPreferences("entitlement", 0).all.isEmpty())
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun legacyManualChoiceOverridesAnAutomaticTargetWithoutMigratingTheSource() {
        val source = installation("legacy_manual")
        assertTrue(phone(source).edit().putBoolean("multi_device", false).commit())
        val document = export(source)
        assertFalse(sessionPolicy(source))

        val target = installation("automatic_target")
        assertTrue(phone(target).edit().putBoolean("automatic_audio_return", true).commit())
        val result = LocalPreferenceStore(target).apply(document, null)
        assertEquals(PreferenceWrite.SAVED, result.sections[PreferenceSection.PHONE])
        assertFalse("restore must use the source policy rather than the target's old choice", sessionPolicy(target))
    }

    @Test fun savedLegacyDeviceExportsItsAutomaticDefaultWithoutConnectionIdentity() {
        val source = installation("legacy_device")
        val address = "AA:BB:CC:DD:EE:10"
        assertTrue(phone(source).edit().putString("device_mac", address).commit())
        val document = export(source)
        assertTrue(sessionPolicy(source))
        assertEquals(true, document.phone?.automaticAudioReturn)
        assertFalse(LocalPreferenceCodec.encode(document).contains(address))
    }

    @Test fun explicitChoiceTakesPrecedenceOverBothLegacySignals() {
        for (choice in listOf(false, true)) {
            val source = installation("explicit_$choice")
            assertTrue(phone(source).edit().putBoolean("automatic_audio_return", choice)
                .putBoolean("multi_device", !choice).putString("device_mac", "AA:BB:CC:DD:EE:10").commit())
            assertEquals(choice, export(source).phone?.automaticAudioReturn)
            assertEquals(choice, sessionPolicy(source))
        }
    }

    @Test fun freshExportStillOmitsAnUnchosenPolicyAndRestoresAsManual() {
        val source = installation("fresh_source")
        val document = export(source)
        assertNull(document.phone?.automaticAudioReturn)
        assertFalse(sessionPolicy(source))
        val target = installation("fresh_destination")
        LocalPreferenceStore(target).apply(document, null)
        assertFalse(sessionPolicy(target))
    }
}
