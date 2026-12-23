package me.hyperpods.bridge.backend

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class SharedListeningMaskEditCodecTest {
    private val edit = SharedListeningMaskEdit("AA:BB:CC:DD:EE:FF", 17, 7, 15)
    @Test fun roundTripRequiresExactScopeMasksAndKnownSchema() {
        val json = SharedListeningMaskEditCodec.encode(edit)
        assertEquals(SharedListeningMaskEditCodec.Decoded.Edit(edit), SharedListeningMaskEditCodec.decode(json))
        for (invalid in listOf(
            json.replace("\"expected\":7", "\"expected\":16"),
            json.replace("\"target\":15", "\"target\":0"),
            json.replace("\"session\":17", "\"session\":17.5"),
            json.replace("\"expected\":7", "\"expected\":\"7\""),
            json.replace("AA:BB:CC:DD:EE:FF", "device"),
            json.dropLast(1) + ",\"extra\":true}",
            "$json trailing"
        )) assertEquals(invalid, SharedListeningMaskEditCodec.Decoded.Invalid, SharedListeningMaskEditCodec.decode(invalid))
        assertEquals(SharedListeningMaskEditCodec.Decoded.Unsupported,
            SharedListeningMaskEditCodec.decode(json.replace("hyperpods.listening-mask.v1", "other.v1")))
    }

    @Test fun projectionRequiresActualSettledMaskAndIgnoresLegacyDefaults() {
        val snapshot = ControlUiSnapshot(17, 1, edit.address, true, 0,
            textValues = mapOf("setting_long_press_modes_state" to "confirmed",
                "setting_long_press_modes_confirmed" to "7"),
            intValues = mapOf("long_press_modes" to 15))
        assertEquals(SharedListeningMaskSnapshot(edit.address, 17, 7), SharedListeningMaskSnapshot.from(snapshot))
        assertNull(SharedListeningMaskSnapshot.from(snapshot.copy(textValues = emptyMap())))
        assertNull(SharedListeningMaskSnapshot.from(snapshot.copy(connected = false)))
        assertNull(SharedListeningMaskSnapshot.from(snapshot.copy(textValues = snapshot.textValues +
            mapOf("setting_long_press_modes_state" to "requested", "setting_long_press_modes_target" to "15"))))
    }
}
