package me.hyperpods.bridge.xposed

/** Profile policy setters may connect/disconnect. Restore only after a matching natural state. */
internal object ProfileRestorePolicy {
    enum class Action { COMPLETE, DEFER, RESTORE }

    fun decide(before: Int, written: Int, current: Int?, connectionState: Int?): Action {
        if (current == null) return Action.DEFER
        // The system or user superseded our write, or the original value is already restored.
        if (current != written || current == before) return Action.COMPLETE
        return when {
            before == 0 && connectionState == 0 -> Action.RESTORE
            before == 100 && connectionState == 2 -> Action.RESTORE
            else -> Action.DEFER
        }
    }
}
