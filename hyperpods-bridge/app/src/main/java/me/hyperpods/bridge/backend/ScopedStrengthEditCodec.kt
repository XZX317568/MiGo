package me.hyperpods.bridge.backend

/** A strength edit belongs to the physical connection shown when the user starts editing. */
data class ScopedStrengthEdit(val address: String, val sessionId: Long, val target: Int)

/** Reuses the extension IPC without changing any legacy AIDL transaction or setter. */
object ScopedStrengthEditCodec {
    private const val SCHEMA = "hyperpods.strength.v1"

    sealed interface Decoded {
        data class Edit(val value: ScopedStrengthEdit) : Decoded
        data object Unsupported : Decoded
        data object Invalid : Decoded
    }

    fun encode(edit: ScopedStrengthEdit): String {
        val obj = ScopedEditJson.envelope(SCHEMA, edit.address, edit.sessionId)
        require(edit.target in 0..100)
        return obj.put("target", edit.target).toString()
    }

    fun decode(json: String): Decoded =
        ScopedEditJson.decode<Decoded>(json, SCHEMA, Decoded.Invalid, Decoded.Unsupported) { obj, address, session ->
            ScopedEditJson.requireFields(obj, "target")
            Decoded.Edit(ScopedStrengthEdit(address, session, ScopedEditJson.intIn(obj, "target", 0..100)))
        }
}
