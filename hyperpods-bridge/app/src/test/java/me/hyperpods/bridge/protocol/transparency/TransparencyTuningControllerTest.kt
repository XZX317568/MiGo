package me.hyperpods.bridge.protocol.transparency

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class TransparencyTuningControllerTest {
    @Test fun defaultOffAndUnavailableDoNotOpenTransport() {
        val auth = TestAuthority().apply { key = null }
        val created = AtomicInteger()
        TransparencyTuningController(auth, { created.incrementAndGet(); TestChannel() }).use {
            assertEquals(TransparencyPhase.OFF, it.state.phase)
            assertFalse(it.edit(TransparencyEdit.Enabled(true)))
            await(it, TransparencyPhase.UNAVAILABLE) { assertTrue(it.read()) }
            assertEquals(0, created.get())
        }
    }

    @Test fun editsReadFreshStateAndPreserveExternalChangesBeforeWriting() {
        val auth = TestAuthority()
        var body = TransparencySettingsTest.fixture()
        val channel = TestChannel().apply { onSend = { packet ->
            when (packet[0].toInt()) {
                0x0A -> incoming.offer(byteArrayOf(0x0B) + body)
                0x12 -> { body = packet.copyOfRange(3, packet.size); incoming.offer(byteArrayOf(0x13)) }
            }
        } }
        TransparencyTuningController(auth, { channel }).use { controller ->
            await(controller, TransparencyPhase.READY) { controller.read() }
            // Simulate an iPad edit after this page's first read.
            body = TransparencySettings.decode(body).edited(TransparencyEdit.NoiseReduction(TransparencyEar.RIGHT, .9f)).bytes()
            await(controller, TransparencyPhase.CONFIRMED) { controller.edit(TransparencyEdit.Tone(TransparencyEar.LEFT, .5f)) }
            assertEquals(listOf(0x0A, 0x0A, 0x12, 0x0A), channel.packets.map { it[0].toInt() })
            assertEquals(.9f, controller.state.settings!!.noiseReduction(TransparencyEar.RIGHT), 0f)
        }
    }

    @Test fun acceptedWriteWithoutReadbackIsNotConfirmedOrDisplayedAsActual() {
        val auth = TestAuthority()
        var reads = 0
        val channel = TestChannel().apply { onSend = { packet ->
            if (packet[0].toInt() == 0x12) incoming.offer(byteArrayOf(0x13))
            else if (++reads == 3) close()
            else incoming.offer(byteArrayOf(0x0B) + TransparencySettingsTest.fixture())
        } }
        TransparencyTuningController(auth, { channel }).use { controller ->
            await(controller, TransparencyPhase.READY) { controller.read() }
            await(controller, TransparencyPhase.ACCEPTED_UNCONFIRMED) { controller.edit(TransparencyEdit.Enabled(false)) }
            assertNull(controller.state.settings)
            assertFalse(controller.state.canEdit)
        }
    }

    @Test fun mismatchingReadbackShowsActualValue() {
        val auth = TestAuthority()
        val channel = TestChannel().apply { onSend = { packet -> incoming.offer(
            if (packet[0].toInt() == 0x12) byteArrayOf(0x13) else byteArrayOf(0x0B) + TransparencySettingsTest.fixture())
        } }
        TransparencyTuningController(auth, { channel }).use { controller ->
            await(controller, TransparencyPhase.READY) { controller.read() }
            await(controller, TransparencyPhase.NOT_APPLIED) { controller.edit(TransparencyEdit.Enabled(false)) }
            assertTrue(controller.state.settings!!.enabled)
        }
    }

    @Test fun invalidationClosesPendingReadAndPreventsOldResultReappearing() {
        val auth = TestAuthority()
        val sent = CountDownLatch(1)
        val channel = TestChannel().apply { onSend = { sent.countDown() } }
        TransparencyTuningController(auth, { channel }).use { controller ->
            controller.read()
            assertTrue(sent.await(1, TimeUnit.SECONDS))
            auth.key = TransparencySessionKey("AA:BB:CC:DD:EE:FF", 2)
            controller.invalidate()
            channel.incoming.offer(byteArrayOf(0x0B) + TransparencySettingsTest.fixture())
            assertEquals(TransparencyFailure.SESSION_CHANGED, controller.state.failure)
            assertNull(controller.state.settings)
            assertTrue(channel.closed)
            assertFalse(controller.edit(TransparencyEdit.Enabled(false)))
        }
    }

    private fun await(controller: TransparencyTuningController, phase: TransparencyPhase, action: () -> Unit) {
        val done = CountDownLatch(1)
        controller.observe { if (it.phase == phase) done.countDown() }
        action()
        assertTrue("Expected $phase, got ${controller.state}", done.await(2, TimeUnit.SECONDS))
    }
}
