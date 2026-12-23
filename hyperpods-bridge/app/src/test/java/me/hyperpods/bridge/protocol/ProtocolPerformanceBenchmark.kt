package me.hyperpods.bridge.protocol

import java.util.Locale
import me.hyperpods.bridge.protocol.data.AirPodsNotifications
import me.hyperpods.bridge.protocol.data.toDiagnosticHex
import kotlin.random.Random

/** Opt-in host JVM benchmark; run with tools/benchmark-protocol.ps1 after compiling tests. */
object ProtocolPerformanceBenchmark {
    @Volatile private var sink = 0
    // Android's test compiler has no management API; this entry point runs only on the host JDK.
    private val allocations = Class.forName("java.lang.management.ManagementFactory")
        .getMethod("getThreadMXBean").invoke(null)
    private val allocationType = Class.forName("com.sun.management.ThreadMXBean")
    private val allocatedBytes = allocationType.getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
    private val threadId = Thread.currentThread().id
    private data class Sample(val nanos: Double, val bytes: Double)

    private fun measure(count: Int, action: (Int) -> Int): Sample {
        var checksum = 0
        val beforeBytes = allocatedBytes.invoke(allocations, threadId) as Long
        val before = System.nanoTime()
        repeat(count) { checksum = checksum xor action(it) }
        val elapsed = System.nanoTime() - before
        val allocated = (allocatedBytes.invoke(allocations, threadId) as Long) - beforeBytes
        sink = checksum
        return Sample(elapsed.toDouble() / count, allocated.toDouble() / count)
    }

    private fun compare(name: String, old: (Int) -> Int, current: (Int) -> Int) {
        // Alternating warm-up and order avoid attributing startup/JIT time to the baseline.
        repeat(6) { measure(2000, old); measure(2000, current) }
        val oldCount = (150_000_000 / measure(2000, old).nanos).toInt().coerceIn(1000, 500_000)
        val newCount = (150_000_000 / measure(2000, current).nanos).toInt().coerceIn(1000, 500_000)
        val before = mutableListOf<Sample>()
        val after = mutableListOf<Sample>()
        repeat(9) {
            if (it % 2 == 0) {
                before += measure(oldCount, old); after += measure(newCount, current)
            } else {
                after += measure(newCount, current); before += measure(oldCount, old)
            }
        }
        fun median(values: List<Double>) = values.sorted()[values.size / 2]
        val oldNs = median(before.map { it.nanos })
        val newNs = median(after.map { it.nanos })
        println(String.format(Locale.ROOT, "%s,%.2f,%.2f,%.2f,%.2f,%.2f,%d,%d",
            name, oldNs, newNs, oldNs / newNs, median(before.map { it.bytes }),
            median(after.map { it.bytes }), oldCount, newCount))
    }

    @JvmStatic fun main(args: Array<String>) {
        allocationType.getMethod("setThreadAllocatedMemoryEnabled", Boolean::class.javaPrimitiveType)
            .invoke(allocations, true)
        println("# Host JVM microbenchmark; not Android latency, startup, battery or whole-app speed")
        println("# java=${System.getProperty("java.version")} vm=${System.getProperty("java.vm.name")}")
        println("scenario,old_ns_op,new_ns_op,speedup,old_bytes_op,new_bytes_op,old_iterations,new_iterations")
        val random = Random(404)
        for (size in listOf(11, 80)) {
            val packets = Array(32) { random.nextBytes(size) }
            compare("diagnostic_hex_$size",
                { packets[it and 31].joinToString(" ") { byte -> "%02X".format(byte) }.hashCode() },
                { packets[it and 31].toDiagnosticHex().hashCode() })
        }
        val prefix = byteArrayOf(4, 0, 4, 0, 6)
        val ears = Array(32) { prefix + random.nextBytes(3) }
        val parser = AirPodsNotifications.EarDetection()
        // Include both positive and negative matches with valid sizes.
        for (i in 1 until ears.size step 2) ears[i][0] = 0
        compare("ear_packet_classification", { i ->
            val data = ears[i and 31]
            val matches = data.size == 8 && data.joinToString("") { "%02x".format(it) }
                .startsWith(prefix.joinToString("") { "%02x".format(it) })
            if (matches) 1 else 0
        }, { if (parser.isEarDetectionData(ears[it and 31])) 1 else 0 })

        val modes = Array(32) { byteArrayOf(4, 0, 4, 0, 9, 0, 0x0d, (it % 4 + 1).toByte(), 0, 0, 0) }
        for (count in listOf(1, 186)) {
            val batches = Array(32) { i -> ByteArray(11 * count) { modes[i][it % 11] } }
            val old = LegacyAacpFrameDecoder()
            val current = AacpFrameDecoder()
            fun checksum(frames: List<ByteArray>): Int {
                var total = frames.size
                for (frame in frames) total = total * 31 + frame[7]
                return total
            }
            compare("decode_${count}_control_frames",
                { checksum(old.feed(batches[it and 31])) },
                { checksum(current.feed(batches[it and 31])) })
        }
        val large = byteArrayOf(4, 0, 4, 0, 0x17, 0, 0, 0, 0x10, 0, 0xf4.toByte(), 0x1f) + random.nextBytes(8180)
        val chunks = large.asList().chunked(64).map { it.toByteArray() }
        val old = LegacyAacpFrameDecoder()
        val current = AacpFrameDecoder()
        compare("decode_8192_bytes_in_64_byte_chunks",
            { var n = 0; for (chunk in chunks) n += old.feed(chunk).size; n },
            { var n = 0; for (chunk in chunks) n += current.feed(chunk).size; n })
        println("# checksum=$sink")
    }
}
