package me.hyperpods.bridge.backend

import org.json.JSONObject

/** Versioned operation on the existing JSON IPC entry point; no AIDL transaction changes. */
object SharedEqEditCodec {
    private const val SCHEMA = "hyperpods.eq.v1"

    sealed interface Decoded {
        data class Edit(val value: SharedEqEdit) : Decoded
        data object Unsupported : Decoded
        data object Invalid : Decoded
    }

    fun encode(edit: SharedEqEdit): String {
        val obj = ScopedEditJson.envelope(SCHEMA, edit.address, edit.sessionId)
        require(edit.expected.valid && edit.target.valid)
        fun value(v: SharedEqValue) = JSONObject().put("enabled", v.enabled)
            .put("low", v.low).put("mid", v.mid).put("high", v.high)
        return obj.put("expected", value(edit.expected)).put("target", value(edit.target)).toString()
    }

    fun decode(json: String): Decoded =
        ScopedEditJson.decode<Decoded>(json, SCHEMA, Decoded.Invalid, Decoded.Unsupported) { obj, address, session ->
            ScopedEditJson.requireFields(obj, "expected", "target")
            fun value(name: String): SharedEqValue {
                val fields = obj.get(name) as? JSONObject ?: error("Expected EQ object")
                require(fields.keys().asSequence().toSet() == setOf("enabled", "low", "mid", "high"))
                return SharedEqValue(fields.get("enabled") as? Boolean ?: error("Expected Boolean"),
                    ScopedEditJson.intIn(fields, "low", 0..100), ScopedEditJson.intIn(fields, "mid", 0..100),
                    ScopedEditJson.intIn(fields, "high", 0..100))
            }
            Decoded.Edit(SharedEqEdit(address, session, value("expected"), value("target")))
        }
}
