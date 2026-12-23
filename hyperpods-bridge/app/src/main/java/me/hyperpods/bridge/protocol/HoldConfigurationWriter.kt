package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.AirPodsResult

/** Both firmware and host stem configuration must be written before recording the choice. */
internal class HoldConfigurationWriter(
    private val sendHold: (Int, Int) -> Boolean,
    private val sendStem: (Int, Int) -> Boolean,
    private val save: (Int, Int) -> Unit
) {
    fun write(left: Int, right: Int, connected: Boolean): Int {
        if (left !in 0..1 || right !in 0..1) return AirPodsResult.ERR_INVALID_ARG
        if (!connected) return AirPodsResult.ERR_NOT_CONNECTED
        val ok = try {
            // Stop after a failed first write rather than adding a second partial mutation.
            sendHold(left, right) && sendStem(left, right)
        } catch (_: Exception) { false }
        if (!ok) return AirPodsResult.ERR_PROTOCOL
        save(left, right)
        return AirPodsResult.OK
    }
}

internal object HoldActionEncoding {
    // A3049 device comparison (2026-11-02): 05 cycles listening modes, 01 selects
    // the assistant path. Keep wire decoding here too; the old protocol notes had
    // these labels reversed. Public/persisted actions remain 0=listening, 1=assistant.
    private const val LISTENING = 0x05
    private const val ASSISTANT = 0x01

    /** CLICK_HOLD_MODE puts the right bud before the left bud. */
    fun encode(left: Int, right: Int): ByteArray {
        require(left in 0..1 && right in 0..1)
        return byteArrayOf(
            (if (right == 1) ASSISTANT else LISTENING).toByte(),
            (if (left == 1) ASSISTANT else LISTENING).toByte()
        )
    }

    fun decode(raw: Int): Int? = when (raw) {
        LISTENING -> 0
        ASSISTANT -> 1
        else -> null
    }
}
