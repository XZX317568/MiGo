package me.hyperpods.bridge.protocol

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class HeadTrackingTest {
    private val state = HeadTrackingState("AA:BB:CC:DD:EE:FF", 7, ready = true, worn = true,
        support = true)

    private fun packet(horizontal: Int = -1400, vertical: Int = 1600, length: Int = 0x44): ByteArray =
        ByteArray(length + 12).also {
            byteArrayOf(4, 0, 4, 0, 0x17, 0, 0, 0, 0x10, 0, length.toByte(), 0).copyInto(it)
            it[51] = horizontal.toByte(); it[52] = (horizontal shr 8).toByte()
            it[53] = vertical.toByte(); it[54] = (vertical shr 8).toByte()
        }

    @Test fun parsesSignedAccelerationFromBothKnownEnvelopesAndBindsThePhysicalIdentity() {
        for (length in listOf(0x44, 0x45)) {
            val sample = HeadTrackingPacketParser.parse(packet(length = length), state.copy(wearGeneration = 9), 1234)!!
            assertEquals(-1400, sample.horizontal); assertEquals(1600, sample.vertical)
            assertEquals(state.address, sample.address); assertEquals(7L, sample.sessionId)
            assertEquals(1234L, sample.timestampMs); assertEquals(9L, sample.wearGeneration)
        }
        assertNotNull(HeadTrackingPacketParser.parse(packet(-6000, 6000), state, 1))
    }

    @Test fun shortMalformedAndCalibrationPacketsNeverBecomeSamples() {
        val valid = packet()
        for (size in valid.indices) assertNull(HeadTrackingPacketParser.parse(valid.copyOf(size), state, 1))
        assertNull(HeadTrackingPacketParser.parse(valid + 0.toByte(), state, 1))
        assertNull(HeadTrackingPacketParser.parse(valid.copyOf().also { it[4] = 0x18 }, state, 1))
        assertNull(HeadTrackingPacketParser.parse(valid.copyOf().also { it[11] = 1 }, state, 1))
        for (value in listOf(6001, -6001, 32767, -32768)) {
            assertNull(HeadTrackingPacketParser.parse(packet(value, 0), state, 1))
            assertNull(HeadTrackingPacketParser.parse(packet(0, value), state, 1))
        }
    }

    @Test fun transportReassemblyRetainsTheSensorEnvelope() {
        val decoder = AacpFrameDecoder()
        val bytes = packet()
        assertTrue(decoder.feed(bytes.copyOfRange(0, 19)).isEmpty())
        val frames = decoder.feed(bytes.copyOfRange(19, bytes.size) + packet(200, -900, 0x45))
        assertEquals(2, frames.size)
        assertEquals(-1400, HeadTrackingPacketParser.parse(frames[0], state, 3)!!.horizontal)
        assertEquals(-900, HeadTrackingPacketParser.parse(frames[1], state, 3)!!.vertical)
    }

    private inner class Fixture {
        var starts = 0; var stops = 0; var successfulStart = true; var successfulStop = true
        val samples = mutableListOf<HeadTrackingSample>()
        val controller = HeadTrackingController({ starts++; successfulStart }, { stops++; successfulStop })
            .also { it.listener = { sample -> samples += sample } }
        var current = controller.observe(state, 3)
        fun receive() = controller.receive(packet(), current, 100)
    }

    private inner class Replay {
        val fixture = Fixture()
        val detector = HeadGestureDetector()
        val gestures = mutableListOf<HeadGesture>()
        var deliveryDelay = 0L

        init {
            fixture.controller.listener = { sample ->
                fixture.samples += sample
                detector.accept(sample, sample.timestampMs + deliveryDelay)?.let { gestures += it }
            }
            assertTrue(fixture.controller.start(fixture.current))
        }

        fun send(at: Long, horizontal: Int = 0, vertical: Int = 0) =
            fixture.controller.receive(packet(horizontal, vertical), fixture.current, at)

        fun wave(start: Long, indices: IntRange, vertical: Boolean = true) {
            for (i in indices) {
                val value = (sin(i * PI / 6) * 1800).toInt()
                if (vertical) send(start + i * 50, vertical = value)
                else send(start + i * 50, horizontal = value)
            }
        }

        fun calibration(at: Long) {
            val samplesBefore = fixture.samples.size
            val gesturesBefore = gestures.size
            send(at, vertical = -6001)
            assertEquals(samplesBefore, fixture.samples.size)
            assertEquals(gesturesBefore, gestures.size)
        }
    }

    @Test fun calibrationPacketBreaksQuietTimeBeforeAnotherGesture() {
        val r = Replay()
        r.wave(1000, 0..99)
        assertEquals(listOf(HeadGesture.NOD), r.gestures)
        r.send(6000)
        r.send(6050)
        r.calibration(6100)
        r.send(6150)
        r.send(6200)
        r.wave(6250, 0..47, vertical = false)
        assertEquals(listOf(HeadGesture.NOD), r.gestures)

        for (at in 8650L..8850L step 50) r.send(at)
        r.wave(8850, 1..47, vertical = false)
        assertEquals(listOf(HeadGesture.NOD, HeadGesture.SHAKE), r.gestures)
    }

    @Test fun calibrationPacketPreventsJoiningPartialGestures() {
        val r = Replay()
        r.wave(1000, 0..9)
        assertTrue(r.gestures.isEmpty())
        r.calibration(1475)
        r.wave(1000, 10..18)
        assertEquals(emptyList<HeadGesture>(), r.gestures)

        r.wave(2400, 0..47)
        assertEquals(listOf(HeadGesture.NOD), r.gestures)
    }

    @Test fun discardedCallbacksDoNotConsumeTheCalibrationBoundary() {
        val r = Replay()
        r.wave(1000, 0..99)
        r.send(6000)
        // The clock is in milliseconds; distinct packets can share a timestamp.
        r.calibration(6000)
        r.send(6000) // duplicate
        r.deliveryDelay = 301
        r.send(6050) // expired when delivered
        r.deliveryDelay = 0
        r.send(6200)
        r.wave(6250, 0..47, vertical = false)
        assertEquals(listOf(HeadGesture.NOD), r.gestures)
    }

    @Test fun stoppedStreamsDoNotCarryCalibrationIntoTheNextStart() {
        for (newSession in listOf(false, true)) {
            val r = Replay()
            val f = r.fixture
            r.calibration(1000)
            f.controller.stop(f.current.address, f.current.sessionId)
            r.send(1050)
            assertTrue(f.samples.isEmpty())
            if (newSession) f.current = f.controller.observe(state.copy(sessionId = 8), 3)
            assertTrue(f.controller.start(f.current))
            r.wave(1100, 0..47)
            assertTrue(f.samples.all { it.lastCalibrationAtMs == null })
            assertEquals(listOf(HeadGesture.NOD), r.gestures)
        }
    }

    @Test fun onlyReadySupportedWornSessionsWithoutKnownPeerAudioCanStart() {
        for (unready in listOf(state.copy(ready = false), state.copy(support = false),
            state.copy(worn = false), state.copy(peerBusy = true), state.copy(address = ""))) {
            val f = Fixture()
            assertFalse(f.controller.start(unready)); assertEquals(0, f.starts)
        }
        val f = Fixture()
        assertTrue(f.controller.start(f.current)) // Local audio need not be playing for a ringing call.
        assertTrue(f.controller.start(f.current)); assertEquals(1, f.starts)
    }

    @Test fun failedStartAndStoppedOrDisconnectedStreamsCannotEmitSamples() {
        val f = Fixture()
        f.receive(); assertTrue(f.samples.isEmpty())
        f.successfulStart = false
        assertFalse(f.controller.start(f.current)); f.receive(); assertTrue(f.samples.isEmpty())
        f.successfulStart = true; assertTrue(f.controller.start(f.current)); f.receive()
        assertEquals(1, f.samples.size)
        f.successfulStop = false
        f.controller.stop(state.address, state.sessionId); f.receive()
        assertEquals(1, f.samples.size); assertEquals(1, f.stops)
        assertTrue(f.controller.start(f.current))
        f.current = f.controller.observe(state.copy(ready = false, sessionId = 8), 0)
        f.receive(); assertEquals(1, f.samples.size); assertEquals(2, f.stops)
    }

    @Test fun removingEitherBudRevokesEvenWhenTheOtherIsStillWorn() {
        val f = Fixture(); assertTrue(f.controller.start(f.current))
        val original = f.current
        f.current = f.controller.observe(state, 1)
        assertTrue(f.current.worn)
        assertTrue(f.current.wearGeneration > original.wearGeneration)
        assertEquals(1, f.stops); f.receive(); assertTrue(f.samples.isEmpty())
        // Adding the second bud cannot resurrect the old interaction.
        f.current = f.controller.observe(state, 3)
        f.receive(); assertTrue(f.samples.isEmpty())
    }

    @Test fun staleStopCannotCancelANewerPhysicalSessionAndPeerAudioRevokesTracking() {
        val f = Fixture(); assertTrue(f.controller.start(f.current))
        f.current = f.controller.observe(state.copy(sessionId = 8), 3)
        assertTrue(f.controller.start(f.current))
        f.controller.stop(state.address, 7); f.receive(); assertEquals(1, f.samples.size)
        assertEquals(8L, f.samples.single().sessionId)
        f.current = f.controller.observe(state.copy(sessionId = 8, peerBusy = true), 3)
        f.receive(); assertEquals(1, f.samples.size); assertEquals(2, f.stops)
    }

    @Test fun listenerRemovalCancelsTheStreamAndMalformedPacketsAreNotForwarded() {
        val f = Fixture(); assertTrue(f.controller.start(f.current))
        f.controller.receive(packet().copyOf(54), f.current, 100)
        assertTrue(f.samples.isEmpty())
        f.controller.listener = null; f.receive()
        assertTrue(f.samples.isEmpty()); assertEquals(1, f.stops)
    }
}
