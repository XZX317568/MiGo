package me.hyperpods.bridge.head.voice

/** Shared native budgets and the small bridge-delivery allowance used by the coordinator. */
internal object HeadVoiceTiming {
    const val SPEECH_MS = 45_000L
    const val LISTEN_MS = 20_000L
    const val DELIVERY_MS = 1_000L
    const val SPEECH_OPERATION_MS = SPEECH_MS + DELIVERY_MS
    const val LISTEN_OPERATION_MS = LISTEN_MS + DELIVERY_MS
}
