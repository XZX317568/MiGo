// Frozen pre-optimization implementation for differential tests and benchmarks.
package me.hyperpods.bridge.protocol

/** Incremental decoder for the structures consumed by our AACP parsers.
 * Unknown messages remain opaque transport records; never scan their payload for magic.
 */
internal class LegacyAacpFrameDecoder {
    private var tail = byteArrayOf()

    fun feed(bytes: ByteArray): List<ByteArray> {
        tail += bytes
        val frames = mutableListOf<ByteArray>()
        while (tail.size >= 6) {
            if (!hasHeader(tail, 0)) {
                val start = (1..tail.size - 4).firstOrNull { hasHeader(tail, it) }
                tail = if (start == null) tail.takeLast(3).toByteArray() else tail.copyOfRange(start, tail.size)
                continue
            }
            val size = frameSize(tail)
            if (size == 0) break // Incomplete length prefix.
            if (size < 0) {
                // No schema: retain the whole record, including any magic in its payload.
                frames += tail
                tail = byteArrayOf()
                break
            }
            if (size > 8192) {
                // Invalid length: discard this header, then seek a real structural prefix.
                tail = tail.copyOfRange(4, tail.size)
                continue
            }
            if (tail.size < size) break
            frames += tail.copyOfRange(0, size)
            tail = tail.copyOfRange(size, tail.size)
        }
        return frames
    }

    private fun frameSize(b: ByteArray): Int {
        fun u(i: Int) = b[i].toInt() and 255
        fun le(i: Int) = u(i) or (u(i + 1) shl 8)
        return when (u(4)) {
            0x04 -> if (b.size < 7) 0 else 7 + u(6) * 5 // Battery component count.
            0x06, 0x19 -> 8 // Ear state / stem press.
            0x08, 0x4B, 0x55 -> 10
            0x09 -> 11 // identifier + four value bytes.
            0x0C -> 14
            0x0E -> 13 // Six-byte MAC can contain the frame magic.
            0x10, 0x11 -> if (b.size < 14) 0 else 14 + le(12)
            0x17 -> if (b.size < 12) 0 else 12 + le(10)
            0x1D -> if (b.size < 9) 0 else 9 + le(7)
            0x2E -> if (b.size < 9) 0 else 9 + u(8) * 8
            0x31 -> {
                if (b.size < 7) return 0
                var offset = 7
                repeat(u(6)) {
                    if (b.size < offset + 4) return 0
                    offset += 4 + u(offset + 2)
                    if (b.size < offset) return 0
                }
                offset
            }
            0x53 -> 140
            0x63 -> if (b.size < 8) 0 else 8 + le(6)
            else -> -1
        }
    }

    private fun hasHeader(b: ByteArray, i: Int): Boolean =
        i + 3 < b.size && b[i] == 4.toByte() && b[i + 1] == 0.toByte() &&
            b[i + 2] == 4.toByte() && b[i + 3] == 0.toByte()
}
