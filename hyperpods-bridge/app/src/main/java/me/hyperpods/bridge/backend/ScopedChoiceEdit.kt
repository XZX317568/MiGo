package me.hyperpods.bridge.backend

/** A choice belongs to the rendered device, not whichever device is online at tap time. */
internal data class ScopedChoiceEdit(
    val address: String, val sessionId: Long, val id: String, val index: Int, val offline: Boolean,
) {
    val pressType: Int? get() = when (id) {
        "stem_single" -> 0
        "stem_double" -> 1
        "stem_triple" -> 2
        else -> null
    }

    fun encode(): String = ScopedEditJson.envelope(SCHEMA, address, sessionId, allowOffline = offline)
        .put("id", id).put("index", index).put("offline", offline).toString()

    companion object {
        private const val SCHEMA = "hyperpods.choice.v1"

        fun decode(json: String): ScopedChoiceEdit? =
            ScopedEditJson.decode<ScopedChoiceEdit?>(json, SCHEMA, null, null, allowOffline = true) { obj, address, session ->
                ScopedEditJson.requireFields(obj, "id", "index", "offline")
                val offline = obj.get("offline") as Boolean
                require(offline || session > 0)
                ScopedChoiceEdit(address, session, obj.get("id") as String,
                    ScopedEditJson.intIn(obj, "index", 0..Int.MAX_VALUE), offline)
            }
    }
}
