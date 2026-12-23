package me.hyperpods.bridge.backend

enum class HoldActionSource(val token: String) {
    CONFIRMED("confirmed"), LOCAL("local"), RECALLED("recalled"), APPLIED("applied")
}

/** A captured companion value, including where it came from.
 * This is specific to an explicit hold edit; it does not grant general readback authority.
 */
data class HoldActionValue(val action: Int, val source: HoldActionSource) {
    companion object {
        fun from(snapshot: ControlUiSnapshot?, left: Boolean): HoldActionValue? {
            snapshot ?: return null
            if (!snapshot.connected || snapshot.sessionId <= 0 || snapshot.deviceAddress.isBlank()) return null
            val id = if (left) "press_hold_left" else "press_hold_right"
            val value = SharedSettingUi.from(snapshot, id)
            if (value.writeFailed || snapshot.textValues["setting_${id}_write_failed"] == "true") return null
            val source = when (value.phase) {
                SharedSettingUi.Phase.CONFIRMED -> HoldActionSource.CONFIRMED
                SharedSettingUi.Phase.LOCAL -> HoldActionSource.LOCAL
                SharedSettingUi.Phase.RECALLED ->
                    if (value.recalledApplied) HoldActionSource.APPLIED else HoldActionSource.RECALLED
                else -> return null
            }
            return value.intValue()?.takeIf { it in 0..1 }?.let { HoldActionValue(it, source) }
        }
    }
}

/** Complete choices, or one side with a captured companion that is revalidated before writing. */
sealed interface ScopedGestureEdit {
    val address: String
    val sessionId: Long
    data class Actions(override val address: String, override val sessionId: Long,
        val left: Int, val right: Int) : ScopedGestureEdit
    data class Side(override val address: String, override val sessionId: Long,
        val left: Boolean, val action: Int, val companion: HoldActionValue) : ScopedGestureEdit
    data class Modes(override val address: String, override val sessionId: Long,
        val mask: Int) : ScopedGestureEdit
}

object ScopedGestureEditCodec {
    private const val SCHEMA = "hyperpods.gesture-set.v1"
    sealed interface Decoded {
        data class Edit(val value: ScopedGestureEdit) : Decoded
        data object Unsupported : Decoded
        data object Invalid : Decoded
    }

    fun encode(edit: ScopedGestureEdit): String {
        val obj = ScopedEditJson.envelope(SCHEMA, edit.address, edit.sessionId)
        when (edit) {
            is ScopedGestureEdit.Actions -> {
                require(edit.left in 0..1 && edit.right in 0..1)
                obj.put("left", edit.left).put("right", edit.right)
            }
            is ScopedGestureEdit.Side -> {
                require(edit.action in 0..1 && edit.companion.action in 0..1)
                obj.put("side", if (edit.left) "left" else "right").put("action", edit.action)
                    .put("companion", edit.companion.action).put("source", edit.companion.source.token)
            }
            is ScopedGestureEdit.Modes -> {
                require(edit.mask in 1..15)
                obj.put("mask", edit.mask)
            }
        }
        return obj.toString()
    }

    fun decode(json: String): Decoded =
        ScopedEditJson.decode<Decoded>(json, SCHEMA, Decoded.Invalid, Decoded.Unsupported) { obj, address, session ->
            fun action(name: String) = ScopedEditJson.intIn(obj, name, 0..1)
            val edit = when (ScopedEditJson.fields(obj)) {
                setOf("left", "right") -> ScopedGestureEdit.Actions(address, session, action("left"), action("right"))
                setOf("side", "action", "companion", "source") -> ScopedGestureEdit.Side(address, session,
                    when (obj.get("side")) {
                        "left" -> true
                        "right" -> false
                        else -> return@decode Decoded.Invalid
                    }, action("action"), HoldActionValue(action("companion"),
                        HoldActionSource.entries.firstOrNull { it.token == obj.get("source") }
                            ?: return@decode Decoded.Invalid))
                setOf("mask") -> ScopedGestureEdit.Modes(address, session, ScopedEditJson.intIn(obj, "mask", 1..15))
                else -> return@decode Decoded.Invalid
            }
            Decoded.Edit(edit)
        }
}
