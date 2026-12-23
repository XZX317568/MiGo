package me.hyperpods.bridge.protocol

/** A value remembered on this phone is never evidence about a new headset session. */
internal class SharedSettingsKnowledge(private val now: () -> Long = android.os.SystemClock::elapsedRealtime) {
    companion object { const val READBACK_WAIT_MS = 15_000L }
    data class Scope(val address: String, val sessionId: Long)
    data class Status(
        val phase: String = "unknown",
        val target: String? = null,
        val confirmed: String? = null,
        val deadline: Long = Long.MAX_VALUE,
    )

    private var scope: Scope? = null
    private val settings = linkedMapOf<String, Status>()

    private fun select(current: Scope) {
        if (scope != current) {
            scope = current
            settings.clear()
        }
    }

    fun status(current: Scope, id: String): Status {
        select(current)
        val value = settings[id] ?: return Status()
        if (value.phase == "requested" && now() >= value.deadline) {
            return value.copy(phase = "unconfirmed").also { settings[id] = it }
        }
        return value
    }

    /** A pending target is never a companion for another compound write. */
    fun settled(current: Scope, id: String): String? = status(current, id).let {
        if (it.phase == "confirmed" || it.phase == "failed") it.confirmed else null
    }

    fun accepted(current: Scope, id: String, target: String, waitForReadback: Boolean = true) {
        val previous = status(current, id)
        settings[id] = previous.copy(phase = "requested", target = target,
            deadline = if (waitForReadback) now() + READBACK_WAIT_MS else Long.MAX_VALUE)
    }

    fun failed(current: Scope, id: String, target: String, preserveConfirmed: Boolean = true) {
        val previous = status(current, id)
        settings[id] = previous.copy(phase = "failed", target = target,
            confirmed = previous.confirmed.takeIf { preserveConfirmed })
    }

    /** Return true for the first observation even when it equals a cached/default value. */
    fun reported(current: Scope, id: String, value: String): Boolean {
        val previous = status(current, id)
        val next = Status(phase = "confirmed", confirmed = value)
        settings[id] = next
        return previous != next
    }
}

/**
 * 每台耳机「最后一次真实值」的进程内记忆，按蓝牙地址分开存。
 *
 * 本次固件探测收到约 16 项设置，盒声音 0x31、麦克风 0x01、长按 0x16 等未收到回报。
 * 后续固件或会话仍可能回报；耳机在盒里时控制通道也可能掉线，
 * 于是每次重连 / 每次打开设置页，[SharedSettingsKnowledge] 都是空的，整页又变回「未读取」。
 *
 * 这里只记录两类**真实发生过**的事件：
 *  - [Source.REPORTED]：耳机亲口回报的值；
 *  - [Source.APPLIED]：传输层接受、真的发给了耳机的值。
 * 默认值、界面猜测、旧机型推断一律不写入，所以「上次读取」不会变成假数据。
 * 只在进程内记，不写盘：每次状态帧都落一次 prefs 会凭空多出写盘，而需要长期保存的值
 * 本来就走「本机设置」那条路。
 */
internal class SharedSettingMemory {
    enum class Source(val token: String) {
        REPORTED("d"),
        APPLIED("a"),
    }

    data class Entry(val value: String, val source: Source)
    private val entries = mutableMapOf<String, Entry>()

    @Synchronized fun remember(address: String, id: String, value: String, source: Source) {
        if (address.isBlank() || id.isBlank()) return
        entries[key(address, id)] = Entry(value, source)
    }

    @Synchronized fun recall(address: String, id: String): Entry? {
        if (address.isBlank() || id.isBlank()) return null
        return entries[key(address, id)]
    }

    private fun key(address: String, id: String) =
        address.uppercase() + "|" + id

}
