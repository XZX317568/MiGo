package me.hyperpods.bridge.protocol

import android.app.Application
import android.os.Binder
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.head.HeadInteractionMachine
import me.hyperpods.bridge.head.HeadReplyAuthorization
import me.hyperpods.bridge.head.voice.HeadVoiceBroker
import me.hyperpods.bridge.head.voice.HeadVoiceOwnership
import me.hyperpods.bridge.head.voice.IHeadVoiceHost
import me.hyperpods.bridge.head.voice.NativeHeadVoice
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class BoundaryVoiceReplayTest {
    private class Port : HeadInteractionMachine.Port {
        var status = ""
        var sent = 0
        override fun valid(scope: HeadInteractionMachine.Scope, target: HeadInteractionMachine.Target) = true
        override fun track(scope: HeadInteractionMachine.Scope, enabled: Boolean) = true
        override fun speak(token: String, text: String) {}
        override fun prepareReply(token: String, target: HeadInteractionMachine.Target) {}
        override fun listen(token: String) {}
        override fun cancelVoice(token: String) {}
        override fun abandon(target: HeadInteractionMachine.Target) {}
        override fun execute(token: String, target: HeadInteractionMachine.Target,
            action: HeadInteractionMachine.Action, text: String?) { sent++ }
        override fun changed(status: String) { this.status = status }
        override fun feedback(nod: Boolean) {}
    }

    private fun readback(duration: Long): Pair<HeadInteractionMachine, Port> {
        val port = Port()
        val machine = HeadInteractionMachine(port)
        val scope = HeadInteractionMachine.Scope("AA:BB:CC:DD:EE:01", 1)
        assertTrue(machine.begin(scope, HeadInteractionMachine.Target("message",
            HeadInteractionMachine.Kind.MESSAGE, "微信", "测试联系人", "测试正文", true, false), 0))
        machine.speechFinished(machine.currentToken!!, 1)
        machine.gesture(true, scope, 2)
        machine.replyPrepared(machine.currentToken!!, HeadReplyAuthorization.ALLOWED, 3)
        machine.recognition(machine.currentToken!!, "这是一段用于核验长文本回读边界的测试内容。".repeat(30), 4)
        assertEquals(HeadInteractionMachine.Phase.READBACK, machine.phase)
        val token = machine.currentToken!!
        val native = HeadVoiceOwnership()
        val lease = requireNotNull(native.begin(token, 1, HeadVoiceOwnership.Phase.SPEAKING, 4))
        assertTrue("Speech is within the actual native TTS contract", native.finishSpeech(lease, 4 + duration))
        machine.speechFinished(token, 4 + duration)
        return machine to port
    }

    @Test fun thirtyOneSecondReadbackWithinNativeBudgetMustStillAllowConfirmation() {
        val (machine, port) = readback(31_000)
        println("AUDIT voice31sec nativeAccepted=true phase=${machine.phase} status=${port.status}")
        assertEquals("Native speech finished within 45 seconds but coordinator discarded the draft",
            HeadInteractionMachine.Phase.CONFIRM, machine.phase)
    }

    @Test fun shortReadbackReachesConfirmationWithoutSendingBeforeGesture() {
        val (machine, port) = readback(1_000)
        assertEquals(HeadInteractionMachine.Phase.CONFIRM, machine.phase)
        assertEquals(0, port.sent)
    }

    @Test fun blockedHostReadMustNotPreventLocalBrokerRelease() {
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val releaseStarted = CountDownLatch(1)
        val released = CountDownLatch(1)
        val binder = Binder()
        val host = Proxy.newProxyInstance(IHeadVoiceHost::class.java.classLoader,
            arrayOf(IHeadVoiceHost::class.java)) { _, method, _ ->
            when (method.name) {
                "asBinder" -> binder
                "readiness" -> { entered.countDown(); unblock.await(5, TimeUnit.SECONDS); null }
                else -> null
            }
        } as IHeadVoiceHost
        val client = NativeHeadVoice(RuntimeEnvironment.getApplication(), object : NativeHeadVoice.Listener {
            override fun onSpeechFinished(sessionId: String) {}
            override fun onRecognition(sessionId: String, text: String) {}
            override fun onInterrupted(sessionId: String, reason: String) {}
        })
        HeadVoiceBroker.claim(client)
        val connection = HeadVoiceBroker.connect(host)
        val read = Thread { HeadVoiceBroker.readiness(client) }
        val release = Thread {
            releaseStarted.countDown()
            HeadVoiceBroker.release(client)
            released.countDown()
        }
        var completedWhileBlocked = false
        try {
            read.start()
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            release.start()
            assertTrue(releaseStarted.await(1, TimeUnit.SECONDS))
            completedWhileBlocked = released.await(250, TimeUnit.MILLISECONDS)
            println("AUDIT blocked-host local-release-completed=$completedWhileBlocked releaseThread=${release.state}")
        } finally {
            unblock.countDown()
            read.join(1_000)
            release.join(1_000)
            HeadVoiceBroker.disconnect(connection, "audit complete")
            HeadVoiceBroker.release(client)
        }
        assertTrue("Remote readiness holds broker monitor and blocks local release", completedWhileBlocked)
    }
}
