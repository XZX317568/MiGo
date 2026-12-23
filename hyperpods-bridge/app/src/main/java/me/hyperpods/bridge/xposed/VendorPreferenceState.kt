package me.hyperpods.bridge.xposed

/** Authenticated reads may finish out of order; unknown never enables native rewriting. */
internal class VendorPreferenceState {
    private var generation = 0L
    private var desired: Boolean? = null

    @Synchronized fun seed(value: Boolean?) {
        generation++
        desired = value
    }

    /** Invalidate the old value as soon as its provider says it changed. */
    @Synchronized fun beginRead(): Long {
        desired = null
        return ++generation
    }

    @Synchronized fun current(token: Long): Boolean = token == generation

    @Synchronized fun accept(token: Long, value: Boolean): Boolean {
        if (token != generation) return false
        desired = value
        return true
    }

    @Synchronized fun confirmed(): Boolean = desired != null

    @Synchronized fun enabled(): Boolean = desired == true
}
