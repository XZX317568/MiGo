package me.hyperpods.bridge.backend

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class ScopedToneEditCodecTest {
    private val edit = ScopedToneEdit("AA:BB:CC:DD:EE:FF", 17, 80)

    @Test fun roundTripRejectsMalformedScopeValuesAndExtraInput() {
        val json = ScopedToneEditCodec.encode(edit)
        assertEquals(ScopedToneEditCodec.Decoded.Edit(edit), ScopedToneEditCodec.decode(json))
        for (invalid in listOf(
            json.replace("\"target\":80", "\"target\":101"),
            json.replace("\"target\":80", "\"target\":-1"),
            json.replace("\"target\":80", "\"target\":\"80\""),
            json.replace("\"session\":17", "\"session\":17.5"),
            json.replace("\"session\":17", "\"session\":0"),
            json.replace("AA:BB:CC:DD:EE:FF", "device"),
            json.dropLast(1) + ",\"extra\":true}",
            "$json trailing"
        )) assertEquals(invalid, ScopedToneEditCodec.Decoded.Invalid, ScopedToneEditCodec.decode(invalid))
        assertEquals(ScopedToneEditCodec.Decoded.Unsupported,
            ScopedToneEditCodec.decode(json.replace("hyperpods.tone.v1", "other.v1")))
    }

    @Test fun editingScopeComesFromReadableSharedStateOnly() {
        val snapshot = ControlUiSnapshot(17, 1, edit.address, true, 0,
            textValues = mapOf("setting_chime_volume_state" to "confirmed",
                "setting_chime_volume_confirmed" to "80"),
            intValues = mapOf("chime_volume" to 20))
        assertEquals(edit, ScopedToneEdit.from(snapshot))
        assertNull(ScopedToneEdit.from(snapshot.copy(textValues = emptyMap())))
        assertNull(ScopedToneEdit.from(snapshot.copy(connected = false)))
        assertNull(ScopedToneEdit.from(snapshot.copy(sessionId = 0)))
        assertNull(ScopedToneEdit.from(snapshot.copy(textValues = mapOf(
            "setting_chime_volume_state" to "confirmed", "setting_chime_volume_confirmed" to "101"))))
        assertEquals(edit.copy(target = 60), ScopedToneEdit.from(snapshot.copy(textValues = mapOf(
            "setting_chime_volume_state" to "requested", "setting_chime_volume_target" to "60",
            "setting_chime_volume_confirmed" to "80"))))
    }
}
