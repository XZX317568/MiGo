package me.hyperpods.bridge.head.voice

import org.junit.Assert.*
import org.junit.Test

class HeadVoiceOwnershipTest {
    private val listening = HeadVoiceOwnership.Phase.LISTENING
    private val speaking = HeadVoiceOwnership.Phase.SPEAKING

    @Test fun onlyTheBoundNativeDialogCanCompleteListening() {
        val owner = HeadVoiceOwnership()
        val lease = owner.begin("message-1", 1, listening, 100)!!
        assertNull(owner.consumeDialog("ordinary-assistant", 101))
        assertTrue(owner.registerDialog("native-dialog-a", lease, 102))
        assertEquals(lease, owner.consumeDialog("native-dialog-a", 103))
        assertNull(owner.consumeDialog("native-dialog-a", 104))
        assertNull(owner.active())
    }

    @Test fun replacingAnInteractionRevokesOldFinalButRetainsItsOwnership() {
        val owner = HeadVoiceOwnership()
        val old = owner.begin("message-1", 1, listening, 0)!!
        owner.registerDialog("old-dialog", old, 1)
        val call = owner.begin("call-2", 2, speaking, 2)!!
        assertNull(owner.consumeDialog("old-dialog", 3))
        assertTrue(owner.ownsDialog("old-dialog"))
        assertEquals(call, owner.active())
    }

    @Test fun cancellationRequiresTheExactSessionAndGeneration() {
        val owner = HeadVoiceOwnership()
        val lease = owner.begin("same-message", 20, listening, 0)!!
        assertNull(owner.cancel("different-message", 20))
        assertNull(owner.cancel("same-message", 19))
        assertEquals(lease, owner.active())
        assertEquals(lease, owner.cancel("same-message", 20))
        assertNull(owner.active())
    }

    @Test fun duplicateOrOutOfOrderCommandsDoNotReplaceTheActiveOperation() {
        val owner = HeadVoiceOwnership()
        val lease = owner.begin("current", 10, speaking, 0)!!
        assertNull(owner.begin("duplicate", 10, listening, 1))
        assertNull(owner.begin("stale", 9, listening, 2))
        assertEquals(lease, owner.active())
    }

    @Test fun recognitionAtTheDeadlineIsExpiredAndCannotBeRetried() {
        val owner = HeadVoiceOwnership()
        val lease = owner.begin("message", 1, listening, 100)!!
        owner.registerDialog("dialog", lease, 101)
        assertNull(owner.consumeDialog("dialog", 20_100))
        assertNull(owner.consumeDialog("dialog", 20_099))
    }

    @Test fun lateNativeRequestCannotRegisterAfterDisconnect() {
        val owner = HeadVoiceOwnership()
        val lease = owner.begin("message", 1, listening, 0)!!
        owner.revoke()
        assertFalse(owner.registerDialog("late-created-dialog", lease, 1))
        assertNull(owner.consumeDialog("late-created-dialog", 2))
    }

    @Test fun anOldTtsCallbackCannotCompleteANewUtteranceWithTheSamePublicId() {
        val owner = HeadVoiceOwnership()
        val first = owner.begin("message", 1, speaking, 0)!!
        val second = owner.begin("message", 2, speaking, 1)!!
        assertFalse(owner.finishSpeech(first, 2))
        assertTrue(owner.finishSpeech(second, 3))
        assertFalse(owner.finishSpeech(second, 4))
    }

    @Test fun speechDoesNotAcquireAsrDialogOwnership() {
        val owner = HeadVoiceOwnership()
        val speech = owner.begin("readback", 1, speaking, 0)!!
        assertFalse(owner.registerDialog("another-asr", speech, 1))
        assertFalse(owner.ownsDialog("another-asr"))
    }

    @Test fun reconnectAllowsNewAppGenerationButKeepsOldDialogTombstone() {
        val owner = HeadVoiceOwnership()
        val old = owner.begin("old-app-process", 100, listening, 0)!!
        owner.registerDialog("old-native-dialog", old, 1)
        owner.newConnection()
        val fresh = owner.begin("new-app-process", 1, listening, 2)!!
        assertNull(owner.consumeDialog("old-native-dialog", 3))
        assertTrue(owner.ownsDialog("old-native-dialog"))
        assertEquals(fresh, owner.active())
    }

    @Test fun actualNativeDialogCannotBeReassignedToAnotherTurn() {
        val owner = HeadVoiceOwnership()
        val first = owner.begin("one", 1, listening, 0)!!
        owner.registerDialog("same-native-id", first, 1)
        val second = owner.begin("two", 2, listening, 2)!!
        assertFalse(owner.registerDialog("same-native-id", second, 3))
        assertNull(owner.consumeDialog("same-native-id", 4))
    }

    @Test fun ttsCompletionAtDeadlineIsRejected() {
        val owner = HeadVoiceOwnership()
        val lease = owner.begin("readback", 1, speaking, 0)!!
        assertFalse(owner.finishSpeech(lease, 45_000))
    }
    @Test fun privateRecognizerCompletionRejectsWrongPhaseAndExpiredLease() {
        val owner = HeadVoiceOwnership()
        val speech = owner.begin("announcement", 1, speaking, 0)!!
        assertFalse(owner.finishListening(speech, 1))
        val asr = owner.begin("dictation", 2, listening, 2)!!
        assertFalse(owner.finishListening(speech, 3))
        assertFalse(owner.finishListening(asr, 20_002))
        owner.revoke()
        assertFalse(owner.finishListening(asr, 3))
    }
    @Test fun privateRecognizerFinalCanOnlyFinishOnce() {
        val owner = HeadVoiceOwnership()
        val asr = owner.begin("dictation", 1, listening, 0)!!
        assertTrue(owner.finishListening(asr, 1))
        assertFalse(owner.finishListening(asr, 2))
        assertNull(owner.active())
    }

    @Test fun reconnectCannotReuseAnOldLeaseEvenWithIdenticalPublicFieldsAndClock() {
        val owner = HeadVoiceOwnership()
        val old = owner.begin("same", 1, speaking, 100)!!
        owner.newConnection()
        val fresh = owner.begin("same", 1, speaking, 100)!!
        assertNotEquals(old, fresh)
        assertFalse(owner.finishSpeech(old, 101))
        assertTrue(owner.finishSpeech(fresh, 101))
    }
}
