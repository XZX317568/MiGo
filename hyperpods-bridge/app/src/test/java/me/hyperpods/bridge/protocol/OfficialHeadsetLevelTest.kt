package me.hyperpods.bridge.protocol

import org.junit.Assert.assertEquals
import org.junit.Test

/** 官方「设备电量」只有一个耳机槽：取先没电的那只耳朵，不用充电仓顶上。 */
class OfficialHeadsetLevelTest {

    @Test
    fun theLowerEarWins() {
        assertEquals(20, OfficialHeadsetLevel.percent(80, 20))
        assertEquals(20, OfficialHeadsetLevel.percent(20, 80))
    }

    @Test
    fun aSingleEarIsEnough() {
        assertEquals(64, OfficialHeadsetLevel.percent(64, -1))
        assertEquals(41, OfficialHeadsetLevel.percent(-1, 41))
    }

    @Test
    fun zeroIsAReadingAndOutOfRangeStaysHidden() {
        // 真实 0% 也是电量，不能被另一耳的正数或未知值吞掉。
        assertEquals(0, OfficialHeadsetLevel.percent(0, 0))
        assertEquals(-1, OfficialHeadsetLevel.percent(-1, 101))
        assertEquals(0, OfficialHeadsetLevel.percent(0, 15))
    }
}
