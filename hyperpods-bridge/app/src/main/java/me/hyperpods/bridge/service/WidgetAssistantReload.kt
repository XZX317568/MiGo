package me.hyperpods.bridge.service

/** The assistant is ready when its overlay binder has actually reconnected to Home. */
internal object WidgetAssistantReload {
    const val COMPONENT = "com.miui.personalassistant/.core.overlay.AssistantOverlayService"

    fun isReady(state: String): Boolean {
        // A dump can contain several users. Evidence must come from the same primary-user
        // service record; another user's completed overlay cannot confirm this repair.
        val user = me.hyperpods.bridge.protocol.WidgetHosts.USER_ID
        val record = Regex("(?m)(?=^[ \\t]*\\* ServiceRecord\\{)")
        val header = Regex("^\\s*\\* ServiceRecord\\{[^\\r\\n]* u$user ${Regex.escape(COMPONENT)}(?:[ }])")
        return state.split(record).any { block ->
            header.containsMatchIn(block) &&
                Regex("app=ProcessRecord\\{[^\\r\\n]* \\d+:com\\.miui\\.personalassistant/u${user}a\\d+\\}")
                    .containsMatchIn(block) &&
                block.contains("act=com.miui.launcher.WINDOW_OVERLAY") &&
                block.contains("received=true hasBound=true") &&
                Regex("Client AppBindRecord\\{[^\\r\\n]* \\d+:com\\.miui\\.home/u${user}a\\d+\\}")
                    .containsMatchIn(block)
        }
    }

    fun restore(readState: () -> String, startService: () -> Boolean, pause: () -> Unit): Boolean {
        fun awaitBinding(): Boolean {
            repeat(10) { attempt ->
                if (isReady(readState())) return true
                if (attempt < 9) pause()
            }
            return false
        }
        if (awaitBinding()) return true
        if (!startService()) return false
        return awaitBinding()
    }
}
