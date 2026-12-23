package me.hyperpods.bridge.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 20261021-rowhonest1：滑杆的最后一次调节 / 未知值 / 无声失败。 */
class RowHonestyTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private fun src(rel: String): String =
        File(module(), "src/main/java/me/hyperpods/bridge/ui/" + rel).readText()

    /** 120ms 防抖窗口内离开页面，最后一次调节不能丢。 */
    @Test
    fun theLastSliderNudgeSurvivesADetach() {
        val row = src("IosRow.kt")
        assertTrue("待写值必须带原会话", row.contains("private data class SliderValue(val value: Int, val session: Pair<Long, String>,"))
        assertTrue("提示音值保留开始编辑时的物理会话", row.contains("val toneEdit: me.hyperpods.bridge.backend.ScopedToneEdit?"))
        assertTrue("要记住待写值", row.contains("private var pendingValue: SliderValue? = null"))
        val detach = row.substringAfter("override fun onDetachedFromWindow()").substringBefore("private val volumeReceiver")
        assertTrue("detach 时要补发一次", detach.contains("writeSlider(flush.value, flush.toneEdit)"))
        assertTrue("只补发原会话的有效值", detach.contains("flush.session == HpControlBus.sessionToken()"))
    }

    /** 读不出来不是 0：必须显示「未读取」，不能把未知画成真实值。 */
    @Test
    fun anUnreadableSliderIsNotZero() {
        val row = src("IosRow.kt")
        assertTrue("要有哨兵", row.contains("UNREAD_SLIDER"))
        assertTrue("要显示未读取", row.contains("R.string.device_info_unread"))
        // 断言要带 "-> "：否则会命中解释这件事的注释（本项目已经栽过三次）
        assertFalse("不许再拿 rangeMin 当读取失败的默认值", row.contains("-> HpControlBus.read(rangeMin)"))
    }

    /** `setStreamVolume` 静默无效时，抬手回读要能发现并提示。 */
    @Test
    fun aSilentlyRejectedVolumeIsVerified() {
        val row = src("IosRow.kt")
        assertTrue(row.contains("private fun verifyMediaVolume()"))
        assertTrue(row.contains("media volume not applied"))
    }

    /** 滑杆要有无障碍名称；音量接收器注册失败要留日志。 */
    @Test
    fun theSliderIsNamedAndTheReceiverFailureIsLogged() {
        val row = src("IosRow.kt")
        assertTrue(row.contains("bar.contentDescription = label"))
        assertTrue(row.contains("volume receiver not registered"))
    }

    /** 取消不追加写入，也不能把画面退回已经被途中提交覆盖的旧值。 */
    @Test
    fun aCancelledDragDoesNotCommit() {
        val eq = src("IosEqGraph.kt")
        assertTrue("要记住按下时的值", eq.contains("private var dragStartBands: IntArray?"))
        val cancel = eq.substringAfter("if (event.actionMasked == MotionEvent.ACTION_CANCEL) {").substringBefore("return true")
        assertTrue("取消只撤回未提交的预览，优先显示最后已提交值", cancel.contains("lastSubmitted ?: dragStartBands"))
        assertTrue("取消要恢复已知值", cancel.contains("it.copyInto(bands)"))
        assertFalse("取消分支里不许提交", cancel.contains("onBandCommitted"))
    }
}
