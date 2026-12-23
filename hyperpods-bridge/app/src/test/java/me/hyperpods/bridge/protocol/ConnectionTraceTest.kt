package me.hyperpods.bridge.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionTraceTest {
    @Test fun boundedHistoryKeepsTimingAndSessionWithoutExposingMutableStorage() {
        val trace = ConnectionTrace()
        repeat(50) { trace.record(1_000L + it, 100L + it, 3L, 7L, "event=$it") }
        val saved = trace.snapshot()
        assertEquals(48, saved.size)
        assertTrue(saved.first().contains("wall=1002 uptime=102 loop=3 session=7 event=2"))
        trace.record(1_050L, 150L, 4L, 8L, "control_ready")
        assertTrue(saved.last().endsWith("event=49"))
        assertTrue(trace.snapshot().last().endsWith("control_ready"))
    }
}
