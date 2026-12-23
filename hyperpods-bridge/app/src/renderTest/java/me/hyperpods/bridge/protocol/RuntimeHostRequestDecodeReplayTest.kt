package me.hyperpods.bridge.protocol

import android.content.Intent
import android.os.Bundle
import android.os.ResultReceiver
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Exercises the same fail-closed decoder called by the authenticated Bluetooth receiver. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class RuntimeHostRequestDecodeReplayTest {
    private fun query(): Intent = Intent(RuntimeHostBridge.ACTION)
        .putExtra("reply", ResultReceiver(null))

    private fun subscription(command: String = "subscribe") = query()
        .putExtra("command", command).putExtra("watch", "watch-token").putExtra("sent_nanos", 123L)

    private fun decode(intent: Intent) = RuntimeHostBridge.readRequest(
        RuntimeHostParcelFixture.deliver(intent).intent)

    @Test fun legacyQueryAndWatchCommandsKeepTheirWireValues() {
        val query = decode(query())!!
        assertEquals(ResultReceiver::class.java, query.reply.javaClass)
        assertNull(query.command)
        assertEquals("", query.watch)
        assertEquals(-1L, query.sentNanos)
        listOf("subscribe", "unsubscribe").forEach { command ->
            val request = decode(subscription(command))!!
            assertEquals(ResultReceiver::class.java, request.reply.javaClass)
            assertEquals(command, request.command)
            assertEquals("watch-token", request.watch)
            assertEquals(123L, request.sentNanos)
        }
    }

    @Test fun aClassMissingFromAnOldHostIsRejectedWithoutEscapingTheDecoder() {
        val received = AtomicInteger()
        val incompatible = object : ResultReceiver(null) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                received.incrementAndGet()
            }
        }
        val delivered = RuntimeHostParcelFixture.deliver(Intent(RuntimeHostBridge.ACTION)
            .putExtra("reply", incompatible))
        assertNull(RuntimeHostBridge.readRequest(delivered.intent))
        assertTrue("decoder must encounter the actual classloader failure",
            delivered.loader.rejected.contains(incompatible.javaClass.name))
        assertEquals(0, received.get())
    }

    @Test fun malformedRepliesAreRejected() {
        listOf(
            Intent(RuntimeHostBridge.ACTION),
            Intent(RuntimeHostBridge.ACTION).putExtra("reply", "not-a-receiver"),
            Intent(RuntimeHostBridge.ACTION).putExtra("reply", Bundle()),
        ).forEach { assertNull(decode(it)) }
    }

    @Test fun aMalformedOrUnknownWatchCommandCannotBecomeALegacyQuery() {
        listOf(
            query().putExtra("command", 1),
            query().putExtra("command", null as String?),
            query().putExtra("command", "unknown-command"),
            query().putExtra("command", "subscribe"),
            query().putExtra("command", "subscribe").putExtra("watch", "watch-token"),
            subscription().putExtra("watch", 12),
            subscription().putExtra("sent_nanos", "123"),
            subscription().putExtra("sent_nanos", 123),
        ).forEach { assertNull(decode(it)) }
    }
}
