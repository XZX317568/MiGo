package me.hyperpods.bridge.head

/** Main-thread ownership of the exact action, independent of available notification/call inventory. */
internal class HeadExecutingTarget<T>(private val revoke: (T) -> Unit) {
    private class Entry<T>(val token: String, val id: String, val target: T)
    private var entry: Entry<T>? = null

    fun track(token: String, id: String, target: T) { entry = Entry(token, id, target) }

    /** Returns true when this handle, rather than the available inventory, owns cancellation. */
    fun cancel(id: String): Boolean {
        val current = entry?.takeIf { it.id == id } ?: return false
        entry = null
        revoke(current.target)
        return true
    }

    fun completed(token: String) {
        if (entry?.token == token) entry = null
    }
}
