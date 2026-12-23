package me.hyperpods.bridge.backend

/** Expected-mask edit on the existing extension IPC; legacy transaction order is unchanged. */
object SharedListeningMaskEditCodec {
    private const val SCHEMA = "hyperpods.listening-mask.v1"

    sealed interface Decoded {
        data class Edit(val value: SharedListeningMaskEdit) : Decoded
        data object Unsupported : Decoded
        data object Invalid : Decoded
    }

    fun encode(edit: SharedListeningMaskEdit): String {
        val obj = ScopedEditJson.envelope(SCHEMA, edit.address, edit.sessionId)
        require(edit.expected in 1..15 && edit.target in 1..15)
        return obj.put("expected", edit.expected).put("target", edit.target).toString()
    }

    fun decode(json: String): Decoded =
        ScopedEditJson.decode<Decoded>(json, SCHEMA, Decoded.Invalid, Decoded.Unsupported) { obj, address, session ->
            ScopedEditJson.requireFields(obj, "expected", "target")
            Decoded.Edit(SharedListeningMaskEdit(address, session,
                ScopedEditJson.intIn(obj, "expected", 1..15), ScopedEditJson.intIn(obj, "target", 1..15)))
        }
}
