package me.hyperpods.bridge.xposed

/** Pairs the host's adapter, screen and observer lifecycle, including partial binds. */
internal class NativePreferenceBinding(
    private val adapter: (Boolean) -> Unit,
    private val screen: (Boolean) -> Unit,
    private val paddingObserver: (Boolean) -> Unit,
    private val removeView: () -> Unit
) : AutoCloseable {
    private var adapterStarted = false
    private var screenStarted = false
    private var observerStarted = false
    private var bound = false
    private var closed = false

    fun bind() {
        check(!closed) { "Preference surface is closed" }
        if (bound) return
        try {
            adapterStarted = true
            adapter(true)
            screenStarted = true
            screen(true)
            observerStarted = true
            paddingObserver(true)
            bound = true
        } catch (failure: Throwable) {
            runCatching { close() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        var failure: Throwable? = null
        fun release(action: () -> Unit) {
            try { action() } catch (error: Throwable) {
                if (failure == null) failure = error else failure!!.addSuppressed(error)
            }
        }
        if (observerStarted) release { paddingObserver(false) }
        if (adapterStarted) release { adapter(false) }
        if (screenStarted) release { screen(false) }
        release(removeView)
        failure?.let { throw it }
    }
}
