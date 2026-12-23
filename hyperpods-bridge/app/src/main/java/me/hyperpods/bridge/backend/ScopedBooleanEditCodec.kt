package me.hyperpods.bridge.backend

/** Explicit, independent boolean settings; a remembered value is never a compound-write input. */
data class ScopedBooleanEdit(val address: String, val sessionId: Long, val id: String, val target: Boolean)

object ScopedBooleanEditCodec {
    private const val SCHEMA = "hyperpods.boolean.v1"
    private const val LOCAL_SCHEMA = "hyperpods.connection.preference.v1"
    private const val SWITCH_SCHEMA = "hyperpods.switch.v1"
    private val ids = setOf("adaptive_volume", "conversation")
    private val switchIds = setOf("hearing_aid", "ear_detection", "in_case_tone", "multi_device",
        "automatic_audio_return") + me.hyperpods.bridge.protocol.BoolFeature.entries.map { it.id }
    sealed interface Decoded {
        data class Edit(val value: ScopedBooleanEdit) : Decoded
        data object Unsupported : Decoded
        data object Invalid : Decoded
    }
    fun encode(edit: ScopedBooleanEdit): String {
        val schema = when (edit.id) {
            "auto_connect" -> LOCAL_SCHEMA
            in ids -> SCHEMA
            in switchIds -> SWITCH_SCHEMA
            else -> throw IllegalArgumentException("Unsupported switch")
        }
        return ScopedEditJson.envelope(schema, edit.address, edit.sessionId, allowOffline = schema == LOCAL_SCHEMA)
            .put("id", edit.id).put("target", edit.target).toString()
    }
    fun decode(json: String): Decoded {
        val legacy = decode(json, SCHEMA, ids)
        if (legacy != Decoded.Unsupported) return legacy
        val device = decode(json, SWITCH_SCHEMA, switchIds)
        return if (device == Decoded.Unsupported) decode(json, LOCAL_SCHEMA, setOf("auto_connect")) else device
    }

    private fun decode(json: String, schema: String, allowed: Set<String>): Decoded =
        ScopedEditJson.decode<Decoded>(json, schema, Decoded.Invalid, Decoded.Unsupported, allowOffline = schema == LOCAL_SCHEMA) { obj, address, session ->
            ScopedEditJson.requireFields(obj, "id", "target")
            val id = obj.get("id") as? String ?: error("Expected setting id")
            require(id in allowed)
            val target = obj.get("target") as? Boolean ?: error("Expected boolean")
            Decoded.Edit(ScopedBooleanEdit(address, session, id, target))
        }
}
