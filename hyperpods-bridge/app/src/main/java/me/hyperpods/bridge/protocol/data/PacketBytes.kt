package me.hyperpods.bridge.protocol.data

/** Compare wire bytes without allocating a formatted copy of the packet. */
internal fun ByteArray.hasPrefix(prefix: ByteArray): Boolean {
    if (size < prefix.size) return false
    for (i in prefix.indices) if (this[i] != prefix[i]) return false
    return true
}

private const val HEX_DIGITS = "0123456789ABCDEF"

/** Same uppercase, space-separated diagnostic representation as "%02X" per byte. */
internal fun ByteArray.toDiagnosticHex(): String {
    if (isEmpty()) return ""
    val chars = CharArray(size * 3 - 1)
    var offset = 0
    for (i in indices) {
        if (i > 0) chars[offset++] = ' '
        val value = this[i].toInt() and 0xff
        chars[offset++] = HEX_DIGITS[value ushr 4]
        chars[offset++] = HEX_DIGITS[value and 0x0f]
    }
    return chars.concatToString()
}
