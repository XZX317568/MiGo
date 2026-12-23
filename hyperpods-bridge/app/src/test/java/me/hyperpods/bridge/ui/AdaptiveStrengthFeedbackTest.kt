package me.hyperpods.bridge.ui

import me.hyperpods.bridge.protocol.AdaptiveStrengthReadback
import org.junit.Assert.*
import org.junit.Test

class AdaptiveStrengthFeedbackTest {
    @Test fun anOlderFailureCannotRejectTheNewerChoiceAfterItsDisplayTimeout() {
        val state = AdaptiveStrengthFeedback()
        state.observe(report(50))
        val old = state.begin(65, 50, 200)
        val current = state.begin(80, 65, 300)
        assertEquals(80, state.display(50, 1600).value)
        state.rejected(old)
        assertEquals(80, state.display(50, 1601).value)
        state.rejected(current)
        assertEquals(50, state.display(50, 1602).value)
    }

    @Test fun clearingTheSessionDoesNotReuseACompletionToken() {
        val state = AdaptiveStrengthFeedback()
        val old = state.begin(65, 50, 200)
        state.clear()
        state.begin(80, 50, 300)
        state.rejected(old)
        assertEquals(80, state.display(50, 301).value)
    }

    private fun report(value: Int, sequence: Long = 1, session: Long = 1, at: Long = 100) =
        AdaptiveStrengthReadback(session, sequence, at, value, value)

    /**
     * 2026-10-15 用户实测后改的口径：耳机不为每次写入回报 0x2E，所以**超时不再回退到旧回报**，
     * 也不再打「耳机未确认」——拖完那个值就留着（旧行为是 6 秒后弹回原处 + 一行报错）。
     */
    @Test fun localWriteCannotConfirmItselfButTimeoutKeepsTheSubmittedValue() {
        val state = AdaptiveStrengthFeedback()
        state.observe(report(50))
        state.begin(70, 50, 200)
        assertEquals(AdaptiveStrengthFeedback.Phase.PENDING, state.display(70, 201).phase)
        assertEquals(70, state.display(70, 6199).value)
        assertEquals(AdaptiveStrengthFeedback.Display(70, 50, AdaptiveStrengthFeedback.Phase.EDITOR),
            state.display(70, 6200))
        assertFalse(state.isPending)
    }

    @Test fun onlyFreshSameSessionTargetConfirms() {
        val state = AdaptiveStrengthFeedback()
        state.observe(report(50))
        state.begin(70, 50, 200)
        assertFalse(state.observe(report(70)))
        assertEquals(AdaptiveStrengthFeedback.Phase.PENDING, state.display(70, 201).phase)
        state.observe(report(70, sequence = 2, at = 250))
        assertEquals(AdaptiveStrengthFeedback.Display(70, 70, AdaptiveStrengthFeedback.Phase.REPORTED),
            state.display(70, 7000))
    }

    @Test fun newerButPreRequestObservationDoesNotConfirm() {
        val state = AdaptiveStrengthFeedback()
        state.observe(report(50))
        state.begin(70, 50, 200)
        state.observe(report(70, sequence = 2, at = 199))
        assertEquals(AdaptiveStrengthFeedback.Phase.PENDING, state.display(70, 201).phase)
    }

    /**
     * 在途请求期间，报来一个**别的**值（多半是上一次写入的迟到回报）不许抢走用户的选择：
     * 显示仍是本地目标，但设备值如实记在 reported 里（UI 需要时能拿到）。
     */
    @Test fun aMismatchingReportDoesNotStealThePendingLocalChoice() {
        val state = AdaptiveStrengthFeedback()
        state.observe(report(50))
        state.begin(70, 50, 200)
        state.observe(report(40, sequence = 2, at = 250))
        assertEquals(70, state.display(70, 300).value)
        val settled = state.display(70, 6200)
        assertEquals(70, settled.value)
        assertEquals(40, settled.reported)
        assertEquals(AdaptiveStrengthFeedback.Phase.EDITOR, settled.phase)
    }

    @Test fun newPhysicalSessionCancelsPendingAndRejectsOldReports() {
        val state = AdaptiveStrengthFeedback()
        state.observe(report(50))
        state.begin(70, 50, 200)
        state.observe(report(30, sequence = 2, session = 2, at = 250))
        assertEquals(30, state.display(70, 7000).value)
        assertEquals(AdaptiveStrengthFeedback.Phase.REPORTED, state.display(70, 7000).phase)
        assertFalse(state.observe(report(70, sequence = 100, session = 1, at = 300)))
    }

    @Test fun rejectedWriteAndDisconnectDoNotLeaveProvisionalValue() {
        val state = AdaptiveStrengthFeedback()
        state.observe(report(50))
        val request = state.begin(70, 50, 200)
        state.rejected(request)
        assertEquals(50, state.display(70, 300).value)
        state.clear()
        assertEquals(AdaptiveStrengthFeedback.Display(35, null, AdaptiveStrengthFeedback.Phase.UNKNOWN),
            state.display(35, 7000))
    }

    /** 一次物理观测都没有时，也要显示用户提交的值（reported 仍为 null，如实区分）。 */
    @Test fun missingInitialReportStillShowsTheSubmittedValue() {
        val state = AdaptiveStrengthFeedback()
        state.begin(70, 50, 200)
        assertEquals(AdaptiveStrengthFeedback.Display(70, null, AdaptiveStrengthFeedback.Phase.EDITOR),
            state.display(70, 6200))
    }

    @Test fun continuousEditsWithoutAReportKeepTheLastEdit() {
        val state = AdaptiveStrengthFeedback()
        state.begin(60, 50, 200)
        state.begin(70, state.display(60, 300).value, 300)
        state.begin(80, state.display(70, 400).value, 400)
        assertEquals(AdaptiveStrengthFeedback.Display(80, null, AdaptiveStrengthFeedback.Phase.EDITOR),
            state.display(80, 6400))
        // 被拒的那次才算没生效 → 回到已知的 fallback
        val request = state.begin(65, state.display(80, 6500).value, 6500)
        state.rejected(request)
        assertEquals(50, state.display(80, 6600).value)
    }

    @Test fun firstPhysicalReportCanConfirmARequestWithoutBaseline() {
        val state = AdaptiveStrengthFeedback()
        state.begin(70, 50, 200)
        state.observe(report(70, at = 250))
        assertEquals(AdaptiveStrengthFeedback.Phase.REPORTED, state.display(70, 300).phase)
    }

    @Test fun lateReportReplacesWarningAndExternalChangeRemainsAuthoritative() {
        val state = AdaptiveStrengthFeedback()
        state.observe(report(50))
        state.begin(70, 50, 200)
        state.display(70, 6200)
        state.observe(report(70, sequence = 2, at = 6500))
        assertEquals(AdaptiveStrengthFeedback.Phase.REPORTED, state.display(70, 6600).phase)
        state.observe(report(25, sequence = 3, at = 6700))
        assertEquals(25, state.display(70, 6800).value)
    }

    @Test fun newerIntentSupersedesEarlierConfirmation() {
        val state = AdaptiveStrengthFeedback()
        state.observe(report(50))
        state.begin(70, 50, 200)
        state.begin(80, 70, 300)
        state.observe(report(70, sequence = 2, at = 350))
        assertEquals(80, state.display(80, 400).value)
        assertEquals(AdaptiveStrengthFeedback.Phase.PENDING, state.display(80, 400).phase)
        state.observe(report(80, sequence = 3, at = 450))
        assertEquals(AdaptiveStrengthFeedback.Phase.REPORTED, state.display(80, 500).phase)
    }
}
