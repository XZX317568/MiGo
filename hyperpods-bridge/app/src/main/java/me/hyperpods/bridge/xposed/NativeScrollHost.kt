package me.hyperpods.bridge.xposed

/** Select from the actual list ancestry, never from SDK level or class availability.
 * New Settings plugins contain BOTH classes. They also use a different class loader
 * from the module, so keep the navigation boundary at framework View/ViewGroup. */
internal object NativeScrollHost {
    enum class Kind { ANDROIDX, MIUIX }

    fun kindOf(type: Class<*>): Kind? {
        var current: Class<*>? = type
        while (current != null) {
            when (current.name) {
                "androidx.core.widget.NestedScrollView" -> return Kind.ANDROIDX
                "miuix.core.widget.NestedScrollView" -> return Kind.MIUIX
            }
            current = current.superclass
        }
        return null
    }
}
