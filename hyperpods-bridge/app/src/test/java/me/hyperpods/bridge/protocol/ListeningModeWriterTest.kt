package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.NoiseMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ListeningModeWriter 的行为回归(普通 JUnit,无 Robolectric):**一次用户意图 = 一次 0x0D 写入**。
 *
 * 冻结的行为边界(2026-10-11):
 *  - 4 个模式各只对应一包,wire = mode + 1;
 *  - 非法值 → -3、断连 → -1、Off 但未允许 → -5:三者都在**零写**的前提下返回;
 *  - 写入返回 false 或抛异常 → -4,并且**释放** pending(不留下一个像"还在等回报"的窗口);
 *  - 成功只有一次 write + markSent;socket write 不是设备回读,没有真回报就不能 confirmed;
 *  - ACK 回报不会带来第二包,之后的 peer 主动切换同样不反写,也不 bump generation。
 */
class ListeningModeWriterTest {

    private val allModes = listOf(
        NoiseMode.OFF,
        NoiseMode.NOISE_CANCELLATION,
        NoiseMode.TRANSPARENCY,
        NoiseMode.ADAPTIVE
    )

    /** 记录每次 write 调用,并可让它失败或抛异常。 */
    private class WriteLog {
        val raw = mutableListOf<Int>()
        var refuse = false
        var boom = false
        var whileWriting: ((Int) -> Unit)? = null
    }

    private fun writer(state: NoiseModeStateMachine, log: WriteLog) =
        ListeningModeWriter(state) { raw ->
            log.raw += raw
            log.whileWriting?.invoke(raw)
            if (log.boom) throw IllegalStateException("socket gone")
            !log.refuse
        }

    @Test
    fun `every mode writes its wire value exactly once`() {
        for (mode in allModes) {
            val state = NoiseModeStateMachine()
            val log = WriteLog()

            val result = writer(state, log)
                .request(mode, connected = true, allowOff = true, nowMs = 7)

            assertEquals("mode $mode must succeed", AirPodsResult.OK, result)
            assertEquals("mode $mode must write exactly one packet", listOf(mode + 1), log.raw)
            assertEquals(mode, state.desiredMode)
            assertEquals("one request, one generation", 1L, state.generation)
            assertEquals("markSent records the write instant", 7L, state.pending?.sentAt)
        }
    }

    @Test
    fun `a socket write is not a device readback`() {
        val state = NoiseModeStateMachine()
        val log = WriteLog()

        writer(state, log).request(NoiseMode.OFF, true, true, 0)

        assertEquals(-1, state.confirmedMode)
        assertEquals(-1, state.displayMode())
        assertNotNull(state.pending)
    }

    @Test
    fun `off is refused while allow-off is false and nothing is written`() {
        val state = NoiseModeStateMachine()
        val log = WriteLog()

        val result = writer(state, log).request(NoiseMode.OFF, true, allowOff = false, nowMs = 0)

        assertEquals(AirPodsResult.ERR_UNSUPPORTED, result)
        assertTrue(log.raw.isEmpty())
        assertEquals("a refusal must not create a request", 0L, state.generation)
        assertNull(state.pending)
    }

    @Test
    fun `off stays selectable while its permission is unread`() {
        val state = NoiseModeStateMachine()
        val log = WriteLog()

        val result = writer(state, log).request(NoiseMode.OFF, connected = true, allowOff = null, nowMs = 0)

        assertEquals(AirPodsResult.OK, result)
        assertEquals(listOf(NoiseMode.OFF + 1), log.raw)
        assertEquals(1L, state.generation)
        assertNotNull(state.pending)
    }

    @Test
    fun `disconnected refuses every mode without writing`() {
        for (mode in allModes) {
            val state = NoiseModeStateMachine()
            val log = WriteLog()

            val result = writer(state, log).request(mode, connected = false, allowOff = true, nowMs = 0)

            assertEquals("mode $mode", AirPodsResult.ERR_NOT_CONNECTED, result)
            assertTrue(log.raw.isEmpty())
            assertEquals(0L, state.generation)
            assertNull(state.pending)
        }
    }

    @Test
    fun `allow-off only gates Off and never locks the rest of the mode row`() {
        for (mode in listOf(NoiseMode.NOISE_CANCELLATION, NoiseMode.TRANSPARENCY, NoiseMode.ADAPTIVE)) {
            val state = NoiseModeStateMachine()
            val log = WriteLog()

            val result = writer(state, log).request(mode, connected = true, allowOff = false, nowMs = 0)

            assertEquals("mode $mode must stay selectable", AirPodsResult.OK, result)
            assertEquals(listOf(mode + 1), log.raw)
            assertEquals(mode, state.desiredMode)
        }
    }
    @Test
    fun `disconnected outranks the allow-off check`() {
        val state = NoiseModeStateMachine()
        val log = WriteLog()

        // 断连 + Off + 未允许:先判连接,返回 -1 而不是 -5。
        val result = writer(state, log).request(NoiseMode.OFF, connected = false, allowOff = false, nowMs = 0)

        assertEquals(AirPodsResult.ERR_NOT_CONNECTED, result)
        assertTrue(log.raw.isEmpty())
    }

    @Test
    fun `invalid modes are rejected before any state change`() {
        for (bad in listOf(-1, -100, 4, 99)) {
            val state = NoiseModeStateMachine()
            val log = WriteLog()

            val result = writer(state, log).request(bad, connected = true, allowOff = true, nowMs = 0)

            assertEquals("mode $bad", AirPodsResult.ERR_INVALID_ARG, result)
            assertTrue(log.raw.isEmpty())
            assertEquals("a rejection must not create a request", 0L, state.generation)
            assertNull(state.pending)
        }
    }

    @Test
    fun `a refused write releases the pending request`() {
        val state = NoiseModeStateMachine()
        val log = WriteLog().apply { refuse = true }

        val result = writer(state, log).request(NoiseMode.NOISE_CANCELLATION, true, true, 0)

        assertEquals(AirPodsResult.ERR_PROTOCOL, result)
        assertEquals("the attempt is visible", listOf(NoiseMode.NOISE_CANCELLATION + 1), log.raw)
        assertNull("a refused write must not stay pending", state.pending)
        assertEquals(-1, state.confirmedMode)
    }

    @Test
    fun `a throwing write is treated as a refusal`() {
        val state = NoiseModeStateMachine()
        val log = WriteLog().apply { boom = true }

        val result = writer(state, log).request(NoiseMode.ADAPTIVE, true, true, 0)

        assertEquals(AirPodsResult.ERR_PROTOCOL, result)
        assertEquals(1, log.raw.size)
        assertNull(state.pending)
        assertEquals(-1, state.confirmedMode)
    }

    @Test
    fun `an ack that lands inside the write still writes only once`() {
        val state = NoiseModeStateMachine()
        val log = WriteLog().apply { whileWriting = { state.onReport(NoiseMode.OFF, 3) } }

        val result = writer(state, log).request(NoiseMode.OFF, true, true, 3)

        assertEquals(AirPodsResult.OK, result)
        assertEquals("the ack must not cause a second packet", 1, log.raw.size)
        assertEquals(NoiseMode.OFF, state.confirmedMode)
        assertNull(state.pending)
    }

    @Test
    fun `a later peer switch is adopted but never written back`() {
        val state = NoiseModeStateMachine()
        val log = WriteLog()
        val target = writer(state, log)

        target.request(NoiseMode.OFF, true, true, 0)
        state.onReport(NoiseMode.OFF, 10) // 我们的请求被确认

        assertEquals(1, log.raw.size)
        assertEquals(1L, state.generation)

        // 对端/耳柄随后主动切到 自适应:采纳,但不产生任何写入。
        val report = state.onReport(NoiseMode.ADAPTIVE, 20)

        assertEquals(NoiseModeStateMachine.Report.ADOPTED, report)
        assertEquals("reports never reach the writer, so nothing is re-sent", 1, log.raw.size)
        assertEquals("a report never bumps the generation", 1L, state.generation)
    }

    @Test
    fun `a peer switch while our request is pending does not write either`() {
        val state = NoiseModeStateMachine()
        val log = WriteLog()

        writer(state, log).request(NoiseMode.OFF, true, true, 0)
        val report = state.onReport(NoiseMode.TRANSPARENCY, 10)

        assertEquals(NoiseModeStateMachine.Report.STALE, report)
        assertEquals(1, log.raw.size)
        assertEquals(1L, state.generation)
        assertNotNull("a stale report must not release our request", state.pending)
    }
}
