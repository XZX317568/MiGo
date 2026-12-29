package me.hyperpods.bridge.backend

import android.os.Bundle

/** Platform types only: safe in Settings' class loader. All wire keys live here. */
object ControlUiSnapshotCodec {
    fun encode(value: ControlUiSnapshot): Bundle = Bundle().apply {
        putInt("schemaVersion", ControlUiSnapshot.SCHEMA_VERSION)
        putLong("sessionId", value.sessionId)
        putLong("capturedAtElapsedMs", value.capturedAtElapsedMs)
        putString("deviceAddress", value.deviceAddress)
        putBoolean("connected", value.connected)
        if (value.linkState != ControlUiSnapshot.UNREAD_LINK_STATE) putInt("linkState", value.linkState)
        value.version?.let {
            putString("captureOwner", it.owner)
            putLong("captureSequence", it.sequence)
        }
        putBundle("textValues", Bundle().apply { value.textValues.forEach { (k, v) -> putString(k, v) } })
        putBundle("booleanValues", Bundle().apply { value.booleanValues.forEach { (k, v) -> putBoolean(k, v) } })
        putBundle("intValues", Bundle().apply { value.intValues.forEach { (k, v) -> putInt(k, v) } })
        putBundle("toggles", Bundle().apply { value.toggles.forEach { (k, v) -> putBoolean(k, v) } })
        putBundle("choices", Bundle().apply { value.choices.forEach { (k, v) -> putInt(k, v) } })
    }

    // Do not use Bundle's typed getters before checking type/presence: they substitute false/0
    // for malformed or missing entries, turning an unknown value into a plausible reading.
    @Suppress("DEPRECATION")
    fun decode(bundle: Bundle): ControlUiSnapshot {
        fun <T : Any> required(key: String, type: Class<T>): T {
            val value = bundle.get(key)
            require(type.isInstance(value)) { "Invalid UI snapshot field: $key" }
            return type.cast(value)!!
        }
        require(required("schemaVersion", Int::class.javaObjectType) == ControlUiSnapshot.SCHEMA_VERSION) {
            "Unsupported UI snapshot schema"
        }
        fun <T : Any> values(key: String, type: Class<T>): Map<String, T> {
            if (!bundle.containsKey(key)) return emptyMap()
            val nested = required(key, Bundle::class.java)
            return nested.keySet().associateWith { name ->
                val value = nested.get(name)
                require(type.isInstance(value)) { "Invalid UI snapshot value: $key/$name" }
                type.cast(value)!!
            }
        }
        return ControlUiSnapshot(required("sessionId", Long::class.javaObjectType),
            required("capturedAtElapsedMs", Long::class.javaObjectType),
            required("deviceAddress", String::class.java), required("connected", Boolean::class.javaObjectType),
            if (bundle.containsKey("linkState")) required("linkState", Int::class.javaObjectType)
            else ControlUiSnapshot.UNREAD_LINK_STATE, values("textValues", String::class.java),
            values("booleanValues", Boolean::class.javaObjectType), values("intValues", Int::class.javaObjectType),
            values("toggles", Boolean::class.javaObjectType), values("choices", Int::class.javaObjectType),
            if (!bundle.containsKey("captureOwner") && !bundle.containsKey("captureSequence")) null
            else ControlSnapshotVersion(required("captureOwner", String::class.java),
                required("captureSequence", Long::class.javaObjectType)))
    }
}
