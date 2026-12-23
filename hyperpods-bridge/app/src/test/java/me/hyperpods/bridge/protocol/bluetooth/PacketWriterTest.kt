package me.hyperpods.bridge.protocol.bluetooth

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Behavioural tests for the extracted outbound write helper.
 *
 * These pin the regression that motivated the extraction: `socket.outputStream?.write/flush`
 * returns `true` even when the stream is null (and swallows IO failures), which made a dropped
 * packet look like a successful send. Plain JUnit — no Android, no socket.
 */
class PacketWriterTest {

    @Test fun boundedWriteAndFlushFailuresNeverReportSuccess() {
        for (failFlush in listOf(false, true)) {
            val out = object : OutputStream() {
                override fun write(b: Int) { if (!failFlush) throw IOException("write refused") }
                override fun flush() { if (failFlush) throw IOException("flush refused") }
            }
            assertFalse(PacketWriter.writeBounded(byteArrayOf(1), out, { true }, {}))
        }
    }

    @Test fun boundedPhysicalWriteRunsOffTheCallerMonitorAndFlushesInOrder() {
        val monitor = Any()
        val events = mutableListOf<String>()
        val out = object : OutputStream() {
            override fun write(b: Int) {
                assertFalse(Thread.holdsLock(monitor))
                events += "write:$b"
            }
            override fun flush() { events += "flush" }
        }
        val result = synchronized(monitor) {
            PacketWriter.writeBounded(byteArrayOf(7), out, { true }, {})
        }
        assertTrue(result)
        assertEquals(listOf("write:7", "flush"), events)
    }

    @Test fun stalledWriteTimesOutRetiresItsLaneAndAbortsOnlyTheCapturedOldSocket() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val exited = CountDownLatch(1)
        val oldAborts = AtomicInteger()
        val replacementAborts = AtomicInteger()
        val current = AtomicBoolean(true)
        val result = AtomicReference<Boolean>()
        val old = object : OutputStream() {
            override fun write(b: Int) {
                entered.countDown()
                try {
                    while (true) {
                        try { release.await(); break } catch (_: InterruptedException) { /* native ignores interrupt */ }
                    }
                } finally { exited.countDown() }
            }
        }
        val caller = Thread {
            result.set(PacketWriter.writeBounded(byteArrayOf(1), old, { current.get() },
                { oldAborts.incrementAndGet() }, timeoutMs = 200L))
        }
        try {
            caller.start()
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            current.set(false) // A replacement exists before the old write's watchdog fires.
            caller.join(1_500)
            assertFalse("a permanently blocked native writer cannot pin its caller", caller.isAlive)
            assertEquals(false, result.get())
            assertEquals(1, oldAborts.get())
            assertFalse(PacketWriter.writeBounded(byteArrayOf(2), old, { true }, { oldAborts.incrementAndGet() }))
            val replacement = ByteArrayOutputStream()
            assertTrue(PacketWriter.writeBounded(byteArrayOf(3), replacement, { true },
                { replacementAborts.incrementAndGet() }))
            assertArrayEquals(byteArrayOf(3), replacement.toByteArray())
            assertEquals(0, replacementAborts.get())
        } finally {
            release.countDown(); caller.join(2_000)
            assertTrue(exited.await(1, TimeUnit.SECONDS))
        }
    }

    @Test fun aSupersededGenerationCannotStartOrCommitABoundedWrite() {
        val out = ByteArrayOutputStream()
        assertFalse(PacketWriter.writeBounded(byteArrayOf(1), out, { false }, {}))
        assertEquals(0, out.size())
        val current = AtomicBoolean(true)
        val replacedDuringFlush = object : ByteArrayOutputStream() {
            override fun flush() { current.set(false) }
        }
        assertFalse(PacketWriter.writeBounded(byteArrayOf(2), replacedDuringFlush, { current.get() }, {}))
        assertArrayEquals(byteArrayOf(2), replacedDuringFlush.toByteArray())
    }

    @Test fun simultaneousPacketsOnTheSameStreamNeverOverlap() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val active = AtomicInteger()
        val maximum = AtomicInteger()
        val bytes = mutableListOf<Int>()
        val out = object : OutputStream() {
            override fun write(b: Int) {
                val writers = active.incrementAndGet()
                maximum.updateAndGet { maxOf(it, writers) }
                try {
                    if (b == 1) { entered.countDown(); release.await(1, TimeUnit.SECONDS) }
                    bytes += b
                } finally { active.decrementAndGet() }
            }
        }
        val one = AtomicBoolean(false); val two = AtomicBoolean(false)
        val first = Thread { one.set(PacketWriter.writeBounded(byteArrayOf(1), out, { true }, {})) }
        val second = Thread {
            secondStarted.countDown()
            two.set(PacketWriter.writeBounded(byteArrayOf(2), out, { true }, {}))
        }
        try {
            first.start(); assertTrue(entered.await(1, TimeUnit.SECONDS))
            second.start(); assertTrue(secondStarted.await(1, TimeUnit.SECONDS))
        } finally { release.countDown(); first.join(2_000); second.join(2_000) }
        assertTrue(one.get()); assertTrue(two.get())
        assertEquals(1, maximum.get())
        assertEquals(listOf(1, 2), bytes)
    }

    @Test fun rapidSequentialWritesAcrossFreshStreamsNeverDropOnWorkerHandoff() {
        for (i in 0 until 64) {
            val out = ByteArrayOutputStream()
            val payload = byteArrayOf(0x04, i.toByte())
            assertTrue("write #$i must not hit RejectedExecutionException",
                PacketWriter.writeBounded(payload, out, { true }, {}))
            assertArrayEquals(payload, out.toByteArray())
        }
    }

    @Test fun rapidReplacementWritesSucceedWhileOneWorkerIsStuck() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val exited = CountDownLatch(1)
        val stalled = object : OutputStream() {
            override fun write(b: Int) {
                entered.countDown()
                try {
                    while (true) {
                        try { release.await(); break } catch (_: InterruptedException) { /* native ignores interrupt */ }
                    }
                } finally { exited.countDown() }
            }
        }
        val stuckCaller = Thread {
            PacketWriter.writeBounded(byteArrayOf(1), stalled, { true }, {}, timeoutMs = 150L)
        }
        try {
            stuckCaller.start()
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            stuckCaller.join(1_500)
            assertFalse(stuckCaller.isAlive)
            val replacement = ByteArrayOutputStream()
            for (i in 0 until 40) {
                assertTrue("same-stream replacement write #$i",
                    PacketWriter.writeBounded(byteArrayOf(i.toByte()), replacement, { true }, {}))
                val fresh = ByteArrayOutputStream()
                assertTrue("fresh-stream replacement write #$i",
                    PacketWriter.writeBounded(byteArrayOf(i.toByte()), fresh, { true }, {}))
                assertArrayEquals(byteArrayOf(i.toByte()), fresh.toByteArray())
            }
            assertEquals(40, replacement.size())
        } finally {
            release.countDown()
            assertTrue(exited.await(1, TimeUnit.SECONDS))
        }
    }

    @Test fun bothWorkersStuckFailsClosedWithinTimeoutWithoutGrowingThreads() {
        val entered = CountDownLatch(2)
        val release = CountDownLatch(1)
        val exited = CountDownLatch(2)
        fun blockingStream() = object : OutputStream() {
            override fun write(b: Int) {
                entered.countDown()
                try {
                    while (true) {
                        try { release.await(); break } catch (_: InterruptedException) { /* native ignores interrupt */ }
                    }
                } finally { exited.countDown() }
            }
        }
        val c1 = Thread { PacketWriter.writeBounded(byteArrayOf(1), blockingStream(), { true }, {}, timeoutMs = 150L) }
        val c2 = Thread { PacketWriter.writeBounded(byteArrayOf(2), blockingStream(), { true }, {}, timeoutMs = 150L) }
        try {
            c1.start(); c2.start()
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            c1.join(1_500); c2.join(1_500)
            assertFalse(c1.isAlive); assertFalse(c2.isAlive)
            val thirdAborts = AtomicInteger()
            val thirdOut = ByteArrayOutputStream()
            assertFalse("third write fails closed when both workers are pinned",
                PacketWriter.writeBounded(byteArrayOf(3), thirdOut, { true },
                    { thirdAborts.incrementAndGet() }, timeoutMs = 150L))
            assertEquals(1, thirdAborts.get())
            assertEquals(0, thirdOut.size())
            val workers = PacketWriter.javaClass.getDeclaredField("workers").apply { isAccessible = true }
                .get(PacketWriter) as java.util.concurrent.ThreadPoolExecutor
            assertTrue("pool stays capped at 2 threads, got poolSize=${workers.poolSize} largest=${workers.largestPoolSize}",
                workers.poolSize <= 2 && workers.largestPoolSize <= 2)
        } finally {
            release.countDown()
            assertTrue(exited.await(1, TimeUnit.SECONDS))
        }
        // After both pinned workers exit, normal writes resume cleanly without clogged lanes.
        val recovered = ByteArrayOutputStream()
        assertTrue(PacketWriter.writeBounded(byteArrayOf(9), recovered, { true }, {}))
        assertArrayEquals(byteArrayOf(9), recovered.toByteArray())
    }

    @Test
    fun `null stream reports failure`() {
        assertFalse(PacketWriter.write(byteArrayOf(1, 2, 3), null))
    }

    @Test
    fun `write throwing IOException reports failure`() {
        val out = object : OutputStream() {
            override fun write(b: Int) = throw IOException("broken pipe")
        }
        assertFalse(PacketWriter.write(byteArrayOf(0x04, 0x00), out))
    }

    @Test
    fun `flush failure reports failure`() {
        var flushed = false
        val out = object : OutputStream() {
            override fun write(b: Int) {}
            override fun flush() {
                flushed = true
                throw IOException("flush failed")
            }
        }
        assertFalse(PacketWriter.write(byteArrayOf(0x09), out))
        assertTrue("flush must have been attempted", flushed)
    }

    @Test
    fun `success writes every byte then flushes and returns true`() {
        val log = ArrayList<String>()
        val out = object : OutputStream() {
            override fun write(b: Int) {
                log.add("b:${b and 0xFF}")
            }
            override fun write(b: ByteArray, off: Int, len: Int) {
                log.add("bytes:${b.size}")
                log.add("range:$off:$len")
            }
            override fun flush() {
                log.add("flush")
            }
        }
        val packet = byteArrayOf(0x04, 0x00, 0x04, 0x00, 0x09, 0x00, 0x01)
        assertTrue(PacketWriter.write(packet, out))
        assertEquals(listOf("bytes:7", "range:0:7", "flush"), log)
    }

    @Test
    fun `success delivers exact packet bytes in order`() {
        val captured = ByteArrayOutputStream()
        val packet = byteArrayOf(0x04, 0x00, 0x04, 0x00, 0x09, 0x00, 0x0D)
        assertTrue(PacketWriter.write(packet, captured))
        assertArrayEquals(packet, captured.toByteArray())
    }
}