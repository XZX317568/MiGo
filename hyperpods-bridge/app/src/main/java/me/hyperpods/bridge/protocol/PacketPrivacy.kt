package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.protocol.data.toDiagnosticHex

/** Classify by opcode even on malformed headers, before any diagnostic can dump the payload. */
internal object PacketPrivacy {
    private val identityOpcodes = setOf(0x0c, 0x0e, 0x10, 0x11, 0x14, 0x1a, 0x1d, 0x2e, 0x31)
    fun diagnostic(bytes: ByteArray): String {
        val opcode = bytes.getOrNull(4)?.toInt()?.and(255)
        return if (opcode in identityOpcodes) "opcode=0x%02X len=${bytes.size} (payload redacted)".format(opcode)
        else bytes.toDiagnosticHex()
    }
}
