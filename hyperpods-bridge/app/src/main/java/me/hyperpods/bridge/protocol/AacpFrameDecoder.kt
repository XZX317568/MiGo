package me.hyperpods.bridge.protocol

/** Incremental decoder for the structures consumed by our AACP parsers.
 * Unknown messages remain opaque transport records; never scan their payload for magic.
 */
internal class AacpFrameDecoder {
    private var buffer = ByteArray(2048)
    private var start = 0
    private var end = 0

    fun feed(bytes: ByteArray): List<ByteArray> = feed(bytes, bytes.size)

    /** Copy only the bytes read; callers may immediately reuse their socket buffer.
     * Incremental callers may supply chunks of ONE record. At its end, discard any
     * incomplete frame or header: a later independent record must never complete it.
     */
    fun feed(bytes: ByteArray, length: Int, endOfRecord: Boolean = false): List<ByteArray> {
        require(length in 0..bytes.size)
        append(bytes, length)
        val frames = mutableListOf<ByteArray>()
        while (end - start >= 6) {
            if (!hasHeader(start)) {
                var next = start + 1
                while (next <= end - 4 && !hasHeader(next)) next++
                start = next // Keep the final three bytes if no complete header was found.
                continue
            }
            val size = frameSize()
            if (size == 0) break // Incomplete length prefix.
            if (size < 0) {
                // No schema: retain the whole record, including any magic in its payload.
                frames += buffer.copyOfRange(start, end)
                start = end
                break
            }
            if (size > 8192) {
                // Invalid length: discard this header, then seek a real structural prefix.
                start += 4
                continue
            }
            if (end - start < size) break
            frames += buffer.copyOfRange(start, start + size)
            start += size
        }
        if (endOfRecord || start == end) { start = 0; end = 0 }
        return frames
    }

    private fun append(bytes: ByteArray, length: Int) {
        if (length > buffer.size - end) {
            val retained = end - start
            val required = retained + length
            if (required > buffer.size) {
                val grown = ByteArray(maxOf(required, buffer.size * 2))
                buffer.copyInto(grown, 0, start, end)
                buffer = grown
            } else {
                buffer.copyInto(buffer, 0, start, end)
            }
            start = 0
            end = retained
        }
        bytes.copyInto(buffer, end, 0, length)
        end += length
    }

    private fun frameSize(): Int {
        val available = end - start
        fun u(i: Int) = buffer[start + i].toInt() and 255
        fun le(i: Int) = u(i) or (u(i + 1) shl 8)
        return when (u(4)) {
            0x04 -> if (available < 7) 0 else 7 + u(6) * 5 // Battery component count.
            0x06, 0x19 -> 8 // Ear state / stem press.
            0x08, 0x4B, 0x55 -> 10
            0x09 -> 11 // identifier + four value bytes.
            0x0C -> 14
            0x0E -> 13 // Six-byte MAC can contain the frame magic.
            0x10, 0x11 -> if (available < 14) 0 else 14 + le(12)
            0x17 -> if (available < 12) 0 else 12 + le(10)
            0x1D -> if (available < 9) 0 else 9 + le(7)
            0x2E -> if (available < 9) 0 else 9 + u(8) * 8
            0x31 -> {
                if (available < 7) return 0
                var offset = 7
                repeat(u(6)) {
                    if (available < offset + 4) return 0
                    offset += 4 + u(offset + 2)
                    if (available < offset) return 0
                }
                offset
            }
            0x53 -> 140
            0x63 -> if (available < 8) 0 else 8 + le(6)
            else -> -1
        }
    }

    private fun hasHeader(i: Int): Boolean =
        i + 3 < end && buffer[i] == 4.toByte() && buffer[i + 1] == 0.toByte() &&
            buffer[i + 2] == 4.toByte() && buffer[i + 3] == 0.toByte()
}
