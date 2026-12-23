package me.hyperpods.bridge.xposed

/** A host fragment still owns its preferences while our navigator displays a different screen. */
internal object NativePreferenceLookup {
    fun <T : Any> find(key: CharSequence?, screens: Iterable<T>, lookup: (T, CharSequence) -> Any?): Any? {
        if (key.isNullOrEmpty()) return null
        return screens.firstNotNullOfOrNull { lookup(it, key) }
    }
}
