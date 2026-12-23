package me.hyperpods.bridge.backend

import org.json.JSONObject
import org.json.JSONTokener

/** Shared wire envelope; each codec retains its schema, value checks and public result types. */
internal object ScopedEditJson {
    private val addressPattern = Regex("(?:[0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")
    private val scopeFields = setOf("schema", "address", "session")

    fun envelope(schema: String, address: String, session: Long, allowOffline: Boolean = false): JSONObject {
        require((session > 0 || allowOffline && session == 0L) && addressPattern.matches(address))
        return JSONObject().put("schema", schema).put("address", address).put("session", session)
    }

    fun <R> decode(json: String, schema: String, invalid: R, unsupported: R, allowOffline: Boolean = false,
        read: (JSONObject, String, Long) -> R): R {
        if (json.length > 1024) return invalid
        return try {
            val tokener = JSONTokener(json)
            val obj = tokener.nextValue() as? JSONObject ?: return invalid
            require(tokener.nextClean() == '\u0000')
            if (obj.opt("schema") != schema) return unsupported
            val address = obj.get("address") as? String ?: return invalid
            require(addressPattern.matches(address))
            val session = integer(obj, "session").also { require(it > 0 || allowOffline && it == 0L) }
            read(obj, address, session)
        } catch (_: Exception) { invalid }
    }

    fun fields(obj: JSONObject): Set<String> = obj.keys().asSequence().toSet() - scopeFields

    fun requireFields(obj: JSONObject, vararg fields: String) {
        require(obj.keys().asSequence().toSet() == scopeFields + fields)
    }

    private fun integer(obj: JSONObject, name: String): Long = when (val value = obj.get(name)) {
        is Int -> value.toLong()
        is Long -> value
        else -> error("Expected integer")
    }

    fun intIn(obj: JSONObject, name: String, range: IntRange): Int =
        integer(obj, name).also { require(it in range.first.toLong()..range.last.toLong()) }.toInt()
}
