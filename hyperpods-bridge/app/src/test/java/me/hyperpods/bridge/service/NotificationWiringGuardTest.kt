package me.hyperpods.bridge.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/** T2/T3：通知/低电量/「正在切到…」的服务侧接线守卫（纯策略测试抓不到这一层）。 */
class NotificationWiringGuardTest {

    private val src: String by lazy {
        File("src/main/java/me/hyperpods/bridge/service/AirPodsControlService.kt").readText()
    }

    private fun body(startMarker: String, endMarker: String): String {
        val start = src.indexOf(startMarker)
        assertTrue("找不到 $startMarker", start >= 0)
        val end = src.indexOf(endMarker, start)
        assertTrue("找不到 $endMarker", end > start)
        return src.substring(start, end)
    }

    @Test fun lowBatteryIsEvaluatedOnEveryStateDispatch() {
        val dispatch = body("private fun dispatchState(", "private fun publishFastConnectBattery(")
        assertTrue("每次状态发布必须用本轮采样评估低电量", dispatch.contains("refreshLowBatteryNotification(snapshot)"))
    }

    @Test fun acceptingAModeRequestRepaintsTheNotification() {
        val accept = body("private fun requestNoiseMode(", "Accepted asynchronously")
        val requestAt = accept.indexOf("modeScheduler.request(")
        assertTrue("受理请求后必须触发一次绘制，否则「正在切到…」永远画不出来", requestAt >= 0)
        assertTrue(
            "调度之后必须有一次 dispatchState()",
            accept.indexOf("dispatchState()", requestAt) > requestAt
        )
    }

    @Test fun adaptiveActionIsOnlyOfferedWhenTheModelSupportsIt() {
        val model = File("src/main/java/me/hyperpods/bridge/service/NotificationCardState.kt").readText()
        assertTrue("Every mode must pass actual capabilities", model.contains("filter(model::supportsNoiseMode)"))
    }

    /** B1a/D-18：通知内容固定后，签名只该覆盖「看得见的两句话 + 点开去哪」，电量必须出局。 */
    @Test fun redrawSignatureCoversOnlyTheVisibleTextAndClickTarget() {
        val notify = body("private fun notifyServiceState(", "private fun refreshLowBatteryNotification(")
        assertTrue("只比正文会漏掉落点变化", notify.contains("lastNotificationSignature"))
        assertTrue("重发判据要走渲染器产出的固定签名",
            notify.contains("renderer.repaintSignature(card)"))
        assertFalse("电量时间戳不再参与重发判据（旧 batteryAgeSignature 已删）",
            notify.contains("batteryAgeSignature"))
        assertFalse("整张卡片（含电量）不再参与重发判据", notify.contains("Triple(card,"))
    }

    @Test fun theLowBatteryAlertUsesTheSameFreshnessRuleAsEverythingElse() {
        val refresh = body("private fun refreshLowBatteryNotification(", "private fun buildLowBatteryNotification(")
        assertTrue("独立刷新仍读取一次新采样", refresh.contains("refreshLowBatteryNotification(backend.uiSnapshot())"))
        assertTrue("左右耳及充电状态必须来自同一次会话采样", refresh.contains("val display = batteryDisplay(snapshot)"))
        assertTrue(refresh.contains("levelLeft = display.left"))
        assertTrue(refresh.contains("levelRight = display.right"))
        val display = body("private fun batteryDisplay(", "private fun publishChargingState(")
        assertTrue("过期或未准入读数不能触发低电量提醒", display.contains("val ready = supportFor(snapshot) != null"))
        assertTrue(display.contains("val fresh = ready && batteryReadingFresh(snapshot)"))
        val freshness = body("private fun batteryReadingFresh(", "private fun batteryDisplay(")
        assertTrue(freshness.contains("BatteryFreshness.isFresh("))
        assertTrue(freshness.contains("batteryReadingAt(snapshot), android.os.SystemClock.elapsedRealtime()"))
        assertTrue(display.contains("takeIf { fresh && it in 0..100 } ?: -1"))
    }

    @Test fun bluetoothOffHasItsOwnReconnectMessage() {
        val activity = SourceTree.unit(SourceUnit.MAIN_ACTIVITY)
        assertTrue("ERR_NOT_READY 不能再掉进「设置失败(code)」（复核 M2）", activity.contains("ERR_NOT_READY ->"))
        assertTrue(activity.contains("R.string.connect_bluetooth_off"))
    }

    @Test fun notificationPhaseGoesThroughThePureFunction() {
        assertTrue(src.contains("NotificationPresentation.phaseOf("))
    }
}
