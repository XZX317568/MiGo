package me.hyperpods.bridge.ui

import me.hyperpods.bridge.backend.ControlUiSnapshot

/** A passive view of one occupancy generation. A visible card never grants command authority. */
internal object PeerAudioPresentation {
    data class Target(val address: String, val sessionId: Long, val generation: Long)
    enum class State { HIDDEN, REMOTE_MEDIA, REMOTE_CALL, LOCAL_CALL, REQUESTING, CONFIRMED, FAILED, UNAVAILABLE }
    enum class Action { NONE, RETURN, SETUP }
    data class Display(
        val state: State = State.HIDDEN,
        val peerName: String = "",
        val action: Action = Action.NONE,
        val target: Target? = null,
        val paused: Boolean = false,
        val entitled: Boolean? = null
    )

    // Current services publish active/paused. Only older services use the entitlement field.
    internal data class Access(val enabled: Boolean?, val paused: Boolean) {
        val active get() = enabled == true && !paused
    }

    fun access(flags: Map<String, Boolean>) = Access(
        flags["system_enhancements_active"] ?: flags["enhancement_entitled"],
        flags["system_enhancements_paused"] == true || flags["enhancements_paused"] == true
    )

    fun from(snapshot: ControlUiSnapshot?): Display {
        if (snapshot == null || !snapshot.connected || snapshot.sessionId <= 0 ||
            snapshot.deviceAddress.isBlank()) return Display()
        val text = snapshot.textValues
        val flags = snapshot.booleanValues
        val phase = text["peer_phase"]
        val occupancy = text["peer_occupancy"]
        val state = when {
            flags["peer_local_call"] == true &&
                (occupancy == "remote_media" || occupancy == "remote_call" ||
                    phase == "requesting" || phase == "confirmed" || phase == "failed") ->
                State.LOCAL_CALL
            occupancy == "remote_call" -> State.REMOTE_CALL
            flags["peer_local_audio_unavailable"] == true &&
                (occupancy == "remote_media" || phase == "requesting" ||
                    phase == "confirmed" || phase == "failed") -> State.UNAVAILABLE
            phase == "requesting" -> State.REQUESTING
            phase == "confirmed" -> State.CONFIRMED
            phase == "failed" -> State.FAILED
            occupancy == "remote_media" -> State.REMOTE_MEDIA
            else -> State.HIDDEN
        }
        if (state == State.HIDDEN) return Display()
        val generation = text["peer_generation"]?.toLongOrNull()?.takeIf { it >= 0 }
        val target = generation?.let { Target(snapshot.deviceAddress, snapshot.sessionId, it) }
        val access = access(flags)
        val returnable = state == State.REMOTE_MEDIA || state == State.FAILED
        val action = when {
            !returnable -> Action.NONE
            !access.active -> Action.SETUP
            target != null && flags["peer_can_return"] == true -> Action.RETURN
            else -> Action.NONE
        }
        // Only the protocol's resolved peer name is used. Never infer iPad from a model,
        // Bluetooth name, remembered pairing or the presence of an Apple account.
        return Display(state, text["peer_name"].orEmpty().trim(), action, target, access.paused, access.enabled)
    }

    /** Re-read immediately before dispatch; an old screen cannot target the next session. */
    fun canSubmit(rendered: Target, current: ControlUiSnapshot?): Boolean {
        val display = from(current)
        val target = display.target ?: return false
        return display.action == Action.RETURN &&
            target.address.equals(rendered.address, ignoreCase = true) &&
            target.sessionId == rendered.sessionId && target.generation == rendered.generation
    }
}
