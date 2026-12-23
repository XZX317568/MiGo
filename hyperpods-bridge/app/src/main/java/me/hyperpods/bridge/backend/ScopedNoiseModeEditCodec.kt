package me.hyperpods.bridge.backend

import me.hyperpods.bridge.NoiseMode

/** The original UI target and click identity survive a delayed Binder call or bounded retry. */
data class ScopedNoiseModeEdit(
    val address: String,
    val sessionId: Long,
    val mode: Int,
    val token: String = java.util.UUID.randomUUID().toString(),
    val retry: Boolean = false,
)

/** Old services reject this schema instead of silently renewing the command's physical scope. */
object ScopedNoiseModeEditCodec {
    private const val SCHEMA = "hyperpods.mode.v1"
    sealed interface Decoded {
        data class Edit(val value: ScopedNoiseModeEdit) : Decoded
        data object Unsupported : Decoded
        data object Invalid : Decoded
    }

    fun encode(edit: ScopedNoiseModeEdit): String {
        val obj = ScopedEditJson.envelope(SCHEMA, edit.address, edit.sessionId)
        require(edit.mode in NoiseMode.OFF..NoiseMode.ADAPTIVE && edit.token.isNotBlank() && edit.token.length <= 128)
        return obj.put("mode", edit.mode).put("token", edit.token).put("retry", edit.retry).toString()
    }

    fun decode(json: String): Decoded =
        ScopedEditJson.decode<Decoded>(json, SCHEMA, Decoded.Invalid, Decoded.Unsupported) { obj, address, session ->
            ScopedEditJson.requireFields(obj, "mode", "token", "retry")
            val mode = ScopedEditJson.intIn(obj, "mode", NoiseMode.OFF..NoiseMode.ADAPTIVE)
            val token = (obj.get("token") as? String)?.takeIf { it.isNotBlank() && it.length <= 128 }
                ?: return@decode Decoded.Invalid
            val retry = obj.get("retry") as? Boolean ?: return@decode Decoded.Invalid
            Decoded.Edit(ScopedNoiseModeEdit(address, session, mode, token, retry))
        }
}
