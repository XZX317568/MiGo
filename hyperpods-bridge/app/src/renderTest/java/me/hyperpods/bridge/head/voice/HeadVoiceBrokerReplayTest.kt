package me.hyperpods.bridge.head.voice

import android.app.Application
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Handler
import android.os.Looper
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class HeadVoiceBrokerReplayTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val interrupted = CopyOnWriteArrayList<String>()
    private val finished = CopyOnWriteArrayList<String>()
    private val speech = CopyOnWriteArrayList<Pair<String, Long>>()
    private val completedSpeech = CopyOnWriteArrayList<String>()
    private val canceled = CopyOnWriteArrayList<Long>()
    private val completedCancels = CopyOnWriteArrayList<Long>()
    private val failedBeforeIngress = CopyOnWriteArrayList<Long>()
    @Volatile private var cancelFailuresBeforeIngress = 0
    private val nativeGate = HeadVoiceRequestGate()
    private val nativeLock = Any()
    @Volatile private var nativeActive: HeadVoiceRequestGate.Ticket? = null
    @Volatile private var cancelThrows = false
    private var readGate: CountDownLatch? = null
    private var speakGate: CountDownLatch? = null
    @Volatile private var cancelGate: CountDownLatch? = null
    private val cancelEntered = CountDownLatch(1)
    private val entered = CountDownLatch(1)
    private lateinit var client: NativeHeadVoice
    private lateinit var token: String
    private val host = object : IHeadVoiceHost.Stub() {
        override fun readiness(address: String): String? {
            readGate?.let { entered.countDown(); it.await(2, TimeUnit.SECONDS) }
            return null
        }
        override fun speak(connection: String, id: String, generation: Long, address: String, text: String) {
            speech += id to generation
            speakGate?.let { entered.countDown(); it.await(5, TimeUnit.SECONDS) }
            synchronized(nativeLock) {
                nativeGate.offer(connection, id, generation)?.let { nativeActive = it }
            }
            completedSpeech += id
        }
        override fun listen(connection: String, id: String, generation: Long, address: String) {
            synchronized(nativeLock) {
                nativeGate.offer(connection, id, generation)?.let { nativeActive = it }
            }
        }
        override fun cancel(connection: String, id: String, generation: Long) {
            val gate = cancelGate
            val throws = cancelThrows
            canceled += generation
            cancelEntered.countDown()
            gate?.await(5, TimeUnit.SECONDS)
            if (cancelFailuresBeforeIngress > 0) {
                cancelFailuresBeforeIngress--
                failedBeforeIngress += generation
                error("remote cancel failed before native ingress")
            }
            synchronized(nativeLock) {
                val old = nativeGate.cancel(connection, id, generation)
                if (nativeActive === old) nativeActive = null
            }
            completedCancels += generation
            if (throws) error("old remote cancel failed after returning")
        }
    }
    @Before fun prepare() {
        shadowOf(app).setComponentNameAndServiceForBindService(
            android.content.ComponentName(HeadVoiceProtocol.HOST, "com.xiaomi.voiceassistant.VoiceService"), android.os.Binder())
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = HeadVoiceProtocol.HOST
            applicationInfo = ApplicationInfo().apply { packageName = HeadVoiceProtocol.HOST; uid = 10001 }
            versionName = HeadVoiceProtocol.VERSION; setLongVersionCode(HeadVoiceProtocol.VERSION_CODE)
        })
        client = NativeHeadVoice(app, object : NativeHeadVoice.Listener {
            override fun onSpeechFinished(sessionId: String) { finished += sessionId }
            override fun onRecognition(sessionId: String, text: String) {}
            override fun onInterrupted(sessionId: String, reason: String) { interrupted += reason }
        })
        client.prepare()
        client.setExpectedOutputAddress("AA:BB:CC:DD:EE:01")
        token = HeadVoiceBroker.connect(host)
        nativeGate.connect(token)
        client.readiness()
        await { client.readiness() == null }
    }
    @After fun cleanup() {
        readGate?.countDown(); speakGate?.countDown(); cancelGate?.countDown()
        client.close(); HeadVoiceBroker.disconnect(token, "done")
        shadowOf(Looper.getMainLooper()).idle()
    }
    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(2)
        } while (System.nanoTime() < deadline)
        assertTrue("background completion was not observed", condition())
    }
    @Test fun blockedCancellationTimesOutLocallyAndNewConnectionGetsIndependentWorkers() {
        val stuck = CountDownLatch(1)
        cancelGate = stuck
        cancelThrows = true
        try {
            client.speak("old", "synthetic speech")
            await { speech.any { it.first == "old" } }
            client.cancel("old")
            assertTrue(cancelEntered.await(1, TimeUnit.SECONDS))
            client.speak("old-pending", "queued revoke")
            await { nativeActive?.id == "old-pending" }
            client.cancel("old-pending")
            val pendingOldGeneration = speech.last().second
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2_001))
            assertTrue(client.admissionReason().orEmpty().contains("取消超时"))
            val oldGeneration = speech.first().second

            cancelGate = null // the old Binder call has already captured its blocking latch
            cancelThrows = false
            token = HeadVoiceBroker.connect(host)
            nativeGate.connect(token)
            nativeActive = null
            await { client.readiness() == null }
            client.speak("new", "fresh connection")
            await { speech.any { it.first == "new" } }
            client.cancel("new")
            val newGeneration = speech.last().second
            await { completedCancels.contains(newGeneration) }
            assertNull(client.admissionReason())
            // A late old cancel completion cannot detach the new connection.
            stuck.countDown()
            // The second old revoke shares the serial lane, so observing it proves the first
            // action's failure handler has really returned, rather than merely logged ingress.
            await { completedCancels.contains(pendingOldGeneration) }
            assertTrue(completedCancels.contains(oldGeneration))
            assertNull(client.admissionReason())
        } finally { stuck.countDown() }
    }

    @Test fun saturatedCancellationRetainsHighestRevokeThroughAndActuallyStopsTheNativeGate() {
        cancelGate = CountDownLatch(1)
        try {
            for (index in 1..20) {
                val id = "burst-$index"
                client.speak(id, "synthetic speech")
                await { nativeActive?.id == id }
                client.cancel(id)
                if (index == 1) assertTrue(cancelEntered.await(1, TimeUnit.SECONDS))
            }
            val highest = speech.last().second
            assertEquals(highest, nativeActive?.generation)
            assertNull("bounded merging preserves availability before the deadline", client.admissionReason())
            cancelGate!!.countDown()
            await { completedCancels.contains(highest) }
            assertNull("the actual native gate, not just a cancel log, is revoked", nativeActive)
            assertNull(nativeGate.offer(token, "delayed-ingress", highest))
            assertEquals(listOf(speech.first().second, highest), canceled.toList())
            assertNull(client.admissionReason())
        } finally { cancelGate!!.countDown() }
    }

    private fun currentConnection(): Any = synchronized(HeadVoiceBroker) {
        HeadVoiceBroker::class.java.getDeclaredField("connection").apply { isAccessible = true }
            .get(HeadVoiceBroker)!!
    }
    private fun cancelDeadline(link: Any): Runnable? = synchronized(HeadVoiceBroker) {
        link.javaClass.getDeclaredField("cancelTimeout").apply { isAccessible = true }.get(link) as Runnable?
    }
    private fun cancellationLane(link: Any): HeadVoiceWorkBudget.Lane =
        link.javaClass.getDeclaredField("work").apply { isAccessible = true }.get(link) as HeadVoiceWorkBudget.Lane

    @Test fun failedCancelBeforeNativeIngressStillDeliversTheLateSpeaksSameGenerationCompensation() {
        speakGate = CountDownLatch(1)
        val compensation = CountDownLatch(1)
        cancelFailuresBeforeIngress = 1
        val old = currentConnection()
        try {
            client.speak("late", "synthetic speech")
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            val generation = speech.single().second
            client.cancel("late")
            await { failedBeforeIngress.contains(generation) && client.admissionReason().orEmpty().contains("取消失败") }
            assertTrue("the first failure never reached native cancellation", completedCancels.isEmpty())
            assertNull(nativeActive)

            cancelGate = compensation
            speakGate!!.countDown()
            await { completedSpeech.contains("late") && canceled.count { it == generation } == 2 }
            assertEquals("late ingress really started before its compensation", "late", nativeActive?.id)
            assertTrue(nativeGate.matches(nativeActive!!))
            compensation.countDown()
            await { completedCancels.contains(generation) && cancellationLane(old).terminated }
            assertNull("the same-generation compensation must stop actual native playback", nativeActive)
            assertNull(nativeGate.offer(token, "late-again", generation))
            assertEquals("one failed attempt and one producer compensation, not an automatic retry loop",
                listOf(generation, generation), canceled.toList())
        } finally { compensation.countDown(); speakGate!!.countDown() }
    }

    @Test fun acknowledgedCancellationClearsItsDeadlineWithoutRetiringTheHealthyConnection() {
        val link = currentConnection()
        client.speak("acknowledged", "speech")
        await { nativeActive?.id == "acknowledged" }
        val generation = speech.single().second
        client.cancel("acknowledged")
        await { completedCancels.contains(generation) && cancelDeadline(link) == null }
        assertNull(nativeActive)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2_001))
        assertSame("an acknowledged cancellation has no remaining retirement deadline", link, currentConnection())
        assertNull(client.admissionReason())
    }

    @Test fun dequeuedOldCancelDeadlineCannotRetireTheNewCancellationWindow() {
        val firstCancel = CountDownLatch(1)
        val nextCancel = CountDownLatch(1)
        val dequeued = CountDownLatch(1)
        val releaseOldTimer = CountDownLatch(1)
        val oldTimerFinished = CountDownLatch(1)
        val oldTimerFailure = AtomicReference<Throwable?>()
        var oldTimerThread: Thread? = null
        cancelGate = firstCancel
        try {
            client.speak("first-window", "speech")
            await { nativeActive?.id == "first-window" }
            client.cancel("first-window")
            assertTrue(cancelEntered.await(1, TimeUnit.SECONDS))
            val link = currentConnection()
            val oldTimer = cancelDeadline(link)!!
            // Simulate a Handler callback already dequeued, delayed just before entering its
            // production monitor. removeCallbacks during the acknowledgement cannot recall it.
            val brokerMain = HeadVoiceBroker::class.java.getDeclaredField("main")
                .apply { isAccessible = true }.get(HeadVoiceBroker) as Handler
            brokerMain.removeCallbacks(oldTimer)
            oldTimerThread = Thread {
                dequeued.countDown()
                try {
                    check(releaseOldTimer.await(5, TimeUnit.SECONDS)) { "old timer was not released" }
                    oldTimer.run()
                } catch (error: Throwable) {
                    oldTimerFailure.compareAndSet(null, error)
                } finally { oldTimerFinished.countDown() }
            }.apply { isDaemon = true; start() }
            assertTrue(dequeued.await(1, TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_500))
            cancelGate = null
            firstCancel.countDown()
            await { cancelDeadline(link) == null }

            cancelGate = nextCancel
            client.speak("next-window", "speech")
            await { nativeActive?.id == "next-window" }
            client.cancel("next-window")
            val newTimer = cancelDeadline(link)!!
            assertNotSame(oldTimer, newTimer)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(501))
            releaseOldTimer.countDown()
            assertTrue(oldTimerFinished.await(1, TimeUnit.SECONDS))
            oldTimerFailure.get()?.let { throw AssertionError("dequeued cancellation timer failed", it) }
            assertNull("the dequeued old timer must not consume the new deadline", client.admissionReason())
            assertSame(newTimer, cancelDeadline(link))
            assertSame(link, currentConnection())

            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_500))
            assertTrue("the new window still expires at its own original deadline",
                client.admissionReason().orEmpty().contains("取消超时"))
            nextCancel.countDown()
            await { nativeActive == null }
        } finally {
            firstCancel.countDown(); nextCancel.countDown(); releaseOldTimer.countDown()
            oldTimerThread?.join(1_000)
        }
    }

    @Test fun mergingCancellationNeverExtendsTheEarliestUnacknowledgedDeadline() {
        cancelGate = CountDownLatch(1)
        try {
            client.speak("first", "speech")
            await { nativeActive?.id == "first" }
            client.cancel("first")
            assertTrue(cancelEntered.await(1, TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_500))
            client.speak("latest", "speech")
            await { nativeActive?.id == "latest" }
            client.cancel("latest")
            val highest = speech.last().second
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(501))
            assertTrue(client.admissionReason().orEmpty().contains("取消超时"))
            cancelGate!!.countDown()
            await { completedCancels.contains(highest) }
            assertNull(nativeActive)
        } finally { cancelGate!!.countDown() }
    }

    @Test fun cancelDuringRemoteReadRevokesBeforeAnySpeechCanStart() {
        readGate = CountDownLatch(1)
        client.speak("old", "synthetic speech")
        assertTrue(entered.await(1, TimeUnit.SECONDS))
        client.cancel("old")
        await { canceled.isNotEmpty() }
        readGate!!.countDown()
        Thread.sleep(30); shadowOf(Looper.getMainLooper()).idle()
        assertTrue(speech.isEmpty()); assertTrue(finished.isEmpty())
    }
    @Test fun deadlineStartsBeforeBlockingRemoteSpeakAndLateCallbackCannotComplete() {
        speakGate = CountDownLatch(1)
        client.speak("slow", "synthetic speech")
        assertTrue(entered.await(1, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(HeadVoiceTiming.SPEECH_OPERATION_MS))
        assertEquals(listOf("小爱语音会话超时"), interrupted)
        val generation = speech.single().second
        await { completedCancels.contains(generation) }
        speakGate!!.countDown()
        // A higher/equal revoke reaches the real ingress gate before the delayed speak returns.
        // Its late offer must not revive native playback, even if the app-side operation is gone.
        await { completedSpeech.contains("slow") }
        assertNull(nativeActive)
        HeadVoiceBroker.report(token, "slow", generation, HeadVoiceProtocol.SPEECH_FINISHED, "")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(finished.isEmpty())
    }
    @Test fun timedOutReadCannotPublishLateReadyOrReviveAnOperation() {
        readGate = CountDownLatch(1)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2_001))
        assertNotNull(client.readiness())
        assertTrue(entered.await(1, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(3_000))
        assertEquals("小爱语音状态查询超时", client.readiness())
        readGate!!.countDown()
        Thread.sleep(30); shadowOf(Looper.getMainLooper()).idle()
        assertEquals("小爱语音状态查询超时", client.readiness())
        assertTrue(speech.isEmpty())
    }
}
