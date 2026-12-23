package me.hyperpods.bridge.head.voice

/** No Android dependencies: bounded operations, native dialog identity and stale-result rejection. */
internal class HeadVoiceOwnership {
    enum class Phase { SPEAKING, LISTENING }
    data class Lease(val sessionId: String, val generation: Long, val phase: Phase, val deadline: Long, val connectionEpoch: Long)
    private data class Dialog(val lease: Lease, var consumed: Boolean = false)
    private var current: Lease? = null
    private val dialogs = LinkedHashMap<String, Dialog>()
    private var highestGeneration = 0L
    private var connectionEpoch = 0L

    @Synchronized fun begin(id: String, generation: Long, phase: Phase, now: Long): Lease? {
        if (id.isBlank() || id.length > 128 || generation <= highestGeneration) return null
        highestGeneration = generation
        revoke()
        return Lease(id, generation, phase, now + (if (phase == Phase.SPEAKING) HeadVoiceTiming.SPEECH_MS else HeadVoiceTiming.LISTEN_MS), connectionEpoch)
            .also { current = it }
    }

    @Synchronized fun active(): Lease? = current
    @Synchronized fun newConnection() {
        revoke()
        highestGeneration = 0L
        connectionEpoch++
    }
    @Synchronized fun matches(lease: Lease, now: Long): Boolean = current == lease && now < lease.deadline

    @Synchronized fun registerDialog(id: String, lease: Lease, now: Long): Boolean {
        if (id.isBlank() || lease.phase != Phase.LISTENING || !matches(lease, now) || dialogs.containsKey(id)) return false
        dialogs[id] = Dialog(lease)
        while (dialogs.size > 128) dialogs.remove(dialogs.keys.first())
        return true
    }

    /** Tombstones also own late native instructions so cancelled ASR cannot launch assistant tasks. */
    @Synchronized fun ownsDialog(id: String): Boolean = dialogs.containsKey(id)

    @Synchronized fun consumeDialog(id: String, now: Long): Lease? {
        val dialog = dialogs[id] ?: return null
        if (dialog.consumed) return null
        dialog.consumed = true
        if (!matches(dialog.lease, now)) return null
        current = null
        return dialog.lease
    }

    @Synchronized fun finishSpeech(lease: Lease, now: Long): Boolean {
        if (lease.phase != Phase.SPEAKING || !matches(lease, now)) return false
        current = null
        return true
    }

    @Synchronized fun finishListening(lease: Lease, now: Long): Boolean {
        if (lease.phase != Phase.LISTENING || !matches(lease, now)) return false
        current = null
        return true
    }

    @Synchronized fun revoke(): Lease? {
        val old = current
        current = null
        dialogs.values.forEach { it.consumed = true }
        return old
    }

    @Synchronized fun cancel(id: String, generation: Long): Lease? {
        val active = current ?: return null
        return if (active.sessionId == id && active.generation == generation) revoke() else null
    }
}
