package me.hyperpods.bridge.backend

/** The draft owns the address. Only an explicit save may bind it to a newer session. */
internal data class ScopedRenameEdit(val address: String, val sessionId: Long, val name: String) {
    fun encode(): String = ScopedEditJson.envelope(SCHEMA, address, sessionId).put("name", name).toString()

    companion object {
        private const val SCHEMA = "hyperpods.rename.v1"

        fun decode(json: String): ScopedRenameEdit? =
            ScopedEditJson.decode<ScopedRenameEdit?>(json, SCHEMA, null, null) { obj, address, session ->
                ScopedEditJson.requireFields(obj, "name")
                ScopedRenameEdit(address, session, obj.get("name") as String)
            }
    }
}
