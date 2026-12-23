package me.hyperpods.bridge.head.comms

import me.hyperpods.bridge.head.comms.NativeQqPolicy.Decision
import me.hyperpods.bridge.head.comms.NativeQqPolicy.Detail
import me.hyperpods.bridge.head.comms.NativeQqPolicy.GroupEvidence
import me.hyperpods.bridge.head.comms.NativeQqPolicy.Outcome
import me.hyperpods.bridge.head.comms.NativeQqPolicy.Role
import me.hyperpods.bridge.head.comms.NativeQqPolicy.Simple
import me.hyperpods.bridge.head.comms.NativeQqPolicy.Status
import me.hyperpods.bridge.head.comms.NativeQqPolicy.Update
import org.junit.Assert.*
import org.junit.Test

class NativeQqPolicyTest {
    private val group = 12345L
    private fun detail(role: Role = Role.MEMBER, all: Int = 0, me: Int = 0, exit: Int = 0) =
        Detail(group, role, exit, all, me)
    private fun simple(role: Role = Role.MEMBER, status: Status = Status.KENABLE) = Simple(group, status, role)
    private fun ready(value: Detail = detail(), member: Simple = simple()): GroupEvidence =
        GroupEvidence(group, 10_000L).also {
            val query = it.beginQuery(0L)!!
            it.queryResult(query, listOf(value), 1L)
            it.listUpdate(Update.GETALL, listOf(member))
        }

    @Test fun groupKeyMustBePositiveDecimalAndAgreeWithNonzeroPeerUin() {
        assertEquals(group, NativeQqPolicy.groupCode("12345", group))
        assertEquals(group, NativeQqPolicy.groupCode("0012345", 0L))
        listOf("", "0", "-1", "+1", " 1", "1 ", "1.0", "9223372036854775808").forEach {
            assertNull(NativeQqPolicy.groupCode(it, 0L))
        }
        assertNull(NativeQqPolicy.groupCode("12345", 12346L))
    }

    @Test fun pureTextUsesActualUtf16LimitWithoutTruncation() {
        assertTrue(NativeQqPolicy.textAllowed("a\uD83D\uDE00", 3))
        assertFalse(NativeQqPolicy.textAllowed("a\uD83D\uDE00", 2))
        assertFalse(NativeQqPolicy.textAllowed(" \n", 10))
        assertFalse(NativeQqPolicy.textAllowed("text", null))
        assertFalse(NativeQqPolicy.textAllowed("text", 0))
    }

    @Test fun noListEventOrNothingChangeCannotInventMembership() {
        val evidence = GroupEvidence(group, 10_000L)
        val query = evidence.beginQuery(0L)!!
        evidence.queryResult(query, listOf(detail()), 1L)
        evidence.listUpdate(Update.NOTHINGCHANGE, emptyList())
        assertEquals(Decision.UNKNOWN, evidence.decision(100L, 2L))
    }

    @Test fun emptyDetailCallbackCannotAuthorizeOrMeanLeftGroup() {
        val evidence = GroupEvidence(group, 10_000L)
        evidence.listUpdate(Update.GETALL, listOf(simple()))
        evidence.queryResult(evidence.beginQuery(0L)!!, emptyList(), 1L)
        assertEquals(Decision.UNKNOWN, evidence.decision(100L, 2L))
        evidence.queryResult(evidence.beginQuery(3L)!!, listOf(detail()), 4L)
        assertEquals(Decision.ALLOWED, evidence.decision(100L, 5L))
    }

    @Test fun initialListAndExactDetailMayArriveInEitherOrder() {
        for (listFirst in listOf(false, true)) {
            val evidence = GroupEvidence(group, 10_000L)
            val query = evidence.beginQuery(0L)!!
            if (listFirst) evidence.listUpdate(Update.GETALL, listOf(simple()))
            evidence.queryResult(query, listOf(detail()), 1L)
            if (!listFirst) evidence.listUpdate(Update.GETALL, listOf(simple()))
            assertEquals(Decision.ALLOWED, evidence.authorize(100L, 2L))
        }
    }

    @Test fun fullListMissingTargetClearsKnownMembershipButOtherModifiedGroupDoesNot() {
        val evidence = ready()
        evidence.listUpdate(Update.MODIFIED, listOf(Simple(999L, Status.KENABLE, Role.MEMBER)))
        assertEquals(Decision.ALLOWED, evidence.decision(100L, 2L))
        evidence.listUpdate(Update.REFRESHALL, emptyList())
        assertEquals(Decision.UNKNOWN, evidence.decision(100L, 3L))
    }

    @Test fun groupDisabledStatusStillUsesActualMembershipAndGagPolicy() {
        assertEquals(Decision.ALLOWED, ready(member = simple(status = Status.KDISABLE)).decision(100L, 2L))
        assertEquals(Decision.DENIED, ready(member = simple(status = Status.KDELETE)).decision(100L, 2L))
        assertEquals(Decision.DENIED, ready(member = simple(role = Role.STRANGER)).decision(100L, 2L))
        assertEquals(Decision.UNKNOWN, ready(member = simple(role = Role.ADMIN)).decision(100L, 2L))
        assertEquals(Decision.UNKNOWN, ready(detail(all = 1), simple(Role.ADMIN)).decision(100L, 2L))
        assertEquals(Decision.UNKNOWN, ready(member = simple(Role.STRANGER, Status.UNKNOWN)).decision(100L, 2L))
    }

    @Test fun personalGagUsesServerSecondsSignedTimestampAndThreeSecondMargin() {
        assertEquals(Decision.DENIED, NativeQqPolicy.groupDecision(detail(me = 100), simple(), 102L))
        assertEquals(Decision.ALLOWED, NativeQqPolicy.groupDecision(detail(me = 100), simple(), 103L))
        assertEquals(Decision.ALLOWED, NativeQqPolicy.groupDecision(detail(me = -1), simple(), 100L))
        assertEquals(Decision.UNKNOWN, NativeQqPolicy.groupDecision(detail(), simple(), null))
        assertEquals(Decision.DENIED, NativeQqPolicy.groupDecision(detail(all = -1), simple(), 100L))
        assertEquals(Decision.ALLOWED, NativeQqPolicy.groupDecision(detail(Role.ADMIN, all = -1), simple(Role.ADMIN), 100L))
        assertEquals(Decision.DENIED, NativeQqPolicy.groupDecision(detail(Role.ADMIN, me = 100), simple(Role.ADMIN), 102L))
    }

    @Test fun queryMayAgreeWithItsEarlierDetailEventButCannotOverwriteDifferentEvent() {
        val evidence = GroupEvidence(group, 10_000L)
        evidence.listUpdate(Update.GETALL, listOf(simple()))
        val query = evidence.beginQuery(0L)!!
        evidence.detailChanged(detail())
        evidence.queryResult(query, listOf(detail()), 1L)
        assertEquals(Decision.ALLOWED, evidence.decision(100L, 2L))

        val different = GroupEvidence(group, 10_000L)
        different.listUpdate(Update.GETALL, listOf(simple()))
        val stale = different.beginQuery(0L)!!
        different.detailChanged(detail(me = 10))
        different.queryResult(stale, listOf(detail()), 1L)
        assertEquals(Decision.UNKNOWN, different.decision(100L, 2L))
        val fresh = different.beginQuery(3L)!!
        different.queryResult(fresh, listOf(detail(me = 10)), 4L)
        assertEquals(Decision.ALLOWED, different.decision(100L, 5L))
    }

    @Test fun simpleChangeDuringQueryRejectsEvenReturningToSameFields() {
        val evidence = ready()
        val query = evidence.beginQuery(2L)!!
        evidence.listUpdate(Update.MODIFIED, listOf(simple(Role.ADMIN)))
        evidence.listUpdate(Update.MODIFIED, listOf(simple()))
        evidence.queryResult(query, listOf(detail()), 3L)
        assertEquals(Decision.UNKNOWN, evidence.decision(100L, 4L))
    }

    @Test fun removalAndCancellationCannotBeRevivedByLateAllowedCallbacks() {
        for (cancel in listOf(false, true)) {
            val evidence = GroupEvidence(group, 10_000L)
            evidence.listUpdate(Update.GETALL, listOf(simple()))
            val query = evidence.beginQuery(0L)!!
            if (cancel) evidence.cancel() else evidence.listUpdate(Update.REMOVE, listOf(simple()))
            evidence.queryResult(query, listOf(detail()), 1L)
            evidence.listUpdate(Update.GETALL, listOf(simple()))
            assertEquals(Decision.DENIED, evidence.authorize(100L, 2L))
            assertNull(evidence.beginQuery(3L))
        }
    }

    @Test fun changedPolicyAfterAuthorizationCancelsOldGrantEvenIfAllowedAgain() {
        val evidence = ready()
        assertEquals(Decision.ALLOWED, evidence.authorize(100L, 2L))
        evidence.detailChanged(detail()) // duplicate event does not revoke.
        assertTrue(evidence.authorizationValid(100L, 3L))
        evidence.detailChanged(detail(me = 10)) // expired gag is still a new policy revision.
        assertFalse(evidence.authorizationValid(100L, 4L))
        evidence.detailChanged(detail())
        assertEquals(Decision.DENIED, evidence.authorize(100L, 5L))
    }

    @Test fun contradictoryDuplicateResultsAndUnknownEnumsNeverAuthorize() {
        val evidence = GroupEvidence(group, 10_000L)
        evidence.listUpdate(Update.GETALL, listOf(simple()))
        evidence.queryResult(evidence.beginQuery(0L)!!, listOf(detail(), detail(Role.ADMIN)), 1L)
        assertEquals(Decision.UNKNOWN, evidence.decision(100L, 2L))
        assertEquals(Decision.UNKNOWN, ready(detail(Role.UNKNOWN)).decision(100L, 2L))
        assertEquals(Decision.UNKNOWN, ready(member = simple(status = Status.UNKNOWN)).decision(100L, 2L))
        val duplicate = GroupEvidence(group, 10_000L)
        duplicate.listUpdate(Update.GETALL, listOf(simple()))
        duplicate.queryResult(duplicate.beginQuery(0L)!!, listOf(detail(), detail()), 1L)
        assertEquals(Decision.UNKNOWN, duplicate.decision(100L, 2L))
    }

    @Test fun exactQueryIsSingleFlightAndBoundedRatherThanEventDrivenRetryLoop() {
        val evidence = GroupEvidence(group, 10L)
        val first = evidence.beginQuery(0L)!!
        assertNull(evidence.beginQuery(1L))
        evidence.queryResult(first, emptyList(), 2L)
        val last = evidence.beginQuery(3L)!!
        evidence.queryResult(first, listOf(detail()), 4L) // stale query cannot consume the live one.
        assertNull(evidence.beginQuery(5L))
        evidence.queryResult(last, emptyList(), 6L)
        assertNull(evidence.beginQuery(7L))
        assertNull(GroupEvidence(group, 10L).beginQuery(10L))
    }

    @Test fun explicitRefreshAndDeadlineDoNotReuseAnOldAllowance() {
        val evidence = ready()
        assertEquals(Decision.ALLOWED, evidence.decision(100L, 2L))
        val refresh = evidence.beginQuery(3L)!!
        assertEquals(Decision.UNKNOWN, evidence.decision(100L, 4L))
        evidence.queryResult(refresh, listOf(detail()), 5L)
        assertEquals(Decision.ALLOWED, evidence.authorize(100L, 6L))
        assertFalse(evidence.authorizationValid(100L, 10_000L))
    }

    @Test fun nativeResultStagesDoNotDowngradeConfirmationOrRetryUnknown() {
        val sent = NativeQqPolicy.SendOutcome()
        assertEquals(Outcome.SUBMITTED, sent.operationResult(0))
        assertEquals(Outcome.CONFIRMED, sent.sendStatus(2))
        assertEquals(Outcome.CONFIRMED, sent.operationResult(0))
        assertEquals(Outcome.CONFIRMED, sent.finishTimeout())
        val failed = NativeQqPolicy.SendOutcome()
        assertEquals(Outcome.FAILED, failed.sendError())
        assertEquals(Outcome.FAILED, failed.operationResult(0))
        val unknown = NativeQqPolicy.SendOutcome()
        assertEquals(Outcome.UNKNOWN, unknown.finishUnknown())
        assertEquals(Outcome.UNKNOWN, unknown.sendStatus(3))
    }

    @Test fun deadlineDistinguishesPositiveSubmissionFromNoKnownResult() {
        val pending = NativeQqPolicy.SendOutcome()
        assertNull(pending.sendStatus(999))
        assertEquals(Outcome.SUBMITTED, pending.sendStatus(1))
        assertEquals(Outcome.SUBMITTED, pending.finishTimeout())
        assertEquals(Outcome.UNKNOWN, NativeQqPolicy.SendOutcome().finishTimeout())
        assertEquals(Outcome.FAILED, NativeQqPolicy.SendOutcome().operationResult(-1))
        assertEquals(Outcome.FAILED, NativeQqPolicy.SendOutcome().sendStatus(0))
    }
}
