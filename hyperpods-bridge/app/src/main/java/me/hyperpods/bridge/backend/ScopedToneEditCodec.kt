package me.hyperpods.bridge.backend

/** Earbud chime editing keeps the physical connection shown when editing began. */
data class ScopedToneEdit(val address: String, val sessionId: Long, val target: Int) {
    companion object {
        fun from(snapshot: ControlUiSnapshot?): ScopedToneEdit? {
            val state = snapshot ?: return null
            val value = SharedSettingUi.from(state, "chime_volume").takeIf { it.settled }?.confirmedInt()
                ?.takeIf { it in 0..100 } ?: return null
            return ScopedToneEdit(state.deviceAddress, state.sessionId, value)
        }
    }
}

/** Reuses extension IPC; the legacy tone setter keeps its original contract. */
object ScopedToneEditCodec {
    private const val SCHEMA = "hyperpods.tone.v1"

    sealed interface Decoded {
        data class Edit(val value: ScopedToneEdit) : Decoded
        data object Unsupported : Decoded
        data object Invalid : Decoded
    }

    fun encode(edit: ScopedToneEdit): String {
        val obj = ScopedEditJson.envelope(SCHEMA, edit.address, edit.sessionId)
        require(edit.target in 0..100)
        return obj.put("target", edit.target).toString()
    }

    fun decode(json: String): Decoded =
        ScopedEditJson.decode<Decoded>(json, SCHEMA, Decoded.Invalid, Decoded.Unsupported) { obj, address, session ->
            ScopedEditJson.requireFields(obj, "target")
            Decoded.Edit(ScopedToneEdit(address, session, ScopedEditJson.intIn(obj, "target", 0..100)))
        }
}
