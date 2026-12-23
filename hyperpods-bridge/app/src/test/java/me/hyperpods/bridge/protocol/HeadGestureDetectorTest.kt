package me.hyperpods.bridge.protocol

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

/** Synthetic replay fixtures; real walking/head-motion recordings remain physical acceptance. */
class HeadGestureDetectorTest {
    private val address = "AA:BB:CC:DD:EE:FF"
    private fun wave(vertical: Boolean, amplitude: Int = 1800, count: Int = 48,
        start: Long = 1000, session: Long = 1, bothAxes: Boolean = false): List<HeadTrackingSample> =
        (0 until count).map { index ->
            val value = (sin(index * 50.0 / 600 * 2 * PI) * amplitude).toInt()
            HeadTrackingSample(address, session, start + index * 50,
                if (!vertical || bothAxes) value else 0, if (vertical || bothAxes) value else 0)
        }

    private fun replay(detector: HeadGestureDetector, samples: List<HeadTrackingSample>) =
        samples.mapNotNull { detector.accept(it, it.timestampMs) }

    @Test fun deliberateVerticalAndHorizontalMotionHaveDistinctResults() {
        assertEquals(listOf(HeadGesture.NOD), replay(HeadGestureDetector(), wave(true)))
        assertEquals(listOf(HeadGesture.SHAKE), replay(HeadGestureDetector(), wave(false)))
    }

    @Test fun stillnessLowAmplitudeWalkingAndDiagonalMotionDoNotConfirm() {
        assertTrue(replay(HeadGestureDetector(), wave(true, amplitude = 0)).isEmpty())
        assertTrue(replay(HeadGestureDetector(), wave(true, amplitude = 180)).isEmpty())
        assertTrue(replay(HeadGestureDetector(), wave(true, bothAxes = true)).isEmpty())
        val isolatedBump = wave(true, amplitude = 0).mapIndexed { i, sample ->
            sample.copy(vertical = if (i == 15) 2000 else 0)
        }
        assertTrue(replay(HeadGestureDetector(), isolatedBump).isEmpty())
    }

    @Test fun continuedMotionCannotProduceASecondConfirmationWithoutQuietRearming() {
        val detector = HeadGestureDetector()
        assertEquals(listOf(HeadGesture.NOD), replay(detector, wave(true, count = 100)))
        assertTrue(replay(detector, wave(true, amplitude = 0, count = 25, start = 6000)).isEmpty())
        assertEquals(listOf(HeadGesture.SHAKE), replay(detector, wave(false, start = 7300)))
    }

    @Test fun repeatedTimestampsAndOldOrFutureSamplesDoNotBuildMotionHistory() {
        val samples = wave(true)
        val old = HeadGestureDetector()
        for (sample in samples) assertNull(old.accept(sample, sample.timestampMs + 301))
        val future = HeadGestureDetector()
        for (sample in samples) assertNull(future.accept(sample, sample.timestampMs - 1))
        val duplicate = HeadGestureDetector()
        assertTrue(samples.mapNotNull { duplicate.accept(it.copy(timestampMs = 1000), 1000) }.isEmpty())
    }

    @Test fun resetReconnectRemovalAndLongDataGapsNeverJoinPartialGestures() {
        val samples = wave(true, count = 20)
        for (change in 0..3) {
            val detector = HeadGestureDetector()
            assertTrue(replay(detector, samples.take(13)).isEmpty())
            val tail = when (change) {
                0 -> { detector.reset(); samples.drop(13) }
                1 -> samples.drop(13).map { it.copy(sessionId = 2) }
                2 -> samples.drop(13).map { it.copy(wearGeneration = 1) }
                else -> samples.drop(13).map { it.copy(timestampMs = it.timestampMs + 1000) }
            }
            assertTrue("partial motion crossed boundary $change", replay(detector, tail).isEmpty())
        }
    }

    @Test fun calibrationAndIntegerOverflowValuesCannotCompletePartialMotion() {
        val detector = HeadGestureDetector(); val samples = wave(true, count = 20)
        assertTrue(replay(detector, samples.take(13)).isEmpty())
        assertNull(detector.accept(HeadTrackingSample(address, 1, 1625, Int.MIN_VALUE, 0), 1625))
        assertTrue(replay(detector, samples.drop(13)).isEmpty())
    }
}
