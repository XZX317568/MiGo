package me.hyperpods.bridge.head.comms

import android.app.Application
import androidx.core.app.NotificationCompat
import com.tencent.common.app.BaseApplicationImpl
import com.tencent.qqnt.kernel.api.impl.WrapperSession
import com.tencent.qqnt.kernel.nativeinterface.*
import com.tencent.qqnt.kernelpublic.nativeinterface.Contact
import com.tencent.qqnt.kernelpublic.nativeinterface.MemberRole
import com.tencent.qqnt.notification.struct.MsgNotifyItem
import com.tencent.qqnt.notification.struct.RecentContactInfo
import de.robv.android.xposed.XposedHelpers
import mqq.app.AppRuntime
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Runs installed candidate hooks and the actual private ReplyTarget through the real host Binder. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    shadows = [HeadSecurityServiceShadow::class])
@LooperMode(LooperMode.Mode.PAUSED)
class NativeQqAdapterReplayTest {
    private lateinit var env: NativeQqReplayEnvironment
    // Register the token consumer first: publication safety must depend on explicit hook priority.
    @Before fun setUp() { env = NativeQqReplayEnvironment(withAdapter = true, runtimeHooksFirst = true) }
    @After fun tearDown() { env.close() }

    private fun prepared(publication: NativeQqReplayPublication = NativeQqReplayPublication(env)): NativeCommsRuntime.Target {
        val target = requireNotNull(publication.captureAndPost())
        assertTrue(target.valid())
        assertEquals(listOf(HeadCommsProtocol.AUTH_ALLOWED), prepare(target))
        return target
    }

    private fun prepare(target: NativeCommsRuntime.Target): List<Int> {
        val results = mutableListOf<Int>()
        env.host.prepareReply(target.id, object : IHeadCommsAuthorization.Stub() {
            override fun completed(authorization: Int) { results += authorization }
        })
        env.idle()
        return results
    }

    private fun queue(target: NativeCommsRuntime.Target, text: String = "Replay reply"): MutableList<Int> {
        val results = mutableListOf<Int>()
        env.host.perform(target.id, HeadCommsProtocol.REPLY, text, object : IHeadCommsResult.Stub() {
            override fun completed(outcome: Int) { results += outcome }
        })
        env.idle()
        return results
    }

    private fun record(entry: IKernelMsgService.CppProxy.Entry, status: Int) =
        MsgRecord(entry.id, entry.contact.chatType, entry.contact.peerUid, status)

    @Test fun originalSourceProcessorBuilderNotificationAndAsynchronousNotifyCreateOneTarget() {
        val p = NativeQqReplayPublication(env)
        p.capture()
        val target = requireNotNull(p.target())
        assertFalse("Facade capture alone is not a posted notification", target.valid())
        p.post()
        assertTrue(target.valid()); assertTrue(env.runtime.owns(target)); assertTrue(env.host.isValid(target.id))
        assertEquals(setOf(HeadCommsProtocol.TOKEN), p.notification.extras.keySet().filter { it.startsWith("me.hyperpods") }.toSet())
        assertEquals(0, env.systemPassQueries)
    }

    @Test fun recentContactPathPreservesOriginalSourceAndMessageTuple() {
        val p = NativeQqReplayPublication(env, recent = true)
        val target = prepared(p)
        p.recentInfo.msgUniqueId = "replaced-message"
        assertFalse(target.valid())
        val result = queue(target)
        assertEquals(listOf(HeadCommsProtocol.FAILED), result)
        assertTrue(env.kernel.msg.queued.isEmpty())
    }

    @Test fun copiedSourceProcessorOwnerAndBuilderSourceCannotAcquireProvenance() {
        val source = NativeQqReplayPublication(env).apply { frameSource = MsgNotifyItem() }
        assertNull(source.captureAndPost()); assertNull(source.token())
        val processor = NativeQqReplayPublication(env).apply { processorOwner = AppRuntime() }
        assertNull(processor.captureAndPost()); assertNull(processor.token())
        val peer = NativeQqReplayPublication(env).apply { processorPeer.peerUid = "another-peer" }
        assertNull(peer.captureAndPost()); assertNull(peer.token())
        val builder = NativeQqReplayPublication(env).apply { builderSource = MsgNotifyItem() }
        assertNull(builder.captureAndPost()); assertNull(builder.token())
        val recent = NativeQqReplayPublication(env, recent = true).apply { builderSource = RecentContactInfo(original.msgInfo) }
        assertNull(recent.captureAndPost()); assertNull(recent.token())
    }

    @Test fun copiedBuilderAndFacadeNotificationCannotAcquireProvenance() {
        val differentBuilder = NativeQqReplayPublication(env).apply {
            actualBuilder = NotificationCompat.Builder(env.context, structure.channel).setSmallIcon(android.R.drawable.ic_dialog_info)
        }
        assertNull(differentBuilder.captureAndPost())
        val copied = NativeQqReplayPublication(env).apply { copyAtFacade = true }
        assertNull(copied.captureAndPost())
    }

    @Test fun copiedNotificationTokenCannotTransferOriginalPublicationEligibility() {
        val p = NativeQqReplayPublication(env)
        val target = requireNotNull(p.captureAndPost())
        val copy = p.notification.clone()
        assertEquals(target.id, copy.extras.getString(HeadCommsProtocol.TOKEN))
        p.post(copy)
        assertNull(copy.extras.getString(HeadCommsProtocol.TOKEN))
        assertFalse(env.runtime.owns(target)); assertFalse(env.host.isValid(target.id))
        assertEquals(listOf(HeadCommsProtocol.AUTH_EXPIRED), prepare(target))
        assertEquals(listOf(HeadCommsProtocol.FAILED), queue(target))
        assertTrue(env.kernel.msg.queued.isEmpty()); assertTrue(env.nativeMsg.sends.isEmpty())
    }

    @Test fun copiedNotificationAtDifferentIdOrTagPreservesOriginalReplyThroughNativeEntry() {
        val p = NativeQqReplayPublication(env)
        val target = requireNotNull(p.captureAndPost())
        val otherId = p.notification.clone()
        val otherTag = p.notification.clone()
        p.post(otherId, id = p.structure.notificationId + 1)
        p.post(otherTag, tag = "copy-only")
        assertNull(otherId.extras.getString(HeadCommsProtocol.TOKEN))
        assertNull(otherTag.extras.getString(HeadCommsProtocol.TOKEN))
        assertSame(target, env.target(target.id))
        assertEquals(target.id, p.token())
        assertTrue(env.runtime.owns(target)); assertTrue(env.host.isValid(target.id))
        assertEquals(listOf(HeadCommsProtocol.AUTH_ALLOWED), prepare(target))
        val result = queue(target)
        env.kernel.msg.deliver(); env.kernel.msg.deliver()
        val entry = env.nativeMsg.sends.single()
        assertEquals(p.original.msgInfo.peerUid, entry.contact.peerUid)
        env.nativeMsg.listeners.values.single().onAddSendMsg(record(entry, 2)); env.idle()
        assertEquals(listOf(HeadCommsProtocol.CONFIRMED), result)
    }

    @Test fun retiredCopyPublicationAndCancellationCannotRetireALaterValidTarget() {
        val old = NativeQqReplayPublication(env)
        val retired = requireNotNull(old.captureAndPost())
        val savedCopy = old.notification.clone()
        old.retract()
        val next = NativeQqReplayPublication(env)
        val target = requireNotNull(next.captureAndPost())
        assertNotEquals(retired.id, target.id)
        assertEquals(retired.id, savedCopy.extras.getString(HeadCommsProtocol.TOKEN))
        old.post(savedCopy, tag = "retired-copy")
        XposedHelpers.callMethod(old.manager, "cancel", "retired-copy", old.structure.notificationId)
        env.idle()
        assertNull(env.target(retired.id)); assertFalse(env.host.isValid(retired.id))
        assertEquals(listOf(HeadCommsProtocol.AUTH_EXPIRED), prepare(retired))
        assertEquals(listOf(HeadCommsProtocol.FAILED), queue(retired))
        assertTrue(env.kernel.msg.queued.isEmpty()); assertTrue(env.nativeMsg.sends.isEmpty())
        assertSame(target, env.target(target.id)); assertEquals(target.id, next.token())
        assertTrue(env.runtime.owns(target)); assertTrue(env.host.isValid(target.id))
        assertEquals(listOf(HeadCommsProtocol.AUTH_ALLOWED), prepare(target))
        val result = queue(target)
        env.kernel.msg.deliver()
        val entry = env.nativeMsg.sends.single()
        env.nativeMsg.listeners.values.single().onAddSendMsg(record(entry, 2)); env.idle()
        assertEquals(listOf(HeadCommsProtocol.CONFIRMED), result)
    }

    @Test fun mismatchedNotifyIdOrTagRetiresCapturedTarget() {
        val wrongId = NativeQqReplayPublication(env)
        wrongId.capture(); val first = requireNotNull(wrongId.target())
        wrongId.post(id = 82)
        assertFalse(env.runtime.owns(first)); assertNull(wrongId.token())
        val tagged = NativeQqReplayPublication(env)
        tagged.capture(); val second = requireNotNull(tagged.target())
        tagged.post(tag = "unexpected-tag")
        assertFalse(env.runtime.owns(second)); assertNull(tagged.token())
    }

    @Test fun actualFreeformRemoteInputKeepsItsOriginalPendingIntentAndTakesPrecedence() {
        val p = NativeQqReplayPublication(env).apply { remoteInput = true }
        assertNull(p.captureAndPost()); assertNull(p.token())
        assertTrue(p.notification.actions.single().remoteInputs.single().allowFreeFormInput)
        val originalPendingIntent = p.notification.actions.single().actionIntent
        assertNotNull(originalPendingIntent)
        assertTrue(env.kernel.msg.queued.isEmpty())
        // A token created by the shared RemoteInput guard is not a dedicated-adapter token.
        env.runtime.captureReplyGuard(p.notification)
        val guard = requireNotNull(p.target())
        p.post()
        assertEquals(guard.id, p.token()); assertTrue(env.runtime.owns(guard))
        assertSame(originalPendingIntent, p.notification.actions.single().actionIntent)
    }

    @Test fun addingRemoteInputBeforeNotifyRevokesTheEarlierDedicatedCapture() {
        val p = NativeQqReplayPublication(env)
        p.capture(); val target = requireNotNull(p.target())
        val action = p.replyAction()
        p.notification.actions = arrayOf(action)
        p.post()
        assertFalse(env.runtime.owns(target)); assertNull(p.token())
        assertSame(action.actionIntent, p.notification.actions.single().actionIntent)
    }

    @Test fun replacementAndRetractionCancelOriginalNotificationTarget() {
        val first = NativeQqReplayPublication(env)
        val old = requireNotNull(first.captureAndPost())
        val next = NativeQqReplayPublication(env)
        val replacement = requireNotNull(next.captureAndPost())
        assertFalse(env.runtime.owns(old)); assertTrue(env.runtime.owns(replacement))
        next.retract()
        assertFalse(env.runtime.owns(replacement)); assertFalse(env.host.isValid(replacement.id))
    }

    @Test fun recallAndMutatedOriginalMessageNeverStartAReply() {
        val recalled = NativeQqReplayPublication(env)
        val first = prepared(recalled)
        XposedHelpers.callMethod(recalled.facade, "G", env.owner, recalled.original, true)
        assertFalse(env.runtime.owns(first))
        val mutated = NativeQqReplayPublication(env)
        val second = prepared(mutated)
        mutated.original.msgInfo.peerUid = "other-recipient"
        assertFalse(second.valid())
        assertEquals(listOf(HeadCommsProtocol.FAILED), queue(second))
        assertTrue(env.kernel.msg.queued.isEmpty())
    }

    @Test fun cancelBeforeDelayedLambdaBlocksNativeEvenBeforeMainRemoval() {
        val target = prepared()
        val result = queue(target)
        assertEquals(1, env.kernel.msg.queued.size); assertTrue(env.nativeMsg.sends.isEmpty())
        env.host.cancel(target.id) // Gate invalidation occurs at Binder arrival.
        env.kernel.msg.deliver()
        env.idle()
        assertEquals(listOf(HeadCommsProtocol.FAILED), result)
        assertTrue(env.nativeMsg.sends.isEmpty()); assertTrue(env.nativeMsg.listeners.isEmpty())
        env.kernel.msg.deliver()
        env.advance(8_000L)
        assertEquals(listOf(HeadCommsProtocol.FAILED), result); assertTrue(env.nativeMsg.sends.isEmpty())
    }

    @Test fun duplicateLambdaAndNativeCallbackEnterOnlyOnceWithoutDowngradingTheResult() {
        val target = prepared(); val result = queue(target)
        env.kernel.msg.deliver(); env.kernel.msg.deliver()
        val entry = env.nativeMsg.sends.single()
        XposedHelpers.callMethod(env.nativeMsg, "sendMsg", entry.id, entry.contact, entry.elements, HashMap<Int, Any>(), entry.callback)
        assertEquals(1, env.nativeMsg.sends.size); assertTrue(result.isEmpty())
        entry.callback.onResult(0, "unused")
        env.nativeMsg.listeners.values.single().onAddSendMsg(record(entry, 2))
        env.idle()
        assertEquals(listOf(HeadCommsProtocol.CONFIRMED), result)
        env.kernel.msg.deliver(); entry.callback.onResult(9, "late failure")
        assertEquals(listOf(HeadCommsProtocol.CONFIRMED), result); assertEquals(1, env.nativeMsg.sends.size)
    }

    @Test fun alteredContactListAndTextAreRejectedAtTheQueuedEntry() {
        val changes: List<(com.tencent.qqnt.kernel.api.impl.`MsgService$sendMsg$1`) -> Unit> = listOf(
            { it.`$peer` = Contact(1, "friend-original", "") },
            { it.`$peer`.peerUid = "different-recipient" },
            { it.`$msgElements` = ArrayList(it.`$msgElements`) },
            { it.`$msgElements`.single().textElement.content = "altered text" },
            { it.`$msgId`++ },
        )
        changes.forEachIndexed { index, change ->
            val result = queue(prepared())
            change(env.kernel.msg.queued[index].lambda)
            env.kernel.msg.deliver(index); env.idle()
            assertEquals(listOf(HeadCommsProtocol.FAILED), result)
            assertTrue(env.nativeMsg.sends.isEmpty())
        }
    }

    @Test fun originalAccountAndWrapperReplacementExpirePendingReply() {
        val first = queue(prepared())
        BaseApplicationImpl.owner = AppRuntime()
        env.kernel.msg.deliver(); env.idle()
        assertEquals(listOf(HeadCommsProtocol.FAILED), first); assertTrue(env.nativeMsg.sends.isEmpty())
        BaseApplicationImpl.owner = env.owner
        val second = queue(prepared())
        val old = env.nativeMsg
        env.kernel.wrapperSession = WrapperSession("replacement-session")
        env.kernel.msg.deliver(1); env.idle()
        assertEquals(listOf(HeadCommsProtocol.FAILED), second); assertTrue(old.sends.isEmpty())
        assertTrue(env.kernel.wrapperSession!!.msg.sends.isEmpty())
    }

    @Test fun nativeReplacementAndDestroyedReceiverCannotReceivePendingSend() {
        val first = queue(prepared())
        val original = env.nativeMsg
        val replacement = IKernelMsgService.CppProxy()
        env.kernel.wrapperSession!!.msg = replacement
        env.kernel.msg.deliver(); env.idle()
        assertEquals(listOf(HeadCommsProtocol.FAILED), first)
        assertTrue(original.sends.isEmpty()); assertTrue(replacement.sends.isEmpty())
        env.kernel.wrapperSession!!.msg = original
        val second = queue(prepared())
        original.destroyed.set(true)
        env.kernel.msg.deliver(1); env.idle()
        assertEquals(listOf(HeadCommsProtocol.FAILED), second); assertTrue(original.sends.isEmpty())
    }

    @Test fun finalSystemPassLossStopsAlreadyQueuedSend() {
        val result = queue(prepared())
        assertEquals(2, env.systemPassQueries) // prepare and host perform
        env.systemPass = false
        env.kernel.msg.deliver(); env.idle()
        assertEquals(3, env.systemPassQueries); assertEquals(listOf(HeadCommsProtocol.FAILED), result)
        assertTrue(env.nativeMsg.sends.isEmpty())
    }

    @Test fun finalNativeEntryRechecksPayloadAndReceiverAfterQueuedEntryWasAllowed() {
        val first = queue(prepared())
        env.kernel.msg.beforeNative = {
            env.kernel.msg.queued[0].lambda.`$msgElements`.single().textElement.content = "changed inside host lambda"
        }
        env.kernel.msg.deliver(); env.idle()
        assertEquals(listOf(HeadCommsProtocol.FAILED), first); assertTrue(env.nativeMsg.sends.isEmpty())
        val second = queue(prepared())
        val replacement = IKernelMsgService.CppProxy()
        env.kernel.msg.beforeNative = { env.kernel.wrapperSession!!.msg = replacement }
        env.kernel.msg.deliver(1); env.idle()
        assertEquals(listOf(HeadCommsProtocol.FAILED), second)
        assertTrue(env.nativeMsg.sends.isEmpty()); assertTrue(replacement.sends.isEmpty())
    }

    @Test fun groupTargetWaitsForOriginalPolicyThenSendsToTheOriginalGroup() {
        val p = NativeQqReplayPublication(env, group = true)
        val target = requireNotNull(p.captureAndPost())
        val status = mutableListOf<Int>()
        env.host.prepareReply(target.id, object : IHeadCommsAuthorization.Stub() {
            override fun completed(authorization: Int) { status += authorization }
        })
        env.idle(); assertTrue(status.isEmpty())
        authorizeGroup()
        assertEquals(listOf(HeadCommsProtocol.AUTH_ALLOWED), status)
        val result = queue(target); env.kernel.msg.deliver()
        val entry = env.nativeMsg.sends.single()
        assertEquals(2, entry.contact.chatType); assertEquals("12345", entry.contact.peerUid)
        env.nativeMsg.listeners.values.single().onAddSendMsg(record(entry, 2)); env.idle()
        assertEquals(listOf(HeadCommsProtocol.CONFIRMED), result)
        assertTrue(env.group.listeners.isEmpty())
    }

    @Test fun groupRevocationAfterPreparationCancelsAlreadyQueuedSend() {
        val target = requireNotNull(NativeQqReplayPublication(env, group = true).captureAndPost())
        env.host.prepareReply(target.id, object : IHeadCommsAuthorization.Stub() {
            override fun completed(authorization: Int) { assertEquals(HeadCommsProtocol.AUTH_ALLOWED, authorization) }
        })
        env.idle(); authorizeGroup()
        val result = queue(target)
        env.group.listeners.values.single().onGroupDetailInfoChange(GroupDetailInfo().apply {
            groupCode = 12345L; cmdUinPrivilege = MemberRole.MEMBER; shutUpAllTimestamp = 1
        })
        env.kernel.msg.deliver(); env.idle()
        assertFalse(env.runtime.owns(target)); assertEquals(listOf(HeadCommsProtocol.FAILED), result)
        assertTrue(env.nativeMsg.sends.isEmpty()); assertTrue(env.group.listeners.isEmpty())
    }

    private fun authorizeGroup() {
        env.group.listeners.values.single().onGroupListUpdate(GroupListUpdateType.GETALL, arrayListOf(GroupSimpleInfo().apply {
            groupCode = 12345L; groupStatus = GroupStatus.KENABLE; memberRole = MemberRole.MEMBER
        }))
        env.group.queries.single().second.onResult(arrayListOf(GroupDetailInfo().apply {
            groupCode = 12345L; cmdUinPrivilege = MemberRole.MEMBER
        }))
        env.idle()
    }

    @Test fun confirmationBeforeAddCallbackRemainsConfirmedAndOtherMessageIdsAreIgnored() {
        val result = queue(prepared()); env.kernel.msg.deliver()
        val entry = env.nativeMsg.sends.single(); val listener = env.nativeMsg.listeners.values.single()
        listener.onAddSendMsg(record(entry, 2).apply { msgId++ })
        listener.onAddSendMsg(record(entry, 2).apply { peerUid = "other-peer" })
        assertTrue(result.isEmpty())
        listener.onMsgInfoListUpdate(arrayListOf(record(entry, 2)))
        entry.callback.onResult(0, "unused"); entry.callback.onResult(7, "late")
        env.idle()
        assertEquals(listOf(HeadCommsProtocol.CONFIRMED), result); assertTrue(env.nativeMsg.listeners.isEmpty())
    }

    @Test fun submittedAndAbsentCallbacksHaveDistinctBoundedResultsWithoutRetry() {
        val submitted = queue(prepared()); env.kernel.msg.deliver()
        env.nativeMsg.sends[0].callback.onResult(0, "unused")
        env.advance(5_499L); assertTrue(submitted.isEmpty())
        env.advance(1L); assertEquals(listOf(HeadCommsProtocol.SUBMITTED), submitted)
        val unknown = queue(prepared()); env.kernel.msg.deliver(1)
        env.advance(5_500L)
        assertEquals(listOf(HeadCommsProtocol.UNKNOWN), unknown)
        assertEquals(2, env.nativeMsg.sends.size); assertEquals(2, env.kernel.msg.queued.size)
    }

    @Test fun callbackBeforeNativeEntryCannotClaimSubmissionOrLeaveAnExecutableLambda() {
        val result = queue(prepared())
        env.kernel.msg.queued.single().callback.onResult(0, "premature")
        env.idle(); env.kernel.msg.deliver()
        assertEquals(listOf(HeadCommsProtocol.UNKNOWN), result)
        assertTrue(env.nativeMsg.sends.isEmpty())
    }

    @Test fun postSubmitCancellationRetainsOnlyBoundedResultObservation() {
        val target = prepared(); val result = queue(target); env.kernel.msg.deliver()
        val entry = env.nativeMsg.sends.single(); val listener = env.nativeMsg.listeners.values.single()
        env.host.cancel(target.id); env.idle()
        assertFalse(env.runtime.owns(target)); assertEquals(1, env.nativeMsg.listeners.size)
        env.kernel.msg.deliver(); assertEquals(1, env.nativeMsg.sends.size)
        listener.onAddSendMsg(record(entry, 3)); env.idle()
        assertEquals(listOf(HeadCommsProtocol.CONFIRMED), result); assertTrue(env.nativeMsg.listeners.isEmpty())
    }

    @Test fun explicitSendFailureAndLostSessionRemainTerminalWithoutRetry() {
        val failed = queue(prepared()); env.kernel.msg.deliver()
        val entry = env.nativeMsg.sends.single()
        env.nativeMsg.listeners.values.single().onSendMsgError(entry.id, entry.contact); env.idle()
        assertEquals(listOf(HeadCommsProtocol.FAILED), failed)
        val unknown = queue(prepared()); env.kernel.msg.deliver(1)
        val second = env.nativeMsg.sends[1]
        env.owner.uid = "replaced-uid"
        second.callback.onResult(0, "unused"); env.idle()
        assertEquals(listOf(HeadCommsProtocol.UNKNOWN), unknown)
        assertEquals(2, env.nativeMsg.sends.size)
    }

    @Test fun cancelInsideNativeListenerRegistrationRemovesTheLateHandleAndNeverQueues() {
        val target = prepared()
        env.nativeMsg.onAdd = { env.runtime.remove(target.id) }
        val result = queue(target)
        assertEquals(listOf(HeadCommsProtocol.FAILED), result)
        assertTrue(env.nativeMsg.listeners.isEmpty()); assertEquals(listOf(1L), env.nativeMsg.removed)
        assertTrue(env.kernel.msg.queued.isEmpty()); assertTrue(env.nativeMsg.sends.isEmpty())
    }
}
