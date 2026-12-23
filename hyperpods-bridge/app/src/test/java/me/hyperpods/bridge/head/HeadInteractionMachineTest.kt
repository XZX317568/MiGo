package me.hyperpods.bridge.head

import org.junit.Assert.*
import org.junit.Test
import me.hyperpods.bridge.head.HeadInteractionMachine.*
import me.hyperpods.bridge.head.HeadInteractionMachine.Target

class HeadInteractionMachineTest {
    private class Fake : Port {
        var valid = true
        var tracking = false
        val speech = mutableListOf<Pair<String, String>>()
        val listens = mutableListOf<String>()
        val preparations = mutableListOf<Pair<String, Target>>()
        val voiceCancellations = mutableListOf<String>()
        val actions = mutableListOf<Triple<String, Action, String?>>()
        var status = ""
        var feedbacks = 0
        val abandoned = mutableListOf<String>()
        override fun valid(scope: Scope, target: Target) = valid
        override fun track(scope: Scope, enabled: Boolean): Boolean { tracking = enabled; return true }
        override fun speak(token: String, text: String) { speech += token to text }
        override fun prepareReply(token: String, target: Target) { preparations += token to target }
        override fun listen(token: String) { listens += token }
        override fun cancelVoice(token: String) { voiceCancellations += token }
        override fun abandon(target: Target) { abandoned += target.id }
        override fun execute(token: String, target: Target, action: Action, text: String?) { actions += Triple(token, action, text) }
        override fun changed(status: String) { this.status = status }
        override fun feedback(nod: Boolean) { feedbacks++ }
    }
    private val scope = Scope("AA:BB:CC:DD:EE:FF", 3)
    private fun message(id: String = "m1", reply: Boolean = true, unlock: Boolean = false) =
        Target(id, Kind.MESSAGE, "微信", "张三", "你好", reply, unlock)
    private fun ready(m: HeadInteractionMachine) { m.speechFinished(m.currentToken!!, 10) }
    private fun startDictation(m: HeadInteractionMachine, nod: Boolean = true) {
        m.gesture(nod, scope, 20)
        assertEquals(Phase.AUTHORIZING, m.phase)
        m.replyPrepared(m.currentToken!!, HeadReplyAuthorization.ALLOWED, 21)
    }
    private fun dictation(m: HeadInteractionMachine) {
        m.begin(scope, message(), 0); ready(m); startDictation(m)
        m.recognition(m.currentToken!!, "明天见", 30)
    }
    @Test fun replyNeedsCompletedReadbackAndSecondGesture() {
        val p = Fake(); val m = HeadInteractionMachine(p); dictation(m)
        m.gesture(true, scope, 31); assertTrue(p.actions.isEmpty())
        m.speechFinished(m.currentToken!!, 40); m.gesture(true, scope, 50)
        m.gesture(true, scope, 51)
        assertEquals(1, p.actions.size); assertEquals("明天见", p.actions.single().third)
        m.result(p.actions.single().first, Result.SUBMITTED)
        assertEquals("已提交给应用", p.status); assertFalse(p.tracking)
    }
    @Test fun callPreemptsDraftAndLateAsrCannotSend() {
        val p = Fake(); val m = HeadInteractionMachine(p)
        m.begin(scope, message(), 0); ready(m); startDictation(m)
        val old = m.currentToken!!
        m.begin(scope, Target("c1", Kind.CALL, "电话", "", "", false, false), 30)
        m.recognition(old, "旧草稿", 40); m.speechFinished(old, 41)
        m.gesture(true, scope, 50)
        assertEquals(Action.ACCEPT, p.actions.single().second)
        assertNull(p.actions.single().third)
        assertEquals(listOf("m1"), p.abandoned)
    }
    @Test fun replacementAndRemovalInvalidateConfirmation() {
        val p = Fake(); val m = HeadInteractionMachine(p); dictation(m)
        val old = m.currentToken!!; m.removed("m1"); m.begin(scope, message("m2"), 50)
        m.speechFinished(old, 60); m.gesture(true, scope, 70)
        assertTrue(p.actions.isEmpty()); assertTrue(p.listens.size == 1)
    }
    @Test fun lockedDefaultOnlyAnnouncesSourceAndCannotReply() {
        val p = Fake(); val m = HeadInteractionMachine(p)
        m.updatePolicy(Policy(locked = true)); m.begin(scope, message(), 0); ready(m)
        assertEquals("微信有新通知。", p.speech.single().second)
        m.gesture(true, scope, 20); assertTrue(p.listens.isEmpty())
    }
    @Test fun bodyModeDoesNotEnableReplyAndAppUnlockStillWins() {
        for ((mode, unlock) in listOf(1 to false, 2 to true)) {
            val p = Fake(); val m = HeadInteractionMachine(p)
            m.updatePolicy(Policy(locked = true, lockMode = mode)); m.begin(scope, message(unlock = unlock), 0); ready(m)
            m.gesture(true, scope, 20); assertTrue(p.listens.isEmpty())
        }
    }
    @Test fun lockChangeAndPermissionRevocationCancelDraft() {
        val p = Fake(); val m = HeadInteractionMachine(p); dictation(m)
        m.updatePolicy(Policy(locked = true, lockMode = 2)); assertFalse(m.active)
        m.begin(scope, message(), 50); p.valid = false; m.tick(60)
        assertFalse(m.active); assertFalse(p.tracking)
    }
    @Test fun assistantInterruptionAndDisconnectDropLateEvents() {
        val p = Fake(); val m = HeadInteractionMachine(p); dictation(m)
        val token = m.currentToken!!; m.interrupted(token, "小爱正在处理其他任务")
        m.speechFinished(token, 40); m.gesture(true, scope, 50); assertTrue(p.actions.isEmpty())
        m.begin(scope, message(), 100); p.valid = false; m.gesture(true, scope, 110)
        assertFalse(m.active)
    }
    @Test fun microphonePromptIsBoundToCurrentDictationOnly() {
        val p = Fake(); val m = HeadInteractionMachine(p)
        m.begin(scope, message(), 0); ready(m); startDictation(m)
        val token = m.currentToken!!
        assertTrue(m.listeningStarted(token, false, 21))
        assertEquals("请靠近手机口述回复", p.status)
        assertFalse(m.listeningStarted("expired", true, 22))
        m.recognition(token, "明天见", 30)
        assertFalse(m.listeningStarted(token, true, 31))
        assertEquals("正在回读回复", p.status)
    }
    @Test fun assistantEnteringBetweenSpeechAndConfirmationCancelsDraft() {
        val p = Fake(); val m = HeadInteractionMachine(p); dictation(m)
        m.speechFinished(m.currentToken!!, 40)
        val confirmation = m.currentToken!!
        m.interrupted(confirmation, "小爱正在处理其他语音任务")
        m.gesture(true, scope, 50)
        assertTrue(p.actions.isEmpty()); assertFalse(m.active)
        assertEquals(listOf("m1"), p.abandoned)
    }
    @Test fun unknownResultAndTimeoutNeverRetry() {
        val p = Fake(); val m = HeadInteractionMachine(p); dictation(m)
        m.speechFinished(m.currentToken!!, 40); m.gesture(true, scope, 50)
        m.tick(30_051); m.gesture(true, scope, 30_060)
        assertEquals(1, p.actions.size); assertTrue(p.status.contains("结果不明"))
        assertEquals(listOf("m1"), p.abandoned)
    }
    @Test fun testGestureNeverExecutesAndScopeMustMatch() {
        val p = Fake(); val m = HeadInteractionMachine(p)
        m.begin(scope, Target("test", Kind.TEST, "", "", "", false, false), 0)
        m.gesture(true, Scope(scope.address, 4), 10); assertEquals(0, p.feedbacks)
        m.gesture(true, scope, 20); m.gesture(false, scope, 30)
        assertEquals(2, p.feedbacks); assertTrue(p.actions.isEmpty()); assertTrue(p.speech.isEmpty())
    }
    @Test fun callWaitingIsBoundToNewestTargetAndMappingCanReverse() {
        val p = Fake(); val m = HeadInteractionMachine(p)
        m.updatePolicy(Policy(reversed = true))
        m.begin(scope, Target("c1", Kind.CALL, "电话", "", "", false, false), 0)
        m.begin(scope, Target("c2", Kind.CALL, "电话", "", "", false, false), 10)
        m.removed("c1"); m.gesture(true, scope, 20)
        assertEquals("c2", m.targetId); assertEquals(Action.REJECT, p.actions.single().second)
        assertEquals(listOf("c1"), p.abandoned)
    }
    @Test fun noticeHasNoDictationAndShakeKeepsNotification() {
        val p = Fake(); val m = HeadInteractionMachine(p)
        m.begin(scope, message(reply = false), 0); ready(m); m.gesture(true, scope, 20)
        assertTrue(p.listens.isEmpty()); m.gesture(false, scope, 30)
        assertFalse(m.active); assertTrue(p.actions.isEmpty()); assertTrue(p.status.contains("通知仍保留"))
    }
    @Test fun reversalOnlyChangesPromptsNeverMessageOrDictation() {
        val p = Fake(); val m = HeadInteractionMachine(p)
        m.updatePolicy(Policy(reversed = true))
        m.begin(scope, message().copy(body = "请点头或摇头"), 0); ready(m)
        assertTrue(p.speech.first().second.endsWith("请点头或摇头"))
        assertEquals("摇头口述回复，点头关闭", p.status)
        startDictation(m, nod = false); m.recognition(m.currentToken!!, "我摇头了", 30)
        assertEquals("回复微信，张三：我摇头了。摇头发送，点头取消。", p.speech.last().second)
    }
    @Test fun unavailableBodyRevealsOnlySourceAndOffersNoDictation() {
        val p = Fake(); val m = HeadInteractionMachine(p)
        m.begin(scope, message().copy(body = ""), 0); ready(m)
        assertEquals("微信有新通知。", p.speech.single().second)
        m.gesture(true, scope, 20); assertTrue(p.listens.isEmpty())
    }
    @Test fun consumedTargetStillReportsItsActionResult() {
        val p = Fake(); val m = HeadInteractionMachine(p); dictation(m)
        m.speechFinished(m.currentToken!!, 40); m.gesture(true, scope, 50)
        val token = m.currentToken!!; m.removed("m1"); p.valid = false; m.tick(51)
        m.result(token, Result.SUBMITTED)
        assertEquals("已提交给应用", p.status); assertFalse(m.active)
        m.gesture(true, scope, 52); assertEquals(1, p.actions.size)
    }
    @Test fun callWaitingWorksWithoutTakingVoiceFromExistingCall() {
        val p = Fake(); val m = HeadInteractionMachine(p)
        m.begin(scope, Target("waiting", Kind.CALL, "电话", "", "", false, false), 0, announceCall = false)
        assertTrue(p.speech.isEmpty()); assertEquals(Phase.OFFER, m.phase)
        m.gesture(true, scope, 10)
        assertEquals(Action.ACCEPT, p.actions.single().second)
    }
    @Test fun silentIncomingCallStillCancelsUnsentDraft() {
        val p = Fake(); val m = HeadInteractionMachine(p); dictation(m)
        val old = m.currentToken!!
        m.begin(scope, Target("waiting", Kind.CALL, "电话", "", "", false, false), 40, announceCall = false)
        m.speechFinished(old, 41); m.gesture(false, scope, 50)
        assertEquals(Action.REJECT, p.actions.single().second); assertNull(p.actions.single().third)
    }
    @Test fun appConfirmationDoesNotClaimRecipientDelivery() {
        val p = Fake(); val m = HeadInteractionMachine(p); dictation(m)
        m.speechFinished(m.currentToken!!, 40); m.gesture(true, scope, 50)
        m.result(m.currentToken!!, Result.CONFIRMED)
        assertEquals("应用已确认发送", p.status); assertFalse(m.active)
        assertTrue(p.abandoned.isEmpty())
    }
    @Test fun cancelledOrExpiredDraftRevokesItsAppTokenOnce() {
        for (expired in listOf(false, true)) {
            val p = Fake(); val m = HeadInteractionMachine(p); dictation(m)
            if (expired) m.tick(30_031) else m.gesture(false, scope, 40)
            m.cancel("再次取消")
            assertEquals(listOf("m1"), p.abandoned)
            assertTrue(p.actions.isEmpty())
        }
    }
    @Test fun realIncomingCallCannotTurnTrialGesturesIntoActions() {
        val p = Fake(); val m = HeadInteractionMachine(p)
        m.begin(scope, Target("test", Kind.TEST, "", "", "", false, false), 0)
        assertFalse(m.begin(scope, Target("c1", Kind.CALL, "电话", "", "", false, false), 10))
        assertFalse(m.begin(scope, message(), 11))
        m.gesture(true, scope, 20); m.gesture(false, scope, 30)
        assertEquals(2, p.feedbacks); assertTrue(p.actions.isEmpty())
        assertEquals(Phase.TEST, m.phase)
    }

    @Test fun cancellingExecutingReplyRevokesPendingWorkAndKeepsUncertainty() {
        for (reason in listOf("耳机已断连", "佩戴代次已变化", "头部动作已关闭", "权限已撤销")) {
            val p = Fake(); val m = HeadInteractionMachine(p); dictation(m)
            m.speechFinished(m.currentToken!!, 40); m.gesture(true, scope, 50)
            val token = m.currentToken!!
            m.cancel(reason); m.cancel(reason)
            assertEquals(listOf("m1"), p.abandoned)
            assertFalse(m.active); assertFalse(p.tracking)
            assertTrue(p.status.contains(reason)); assertTrue(p.status.contains("结果不明"))
            m.result(token, Result.CONFIRMED); m.gesture(true, scope, 60)
            assertFalse(m.active); assertEquals(1, p.actions.size)
            assertTrue(p.status.contains("结果不明"))
        }
    }

    @Test fun callPreemptsQueuedSendAndLateResultCannotCompleteNewCall() {
        val p = Fake(); val m = HeadInteractionMachine(p); dictation(m)
        m.speechFinished(m.currentToken!!, 40); m.gesture(true, scope, 50)
        val old = m.currentToken!!
        m.begin(scope, Target("c1", Kind.CALL, "电话", "", "", false, false), 60, announceCall = false)
        assertEquals(listOf("m1"), p.abandoned)
        assertTrue(p.status.contains("结果不明")); assertTrue(p.status.contains("来电"))
        m.gesture(true, scope, 70)
        val current = m.currentToken
        m.result(old, Result.CONFIRMED)
        assertEquals(current, m.currentToken); assertEquals(Phase.EXECUTING, m.phase)
        assertEquals(listOf(Action.REPLY, Action.ACCEPT), p.actions.map { it.second })
        m.result(current!!, Result.CONFIRMED)
        assertTrue(p.status.contains("通话操作已确认")); assertTrue(p.status.contains("结果不明"))
    }

    @Test fun callWaitingRevokesQueuedOldCallWithoutIssuingHangup() {
        val p = Fake(); val m = HeadInteractionMachine(p)
        m.begin(scope, Target("c1", Kind.CALL, "电话", "", "", false, false), 0)
        m.gesture(true, scope, 10)
        val old = m.currentToken!!
        m.begin(scope, Target("c2", Kind.CALL, "电话", "", "", false, false), 20)
        assertEquals(listOf("c1"), p.abandoned)
        assertEquals(listOf(Action.ACCEPT), p.actions.map { it.second })
        m.result(old, Result.CONFIRMED)
        assertEquals("c2", m.targetId)
        m.cancel("耳机已断连")
        assertEquals(listOf("c1", "c2"), p.abandoned)
        assertEquals(1, p.actions.size)
    }

    @Test fun everyNormalOutcomeReleasesWithoutNativeCancellation() {
        for (outcome in Result.values()) {
            val p = Fake(); val m = HeadInteractionMachine(p); dictation(m)
            m.speechFinished(m.currentToken!!, 40); m.gesture(true, scope, 50)
            val token = m.currentToken!!
            m.result(token, outcome); m.result(token, outcome); m.cancel("已结束")
            assertFalse(m.active); assertFalse(p.tracking)
            assertTrue(p.abandoned.isEmpty()); assertEquals(1, p.actions.size)
        }
    }

    @Test fun consumedInventoryDoesNotPreventSubsequentScopeCancellation() {
        val p = Fake(); val m = HeadInteractionMachine(p); dictation(m)
        m.speechFinished(m.currentToken!!, 40); m.gesture(true, scope, 50)
        m.removed("m1"); p.valid = false
        assertTrue(m.active)
        m.cancel("耳机已断连")
        assertEquals(listOf("m1"), p.abandoned)
        assertTrue(p.status.contains("结果不明"))
    }

    @Test fun lockAndAssistantChangesAlsoRevokeExecutingReply() {
        for (lock in listOf(false, true)) {
            val p = Fake(); val m = HeadInteractionMachine(p); dictation(m)
            m.speechFinished(m.currentToken!!, 40); m.gesture(true, scope, 50)
            if (lock) m.updatePolicy(Policy(locked = true))
            else m.interrupted(m.currentToken!!, "助手正在处理其他任务")
            assertEquals(listOf("m1"), p.abandoned)
            assertFalse(m.active); assertTrue(p.status.contains("结果不明"))
        }
    }

    @Test fun firstNodWaitsForMatchingAuthorizationAndDuplicatesCannotStartTwoMicrophones() {
        val p = Fake(); val m = HeadInteractionMachine(p)
        m.begin(scope, message(), 0); ready(m)
        val announcement = m.currentToken!!
        m.gesture(true, scope, 20)
        val authorization = m.currentToken!!
        assertEquals(Phase.AUTHORIZING, m.phase)
        assertNotEquals(announcement, authorization)
        assertTrue(p.listens.isEmpty()); assertTrue(p.voiceCancellations.isEmpty())
        m.gesture(true, scope, 21)
        assertEquals(1, p.preparations.size)
        m.replyPrepared(authorization, HeadReplyAuthorization.ALLOWED, 22)
        val listening = m.currentToken!!
        assertNotEquals(authorization, listening)
        assertEquals(listOf(listening), p.listens)
        assertEquals(listOf(announcement), p.voiceCancellations)
        m.replyPrepared(authorization, HeadReplyAuthorization.ALLOWED, 23)
        m.replyPrepared(authorization, HeadReplyAuthorization.POLICY_DENIED, 24)
        assertEquals(listening, m.currentToken); assertEquals(1, p.listens.size)
    }

    @Test fun denialKeepsItsFixedReasonEvenWhenHostAlreadyRevokedTarget() {
        for (authorization in HeadReplyAuthorization.values().filter { it != HeadReplyAuthorization.ALLOWED }) {
            val p = Fake(); val m = HeadInteractionMachine(p)
            m.begin(scope, message(), 0); ready(m); m.gesture(true, scope, 20)
            val token = m.currentToken!!; p.valid = false
            m.replyPrepared(token, authorization, 21)
            assertFalse(m.active); assertTrue(p.listens.isEmpty())
            assertEquals(authorization.reason, p.status)
            assertEquals(listOf("m1"), p.abandoned)
        }
    }

    @Test fun authorizationTimeoutRevokesTargetAndCannotResumeAfterLateSuccess() {
        val p = Fake(); val m = HeadInteractionMachine(p)
        m.begin(scope, message(), 0); ready(m)
        val voice = m.currentToken!!
        m.gesture(true, scope, 20); val token = m.currentToken!!
        m.tick(8_019); assertTrue(m.active)
        m.tick(8_020); assertFalse(m.active)
        m.replyPrepared(token, HeadReplyAuthorization.ALLOWED, 8_021)
        assertTrue(p.listens.isEmpty()); assertEquals(listOf("m1"), p.abandoned)
        assertEquals(listOf(voice), p.voiceCancellations)
        assertEquals(HeadReplyAuthorization.TIMEOUT.reason, p.status)
    }

    @Test fun priorSpeechLeaseStillCancelsAuthorizationOnOrdinaryAssistantWake() {
        val p = Fake(); val m = HeadInteractionMachine(p)
        m.begin(scope, message(), 0); ready(m); val voice = m.currentToken!!
        m.gesture(true, scope, 20); val token = m.currentToken!!
        m.interrupted(voice, "小爱正在处理其他语音任务")
        m.replyPrepared(token, HeadReplyAuthorization.ALLOWED, 21)
        assertFalse(m.active); assertTrue(p.listens.isEmpty())
        assertEquals(listOf("m1"), p.abandoned)
        m.begin(scope, message("m2"), 30)
        m.interrupted(voice, "旧会话中断")
        assertEquals("m2", m.targetId)
    }

    @Test fun callPreemptionRejectsLateAuthorizationBeforeConsultingNewSessionDeadline() {
        val p = Fake(); val m = HeadInteractionMachine(p)
        m.begin(scope, message(), 0); ready(m); m.gesture(true, scope, 20)
        val old = m.currentToken!!
        m.begin(scope, Target("c1", Kind.CALL, "电话", "", "", false, false), 30, announceCall = false)
        val call = m.currentToken!!
        m.replyPrepared(old, HeadReplyAuthorization.ALLOWED, 100_000)
        assertEquals(call, m.currentToken); assertTrue(p.listens.isEmpty())
        assertEquals(listOf("m1"), p.abandoned)
        m.gesture(true, scope, 40)
        assertEquals(Action.ACCEPT, p.actions.single().second)
    }

    @Test fun replacementLockChangeScopeLossAndShakeRevokePendingPreparation() {
        for (cause in 0..3) {
            val p = Fake(); val m = HeadInteractionMachine(p)
            m.begin(scope, message(), 0); ready(m); m.gesture(true, scope, 20)
            val old = m.currentToken!!
            when (cause) {
                0 -> { m.removed("m1"); m.begin(scope, message("m2"), 30) }
                1 -> m.updatePolicy(Policy(locked = true, lockMode = 2))
                2 -> { p.valid = false; m.tick(30) }
                else -> m.gesture(false, scope, 30)
            }
            m.replyPrepared(old, HeadReplyAuthorization.ALLOWED, 31)
            assertTrue(p.listens.isEmpty()); assertTrue(p.actions.isEmpty())
            assertEquals(listOf("m1"), p.abandoned)
        }
    }

    @Test fun successAtDeadlineDoesNotStartAsrAndReversedMappingStillAuthorizes() {
        val p = Fake(); val m = HeadInteractionMachine(p)
        m.updatePolicy(Policy(reversed = true))
        m.begin(scope, message(), 0); ready(m); m.gesture(false, scope, 20)
        assertEquals(1, p.preparations.size)
        m.replyPrepared(m.currentToken!!, HeadReplyAuthorization.ALLOWED, 8_020)
        assertFalse(m.active); assertTrue(p.listens.isEmpty())
    }

    private fun page(id: String = "page", label: String = "号码尾号1234", slot: Int = 1) =
        Target(id, Kind.MESSAGE, "短信", label, "", true, true, HeadReplyOrigin.AUTHENTICATED_PAGE, slot)

    @Test fun pageClickHasNoDraftAndRequiresTwoNodsWithRecipientAndActualSimReadBack() {
        val p = Fake(); val m = HeadInteractionMachine(p)
        assertTrue(m.begin(scope, page(), 0))
        assertEquals("回复短信，号码尾号1234，使用 SIM 卡 2。点头口述回复，摇头取消。", p.speech.single().second)
        m.gesture(true, scope, 5)
        assertTrue(p.preparations.isEmpty()); assertTrue(p.actions.isEmpty())
        ready(m); startDictation(m)
        val asr = m.currentToken!!
        m.recognition(asr, "明天到", 30)
        assertEquals("使用 SIM 卡 2，回复短信给号码尾号1234：明天到。点头发送，摇头取消。", p.speech.last().second)
        m.gesture(true, scope, 31); assertTrue(p.actions.isEmpty())
        m.speechFinished(m.currentToken!!, 40)
        m.gesture(true, scope, 50); m.gesture(true, scope, 51)
        assertEquals(1, p.actions.size); assertEquals("明天到", p.actions.single().third)
    }

    @Test fun readbackAcceptsLastNativeInstantAndExpiresAtTheBridgeDeadline() {
        val p = Fake(); val m = HeadInteractionMachine(p)
        m.begin(scope, message(), 0); ready(m); startDictation(m)
        m.recognition(m.currentToken!!, "测试草稿", 30)
        val voice = m.currentToken!!
        m.tick(30 + 44_999)
        assertEquals(Phase.READBACK, m.phase)
        m.speechFinished(voice, 30 + 44_999)
        assertEquals(Phase.CONFIRM, m.phase); assertTrue(p.actions.isEmpty())
        m.cancel("")
        m.begin(scope, message(), 100_000)
        m.tick(100_000 + me.hyperpods.bridge.head.voice.HeadVoiceTiming.SPEECH_OPERATION_MS)
        assertFalse(m.active)
        assertTrue(p.actions.isEmpty())
    }

    @Test fun pageNeverSpeaksPrivateRecipientWhenLockedInAnyNotificationPolicy() {
        for (mode in 0..2) {
            val p = Fake(); val m = HeadInteractionMachine(p)
            m.updatePolicy(Policy(locked = true, lockMode = mode))
            assertFalse(m.begin(scope, page(), 0))
            assertTrue(p.speech.isEmpty()); assertTrue(p.listens.isEmpty()); assertFalse(p.tracking)
        }
    }

    @Test fun pageCancellationAndReversalPreserveRecipientDraftAndFreshInteraction() {
        val p = Fake(); val m = HeadInteractionMachine(p)
        m.updatePolicy(Policy(reversed = true))
        m.begin(scope, page(label = "点头同学"), 0); ready(m); startDictation(m, nod = false)
        m.recognition(m.currentToken!!, "我会摇头", 30)
        assertEquals("使用 SIM 卡 2，回复短信给点头同学：我会摇头。摇头发送，点头取消。", p.speech.last().second)
        val old = m.currentToken!!
        m.gesture(true, scope, 31)
        assertEquals("已取消本次回复", p.status)
        m.begin(scope, page("new"), 40)
        m.speechFinished(old, 41); m.recognition(old, "旧草稿", 42)
        assertEquals(Phase.ANNOUNCING, m.phase); assertTrue(p.actions.isEmpty())
        assertEquals(listOf("page"), p.abandoned)
    }

    @Test fun pageCannotInterruptAnActiveCallTrialOrMessageAndLockRetiresItsDraft() {
        for (kind in listOf(Kind.CALL, Kind.TEST, Kind.MESSAGE)) {
            val p = Fake(); val m = HeadInteractionMachine(p)
            val first = if (kind == Kind.MESSAGE) message() else Target("busy", kind, "", "", "", false, false)
            m.begin(scope, first, 0)
            assertFalse(m.begin(scope, page(), 1)); assertEquals(first.id, m.targetId)
        }
        val p = Fake(); val m = HeadInteractionMachine(p)
        m.begin(scope, page(), 0); ready(m); startDictation(m)
        val old = m.currentToken!!
        m.updatePolicy(Policy(locked = true, lockMode = 2))
        m.recognition(old, "不能发送", 30)
        assertFalse(m.active); assertTrue(p.actions.isEmpty()); assertEquals(listOf("page"), p.abandoned)
    }
}
