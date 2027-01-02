package me.hyperpods.bridge.protocol

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothAdapter
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Execute the real extracted transport with plain handles, recorded writes and owner callbacks. */
class AacpSessionTransportTest {
    private fun hex(s: String) = s.split(" ").map { it.toInt(16).toByte() }.toByteArray()

    /** Like BluetoothInputStream: a read can split one SDU, but never crosses into the next. */
    private class L2capInputStream(private vararg val records: ByteArray) : InputStream() {
        private var record = 0
        private var offset = 0
        val readSizes = mutableListOf<Int>()
        override fun read(): Int = error("bulk reads only")
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (record == records.size) return -1
            val current = records[record]
            val count = minOf(len, current.size - offset)
            current.copyInto(b, off, offset, offset + count)
            offset += count
            if (offset == current.size) { record++; offset = 0 }
            readSizes += count
            return count
        }
    }

    internal class Socket {
        var input: InputStream = ByteArrayInputStream(byteArrayOf())
        var maxReceivePacketSize = 0xffff
        var closes = 0
        var connects = 0
        var connectAction: () -> Unit = {}
        var closeAction: () -> Unit = {}
    }
    internal class Fixture : SessionTransportHost<Socket>, SessionSocketIo<Socket>, SessionHandshakeWire {
        val jobs = linkedMapOf<String, () -> Unit>()
        val commands = mutableListOf<String>()
        val pauses = mutableListOf<Long>()
        val packets = mutableListOf<ByteArray>()
        val failures = mutableListOf<LinkDropReason>()
        var failAt = -1
        var session = 17L
        var active: Socket? = Socket()
        var ready = 0
        var admitted = false
        var singleDevice = true
        var disconnected = 0
        var published: Socket? = null
        var onPause: (Long) -> Unit = {}
        var onWrite: (String) -> Unit = {}
        val monitor = Any()
        val transport = AacpSessionTransport(monitor, this, this, this,
            launch = { name, action -> jobs[name] = action; Thread({}, name) },
            sleep = { pauses += it; onPause(it) })
        override fun isCurrent(socket: Socket, sessionId: Long) = active === socket && session == sessionId
        override fun claimOwnership() = singleDevice
        override fun isAdmitted(socket: Socket, sessionId: Long) = isCurrent(socket, sessionId) && admitted
        override fun onReady(socket: Socket, sessionId: Long) {
            check(isCurrent(socket, sessionId)); ready++
        }
        override fun onPacket(socket: Socket, sessionId: Long, packet: ByteArray) {
            check(isCurrent(socket, sessionId)); packets += packet
        }
        override fun onFailure(socket: Socket, sessionId: Long, reason: LinkDropReason, message: String) {
            if (!isCurrent(socket, sessionId)) return
            failures += reason; active = null; session++; transport.close()
        }
        override fun create(adapter: BluetoothAdapter, device: BluetoothDevice): Socket = error("not requested")
        override fun connect(socket: Socket) { socket.connects++; socket.connectAction() }
        override fun input(socket: Socket) = socket.input
        override fun maxReceivePacketSize(socket: Socket) = socket.maxReceivePacketSize
        override fun close(socket: Socket) { socket.closes++; socket.closeAction() }
        override fun publish(socket: Socket?) { published = socket }
        private fun write(name: String): Boolean { commands += name; onWrite(name); return commands.size != failAt }
        override fun handshake() = write("handshake")
        override fun featureFlags() = write("flags")
        override fun notifications() = write("notifications")
        override fun proximity(bothKeys: Boolean) = write(if (bothKeys) "keys-both" else "keys-irk")
        override fun unknownPacket() { write("unknown") }
        override fun claim() = write("owns")
        override fun disconnected() { disconnected++ }
        fun runHandshake() {
            val sock = active!!; transport.admit(sock); transport.startHandshake(sock, session)
            jobs.getValue("HyperPods-handshake")()
        }
    }

    @Test fun constructionHasNoThreadsIoOrTruthOfItsOwn() {
        val f = Fixture()
        assertTrue(f.jobs.isEmpty()); assertTrue(f.commands.isEmpty()); assertNull(f.published)
        assertNull(f.transport.socket); assertEquals(0, f.disconnected)
        val fields = AacpSessionTransport::class.java.declaredFields.map { it.name }
        for (name in listOf("connected", "controlReady", "controlSessionId", "target", "pendingControls")) {
            assertFalse("transport must not own $name", fields.contains(name))
        }
    }

    @Test fun everyPhysicalHandshakeAndAdmissionWriteRunsOutsideTheOwnerMonitor() {
        val f = Fixture()
        f.onWrite = { assertFalse("$it holds the owner lock", Thread.holdsLock(f.monitor)) }
        f.runHandshake()
        f.transport.completeAdmission(f.active!!, f.session)
        f.admitted = true
        f.jobs.getValue("HyperPods-admitted-refresh")()
        assertEquals(1, f.ready)
    }

    @Test fun readerEofCanCloseTheCurrentSocketWhileAHandshakeWriteIsBlocked() {
        val f = Fixture()
        val old = f.active!!
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        old.closeAction = { release.countDown() }
        f.onWrite = { if (it == "handshake") { entered.countDown(); release.await(2, TimeUnit.SECONDS) } }
        val writer = Thread { f.runHandshake() }
        var reader: Thread? = null
        try {
            writer.start()
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            f.transport.startReader(old, f.session)
            reader = Thread { f.jobs.getValue("HyperPods-aacp-read")() }.also { it.start() }
            reader.join(1_000)
            assertFalse("EOF cannot wait for the blocked wire's owner monitor", reader.isAlive)
            writer.join(1_000)
            assertFalse(writer.isAlive)
            assertEquals(0, f.ready)
            assertEquals(listOf(LinkDropReason.CONTROL_EOF), f.failures)
            assertEquals(1, old.closes)
        } finally { release.countDown(); writer.join(2_000); reader?.join(2_000) }
    }

    @Test fun replacementDuringAWriteNeverCommitsReadyOrClosesTheNewSocket() {
        val f = Fixture()
        val old = f.active!!
        val replacement = Socket()
        f.onWrite = {
            if (it == "handshake") synchronized(f.monitor) {
                f.session++; f.active = replacement; f.transport.admit(replacement)
            }
        }
        f.runHandshake()
        assertEquals(0, f.ready)
        assertTrue(f.failures.isEmpty())
        assertSame(replacement, f.transport.socket)
        assertEquals(0, replacement.closes)
        assertEquals(0, old.closes)
    }

    @Test fun everyMandatoryHandshakeFailurePreventsReadiness() {
        for (step in 1..6) {
            val f = Fixture(); f.failAt = step; val sock = f.active!!
            f.runHandshake()
            assertEquals("write $step", 0, f.ready)
            assertEquals(listOf(LinkDropReason.CONNECT_FAILED), f.failures)
            assertEquals(1, sock.closes); assertNull(f.transport.socket)
        }
    }

    @Test fun identityHandshakeContainsOnlyIdentificationWrites() {
        val f = Fixture(); f.runHandshake()
        assertEquals(listOf("handshake", "flags", "notifications", "handshake", "flags", "notifications"), f.commands)
        assertEquals(listOf(200L, 200L, 200L), f.pauses)
        assertEquals(1, f.ready); assertTrue(f.failures.isEmpty())
        assertFalse(f.jobs.containsKey("HyperPods-admitted-refresh"))
    }

    @Test fun missingIdentityRetriesEarlyAndRetainsTheFiveSecondFallback() {
        val f = Fixture(); f.runHandshake()
        val refresh = f.jobs["HyperPods-identity-refresh"]
        assertNotNull("missing metadata must retain the bounded late identification refresh", refresh)
        refresh!!()
        assertEquals(List(4) { listOf("handshake", "flags", "notifications") }.flatten(), f.commands.drop(6))
        assertEquals(listOf(1_000L, 1_000L, 1_000L, 2_000L), f.pauses.drop(3))
        assertEquals(5_600L, f.pauses.sum())
        assertEquals(1, f.ready)
        assertFalse(f.commands.any { it.startsWith("keys") || it == "unknown" || it == "owns" })
    }

    @Test fun earlyIdentityReplyStopsTheFallbackWithoutOwnershipOrASecondReady() {
        val f = Fixture(); f.runHandshake()
        f.onWrite = {
            if (f.commands.size == 9) {
                f.admitted = true
                f.transport.cancelIdentityDeadline()
            }
        }
        f.jobs.getValue("HyperPods-identity-refresh")()
        assertEquals(9, f.commands.size)
        assertEquals(listOf(200L, 200L, 200L, 1_000L), f.pauses)
        assertEquals(1, f.ready)
        assertFalse(f.commands.any { it.startsWith("keys") || it == "unknown" || it == "owns" })
    }

    @Test fun identityBecomingAvailableDuringStartupDoesNotWaitForTheLateFallback() {
        // A responsive headset can return battery/mode packets before it can report its model.
        // Model that readiness separately from the last received packet or socket connection.
        for (identityAvailableAt in listOf(1_700L, 2_700L)) {
            val f = Fixture(); f.runHandshake()
            var now = f.pauses.sum()
            var identifiedAt = -1L
            f.onPause = { now += it }
            f.onWrite = { command ->
                if (command == "notifications" && now >= identityAvailableAt) {
                    identifiedAt = now
                    f.admitted = true
                    f.transport.cancelIdentityDeadline()
                }
            }
            f.jobs.getValue("HyperPods-identity-refresh")()
            assertTrue("Identity ready at $identityAvailableAt waited until $identifiedAt",
                identifiedAt - identityAvailableAt in 0..1_000L)
            assertEquals(1, f.ready)
            assertFalse(f.commands.any { it.startsWith("keys") || it == "unknown" || it == "owns" })
        }
    }

    @Test fun cancelOrReplaceDuringEveryIdentityWaitCannotWriteAgain() {
        for (pauseToCancel in 1..4) for (replace in listOf(false, true)) {
            val f = Fixture(); f.runHandshake()
            var pauseIndex = 0
            f.onPause = {
                if (++pauseIndex == pauseToCancel) {
                    if (replace) { f.session++; f.active = Socket() }
                    else f.transport.cancelIdentityDeadline()
                }
            }
            f.jobs.getValue("HyperPods-identity-refresh")()
            assertEquals(6 + (pauseToCancel - 1) * 3, f.commands.size)
            assertTrue(f.failures.isEmpty())
        }
    }

    @Test fun identityRefreshIsRevokedByAdmissionCancellationOrReplacement() {
        for (reason in 0..2) {
            val f = Fixture(); f.runHandshake()
            val refresh = f.jobs["HyperPods-identity-refresh"]
            assertNotNull(refresh)
            when (reason) {
                0 -> { f.admitted = true; f.transport.cancelIdentityDeadline() }
                1 -> f.transport.cancelIdentityDeadline()
                2 -> { f.session++; f.active = Socket() }
            }
            refresh!!()
            assertEquals(6, f.commands.size)
            assertTrue(f.failures.isEmpty())
        }
    }

    @Test fun failedIdentityRefreshRetiresOnlyItsOwnSession() {
        for (step in 7..18) {
            val f = Fixture(); f.runHandshake(); val sock = f.active!!
            f.failAt = step
            val refresh = f.jobs["HyperPods-identity-refresh"]
            assertNotNull(refresh)
            refresh!!()
            assertEquals(listOf(LinkDropReason.CONNECT_FAILED), f.failures)
            assertEquals(1, sock.closes)
        }
    }

    @Test fun multipointHandshakeNeverClaimsOwnership() {
        val f = Fixture(); f.singleDevice = false; f.runHandshake()
        f.transport.completeAdmission(f.active!!, f.session)
        assertEquals(1, f.ready); assertFalse(f.commands.contains("owns"))
        assertEquals(listOf(200L, 200L, 200L), f.pauses)
    }

    @Test fun admissionReadsEarlySourceBeforeOwnershipAndRefreshRequiresReadyIdentity() {
        val f = Fixture(); f.runHandshake()
        f.transport.completeAdmission(f.active!!, f.session) {
            f.commands += "early-call-source"
            f.singleDevice = false
        }
        assertEquals(listOf("early-call-source", "unknown", "keys-both", "notifications"), f.commands.drop(6))
        f.jobs.getValue("HyperPods-admitted-refresh")()
        assertEquals(10, f.commands.size) // Still not admitted by owner: no extra writes.
        f.admitted = true
        f.jobs.getValue("HyperPods-admitted-refresh")()
        assertEquals(listOf("handshake", "flags", "notifications", "keys-irk"), f.commands.takeLast(4))
    }

    @Test fun admittedRefreshFailureAtEachWriteRetiresOnlyItsOwnSessionOnce() {
        for (step in 1..4) {
            val f = Fixture(); f.runHandshake(); val socket = f.active!!
            f.transport.completeAdmission(socket, f.session)
            f.admitted = true
            f.failAt = f.commands.size + step
            val refresh = f.jobs.getValue("HyperPods-admitted-refresh")
            refresh() // Any exception escaping this worker fails the test.
            assertEquals(5_000L, f.pauses.last())
            assertEquals(f.failAt, f.commands.size)
            refresh()
            assertEquals(listOf(LinkDropReason.CONNECT_FAILED), f.failures)
            assertEquals(1, socket.closes)
        }
    }

    @Test fun admittedRefreshWriteExceptionAfterReplacementCannotCloseNewSocket() {
        val f = Fixture(); f.runHandshake()
        f.transport.completeAdmission(f.active!!, f.session)
        f.admitted = true
        val replacement = Socket()
        f.onWrite = {
            f.session++; f.active = replacement; f.transport.admit(replacement)
            throw IOException("old socket failed")
        }
        f.jobs.getValue("HyperPods-admitted-refresh")()
        assertTrue(f.failures.isEmpty())
        assertSame(replacement, f.transport.socket)
        assertEquals(0, replacement.closes)
    }

    @Test fun admissionFailureOrReplacedEarlyCallbackCannotScheduleRefresh() {
        for (step in listOf(9, 10)) {
            val f = Fixture(); f.runHandshake(); f.failAt = step
            assertTrue(runCatching { f.transport.completeAdmission(f.active!!, f.session) }.exceptionOrNull() is IOException)
            assertFalse(f.jobs.containsKey("HyperPods-admitted-refresh"))
        }
        val f = Fixture(); f.runHandshake(); val old = f.active!!
        assertTrue(runCatching {
            f.transport.completeAdmission(old, f.session) { f.session++; f.active = Socket() }
        }.exceptionOrNull() is InterruptedException)
        assertEquals(6, f.commands.size)
    }

    @Test fun modelDeadlineExpiresAtTwentySecondsAndCanceledOrReplacedCallbacksAreHarmless() {
        val f = Fixture(); val sock = f.active!!; var expired = 0
        f.transport.admit(sock)
        f.transport.startIdentityDeadline(sock, f.session) { expired++ }
        val canceled = f.jobs.getValue("HyperPods-model-deadline")
        f.transport.cancelIdentityDeadline()
        canceled(); assertEquals(0, expired)
        f.transport.startIdentityDeadline(sock, f.session) { expired++ }
        val current = f.jobs.getValue("HyperPods-model-deadline")
        canceled(); assertEquals(0, expired)
        current(); assertEquals(1, expired)
        assertTrue(f.pauses.all { it == 20_000L })
        f.session++; f.active = Socket(); current(); assertEquals(1, expired)
    }

    @Test fun replacedGenerationDuringPauseCannotWriteReadyOrCloseReplacement() {
        val f = Fixture(); val replacement = Socket()
        f.onPause = { f.session++; f.active = replacement; f.transport.admit(replacement) }
        f.runHandshake()
        assertEquals(3, f.commands.size); assertEquals(0, f.ready); assertTrue(f.failures.isEmpty())
        assertSame(replacement, f.transport.socket); assertEquals(0, replacement.closes)
    }

    @Test fun oldReaderEofOrPacketCannotRetireOrMutateReplacement() {
        val frame = byteArrayOf(4, 0, 4, 0, 9, 0, 13, 3, 0, 0, 0)
        for (data in listOf(byteArrayOf(), frame)) {
            val f = Fixture(); val old = f.active!!; val replacement = Socket()
            old.input = object : ByteArrayInputStream(data) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    f.active = replacement; f.session++; f.transport.admit(replacement)
                    return super.read(b, off, len)
                }
            }
            f.transport.admit(old); f.transport.startReader(old, f.session)
            f.jobs.getValue("HyperPods-aacp-read")()
            assertTrue(f.packets.isEmpty()); assertTrue(f.failures.isEmpty())
            assertSame(replacement, f.transport.socket); assertEquals(0, replacement.closes)
        }
    }

    @Test fun currentReaderDecodesPacketsAndReportsEofOnce() {
        val f = Fixture(); val sock = f.active!!
        val frame = byteArrayOf(4, 0, 4, 0, 9, 0, 13, 3, 0, 0, 0)
        sock.input = ByteArrayInputStream(frame)
        f.transport.admit(sock); f.transport.startReader(sock, f.session)
        f.jobs.getValue("HyperPods-aacp-read")()
        assertArrayEquals(frame, f.packets.single())
        assertEquals(listOf(LinkDropReason.CONTROL_EOF), f.failures); assertEquals(1, sock.closes)
    }

    @Test fun truncatedBatteryRecordCannotConsumeTheNextModeRecord() {
        val f = Fixture(); val sock = f.active!!
        val truncated = hex("04 00 04 00 04 00 01 04 01")
        val mode = hex("04 00 04 00 09 00 0D 03 00 00 00")
        sock.input = L2capInputStream(truncated, mode)
        f.transport.admit(sock); f.transport.startReader(sock, f.session)
        f.jobs.getValue("HyperPods-aacp-read")()
        assertEquals("only the intact mode record may be delivered", 1, f.packets.size)
        assertArrayEquals(mode, f.packets.single())
        assertEquals(listOf(LinkDropReason.CONTROL_EOF), f.failures)
        assertEquals(1, sock.closes)
    }

    @Test fun completeFrameBeforeATruncatedTailSurvivesWithoutContaminatingTheNextRecord() {
        val f = Fixture(); val sock = f.active!!
        val source = hex("04 00 04 00 0E 00 04 00 04 00 55 66 02")
        val truncated = hex("04 00 04 00 04 00 01 04 01")
        val mode = hex("04 00 04 00 09 00 0D 03 00 00 00")
        sock.input = L2capInputStream(source + truncated, mode)
        f.transport.admit(sock); f.transport.startReader(sock, f.session)
        f.jobs.getValue("HyperPods-aacp-read")()
        assertEquals(2, f.packets.size)
        assertArrayEquals(source, f.packets[0])
        assertArrayEquals(mode, f.packets[1])
    }

    @Test fun negotiatedReceiveBufferReadsLongSduAndAllItsFramesWithoutSplitting() {
        val f = Fixture(); val sock = f.active!!
        val mode = hex("04 00 04 00 09 00 0D 03 00 00 00")
        val source = hex("04 00 04 00 0E 00 04 00 04 00 55 66 02")
        val payload = ByteArray(8180) { (it % 251).toByte() }
        hex("04 00 04 00").copyInto(payload, 2040)
        val longFrame = hex("04 00 04 00 17 00 00 00 10 00 F4 1F") + payload
        val record = longFrame + source + mode
        sock.maxReceivePacketSize = record.size
        val input = L2capInputStream(record, mode)
        sock.input = input
        f.transport.admit(sock); f.transport.startReader(sock, f.session)
        f.jobs.getValue("HyperPods-aacp-read")()
        assertEquals(listOf(record.size, mode.size), input.readSizes)
        assertEquals(4, f.packets.size)
        assertArrayEquals(longFrame, f.packets[0])
        assertArrayEquals(source, f.packets[1])
        assertArrayEquals(mode, f.packets[2])
        assertArrayEquals(mode, f.packets[3])
        assertEquals(listOf(LinkDropReason.CONTROL_EOF), f.failures)
    }

    @Test fun expiredConnectBudgetClosesSocketOnceWithoutStartingIo() {
        val f = Fixture(); val sock = Socket()
        assertFalse(f.transport.connect(sock) { 0L }); assertEquals(0, sock.connects)
        assertEquals(1, sock.closes)
        assertNull(f.transport.socket); assertNull(f.published)
    }

    @Test fun connectIOExceptionClosesUnadmittedSocketAndAllowsTheNextConnection() {
        assertConnectFailureCleanup(IOException("I/O failure"))
    }

    @Test fun connectSecurityExceptionClosesUnadmittedSocketAndAllowsTheNextConnection() {
        assertConnectFailureCleanup(SecurityException("permission lost"))
    }

    @Test fun connectRuntimeExceptionClosesUnadmittedSocketAndAllowsTheNextConnection() {
        assertConnectFailureCleanup(RuntimeException("platform failure"))
    }

    private fun assertConnectFailureCleanup(error: Exception) {
        for (hasCurrentSocket in listOf(false, true)) {
            val f = Fixture()
            val current = if (hasCurrentSocket) Socket().also { f.transport.admit(it) } else null
            val failed = Socket().apply { connectAction = { throw error } }

            assertSame(error, runCatching { f.transport.connect(failed) { null } }.exceptionOrNull())
            assertEquals(1, failed.connects); assertEquals(1, failed.closes)
            assertSame(current, f.transport.socket); assertSame(current, f.published)
            current?.let { assertEquals(0, it.closes) }

            val next = Socket()
            assertTrue(f.transport.connect(next) { null })
            assertEquals(1, next.connects); assertEquals(0, next.closes)
            assertSame(current, f.transport.socket); assertSame(current, f.published)
            f.transport.admit(next)
            assertSame(next, f.transport.socket); assertSame(next, f.published)
            current?.let { assertEquals(0, it.closes) }
        }
    }

    @Test fun connectBudgetFailureClosesUnadmittedSocketAndPreservesTheException() {
        for (failOnRead in listOf(1, 3)) {
            val f = Fixture(); val sock = Socket(); var reads = 0
            val error = IllegalStateException("owner budget failure")
            assertSame(error, runCatching {
                f.transport.connect(sock) {
                    if (++reads == failOnRead) throw error
                    null
                }
            }.exceptionOrNull())
            assertEquals(if (failOnRead == 1) 0 else 1, sock.connects)
            assertEquals(1, sock.closes)
            assertNull(f.transport.socket); assertNull(f.published)
        }
    }

    @Test fun blockingConnectIsClosedWhenItsProbeBudgetExpires() {
        val f = Fixture(); val sock = Socket(); val release = CountDownLatch(1)
        sock.connectAction = { release.await(2, TimeUnit.SECONDS) }
        val began = System.nanoTime()
        try {
            assertFalse(f.transport.connect(sock) {
                30L - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)
            })
            assertEquals(1, sock.closes)
        } finally { release.countDown() }
    }

    @Test fun watchdogCannotReviveStoppedOrReplacedSessionAndLoopOwnsItsHandle() {
        val f = Fixture(); var running = true; val expected = f.session; var restarts = 0
        f.transport.startConnectLoop { throw IOException("loop crash") }
        assertEquals("HyperPods-connect", f.transport.connectThread?.name)
        assertTrue(runCatching { f.jobs.getValue("HyperPods-connect")() }.exceptionOrNull() is IOException)
        f.transport.scheduleWatchdog(1000, { running && f.session == expected }, { restarts++ })
        running = false; f.jobs.getValue("HyperPods-watchdog")(); assertEquals(0, restarts)
        running = true; f.session++; f.jobs.getValue("HyperPods-watchdog")(); assertEquals(0, restarts)
        f.session = expected; f.jobs.getValue("HyperPods-watchdog")(); assertEquals(1, restarts)
    }
}
