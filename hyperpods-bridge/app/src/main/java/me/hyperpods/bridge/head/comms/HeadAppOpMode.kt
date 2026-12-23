package me.hyperpods.bridge.head.comms

internal object HeadAppOpMode {
    val valid = setOf("allow", "ignore", "deny", "default", "foreground")
    fun parse(output: String): String? {
        if (!output.startsWith("code=0\n")) return null
        val body = output.substringAfter('\n').trim()
        if (body == "No operations." || body.matches(Regex("No operations\\.\\s+Default mode: default"))) return "default"
        val match = Regex("(?m)^\\s*MANAGE_ONGOING_CALLS:\\s*(allow|ignore|deny|default|foreground)(?:;|\\s|$)").find(body)
        return match?.groupValues?.get(1)
    }
}
