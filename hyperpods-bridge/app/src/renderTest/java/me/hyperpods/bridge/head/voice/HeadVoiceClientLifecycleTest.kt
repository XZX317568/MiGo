package me.hyperpods.bridge.head.voice

import android.content.ComponentName
import android.content.ServiceConnection
import android.os.Handler
import android.os.Looper
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class HeadVoiceClientLifecycleTest {
    private val main = Handler(Looper.getMainLooper())

    @Test fun asynchronousInstallFailureRetiresAndNeverBinds() {
        var current = true
        val initialized = AtomicInteger()
        val bound = AtomicInteger()
        val cleaned = AtomicInteger()
        val released = AtomicInteger()
        val failed = AtomicInteger()
        val lifecycle = HeadVoiceClientLifecycle(main, { current },
            initialize = { initialized.incrementAndGet(); error("unsupported native contract") },
            bind = { bound.incrementAndGet() }, cleanup = { cleaned.incrementAndGet() },
            release = { released.incrementAndGet() }, onFailure = { failed.incrementAndGet() })
        Thread { lifecycle.install() }.apply { start(); join() }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, initialized.get())
        assertEquals(0, bound.get())
        assertEquals(1, cleaned.get())
        assertEquals(1, released.get())
        assertEquals(1, failed.get())
        assertFalse(lifecycle.active)
    }

    @Test fun retirementBeforePostedBindAndOldGenerationCannotTouchReplacement() {
        val slot = HeadVoiceInstallationSlot()
        val oldTicket = slot.acquire()!!
        var oldBinds = 0
        var oldCleanup = 0
        val old = HeadVoiceClientLifecycle(main, { slot.owns(oldTicket) },
            initialize = {}, bind = { oldBinds++ }, cleanup = { oldCleanup++ },
            release = { slot.release(oldTicket) }, onFailure = { fail(it.message) })
        old.install() // success posts the bind callback
        assertTrue(old.active)
        old.retire() // remove the pending bind before it can run
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, oldBinds)
        assertEquals(1, oldCleanup)

        val newTicket = slot.acquire()!!
        slot.release(oldTicket) // a late old release cannot clear the current generation
        assertTrue(slot.owns(newTicket))
        var newBinds = 0
        val fresh = HeadVoiceClientLifecycle(main, { slot.owns(newTicket) },
            initialize = {}, bind = { newBinds++ }, cleanup = {},
            release = { slot.release(newTicket) }, onFailure = { fail(it.message) })
        fresh.install(); shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, newBinds)
        assertTrue(fresh.active)
        var connectedByOldClient = false
        assertFalse(old.acceptConnection(connect = { connectedByOldClient = true; "old" },
            adopt = { _, _ -> fail("retired client adopted bridge") }, discard = {}))
        assertFalse(connectedByOldClient)
        var connectedByFreshClient = false
        assertTrue(fresh.acceptConnection(connect = { "new" },
            adopt = { value, _ -> assertEquals("new", value); connectedByFreshClient = true },
            discard = { fail("healthy bridge discarded") }))
        await { connectedByFreshClient }
        fresh.retire(); shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun blockedHandshakeBeforeRemoteRegistrationFailsClosedUntilItReturnsAndLateDiscardCannotTouchNewToken() {
        val slot = HeadVoiceInstallationSlot()
        val oldTicket = slot.acquire()!!
        val beforeRegistration = CountDownLatch(1)
        val releaseConnect = CountDownLatch(1)
        val discardEntered = CountDownLatch(1)
        val releaseDiscard = CountDownLatch(1)
        val discarded = CountDownLatch(1)
        val remoteToken = AtomicReference<String?>()
        var cleanups = 0
        var releases = 0
        val old = HeadVoiceClientLifecycle(main, { slot.owns(oldTicket) }, initialize = {}, bind = {},
            cleanup = { cleanups++; main.removeCallbacksAndMessages(null) },
            release = { releases++; slot.release(oldTicket) }, onFailure = { fail(it.message) })
        old.install()
        val freshTicket = AtomicReference<Any?>()
        var fresh: HeadVoiceClientLifecycle? = null
        var freshChannel: HeadVoiceClientLifecycle.RemoteConnection? = null
        try {
            assertTrue(old.acceptConnection(connect = {
                beforeRegistration.countDown()
                releaseConnect.await(5, TimeUnit.SECONDS)
                remoteToken.set("old") // The stall is before the remote registration, not after it.
                "old"
            }, adopt = { _, _ -> fail("retired old attempt adopted") }, discard = { value ->
                discardEntered.countDown()
                try {
                    releaseDiscard.await(5, TimeUnit.SECONDS)
                    remoteToken.compareAndSet(value, null)
                    error("late old disconnect failed")
                } finally { discarded.countDown() }
            }))
            assertTrue(beforeRegistration.await(1, TimeUnit.SECONDS))
            old.retire()
            assertEquals(1, cleanups)
            assertEquals(1, releases)
            assertFalse(old.active)
            freshTicket.set(slot.acquire()!!)
            var newConnects = 0
            val newClient = HeadVoiceClientLifecycle(main, { slot.owns(freshTicket.get()!!) }, initialize = {}, bind = {},
                cleanup = { freshChannel?.close { remoteToken.compareAndSet("new", null) } },
                release = { slot.release(freshTicket.get()!!) }, onFailure = { fail(it.message) })
            fresh = newClient
            newClient.install()
            assertFalse("single-flight cannot let B register before A", newClient.acceptConnection(
                connect = { newConnects++; remoteToken.set("new"); "new" },
                adopt = { _, _ -> fail("new handshake escaped single-flight") }, discard = {}))
            assertEquals(0, newConnects)
            assertNull(remoteToken.get())
            assertTrue("a rejected attempt must not retire its healthy local client", newClient.active)
            releaseConnect.countDown()
            await { discardEntered.count == 0L }
            assertTrue(newClient.acceptConnection(connect = { newConnects++; remoteToken.set("new"); "new" },
                adopt = { _, channel -> freshChannel = channel }, discard = { remoteToken.compareAndSet(it, null) }))
            await { freshChannel != null }
            releaseDiscard.countDown()
            assertTrue(discarded.await(1, TimeUnit.SECONDS))
            assertEquals("new", remoteToken.get())
            assertTrue(newClient.active)
            val delivered = CountDownLatch(1)
            assertTrue(freshChannel!!.event(1, true) { delivered.countDown() })
            assertTrue(delivered.await(1, TimeUnit.SECONDS))
        } finally {
            releaseConnect.countDown(); releaseDiscard.countDown()
            old.retire(); fresh?.retire()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun connectTimeoutRetiresAndReleasesImmediatelyWhileLateResultIsDiscardedOffMain() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val discarded = CountDownLatch(1)
        var cleanups = 0
        var releases = 0
        var failures = 0
        val lifecycle = HeadVoiceClientLifecycle(main, { true }, initialize = {}, bind = {},
            cleanup = { cleanups++ }, release = { releases++ }, onFailure = { failures++ })
        lifecycle.install()
        try {
            assertTrue(lifecycle.acceptConnection(connect = {
                assertNotSame(Looper.getMainLooper().thread, Thread.currentThread())
                entered.countDown(); release.await(5, TimeUnit.SECONDS); "late"
            }, adopt = { _, _ -> fail("timed out connect adopted") }, discard = {
                assertEquals("late", it)
                assertNotSame(Looper.getMainLooper().thread, Thread.currentThread())
                discarded.countDown()
            }))
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2_001))
            assertFalse(lifecycle.active)
            assertEquals(1, cleanups); assertEquals(1, releases); assertEquals(1, failures)
            release.countDown()
            await { discarded.count == 0L }
        } finally { release.countDown(); lifecycle.retire(); shadowOf(Looper.getMainLooper()).idle() }
    }

    @Test fun blockedReportsAndDisconnectNeverDelayLocalRetirementOrMainCallbacks() {
        val reportEntered = CountDownLatch(1)
        val disconnectEntered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var channel: HeadVoiceClientLifecycle.RemoteConnection? = null
        var cleanups = 0
        var releases = 0
        val lifecycle = HeadVoiceClientLifecycle(main, { true }, initialize = {}, bind = {}, cleanup = {
            cleanups++
            channel?.close { disconnectEntered.countDown(); release.await(5, TimeUnit.SECONDS) }
        }, release = { releases++ }, onFailure = { fail(it.message) })
        lifecycle.install()
        try {
            assertTrue(lifecycle.acceptConnection(connect = { "connection" },
                adopt = { _, work -> channel = work }, discard = {}))
            await { channel != null }
            assertTrue(channel!!.event(1, false) {
                reportEntered.countDown(); release.await(5, TimeUnit.SECONDS)
            })
            assertTrue(reportEntered.await(1, TimeUnit.SECONDS))
            var heartbeat = false
            main.post { heartbeat = true }
            lifecycle.retire()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(heartbeat)
            assertEquals(1, cleanups); assertEquals(1, releases)
            assertFalse(lifecycle.active)
            assertTrue(disconnectEntered.await(1, TimeUnit.SECONDS))
        } finally { release.countDown(); lifecycle.retire(); shadowOf(Looper.getMainLooper()).idle() }
    }

    @Test fun exhaustedRetiredLanesRejectNewAttemptWithoutBreakingHealthyChannelAndRecoverAfterRealDrain() {
        val releaseA = CountDownLatch(1)
        val releaseB = CountDownLatch(1)
        val cleanupEntered = CountDownLatch(2)
        var channelA: HeadVoiceClientLifecycle.RemoteConnection? = null
        var channelB: HeadVoiceClientLifecycle.RemoteConnection? = null
        var healthyChannel: HeadVoiceClientLifecycle.RemoteConnection? = null
        var replacementChannel: HeadVoiceClientLifecycle.RemoteConnection? = null
        fun client(cleanup: () -> Unit) = HeadVoiceClientLifecycle(main, { true },
            initialize = {}, bind = {}, cleanup = cleanup, release = {}, onFailure = { fail(it.message) })
            .apply { install() }
        val oldA = client { channelA?.close { cleanupEntered.countDown(); releaseA.await(5, TimeUnit.SECONDS) } }
        val oldB = client { channelB?.close { cleanupEntered.countDown(); releaseB.await(5, TimeUnit.SECONDS) } }
        val healthy = client {}
        try {
            await { oldA.acceptConnection(connect = { "A" }, adopt = { _, channel -> channelA = channel }, discard = {}) }
            await { channelA != null }
            oldA.retire()
            await { oldB.acceptConnection(connect = { "B" }, adopt = { _, channel -> channelB = channel }, discard = {}) }
            await { channelB != null }
            oldB.retire()
            assertTrue(cleanupEntered.await(1, TimeUnit.SECONDS))
            await { healthy.acceptConnection(connect = { "healthy" }, adopt = { _, channel -> healthyChannel = channel }, discard = {}) }
            await { healthyChannel != null }
            var rejectedConnects = 0
            assertFalse(healthy.acceptConnection(connect = { rejectedConnects++; "unbudgeted" },
                adopt = { _, _ -> fail("over-budget attempt adopted") }, discard = {}))
            assertEquals(0, rejectedConnects)
            assertTrue(healthy.active)
            val delivered = CountDownLatch(1)
            assertTrue("rejection must not increment the healthy channel's attempt", healthyChannel!!.event(1, true) { delivered.countDown() })
            assertTrue(delivered.await(1, TimeUnit.SECONDS))
            releaseA.countDown()
            await { healthy.acceptConnection(connect = { "replacement" },
                adopt = { _, channel -> replacementChannel = channel }, discard = {}) }
            await { replacementChannel != null }
            val replacementDelivered = CountDownLatch(1)
            assertTrue(replacementChannel!!.event(2, true) { replacementDelivered.countDown() })
            assertTrue(replacementDelivered.await(1, TimeUnit.SECONDS))
            assertTrue(healthy.active)
        } finally {
            releaseA.countDown(); releaseB.countDown()
            oldA.retire(); oldB.retire(); healthy.retire()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun oldHookReportFailureCannotInvalidateThePendingReplacementHandshake() {
        val app = RuntimeEnvironment.getApplication()
        val type = Class.forName("me.hyperpods.bridge.head.voice.NativeHeadVoiceHook\$Client")
        val constructor = type.declaredConstructors.single { it.parameterCount == 4 }.apply { isAccessible = true }
        val current: () -> Boolean = { true }
        val release: () -> Unit = {}
        val adapter = constructor.newInstance(app, javaClass.classLoader, current, release)
        fun field(name: String) = type.getDeclaredField(name).apply { isAccessible = true }
        val lifecycle = field("lifecycle").get(adapter) as HeadVoiceClientLifecycle
        // Native symbol installation is outside this race fixture. Only its initial ready state
        // is supplied; Client callbacks, handshake/adoption, report workers and cleanup are real.
        HeadVoiceClientLifecycle::class.java.getDeclaredField("ready").apply { isAccessible = true }
            .setBoolean(lifecycle, true)
        val serviceConnection = field("connection").get(adapter) as ServiceConnection
        val gate = field("requests").get(adapter) as HeadVoiceRequestGate
        val report = type.getDeclaredMethod("report", HeadVoiceRequestGate.Ticket::class.java,
            Int::class.javaPrimitiveType, String::class.java).apply { isAccessible = true }
        fun pending() = HeadVoiceClientLifecycle::class.java.getDeclaredField("pendingWork")
            .apply { isAccessible = true }.get(lifecycle) as HeadVoiceWorkBudget.Lane?
        fun channelWork(channel: HeadVoiceClientLifecycle.RemoteConnection) =
            HeadVoiceClientLifecycle.RemoteConnection::class.java.getDeclaredField("work")
                .apply { isAccessible = true }.get(channel) as HeadVoiceWorkBudget.Lane
        val lanes = mutableListOf<HeadVoiceWorkBudget.Lane>()
        val reportEntered = CountDownLatch(1)
        val releaseReport = CountDownLatch(1)
        val replacementEntered = CountDownLatch(1)
        val releaseReplacement = CountDownLatch(1)
        val replacementReports = CountDownLatch(1)
        val discarded = java.util.concurrent.CopyOnWriteArrayList<String>()
        val first = object : IHeadVoiceBridge.Stub() {
            override fun connect(host: IHeadVoiceHost) = "first-token"
            override fun disconnect(token: String) { discarded += token }
            override fun report(token: String, sessionId: String, generation: Long, event: Int, value: String) {
                reportEntered.countDown()
                releaseReport.await(5, TimeUnit.SECONDS)
                error("old report failed after the replacement handshake was accepted")
            }
        }
        val replacement = object : IHeadVoiceBridge.Stub() {
            override fun connect(host: IHeadVoiceHost): String {
                replacementEntered.countDown()
                releaseReplacement.await(5, TimeUnit.SECONDS)
                return "replacement-token"
            }
            override fun disconnect(token: String) { discarded += token }
            override fun report(token: String, sessionId: String, generation: Long, event: Int, value: String) {
                replacementReports.countDown()
            }
        }
        val component = ComponentName("me.hyperpods.bridge", HeadVoiceProtocol.SERVICE)
        try {
            assertTrue(lifecycle.active)
            serviceConnection.onServiceConnected(component, first)
            await { field("token").get(adapter) == "first-token" }
            val oldChannel = field("bridgeWork").get(adapter) as HeadVoiceClientLifecycle.RemoteConnection
            lanes += channelWork(oldChannel)
            val request = gate.offer("first-token", "first-report", 1)!!
            report.invoke(adapter, request, HeadVoiceProtocol.SPEECH_FINISHED, "")
            assertTrue(reportEntered.await(1, TimeUnit.SECONDS))

            serviceConnection.onServiceConnected(component, replacement)
            assertTrue(replacementEntered.await(1, TimeUnit.SECONDS))
            val pendingReplacement = pending()
            assertNotNull(pendingReplacement)
            lanes += pendingReplacement!!
            releaseReport.countDown()
            // This observes the real posted failure cleanup, not merely the fake report's throw.
            await { field("bridgeWork").get(adapter) == null && field("token").get(adapter) == "" }
            assertTrue(lifecycle.active)
            assertSame("old channel failure must not close/invalidate the pending attempt", pendingReplacement, pending())

            releaseReplacement.countDown()
            await { field("token").get(adapter) == "replacement-token" }
            val newChannel = field("bridgeWork").get(adapter) as HeadVoiceClientLifecycle.RemoteConnection
            assertNotSame(oldChannel, newChannel)
            assertTrue(newChannel.attempt > oldChannel.attempt)
            val next = gate.offer("replacement-token", "replacement-report", 1)!!
            report.invoke(adapter, next, HeadVoiceProtocol.SPEECH_FINISHED, "")
            assertTrue(replacementReports.await(1, TimeUnit.SECONDS))
            // Even a cleanup already posted with the old identity cannot clear the new channel.
            type.getDeclaredMethod("disconnected", Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType, HeadVoiceClientLifecycle.RemoteConnection::class.java)
                .apply { isAccessible = true }.invoke(adapter, false, true, oldChannel)
            assertSame(newChannel, field("bridgeWork").get(adapter))
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2_001))
            assertTrue(lifecycle.active)
            assertSame(newChannel, field("bridgeWork").get(adapter))
            assertEquals("replacement-token", field("token").get(adapter))
            assertFalse("a replacement must be adopted, never discarded by the old failure", discarded.contains("replacement-token"))
        } finally {
            releaseReport.countDown(); releaseReplacement.countDown()
            pending()?.let { lanes += it }
            (field("bridgeWork").get(adapter) as? HeadVoiceClientLifecycle.RemoteConnection)?.let { lanes += channelWork(it) }
            lifecycle.retire()
            await { lanes.all { it.terminated } }
        }
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.yield()
        } while (System.nanoTime() < deadline)
        assertTrue("async handoff did not complete", condition())
    }

    @Test fun nonMainInstallBecomesInertIfItsGenerationRetiresBeforeMainExecutes() {
        var current = true
        var initializes = 0
        var binds = 0
        var cleanups = 0
        val lifecycle = HeadVoiceClientLifecycle(main, { current },
            initialize = { initializes++ }, bind = { binds++ }, cleanup = { cleanups++ },
            release = {}, onFailure = { fail(it.message) })
        Thread { lifecycle.install() }.apply { start(); join() }
        current = false
        lifecycle.retire()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, initializes)
        assertEquals(0, binds)
        assertEquals(1, cleanups)
    }
}
