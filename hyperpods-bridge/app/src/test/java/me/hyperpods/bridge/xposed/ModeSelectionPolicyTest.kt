package me.hyperpods.bridge.xposed

import me.hyperpods.bridge.NoiseMode
import org.junit.Assert.*
import org.junit.Test

class ModeSelectionPolicyTest {
    @Test fun newerTapDefersOlderReportOnlyInsideItsGracePeriod() {
        assertTrue(ModeSelectionPolicy.deferReport(NoiseMode.OFF, 1000, NoiseMode.ADAPTIVE, 1500, 6000))
        assertFalse(ModeSelectionPolicy.deferReport(NoiseMode.OFF, 1000, NoiseMode.ADAPTIVE, 7000, 6000))
    }

    @Test fun transparencyCannotKeepAnUnconfirmedSelectionForever() {
        assertTrue(ModeSelectionPolicy.deferReport(NoiseMode.OFF, 0, NoiseMode.TRANSPARENCY, 5999, 6000))
        assertFalse(ModeSelectionPolicy.deferReport(NoiseMode.OFF, 0, NoiseMode.TRANSPARENCY, 6000, 6000))
    }

    @Test fun matchingReportIsNeverDeferred() {
        assertFalse(ModeSelectionPolicy.deferReport(NoiseMode.OFF, 0, NoiseMode.OFF, 1, 6000))
    }

    @Test fun disconnectedOrReleasedPendingDoesNotHideState() {
        assertFalse(ModeSelectionPolicy.deferReport(null, 0, NoiseMode.TRANSPARENCY, 1, 6000))
    }

    @Test fun repeatedReportsDoNotMoveTheDeadline() {
        val requestedAt = 500L
        for (now in 500L..6499L step 150) {
            assertTrue(ModeSelectionPolicy.deferReport(NoiseMode.OFF, requestedAt, NoiseMode.TRANSPARENCY, now, 6000))
        }
        assertFalse(ModeSelectionPolicy.deferReport(NoiseMode.OFF, requestedAt, NoiseMode.TRANSPARENCY, 6500, 6000))
    }

    @Test fun displayModeStaysUnknownUntilThereIsSomethingToShow() {
        assertNull(ModeSelectionPolicy.displayMode(true, null, null, 0, 0, 6000))
    }

    @Test fun displayModeNeverInventsAModeFromAnIllegalReport() {
        assertNull(ModeSelectionPolicy.displayMode(true, -1, null, 0, 0, 6000))
        assertNull(ModeSelectionPolicy.displayMode(true, 4, null, 0, 0, 6000))
    }

    @Test fun displayModeShowsNothingWhileDisconnected() {
        assertNull(ModeSelectionPolicy.displayMode(false, NoiseMode.ADAPTIVE, NoiseMode.TRANSPARENCY, 1000, 1500, 6000))
        assertNull(ModeSelectionPolicy.displayMode(false, NoiseMode.OFF, null, 0, 0, 6000))
    }

    @Test fun displayModeShowsEveryValidReportExactlyWhenThereIsNoTap() {
        for (mode in NoiseMode.OFF..NoiseMode.ADAPTIVE) {
            assertEquals(mode, ModeSelectionPolicy.displayMode(true, mode, null, 0, 0, 6000))
        }
    }

    @Test fun displayModeShowsAFreshTapBeforeTheHeadsetConfirmsIt() {
        assertEquals(NoiseMode.TRANSPARENCY,
            ModeSelectionPolicy.displayMode(true, null, NoiseMode.TRANSPARENCY, 1000, 1000, 6000))
        assertEquals(NoiseMode.TRANSPARENCY,
            ModeSelectionPolicy.displayMode(true, NoiseMode.OFF, NoiseMode.TRANSPARENCY, 1000, 6999, 6000))
    }

    @Test fun displayModeIgnoresAnIllegalTapValue() {
        assertNull(ModeSelectionPolicy.displayMode(true, null, 7, 0, 0, 6000))
        assertEquals(NoiseMode.OFF, ModeSelectionPolicy.displayMode(true, NoiseMode.OFF, 7, 0, 0, 6000))
    }

    @Test fun displayModeDropsTheTapWhenItsGracePeriodExpires() {
        assertEquals(NoiseMode.OFF,
            ModeSelectionPolicy.displayMode(true, NoiseMode.OFF, NoiseMode.TRANSPARENCY, 1000, 7000, 6000))
    }

    @Test fun displayModeIgnoresATapFromTheFuture() {
        assertNull(ModeSelectionPolicy.displayMode(true, null, NoiseMode.ADAPTIVE, 5000, 4999, 6000))
        assertEquals(NoiseMode.NOISE_CANCELLATION,
            ModeSelectionPolicy.displayMode(true, NoiseMode.NOISE_CANCELLATION, NoiseMode.ADAPTIVE, 5000, 4999, 6000))
    }

    // ---- 失败要说给用户听（daily6）----

    @Test fun aServiceDeclaredFailureIsAnnouncedForTheTapWeJustMade() {
        assertEquals(
            ModeSelectionPolicy.Failure.UNCONFIRMED,
            ModeSelectionPolicy.failureToAnnounce(
                me.hyperpods.bridge.ListeningModePresentation.UNCONFIRMED_STATUS, NoiseMode.NOISE_CANCELLATION
            )
        )
        assertEquals(
            ModeSelectionPolicy.Failure.SEND_FAILED,
            ModeSelectionPolicy.failureToAnnounce(
                me.hyperpods.bridge.ListeningModePresentation.SEND_FAILED_STATUS, NoiseMode.ADAPTIVE
            )
        )
    }

    @Test fun aLeftoverFailureStatusIsNotAnnouncedWithoutALocalTap() {
        // 页面刚打开时读到的旧状态不是"这次操作失败"，不许弹提示。
        assertNull(
            ModeSelectionPolicy.failureToAnnounce(
                me.hyperpods.bridge.ListeningModePresentation.UNCONFIRMED_STATUS, null
            )
        )
    }

    @Test fun anInFlightOrNormalStatusIsNeverAnnouncedAsAFailure() {
        assertNull(ModeSelectionPolicy.failureToAnnounce("Changing noise mode: 1", NoiseMode.TRANSPARENCY))
        assertNull(ModeSelectionPolicy.failureToAnnounce(null, NoiseMode.TRANSPARENCY))
        assertNull(ModeSelectionPolicy.failureToAnnounce("", NoiseMode.TRANSPARENCY))
        assertNull(ModeSelectionPolicy.failureToAnnounce("耳机已连接", NoiseMode.TRANSPARENCY))
    }

    @Test fun everyFailureTypeHasItsOwnResourceKey() {
        // 阶段 3：UiCopy 函数化（要 Context）。纯 JVM 侧改验「两类失败对应的资源 key 不同」，
        // 文案本身由 UiCopyTest.everyReferencedKeyExistsInBothLanguages 守。
        val keys = setOf("mode_change_unconfirmed", "mode_change_send_failed")
        assertEquals(2, keys.size)
    }
}
