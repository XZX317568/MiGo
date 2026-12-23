package me.hyperpods.bridge.head.comms

import android.app.Application
import android.os.Looper
import android.telecom.Call
import android.telecom.VideoProfile
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    shadows = [HeadTelecomReplayShadow.ConcreteCall::class, HeadTelecomReplayShadow.Permission::class])
@LooperMode(LooperMode.Mode.PAUSED)
class HeadTelecomReplayTest {
    private lateinit var service: HeadGestureInCallService
    private lateinit var unsubscribe: () -> Unit
    private val offered = mutableListOf<HeadInteractionTarget>()
    private val removed = mutableListOf<String>()

    @Before fun setUp() {
        HeadTelecomReplayShadow.Permission.resetPermission()
        service = Robolectric.buildService(HeadGestureInCallService::class.java).create().get()
        unsubscribe = HeadCommunicationHub.subscribe {
            when (it) {
                is HeadTargetEvent.Available -> offered += it.target
                is HeadTargetEvent.Removed -> removed += it.id
            }
        }
        idle()
    }

    @After fun tearDown() {
        service.onDestroy()
        unsubscribe()
        idle()
        assertEquals("No global answer or hangup fallback is allowed", 0, HeadTelecomReplayShadow.Permission.globalActions)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private data class Incoming(val call: Call, val shadow: HeadTelecomReplayShadow.ConcreteCall,
                                val target: HeadInteractionTarget)
    private fun incoming(videoState: Int = VideoProfile.STATE_AUDIO_ONLY): Incoming {
        val call = Shadow.newInstanceOf(Call::class.java)
        val shadow = Shadow.extract<HeadTelecomReplayShadow.ConcreteCall>(call)
        shadow.details = Shadow.newInstanceOf(Call.Details::class.java).also {
            ReflectionHelpers.setField(it, "mVideoState", videoState)
        }
        service.onCallAdded(call)
        idle()
        return Incoming(call, shadow, offered.last())
    }

    @Test fun answerTargetsOnlyTheWaitingCallAndPreservesItsVideoState() {
        val active = incoming()
        active.shadow.changeState(Call.STATE_ACTIVE); idle()
        val waiting = incoming(VideoProfile.STATE_BIDIRECTIONAL)
        val results = mutableListOf<HeadActionOutcome>()
        waiting.target.perform(HeadTargetAction.ACCEPT, null) { results += it }; idle()
        assertEquals(listOf(VideoProfile.STATE_BIDIRECTIONAL), waiting.shadow.answers)
        assertTrue(active.shadow.answers.isEmpty()); assertEquals(0, active.shadow.rejections)
        assertTrue(results.isEmpty())
        waiting.shadow.changeState(Call.STATE_ACTIVE); idle()
        assertEquals(listOf(HeadActionOutcome.CONFIRMED), results)
    }

    @Test fun staleCallCannotAffectItsReplacementAndRejectDoesNotSendText() {
        val old = incoming()
        service.onCallRemoved(old.call); idle()
        val current = incoming()
        val staleResults = mutableListOf<HeadActionOutcome>()
        old.target.perform(HeadTargetAction.REJECT, null) { staleResults += it }; idle()
        assertEquals(listOf(HeadActionOutcome.FAILED), staleResults)
        assertEquals(0, old.shadow.rejections); assertEquals(0, current.shadow.rejections)
        val results = mutableListOf<HeadActionOutcome>()
        current.target.perform(HeadTargetAction.REJECT, "ignored") { results += it }; idle()
        assertEquals(1, current.shadow.rejections)
        assertFalse(current.shadow.rejectWithMessage); assertNull(current.shadow.rejectText)
        current.shadow.changeState(Call.STATE_DISCONNECTED); idle()
        assertEquals(listOf(HeadActionOutcome.CONFIRMED), results)
    }

    @Test fun actualPermissionRevocationPreventsBothConcreteActions() {
        val call = incoming()
        HeadTelecomReplayShadow.Permission.granted = false
        assertFalse(call.target.isValid())
        val results = mutableListOf<HeadActionOutcome>()
        call.target.perform(HeadTargetAction.ACCEPT, null) { results += it }
        call.target.perform(HeadTargetAction.REJECT, null) { results += it }; idle()
        assertEquals(listOf(HeadActionOutcome.FAILED, HeadActionOutcome.FAILED), results)
        assertTrue(call.shadow.answers.isEmpty()); assertEquals(0, call.shadow.rejections)
    }

    @Test fun expiredRingingStateAndDuplicateConfirmationNeverExecuteAgain() {
        val stale = incoming()
        stale.shadow.changeState(Call.STATE_DISCONNECTED); idle()
        val results = mutableListOf<HeadActionOutcome>()
        stale.target.perform(HeadTargetAction.ACCEPT, null) { results += it }; idle()
        assertEquals(listOf(HeadActionOutcome.FAILED), results)
        assertTrue(stale.shadow.answers.isEmpty())
        val current = incoming()
        results.clear()
        current.target.perform(HeadTargetAction.ACCEPT, null) { results += it }; idle()
        current.target.perform(HeadTargetAction.ACCEPT, null) { results += it }; idle()
        assertEquals(1, current.shadow.answers.size)
        assertEquals(listOf(HeadActionOutcome.FAILED), results)
        current.shadow.changeState(Call.STATE_ACTIVE); idle()
        assertEquals(listOf(HeadActionOutcome.FAILED, HeadActionOutcome.CONFIRMED), results)
    }

    @Test fun timeoutReportsUnknownAndDoesNotRetryOrHangUpCommittedCall() {
        val call = incoming()
        val results = mutableListOf<HeadActionOutcome>()
        call.target.perform(HeadTargetAction.ACCEPT, null) { results += it }; idle()
        call.target.cancelInteraction()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(6))
        assertEquals(listOf(HeadActionOutcome.UNKNOWN), results)
        call.shadow.changeState(Call.STATE_ACTIVE); idle()
        assertEquals(1, results.size); assertEquals(1, call.shadow.answers.size)
        assertEquals(0, call.shadow.rejections)
    }

    @Test fun permissionExceptionFailsButUncertainBinderFailureIsUnknown() {
        for ((failure, expected) in listOf(
            SecurityException("test") to HeadActionOutcome.FAILED,
            IllegalStateException("test") to HeadActionOutcome.UNKNOWN
        )) {
            val call = incoming()
            call.shadow.actionFailure = failure
            val results = mutableListOf<HeadActionOutcome>()
            call.target.perform(HeadTargetAction.ACCEPT, null) { results += it }; idle()
            assertEquals(listOf(expected), results)
            assertEquals(1, call.shadow.answers.size)
            service.onCallRemoved(call.call); idle()
        }
    }

    @Test fun serviceDestructionRetiresObserversAndCompletesPendingResultOnce() {
        val call = incoming()
        val results = mutableListOf<HeadActionOutcome>()
        assertTrue(HeadCommunicationHub.inCallServiceConnected)
        assertEquals(1, call.shadow.callbackCount())
        call.target.perform(HeadTargetAction.ACCEPT, null) { results += it }; idle()
        service.onDestroy(); idle()
        assertFalse(HeadCommunicationHub.inCallServiceConnected)
        assertEquals(0, call.shadow.callbackCount()); assertFalse(call.target.isValid())
        assertEquals(listOf(HeadActionOutcome.UNKNOWN), results)
        call.shadow.changeState(Call.STATE_ACTIVE)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(6))
        assertEquals(1, results.size); assertTrue(removed.contains(call.target.id))
    }
}
