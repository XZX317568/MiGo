package me.hyperpods.bridge.backend

import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35], manifest = org.robolectric.annotation.Config.NONE,
    application = android.app.Application::class)
class SharedEqCodecReplayTest {
    private val edit = SharedEqEdit("AA:BB:CC:DD:EE:FF", 17L, SharedEqValue.RECOMMENDED,
        SharedEqValue(true, 0, 50, 100))

    @Test fun codecRoundTripsTheCompleteScopedEdit() {
        assertEquals(SharedEqEditCodec.Decoded.Edit(edit), SharedEqEditCodec.decode(SharedEqEditCodec.encode(edit)))
        val lowercase = edit.copy(address = edit.address.lowercase())
        assertEquals(SharedEqEditCodec.Decoded.Edit(lowercase),
            SharedEqEditCodec.decode(SharedEqEditCodec.encode(lowercase)))
    }

    @Test fun unknownOperationsRemainUnsupported() {
        assertEquals(SharedEqEditCodec.Decoded.Unsupported, SharedEqEditCodec.decode("{}"))
        assertEquals(SharedEqEditCodec.Decoded.Unsupported, SharedEqEditCodec.decode("{\"schema\":\"other.v1\"}"))
    }

    @Test fun invalidRequestsCannotCoerceStringsFractionsOrExtraFields() {
        val json = SharedEqEditCodec.encode(edit)
        for (invalid in listOf("", "[]", json + " {}", "x".repeat(1025),
            json.replace("\"session\":17", "\"session\":0"),
            json.replace("\"session\":17", "\"session\":17.5"),
            json.replace("\"session\":17", "\"session\":\"17\""),
            json.replace("AA:BB:CC:DD:EE:FF", "unknown"),
            json.replace("\"low\":0", "\"low\":-1"),
            json.replace("\"high\":100", "\"high\":101"),
            json.replace("\"enabled\":true", "\"enabled\":\"true\""),
            json.replace("\"enabled\":true", "\"enabled\":true,\"extra\":1"),
            json.dropLast(1) + ",\"extra\":1}")) {
            assertEquals(invalid, SharedEqEditCodec.Decoded.Invalid, SharedEqEditCodec.decode(invalid))
        }
    }

}
