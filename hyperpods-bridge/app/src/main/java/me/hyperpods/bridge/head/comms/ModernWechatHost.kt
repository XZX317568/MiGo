package me.hyperpods.bridge.head.comms

/** Process-local startup is dormant until the user's call setting is enabled. */
internal class ModernWechatHost(
    private val runtime: NativeCommsRuntime,
    enqueue: (Long, Runnable) -> Unit,
    load: () -> Boolean,
    open: ((ModernWechatNativeState) -> Unit) -> ModernWechatStartupLoop.Session
) {
    private val loop = ModernWechatStartupLoop(
        enqueue = enqueue,
        load = load,
        open = { open(::stateChanged) },
        failed = { reason -> stateChanged(ModernWechatNativeState(ModernWechatNativeState.FAILED, reason)) }
    )

    fun install() {
        runtime.configured += ::configurationChanged
        runtime.reportModernCallState(ModernWechatNativeState.PENDING, 0)
        configurationChanged()
    }

    private fun configurationChanged() = loop.requested(runtime.callsRequested)

    private fun stateChanged(next: ModernWechatNativeState) = runtime.onMain {
        // Use the accepted monotonic state. A late READY cannot reopen terminal
        // failure, and ordinary calls/replies keep their independently earned bits.
        val accepted = runtime.reportModernCallState(next.phase, next.reasonCode)
        val current = runtime.capabilities
        runtime.capabilities = if (accepted.ready) {
            current or HeadCommsProtocol.CAP_CALLS or HeadCommsProtocol.CAP_MODERN_CALLS
        } else {
            val retained = current and HeadCommsProtocol.CAP_MODERN_CALLS.inv()
            if (retained and HeadCommsProtocol.CAP_ORDINARY_CALLS != 0) retained
            else retained and HeadCommsProtocol.CAP_CALLS.inv()
        }
    }

}
