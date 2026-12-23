package me.hyperpods.bridge.xposed

internal object NativeScrollPosition {
    /** Preserve screen-space content when the host reapplies a coordinate inset. */
    fun restore(savedY: Int, savedTop: Int?, currentTop: Int): Int =
        if (savedTop == null) savedY else (savedY + currentTop - savedTop).coerceAtLeast(0)

    /**
     * A directory page the user has never scrolled may be pulled back to the top from any
     * distance. A page that already has the user's position only accepts a large jump inside
     * [force]; otherwise it stays within one title-bar height. A touch always wins.
     */
    fun correctionAllowed(
        drift: Int,
        barHeight: Int,
        userOwnedPosition: Boolean,
        force: Boolean,
        userTouched: Boolean
    ): Boolean {
        if (userTouched || drift == 0) return false
        if (!userOwnedPosition || force) return true
        return barHeight > 0 && kotlin.math.abs(drift) <= barHeight
    }

    /** Home keeps the reading position. A directory page records one only after the user scrolls it. */
    fun shouldPersistScroll(isHome: Boolean, userScrolled: Boolean): Boolean = isHome || userScrolled
}
