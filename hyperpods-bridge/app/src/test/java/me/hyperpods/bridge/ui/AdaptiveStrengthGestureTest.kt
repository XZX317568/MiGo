package me.hyperpods.bridge.ui

import org.junit.Assert.*
import org.junit.Test

class AdaptiveStrengthGestureTest {
    private val session = 1L to "device"
    private fun ready() = AdaptiveStrengthGesture().apply { sync(50, true, session); begin(session) }

    @Test fun releaseReturnsOneValueAndCannotRepeat() {
        val gesture = ready()
        gesture.move(70)
        assertEquals(70, gesture.release(true, session))
        assertNull(gesture.release(true, session))
    }

    @Test fun refreshDoesNotOverrideFinger() {
        val gesture = ready()
        gesture.move(70)
        gesture.sync(15, true, session)
        assertEquals(70, gesture.progress)
        assertEquals(70, gesture.release(true, session))
    }

    @Test fun reconnectionCancelsGestureEvenForSameAddress() {
        val gesture = ready()
        gesture.move(70)
        gesture.sync(15, true, 2L to "device")
        assertEquals(15, gesture.progress)
        assertNull(gesture.release(true, 2L to "device"))
    }

    @Test fun changingDeviceRejectsReleaseWithoutRefresh() {
        val gesture = ready()
        gesture.move(70)
        assertNull(gesture.release(true, 1L to "other-device"))
    }

    @Test fun reconnectionRejectsReleaseBeforeTheNextRefresh() {
        val gesture = ready()
        gesture.move(70)
        assertNull(gesture.release(true, 2L to "device"))
        assertFalse(gesture.dragging)
    }

    @Test fun cancelNeverSubmitsAndRestoresReportedValue() {
        val gesture = ready()
        gesture.move(70)
        gesture.cancel()
        assertNull(gesture.release(true, session))
        gesture.sync(50, true, session)
        assertEquals(50, gesture.progress)
    }

    @Test fun hidingOrDisconnectingCancelsGesture() {
        val gesture = ready()
        gesture.move(70)
        gesture.sync(50, false, session)
        assertFalse(gesture.dragging)
        assertNull(gesture.release(true, session))
    }

    @Test fun inactiveReleaseIsRejected() {
        val gesture = ready()
        gesture.move(70)
        assertNull(gesture.release(false, session))
    }

    @Test fun tapOrReturningToInitialValueDoesNotWrite() {
        val gesture = ready()
        assertNull(gesture.release(true, session))
        gesture.begin(session)
        gesture.move(80)
        gesture.move(50)
        assertNull(gesture.release(true, session))
    }

    @Test fun valuesClampToProtocolRange() {
        val gesture = ready()
        gesture.move(200)
        assertEquals(100, gesture.release(true, session))
        gesture.begin(session)
        gesture.move(-200)
        assertEquals(0, gesture.release(true, session))
    }

    @Test fun draggingPastAnEndpointDoesNotResubmitThatEndpoint() {
        val gesture = AdaptiveStrengthGesture()
        gesture.sync(100, true, session)
        gesture.begin(session)
        gesture.move(150)
        assertNull(gesture.release(true, session))
        gesture.sync(0, true, session)
        gesture.begin(session)
        gesture.move(-50)
        assertNull(gesture.release(true, session))
    }

    @Test fun firstMovementSendsBeforeReleaseAndEqualSamplesDoNotRepeat() {
        val gesture = ready()
        gesture.move(60)
        assertEquals(60, gesture.sample(1000, true, session))
        assertTrue(gesture.dragging)
        assertNull(gesture.sample(1100, true, session))
        assertNull(gesture.release(true, session))
    }

    @Test fun busyDragKeepsOnlyTheLatestValueForTheNextSamplingDeadline() {
        val gesture = ready()
        gesture.move(55)
        assertEquals(55, gesture.sample(1000, true, session))
        for (value in 56..80) {
            gesture.move(value)
            assertNull(gesture.sample(1050, true, session))
        }
        // 采样间隔已从 100ms 放宽到 200ms（每次写入都会让服务端回一整套状态回调，
        // 太密会把设置页 UI 线程切成 100ms 一段）。这里跟着常量走，别再写死绝对值。
        assertEquals(AdaptiveStrengthGesture.SAMPLE_MS - 50, gesture.nextSampleDelay(1050))
        assertEquals(80, gesture.sample(1000 + AdaptiveStrengthGesture.SAMPLE_MS, true, session))
        assertNull(gesture.nextSampleDelay(1000 + AdaptiveStrengthGesture.SAMPLE_MS))
    }

    @Test fun releaseFlushesExactFinalValueWithoutWaitingForTheNextSample() {
        val gesture = ready()
        gesture.move(60)
        assertEquals(60, gesture.sample(1000, true, session))
        gesture.move(73)
        assertNull(gesture.sample(1020, true, session))
        assertEquals(73, gesture.release(true, session))
        assertNull(gesture.nextSampleDelay(1100))
        assertNull(gesture.sample(1100, true, session))
    }

    @Test fun returningToInitialStrengthAfterALiveWriteMustRestoreIt() {
        val gesture = ready()
        gesture.move(80)
        assertEquals(80, gesture.sample(1000, true, session))
        gesture.move(50)
        assertEquals(50, gesture.release(true, session))
    }

    @Test fun returningToTheLastSampleDropsUnsentIntermediateValues() {
        val gesture = ready()
        gesture.move(60)
        gesture.sample(1000, true, session)
        gesture.move(80)
        gesture.move(60)
        assertNull(gesture.nextSampleDelay(1050))
        assertNull(gesture.release(true, session))
    }

    @Test fun cancelDropsOnlyUnsentValuesAndDoesNotWriteACompensatingValue() {
        val gesture = ready()
        gesture.move(60)
        gesture.sample(1000, true, session)
        gesture.move(80)
        gesture.cancel()
        assertNull(gesture.nextSampleDelay(1100))
        assertNull(gesture.sample(1100, true, session))
        assertNull(gesture.release(true, session))
    }

    @Test fun delayedSampleRejectsAReplacedPhysicalSessionBeforeRefresh() {
        val gesture = ready()
        gesture.move(60)
        gesture.sample(1000, true, session)
        gesture.move(80)
        assertNull(gesture.sample(1100, true, 2L to "device"))
        assertFalse(gesture.dragging)
        assertNull(gesture.release(true, 2L to "device"))
    }

    @Test fun delayedSampleRejectsAHiddenOrDisconnectedControl() {
        val gesture = ready()
        gesture.move(60)
        gesture.sample(1000, true, session)
        gesture.move(80)
        assertNull(gesture.sample(1100, false, session))
        assertFalse(gesture.dragging)
    }

    @Test fun nextDragDoesNotInheritThePreviousSamplingDelay() {
        val gesture = ready()
        gesture.move(60)
        gesture.sample(1000, true, session)
        gesture.release(true, session)
        gesture.sync(60, true, session)
        gesture.begin(session)
        gesture.move(70)
        assertEquals(70, gesture.sample(1010, true, session))
    }
}
