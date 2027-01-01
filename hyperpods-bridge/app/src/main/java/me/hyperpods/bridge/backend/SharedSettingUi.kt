package me.hyperpods.bridge.backend

/**
 * 一个共享设置在界面上的当前状态，按可信度分档：
 *  - CONFIRMED / REQUESTED / FAILED：本次会话耳机回报 / 本机写入在途 / 写入失败；
 *  - RECALLED：本机记下的真实历史（耳机上次回报，或上次成功写入），控制通道掉线时仍可用；
 *  - LOCAL：当前无设备回报，显示本机档案中已保存的设置，副标题写明来源。
 * [Phase.UNKNOWN] 才是真的什么都没有。
 */
data class SharedSettingUi(
    val phase: Phase = Phase.UNKNOWN,
    val target: String? = null,
    val confirmed: String? = null,
    /** [Phase.RECALLED] 的值来自本机记录：true = 我们自己写下去的值，false = 耳机上次回报的值。 */
    val recalledApplied: Boolean = false,
    /** [Phase.LOCAL] 的值来自本机已有档案，不代表当前设备回报。 */
    val local: String? = null,
    val writeFailed: Boolean = false
) {
    enum class Phase { UNKNOWN, REQUESTED, CONFIRMED, FAILED, RECALLED, LOCAL }
    val display: String? get() = when (phase) {
        Phase.REQUESTED -> target
        Phase.LOCAL -> local
        else -> confirmed
    }
    fun booleanValue(): Boolean? = display?.toBooleanStrictOrNull()
    fun confirmedBoolean(): Boolean? = confirmed?.toBooleanStrictOrNull()
    fun intValue(): Int? = display?.toIntOrNull()
    fun confirmedInt(): Int? = confirmed?.toIntOrNull()
    /**
     * Compound writes cannot reuse a companion whose replacement is still in flight.
     * 只认本次会话里落定的值：RECALLED 是别的会话留下的记录，用来显示可以，
     * 拿来拼复合写入就会用旧值覆盖耳机现在的真实状态，所以不算 settled。
     */
    val settled: Boolean get() =
        phase == Phase.CONFIRMED || phase == Phase.FAILED
    val statusKey: String? get() = if (writeFailed) "setting_value_failed" else when (phase) {
        Phase.UNKNOWN -> "device_info_unread"
        Phase.REQUESTED -> "setting_value_sent"
        Phase.FAILED -> "setting_value_failed"
        Phase.CONFIRMED -> null
        Phase.RECALLED -> if (recalledApplied) "setting_value_written" else "setting_value_recalled"
        Phase.LOCAL -> "setting_value_local"
    }

    companion object {
        fun from(snapshot: ControlUiSnapshot?, id: String, expectedAddress: String? = null,
            expectedSession: Long? = null): SharedSettingUi {
            if (snapshot == null) return SharedSettingUi()
            val address = snapshot.deviceAddress.trim()
            val expected = expectedAddress?.trim()
            // 记忆和本机设置同样必须属于一台明确的耳机：空地址、空目标地址或不匹配都不算可靠来源。
            val addressMatches = address.isNotEmpty() &&
                (expectedAddress == null || (expected != null && expected.isNotEmpty() &&
                    address.equals(expected, true)))
            if (!addressMatches) return SharedSettingUi()
            val prefix = "setting_${id}_"
            val state = snapshot.textValues[prefix + "state"]
            val target = snapshot.textValues[prefix + "target"]
            val confirmed = snapshot.textValues[prefix + "confirmed"]
            // 长按动作只写入一部分时，失败标记可跨重连保留，即使本机没有旧值。
            val writeFailed = snapshot.textValues[prefix + "write_failed"] == "true"
            if (state == "unknown") return SharedSettingUi(writeFailed = writeFailed)
            // 本机记录的值只要求「还是同一台耳机」：耳机在盒里、控制通道掉线时照样要能显示，
            // 否则整页又退回「未读取」。
            if (state == "remembered") {
                if (confirmed.isNullOrBlank()) return SharedSettingUi()
                val recalled = snapshot.textValues[prefix + "recalled"]
                if (recalled != "a" && recalled != "d") return SharedSettingUi()
                return SharedSettingUi(Phase.RECALLED, confirmed = confirmed,
                    recalledApplied = recalled == "a", writeFailed = writeFailed)
            }
            // 当前无回报时可展示已有本机档案，副标题写明来源。
            if (state == "local") {
                val local = snapshot.textValues[prefix + "local"]?.takeIf { it.isNotBlank() }
                    ?: return SharedSettingUi()
                return SharedSettingUi(Phase.LOCAL, local = local, writeFailed = writeFailed)
            }
            if (!snapshot.connected || snapshot.sessionId <= 0 ||
                (expectedSession != null && snapshot.sessionId != expectedSession)) return SharedSettingUi()
            return when (state) {
                "confirmed" -> if (confirmed != null && target == null)
                    SharedSettingUi(Phase.CONFIRMED, confirmed = confirmed) else SharedSettingUi()
                "requested" -> if (target != null) SharedSettingUi(Phase.REQUESTED, target, confirmed) else SharedSettingUi()
                "failed" -> SharedSettingUi(Phase.FAILED, target, confirmed)
                else -> SharedSettingUi()
            }
        }
    }
}
