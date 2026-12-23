package me.hyperpods.bridge.backend

/** One immutable service-owned operation. Its identity never comes from the selected UI mode. */
internal data class SharedModeOperation(
    val revision: Long = 0,
    val token: String = "",
    val target: Int? = null,
    val phase: String = "idle",
    val sessionId: Long = 0,
    val address: String = ""
) {
    val pending get() = (phase == "accepted" || phase == "queued" || phase == "sent") && target != null
    val terminal get() = !pending

    fun append(snapshot: ControlUiSnapshot): ControlUiSnapshot {
        val scoped = if (snapshot.connected && snapshot.sessionId == sessionId &&
            snapshot.deviceAddress.equals(address, true)) this
        else SharedModeOperation(revision = revision, sessionId = snapshot.sessionId, address = snapshot.deviceAddress)
        return snapshot.withValues(textValues = mapOf(
            REVISION to scoped.revision.toString(), TOKEN to scoped.token, PHASE to scoped.phase,
            SESSION to scoped.sessionId.toString(), ADDRESS to scoped.address),
            intValues = mapOf(TARGET to (scoped.target ?: -1)))
    }

    companion object {
        const val REVISION = "mode_operation_revision"
        const val TOKEN = "mode_operation_token"
        const val TARGET = "mode_operation_target"
        const val PHASE = "mode_operation_phase"
        const val SESSION = "mode_operation_session"
        const val ADDRESS = "mode_operation_address"

        /** Absent metadata is the old contract; malformed/new metadata is explicitly unknown. */
        fun from(snapshot: ControlUiSnapshot?): SharedModeOperation? {
            snapshot ?: return null
            val phase = snapshot.textValues[PHASE] ?: return null
            val revision = snapshot.textValues[REVISION]?.toLongOrNull() ?: -1
            val session = snapshot.textValues[SESSION]?.toLongOrNull() ?: -1
            val address = snapshot.textValues[ADDRESS].orEmpty()
            val token = snapshot.textValues[TOKEN].orEmpty()
            val target = snapshot.intValues[TARGET]?.takeIf { it in 0..3 }
            val valid = revision >= 0 && session == snapshot.sessionId &&
                address.equals(snapshot.deviceAddress, true) &&
                (phase == "idle" || (token.isNotBlank() && target != null))
            return SharedModeOperation(revision, token, target, if (valid) phase else "unknown", session, address)
        }
    }
}
