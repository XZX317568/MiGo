package me.hyperpods.bridge.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/** 20261021-eqknown1：EQ 的"未知"与部分成功。 */
class EqHonestyTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private val main: String
        get() = SourceTree.unit(SourceUnit.MAIN_ACTIVITY)

    /** 读不到真值时不能把「推荐 + 50/50/50」画成一个真实状态。 */
    @Test
    fun anUnreadEqIsNotANormalState() {
        // 显式标成"未知"的那份（就是 HpControlBus.read 的兜底值）不许被当成真实状态。
        val unread = EqUiSnapshot(known = false)
        val read = EqPresentation().show(unread, 0L to "")
        assertFalse(read.known)
        assertTrue("兜底值必须显式标未知", main.contains("EqUiSnapshot(known = false)"))
        assertTrue("完整快照或本会话已接受写入才显示选中态", main.contains("eqOptRecommended?.bind(getString(R.string.eq_recommended), !state.custom, null)") && main.contains("eqOptCustom?.bind(getString(R.string.eq_custom), state.custom, null)"))
        assertTrue("未知时不许勾任何一项", main.contains("eqOptRecommended?.bind(getString(R.string.eq_recommended), false)"))
    }

    /** 未读到的快照不许再叠"拒绝前的显示"（两样都是猜的）。 */
    @Test
    fun anUnknownSnapshotSkipsTheRejectedOverlay() {
        val p = EqPresentation()
        p.reject(EqUiSnapshot(custom = true, low = 10, mid = 10, high = 10, known = true),
            EqUiSnapshot(custom = true, low = 10, mid = 10, high = 10, known = true), 1L to "a")
        val shown = p.show(EqUiSnapshot(known = false), 1L to "a")
        assertFalse(shown.known)
        assertEquals(50, shown.low)
    }

    /** 请求回包超时后，无 id 的推送要能被接受（否则整场显示「—」）。 */
    @Test
    fun aLostRequestReplyDoesNotFreezeTheBattery() {
        val state = AppBatteryState()
        state.beginRequest("req", nowMs = 1_000L, timeoutMs = 3_000L)
        val report = me.hyperpods.bridge.backend.AppBatterySnapshot(sessionId = 9, sequence = 1)
        assertFalse("飞行中先别接受别人的会话", state.accept(null, report, nowMs = 2_000L))
        assertTrue("超时后要接受", state.accept(null, report, nowMs = 5_000L))
    }

    /** Reset is one complete protocol operation; partial accepted state cannot escape. */
    @Test
    fun resetUsesOneScopedCompleteOperation() {
        val body = main.substringAfter("private fun resetEq()").substringBefore("private fun writeEq(")
        assertTrue(body.contains("writeEq(current.edit(me.hyperpods.bridge.backend.SharedEqValue.RECOMMENDED))"))
        assertFalse(body.contains("setCustomEq(")); assertFalse(body.contains("setCustomEqEnabled("))
    }

    @Test fun aCurveWriteChecksTheRenderedSessionBeforeCallingTheControl() {
        assertTrue("App 曲线必须在松手时只提交一次完整修改", main.contains("commitWhileDragging = false"))
        val commit = main.substringAfter("onBandCommitted = { low, mid, high ->")
            .substringBefore("eqOptRecommended =")
        assertTrue("画面会话检查必须早于频段写入", commit.indexOf("controlSession != HpControlBus.sessionToken()") in
            0 until commit.indexOf("writeEq(opening.edit("))
        assertTrue(commit.contains("opening != HpControlBus.eqSnapshot()"))
        assertTrue(commit.contains("cancelDrag()"))
        val sync = main.substringAfter("private fun syncEqGraph() {").substringBefore("private fun refreshFindRows()")
        assertTrue("先同步会话使旧手势失效，再接收新设备数值", sync.indexOf("graph.controlSession = session") in
            0 until sync.indexOf("graph.setBands("))
        assertTrue("模式关闭先取消拖动再读入曲线，不能丢掉这次回读", sync.indexOf("graph.graphEnabled =") in
            0 until sync.indexOf("graph.setBands("))
    }

    @Test fun theRealGestureReplayCoversCancellationAndADeviceChangeWithoutAPush() {
        val replay = File(module(), "src/renderTest/java/me/hyperpods/bridge/ui/EqGestureSafetyRenderTest.kt").readText()
        for (name in listOf("cancellingAfterAnIntermediateSubmitShowsThatSubmitWithoutAnExtraWrite",
            "replacingTheDeviceWithoutAStatePushCannotWriteTheOldCurveToIt",
            "switchingOffCustomDuringADragReadsTheInactiveCurveBeforeDisplayingIt",
            "aRejectedReleaseRestoresTheConfirmedCurveWithoutAnotherWrite",
            "releaseOnlyPreviewCommitsTheFinalCurveOnce",
            "cancellingAReleaseOnlyPreviewRestoresTheReadCurveWithoutWriting")) {
            assertTrue(name, replay.contains("fun $name("))
        }
    }
}
