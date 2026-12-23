package me.hyperpods.bridge.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BatteryAgeTextTest {
    @Test fun fiveMinuteOldReportUsesMinutesInsteadOfRawSeconds() {
        assertEquals(BatteryAgeText.Age(BatteryAgeText.Unit.MINUTE, 5),
            BatteryAgeText.age(1_000, 289_000))
    }

    @Test fun recentAndFutureReadingsDoNotDisplayNegativeAges() {
        assertEquals(BatteryAgeText.Age(BatteryAgeText.Unit.NOW), BatteryAgeText.age(10_000, 1_000))
        assertEquals(BatteryAgeText.Age(BatteryAgeText.Unit.NOW), BatteryAgeText.age(1_000, 60_999))
    }

    @Test fun minuteHourAndDayBoundariesStayReadable() {
        val cases = listOf(
            60_000L to BatteryAgeText.Age(BatteryAgeText.Unit.MINUTE, 1),
            3_599_999L to BatteryAgeText.Age(BatteryAgeText.Unit.MINUTE, 59),
            3_600_000L to BatteryAgeText.Age(BatteryAgeText.Unit.HOUR, 1),
            86_399_999L to BatteryAgeText.Age(BatteryAgeText.Unit.HOUR, 23),
            86_400_000L to BatteryAgeText.Age(BatteryAgeText.Unit.DAY, 1),
            216_000_000L to BatteryAgeText.Age(BatteryAgeText.Unit.DAY, 3)
        )
        cases.forEach { (elapsed, expected) -> assertEquals(expected, BatteryAgeText.age(1_000, elapsed + 1_000)) }
    }

    @Test fun routineFreshReadingsDoNotAnnounceTheirAge() {
        val now = 10_000_000L
        fun snapshot(observedAt: Long, approximate: Boolean = false, caseAt: Long = observedAt,
            caseHistorical: Boolean = false) =
            me.hyperpods.bridge.backend.BatteryDisplaySnapshot(
                case = me.hyperpods.bridge.backend.BatteryDisplaySnapshot.Slot(level = 50),
                approximate = approximate, observedAtElapsedMs = observedAt,
                caseObservedAtElapsedMs = caseAt, caseHistorical = caseHistorical)
        assertFalse("常规新鲜读数不写字", BatteryAgeText.worthAnnouncing(snapshot(now - 30_000), now))
        assertFalse("9 分钟内仍算新鲜", BatteryAgeText.worthAnnouncing(snapshot(now - 9 * 60_000), now))
        assertTrue("满 10 分钟开始提醒", BatteryAgeText.worthAnnouncing(snapshot(now - 10 * 60_000), now))
        assertTrue("广播估值必须如实说明", BatteryAgeText.worthAnnouncing(snapshot(now, approximate = true), now))
        assertFalse("历史盒读数不再单独弹盒电历史估值提示",
            BatteryAgeText.worthAnnouncing(snapshot(now - 1_000, caseHistorical = true), now))
        assertTrue("读不到时间本身是信息", BatteryAgeText.worthAnnouncing(snapshot(0), now))
    }
}
