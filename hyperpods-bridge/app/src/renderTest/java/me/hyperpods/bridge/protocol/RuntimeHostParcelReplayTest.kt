package me.hyperpods.bridge.protocol

import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.os.BadParcelableException
import android.os.Bundle
import android.os.Parcel
import android.os.ResultReceiver
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode

/**
 * Robolectric's stock shadow calls onReceiveResult on the transport wrapper itself.
 * Use the SDK implementation so a parcelled receiver actually follows its Binder back
 * to the original receiver. Parcel, CREATOR and the restrictive host loader stay real.
 */
@Implements(value = ResultReceiver::class, callThroughByDefault = true)
class FrameworkResultReceiverTransport

/** Real Android Intent/Bundle/Parcel boundary; this loader models an older injected module. */
internal object RuntimeHostParcelFixture {
    class OldHostLoader : ClassLoader(RuntimeHostBridge::class.java.classLoader) {
        val rejected = CopyOnWriteArrayList<String>()

        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            if (name.startsWith("me.hyperpods.bridge.")) {
                rejected += name
                throw ClassNotFoundException("Old host cannot load $name")
            }
            return super.loadClass(name, resolve)
        }
    }

    data class Delivered(val intent: Intent, val loader: OldHostLoader)

    fun deliver(source: Intent): Delivered {
        val loader = OldHostLoader()
        val parcel = Parcel.obtain()
        return try {
            source.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            val intent = Intent.CREATOR.createFromParcel(parcel)
            intent.setExtrasClassLoader(loader)
            Delivered(intent, loader)
        } finally {
            parcel.recycle()
        }
    }

    @Suppress("DEPRECATION")
    fun reply(delivered: Delivered): ResultReceiver =
        delivered.intent.getParcelableExtra<ResultReceiver>("reply")
            ?: throw AssertionError("Runtime broadcast has no reply")

    fun evidence(vendor: Boolean, watch: String? = null, sequence: Long = 1) = Bundle().apply {
        putBoolean("vendor_ready", vendor)
        putBoolean("route_ready", vendor)
        putString("local_address", if (vendor) "12:34:56:78:90:AB" else "")
        watch?.let { putString("watch", it); putLong("sequence", sequence) }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE,
    shadows = [FrameworkResultReceiverTransport::class])
@LooperMode(LooperMode.Mode.PAUSED)
class RuntimeHostParcelReplayTest {
    private class Boundary : ContextWrapper(RuntimeEnvironment.getApplication()) {
        val broadcasts = CopyOnWriteArrayList<Intent>()
        val queryEntered = CountDownLatch(1)
        val releaseQuery = CountDownLatch(1)
        var blockQuery = false

        override fun checkSelfPermission(permission: String): Int = PackageManager.PERMISSION_GRANTED

        override fun sendBroadcast(intent: Intent) {
            broadcasts += intent
            if (blockQuery && intent.getStringExtra("command") == null && broadcasts.size == 1) {
                queryEntered.countDown()
                check(releaseQuery.await(5, TimeUnit.SECONDS)) { "query broadcast was not released" }
            }
        }
    }

    @Test fun theBoundaryReallyRejectsAnAppParcelableClass() {
        val oldStyleReceiver = object : ResultReceiver(null) {}
        val delivered = RuntimeHostParcelFixture.deliver(Intent(RuntimeHostBridge.ACTION)
            .putExtra("reply", oldStyleReceiver))
        assertThrows(BadParcelableException::class.java) { RuntimeHostParcelFixture.reply(delivered) }
        assertTrue("negative control must reach the incompatible classloader",
            delivered.loader.rejected.contains(oldStyleReceiver.javaClass.name))
    }

    @Test fun watchSubscribeAndUnsubscribeSurviveAnOldHostAndKeepTheCallback() {
        val boundary = Boundary()
        val callbacks = CopyOnWriteArrayList<Pair<Long, RuntimeHostEvidence>>()
        val watch = RuntimeHostBridge.Watch(boundary) { _, sequence, evidence ->
            callbacks += sequence to evidence
        }
        try {
            watch.request()
            assertEquals(2, boundary.broadcasts.size)
            val subscriptions = boundary.broadcasts.map(RuntimeHostParcelFixture::deliver)
            assertEquals(setOf("com.android.bluetooth", "com.google.android.bluetooth"),
                subscriptions.map { it.intent.`package` }.toSet())
            val token = subscriptions.first().intent.getStringExtra("watch")!!
            subscriptions.forEach {
                assertEquals("subscribe", it.intent.getStringExtra("command"))
                assertEquals(token, it.intent.getStringExtra("watch"))
                assertEquals(ResultReceiver::class.java, RuntimeHostParcelFixture.reply(it).javaClass)
                assertTrue(it.loader.rejected.isEmpty())
            }
            val callback = RuntimeHostParcelFixture.reply(subscriptions.first())
            callback.send(RuntimeHostBridge.SCHEMA,
                RuntimeHostParcelFixture.evidence(true, "another-watch", 1))
            assertTrue("a foreign token must not invoke the callback", callbacks.isEmpty())
            callback.send(RuntimeHostBridge.SCHEMA, RuntimeHostParcelFixture.evidence(true, token, 8))
            assertEquals(1, callbacks.size)
            assertEquals(8L, callbacks.single().first)
            assertEquals(true, callbacks.single().second.vendorIdReady)
            assertEquals("12:34:56:78:90:AB", callbacks.single().second.localAddress)

            watch.close()
            assertEquals(4, boundary.broadcasts.size)
            boundary.broadcasts.drop(2).map(RuntimeHostParcelFixture::deliver).forEach {
                assertEquals("unsubscribe", it.intent.getStringExtra("command"))
                assertEquals(token, it.intent.getStringExtra("watch"))
                assertEquals(ResultReceiver::class.java, RuntimeHostParcelFixture.reply(it).javaClass)
                assertTrue(it.loader.rejected.isEmpty())
            }
            callback.send(RuntimeHostBridge.SCHEMA, RuntimeHostParcelFixture.evidence(false, token, 9))
            watch.request()
            watch.close()
            assertEquals("closed watch must ignore the still-live Binder callback", 1, callbacks.size)
            assertEquals("closed watch cannot resubscribe or unsubscribe twice", 4, boundary.broadcasts.size)
        } finally {
            watch.close()
        }
    }

    @Test fun querySurvivesAnOldHostAndOnlyAcceptsItsFirstValidReply() {
        val boundary = Boundary().apply { blockQuery = true }
        val result = AtomicReference<RuntimeHostEvidence?>()
        val failure = AtomicReference<Throwable?>()
        val worker = Thread({
            try { result.set(RuntimeHostBridge.query(boundary)) }
            catch (error: Throwable) { failure.set(error) }
        }, "runtime-parcel-query")
        worker.start()
        try {
            assertTrue(boundary.queryEntered.await(2, TimeUnit.SECONDS))
            val delivered = RuntimeHostParcelFixture.deliver(boundary.broadcasts.single())
            val reply = RuntimeHostParcelFixture.reply(delivered)
            assertEquals(ResultReceiver::class.java, reply.javaClass)
            assertFalse(delivered.intent.hasExtra("command"))
            assertTrue(delivered.loader.rejected.isEmpty())
            reply.send(-1, RuntimeHostParcelFixture.evidence(false))
            reply.send(RuntimeHostBridge.SCHEMA, RuntimeHostParcelFixture.evidence(true))
            reply.send(RuntimeHostBridge.SCHEMA, RuntimeHostParcelFixture.evidence(false))
        } finally {
            boundary.releaseQuery.countDown()
            worker.join(2_000)
        }
        assertFalse("query worker did not finish", worker.isAlive)
        failure.get()?.let { throw AssertionError("production query failed", it) }
        assertEquals(true, result.get()?.vendorIdReady)
        assertEquals(true, result.get()?.preciseRoutingReady)
        assertEquals(2, boundary.broadcasts.size)
        boundary.broadcasts.map(RuntimeHostParcelFixture::deliver).forEach {
            assertEquals(ResultReceiver::class.java, RuntimeHostParcelFixture.reply(it).javaClass)
            assertTrue(it.loader.rejected.isEmpty())
        }
    }
}
