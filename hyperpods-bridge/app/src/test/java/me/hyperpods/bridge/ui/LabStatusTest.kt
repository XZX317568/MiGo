package me.hyperpods.bridge.ui

import me.hyperpods.bridge.service.HostWiringHealth.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 「连接与排障」状态点的颜色判据（20261028-labui1）。
 *
 * 这一页是用户"为什么今天不灵"时来看的地方：绿点必须有据，拿「没坏的证据」装绿灯
 * 会把人从真正的原因那里引开 —— 所以旧记录 / 没检测过 / 未激活一律灰，只有刚确认接上才绿。
 */
class LabStatusTest {

    private fun host(state: State, wired: Boolean = false, fingerprintChanged: Boolean = false,
                     appUnlocked: Boolean = false) =
        HostWiringStatus.tone(state, wired, fingerprintChanged, appUnlocked)

    @Test fun onlyAFreshConfirmedWiringIsGreen() {
        assertEquals(StatusTone.OK, host(State.OK, wired = true))
        assertEquals("旧的「正常」不是现在正常", StatusTone.NEUTRAL, host(State.STALE, wired = true))
        assertEquals("从没检测过不是故障，也不是正常", StatusTone.NEUTRAL, host(State.NEVER))
        assertEquals("没激活就本来不该注入", StatusTone.NEUTRAL, host(State.GATED))
    }

    @Test fun thingsTheUserMustActOnAreOrange() {
        assertEquals(StatusTone.ATTENTION, host(State.DEGRADED))
        assertEquals("L4：上一次就未接线，过期了也不能洗成灰", StatusTone.ATTENTION, host(State.STALE, wired = false))
        assertEquals("M2：App 已解锁注入侧却读不到授权，要用户点「重新检查」",
            StatusTone.ATTENTION, host(State.GATED, appUnlocked = true))
    }

    @Test fun aSystemUpdateVoidsTheOldRecordEitherWay() {
        assertEquals(StatusTone.NEUTRAL, host(State.STALE, wired = true, fingerprintChanged = true))
        assertEquals("L5：升级前的「未接线」同样作废，只能说未复核",
            StatusTone.NEUTRAL, host(State.STALE, wired = false, fingerprintChanged = true))
    }

    @Test fun greenAppearsForNoStateButOk() {
        // 穷举所有组合：以后谁给 STALE/GATED 加个"顺手亮绿"的分支，这里立刻红。
        for (state in State.values()) for (wired in listOf(true, false))
            for (changed in listOf(true, false)) for (unlocked in listOf(true, false)) {
                val tone = host(state, wired, changed, unlocked)
                assertEquals("$state wired=$wired changed=$changed unlocked=$unlocked",
                    state == State.OK, tone == StatusTone.OK)
            }
    }

    @Test fun readinessIsOrangeExactlyWhenSomethingNeedsDoing() {
        assertEquals(StatusTone.OK, LabStatus.readinessTone(ReadinessSummary(emptyList())))
        assertEquals(StatusTone.ATTENTION,
            LabStatus.readinessTone(ReadinessSummary(listOf(ReadinessItem.NOTIFICATIONS))))
    }

    @Test fun beingDisconnectedIsGreyNotAWarning() {
        assertEquals(StatusTone.OK, LabStatus.linkTone(connected = true))
        assertEquals("耳机在盒里是常态，不该亮橙", StatusTone.NEUTRAL, LabStatus.linkTone(connected = false))
    }

    @Test fun theLatestEventLineSkipsBlanksAndRepeats() {
        assertNull(LabStatus.recentEvent("未连接", null))
        assertNull(LabStatus.recentEvent("未连接", "   "))
        assertNull("与主句一样就别再写一遍", LabStatus.recentEvent("未连接", " 未连接 "))
        assertEquals("AACP connect timeout", LabStatus.recentEvent("未连接", "AACP connect timeout"))
    }

    @Test fun extraLinesGoBelowTheMainSentence() {
        assertEquals("正常", LabStatus.appendLine("正常", null).toString())
        assertEquals("正常", LabStatus.appendLine("正常", " ").toString())
        assertEquals("正常\n宿主：fragment=ok", LabStatus.appendLine("正常", "宿主：fragment=ok").toString())
    }
}
