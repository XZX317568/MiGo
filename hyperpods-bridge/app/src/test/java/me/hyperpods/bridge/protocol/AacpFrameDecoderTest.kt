package me.hyperpods.bridge.protocol

import org.junit.Assert.*
import org.junit.Test

class AacpFrameDecoderTest {
    private fun hex(s: String) = s.split(" ").map { it.toInt(16).toByte() }.toByteArray()
    private val source = hex("04 00 04 00 0E 00 04 00 04 00 55 66 02")
    private val mode = hex("04 00 04 00 09 00 0D 03 00 00 00")

    @Test fun truncatedBatteryAtRecordEndCannotBecomeFourPercentOrSwallowMode() {
        val decoder = AacpFrameDecoder()
        val truncated = hex("04 00 04 00 04 00 01 04 01")
        assertTrue(decoder.feed(truncated, truncated.size, endOfRecord = true).isEmpty())
        assertArrayEquals(mode, decoder.feed(mode, mode.size, endOfRecord = true).single())
    }

    @Test fun everyTruncatedFrameAndHeaderIsDiscardedAtRecordEnd() {
        val battery = hex("04 00 04 00 04 00 01 04 01 64 02 01")
        val variable = hex("04 00 04 00 17 00 00 00 10 00 04 00 04 00 04 00")
        val key = hex("04 00 04 00 31 00 01 01 00 04 00 04 00 04 00")
        for (packet in listOf(battery, mode, source, variable, key)) {
            for (cut in 1 until packet.size) {
                val decoder = AacpFrameDecoder()
                val record = source + packet.copyOf(cut)
                assertArrayEquals(source, decoder.feed(record, record.size, endOfRecord = true).single())
                assertArrayEquals(mode, decoder.feed(mode, mode.size, endOfRecord = true).single())
            }
        }
    }

    @Test fun sameRecordChunksRetainFramesAndPayloadMagicUntilTheFinalChunk() {
        val record = source + mode
        for (cut in 1 until record.size) {
            val decoder = AacpFrameDecoder()
            val first = record.copyOf(cut)
            val last = record.copyOfRange(cut, record.size)
            val frames = decoder.feed(first, first.size, endOfRecord = false) +
                decoder.feed(last, last.size, endOfRecord = true)
            assertEquals("cut=$cut", 2, frames.size)
            assertArrayEquals(source, frames[0])
            assertArrayEquals(mode, frames[1])
        }
    }

    @Test fun opaqueRecordKeepsPayloadMagicAndDoesNotConsumeTheFollowingRecord() {
        val decoder = AacpFrameDecoder()
        val unknown = hex("04 00 04 00 7F 00 01 04 00 04 00 02")
        assertArrayEquals(unknown, decoder.feed(unknown, unknown.size, endOfRecord = true).single())
        assertArrayEquals(mode, decoder.feed(mode, mode.size, endOfRecord = true).single())
    }

    @Test fun recordEndIgnoresUnusedSocketBytesAndEmptyEndDiscardsTheTail() {
        val decoder = AacpFrameDecoder()
        val truncated = hex("04 00 04 00 04 00 01 04 01")
        val socket = truncated + mode
        assertTrue(decoder.feed(socket, truncated.size, endOfRecord = true).isEmpty())
        assertArrayEquals(mode, decoder.feed(mode, mode.size, endOfRecord = true).single())
        assertTrue(decoder.feed(truncated).isEmpty())
        assertTrue(decoder.feed(byteArrayOf(), 0, endOfRecord = true).isEmpty())
        assertArrayEquals(mode, decoder.feed(mode, mode.size, endOfRecord = true).single())
    }

    @Test fun payloadMagicIsNotAFrameBoundary() {
        val frames = AacpFrameDecoder().feed(source + mode)
        assertEquals(2, frames.size)
        assertArrayEquals(source, frames[0])
        assertArrayEquals(mode, frames[1])
    }

    @Test fun allPossibleSplitsReassembleWithoutLoss() {
        val both = source + mode
        for (split in 1 until both.size) {
            val decoder = AacpFrameDecoder()
            val frames = decoder.feed(both.copyOfRange(0, split)) + decoder.feed(both.copyOfRange(split, both.size))
            assertEquals("split=$split", 2, frames.size)
            assertArrayEquals(source, frames[0])
            assertArrayEquals(mode, frames[1])
        }
    }

    @Test fun byteAtATimeAndLeadingNoiseKeepTheHeaderTail() {
        val decoder = AacpFrameDecoder()
        val frames = (hex("AB CD EF") + source).flatMap { decoder.feed(byteArrayOf(it)) }
        assertEquals(1, frames.size)
        assertArrayEquals(source, frames[0])
    }

    @Test fun batteryAndConnectedDevicesUseTheirCounts() {
        val battery = hex("04 00 04 00 04 00 03 02 01 64 02 01 04 01 64 02 01 08 01 00 04 01")
        val devices = hex("04 00 04 00 2E 00 01 00 01 04 00 04 00 55 66 02 04")
        val frames = AacpFrameDecoder().feed(battery + devices + source)
        assertEquals(3, frames.size)
        assertArrayEquals(battery, frames[0])
        assertArrayEquals(devices, frames[1])
        assertArrayEquals(source, frames[2])
    }

    @Test fun variableLengthReportsKeepTheirPayloadAndTheFollowingControl() {
        for (packet in listOf(
            hex("04 00 04 00 17 00 00 00 10 00 04 00 04 00 04 00"),
            hex("04 00 04 00 1D 00 02 04 00 04 00 04 00"),
            hex("04 00 04 00 63 00 05 00 01 02 32 32 32"),
            hex("04 00 04 00 11 00 04 00 04 00 55 66 04 00 04 00 04 00"),
        )) {
            for (cut in 1 until packet.size) {
                val decoder = AacpFrameDecoder()
                assertTrue(decoder.feed(packet.copyOfRange(0, cut)).isEmpty())
                val result = decoder.feed(packet.copyOfRange(cut, packet.size) + mode)
                assertEquals(2, result.size)
                assertArrayEquals(packet, result[0])
                assertArrayEquals(mode, result[1])
            }
        }
    }

    @Test fun unknownTransportRecordIsNotSplitAtPayloadMagic() {
        val unknown = hex("04 00 04 00 7F 00 01 04 00 04 00 02")
        assertArrayEquals(unknown, AacpFrameDecoder().feed(unknown).single())
    }

    @Test fun proximityKeyPayloadCanContainMagicAndBeFragmented() {
        val key = hex("04 00 04 00 31 00 01 01 00 04 00 04 00 04 00")
        val decoder = AacpFrameDecoder()
        assertTrue(decoder.feed(key.copyOfRange(0, 12)).isEmpty())
        val result = decoder.feed(key.copyOfRange(12, key.size) + mode)
        assertEquals(2, result.size)
        assertArrayEquals(key, result[0])
    }

    @Test fun socketBufferReuseAndReturnedFrameMutationCannotCorruptRetainedBytes() {
        val decoder = AacpFrameDecoder()
        val socket = ByteArray(2048) { 0x7f }
        (mode + source.copyOfRange(0, 7)).copyInto(socket)
        val first = decoder.feed(socket, mode.size + 7).single()
        assertArrayEquals(mode, first)
        first.fill(0)
        socket.fill(0)
        source.copyInto(socket, 0, 7)
        assertArrayEquals(source, decoder.feed(socket, source.size - 7).single())
        assertTrue(decoder.feed(socket, 0).isEmpty())
    }

    @Test fun longFragmentedFrameGrowsThenCompactsWithoutLosingTheFollowingPacket() {
        val payload = ByteArray(8180) { (it % 251).toByte() }
        val packet = hex("04 00 04 00 17 00 00 00 10 00 F4 1F") + payload
        val decoder = AacpFrameDecoder()
        for (index in 0 until packet.lastIndex) assertTrue(decoder.feed(byteArrayOf(packet[index])).isEmpty())
        val frames = decoder.feed(byteArrayOf(packet.last()) + mode + source.copyOf(5))
        assertEquals(2, frames.size)
        assertArrayEquals(packet, frames[0])
        assertArrayEquals(mode, frames[1])
        assertArrayEquals(source, decoder.feed(source.copyOfRange(5, source.size)).single())
    }

    @Test fun mixedFragmentedTrafficMatchesPreviousDecoderAtEveryReadBoundary() {
        val random = kotlin.random.Random(1204)
        repeat(100) { run ->
            val old = LegacyAacpFrameDecoder()
            val current = AacpFrameDecoder()
            val packets = mutableListOf<ByteArray>()
            repeat(100) {
                packets += when (random.nextInt(8)) {
                    0 -> mode
                    1 -> source
                    2 -> hex("04 00 04 00 17 00 00 00 10 00 FF FF") // oversized length
                    3 -> hex("04 00 04 00 7F 00") + random.nextBytes(30) // opaque record
                    4 -> hex("04 00 04 00 31 00 01 01 00 04 00 04 00 04 00")
                    5 -> hex("04 00 04 00 04 00 01 04 01 64 02 01")
                    6 -> random.nextBytes(random.nextInt(0, 20)) // malformed / partial magic
                    else -> hex("04 00 04 00 17 00 00 00 10 00 44 00") + random.nextBytes(68)
                }
            }
            val stream = packets.fold(byteArrayOf()) { all, packet -> all + packet }
            var offset = 0
            while (offset < stream.size) {
                val count = minOf(random.nextInt(1, 2050), stream.size - offset)
                val input = stream.copyOfRange(offset, offset + count)
                val expected = old.feed(input)
                val actual = current.feed(input)
                assertEquals("run=$run offset=$offset", expected.size, actual.size)
                for (i in expected.indices) assertArrayEquals(expected[i], actual[i])
                offset += count
            }
        }
    }
}
