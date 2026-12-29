package me.hyperpods.bridge.protocol

/** Accepted current-session permission writes may authorize the following user operation.
 * This is command admission only; UI confirmation still requires a headset report. */
internal object SharedSettingPermission {
    fun enabled(fields: Map<String, String>, id: String): Boolean = booleanValue(fields, id) == true

    /** Preserve an unread value separately from an explicit false report. */
    fun booleanValue(fields: Map<String, String>, id: String): Boolean? =
        when (fields["setting_${id}_state"]) {
            "requested" -> fields["setting_${id}_target"]?.toBooleanStrictOrNull()
            "confirmed", "failed" -> fields["setting_${id}_confirmed"]?.toBooleanStrictOrNull()
            // A no-echo write can authorize its current session only; history is display-only.
            "remembered" -> fields["setting_${id}_confirmed"]?.toBooleanStrictOrNull()?.takeIf {
                fields["setting_${id}_recalled"] == "a" && fields["setting_${id}_accepted_current"] == "true"
            }
            else -> null
        }
}
