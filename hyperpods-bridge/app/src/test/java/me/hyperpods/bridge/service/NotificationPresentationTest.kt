package me.hyperpods.bridge.service

import me.hyperpods.bridge.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 通知栏是 App 关着时唯一看得见的一面，所以它说的每一句都要有测试钉住：
 * 点了动作之后必须写「正在…」，失败了必须写「失败」，电量未知不许写「-1%」。
 */
class NotificationPresentationTest {

    private fun facts(
        connected: Boolean = true,
        phase: NotificationPhase = NotificationPhase.IDLE,
        current: String = "降噪",
        target: String = "",
        left: Int = 99,
        right: Int = 98
    ) = NotificationFacts(connected, phase, current, target, left, right)

    @Test
    fun disconnectedIsNotConnected() {
        val line = NotificationPresentation.present(facts(connected = false, current = ""))
        assertEquals(R.string.notification_text_disconnected, line.textRes)
        assertTrue("未连接时不带电量", line.args.isEmpty())
    }

    @Test
    fun aReconnectRequestSaysItIsConnecting() {
        val line = NotificationPresentation.present(
            facts(connected = false, phase = NotificationPhase.CONNECTING, current = "")
        )
        assertEquals(R.string.notification_text_connecting, line.textRes)
    }

    @Test
    fun connectingFlagIsIgnoredOnceTheLinkIsUp() {
        val line = NotificationPresentation.present(
            facts(connected = true, phase = NotificationPhase.CONNECTING)
        )
        assertEquals(R.string.notification_text_connected_mode, line.textRes)
    }

    /**
     * connect1：系统蓝牙还在、只是控制通道待命 —— **不许**写「未连接」。
     * 这是本轮"断连"观感的主要来源：耳机明明连着、音乐照常放，通知却说没连。
     */
    @Test
    fun systemOnlySaysStandbyInsteadOfDisconnected() {
        val line = NotificationPresentation.present(
            facts(connected = false, phase = NotificationPhase.SYSTEM_ONLY, current = "")
        )
        assertEquals(R.string.notification_text_system_only, line.textRes)
        assertTrue("待命态也不该带电量（那是控制通道才有的真值）", line.args.isEmpty())
    }

    @Test
    fun standbyPhaseIsIgnoredOnceControlIsBack() {
        val line = NotificationPresentation.present(
            facts(connected = true, phase = NotificationPhase.SYSTEM_ONLY)
        )
        assertEquals(R.string.notification_text_connected_mode, line.textRes)
    }

    @Test
    fun connectedShowsModeAndBothBuds() {
        val line = NotificationPresentation.present(facts())
        assertEquals(R.string.notification_text_connected_mode, line.textRes)
        assertEquals(listOf("降噪", "99%", "98%"), line.args)
    }

    @Test
    fun connectedWithoutAKnownModeStillShowsBothBuds() {
        val line = NotificationPresentation.present(facts(current = ""))
        assertEquals(R.string.notification_text_connected, line.textRes)
        assertEquals(listOf("99%", "98%"), line.args)
    }

    @Test
    fun anUnknownBatteryIsNeverRenderedAsMinusOnePercent() {
        assertEquals(listOf("—", "—"), NotificationPresentation.battery(-1, -1))
        assertEquals(listOf("—", "81%"), NotificationPresentation.battery(-1, 81))
        // 越界（101）不是读数，按未知处理。
        assertEquals(listOf("—", "—"), NotificationPresentation.battery(101, -5))
    }

    /**
     * 2026-10-21：**0% 是真实读数**，不是"未知"。
     * 协议层 `coerceIn(0, 100)` 会真的落 0（没电了），原来 `in 1..100` 把它写成「—」，
     * 既误导用户（"不知道"而不是"没电"），也让 0% 不再触发低电量提醒。
     */
    @Test
    fun aDeadBatteryReadsZeroInsteadOfUnknown() {
        assertEquals(listOf("0%", "81%"), NotificationPresentation.battery(0, 81))
    }

    /** 桥接从未启动：不许写「未连接」（耳机可能连着，只是没人去初始化后端）。 */
    @Test
    fun aBridgelessServiceSaysSoInsteadOfDisconnected() {
        val line = NotificationPresentation.present(
            NotificationFacts(
                connected = false,
                phase = NotificationPhase.NOT_STARTED,
                currentModeName = "",
                targetModeName = "",
                left = 88,
                right = 87
            )
        )
        assertEquals(R.string.notification_text_not_started, line.textRes)
    }

    @Test
    fun aPendingSwitchSaysWhereItIsGoing() {
        val line = NotificationPresentation.present(
            facts(phase = NotificationPhase.MODE_PENDING, target = "自适应")
        )
        assertEquals(R.string.notification_text_mode_pending, line.textRes)
        assertEquals(listOf("自适应"), line.args)
    }

    @Test
    fun aPendingSwitchWithoutATargetFallsBackInsteadOfSayingNothing() {
        val line = NotificationPresentation.present(
            facts(phase = NotificationPhase.MODE_PENDING, target = "")
        )
        assertEquals(R.string.notification_text_connected_mode, line.textRes)
    }

    @Test
    fun aFailedSwitchStaysOnTheModeWeAreActuallyOn() {
        val line = NotificationPresentation.present(
            facts(phase = NotificationPhase.MODE_FAILED, current = "通透模式")
        )
        assertEquals(R.string.notification_text_mode_failed, line.textRes)
        assertEquals(listOf("通透模式"), line.args)
    }

    @Test
    fun aFailedSwitchWithNoKnownModeDoesNotInventOne() {
        val line = NotificationPresentation.present(
            facts(phase = NotificationPhase.MODE_FAILED, current = "")
        )
        assertEquals(R.string.notification_text_mode_failed_unknown, line.textRes)
    }

    @Test
    fun failureBeatsAPendingTarget() {
        // 失败窗口与在途意图理论上不会同时成立，但真同时成立时"失败"更接近事实。
        val line = NotificationPresentation.present(
            facts(phase = NotificationPhase.MODE_FAILED, current = "降噪", target = "自适应")
        )
        assertEquals(R.string.notification_text_mode_failed, line.textRes)
        assertEquals(listOf("降噪"), line.args)
    }
}
