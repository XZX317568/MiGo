package me.hyperpods.bridge.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import me.hyperpods.bridge.ui.QuickModeFeedback

/** 20261021-widgethonest1：磁贴与快捷面板的"假状态"。 */
class WidgetHonestyTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private fun src(rel: String): String =
        File(module(), "src/main/java/me/hyperpods/bridge/" + rel).readText()

    /** 控制通道在线但模式未知时，磁贴要写"读取中"，而不是"未连接"，也不许猜下一个模式。 */
    @Test
    fun aConnectedTileWithNoModeSaysReadingInsteadOfDisconnected() {
        val w = src("widget/AirPodsModeWidgetProvider.kt")
        assertTrue(w.contains("R.string.widget_mode_reading"))
        assertTrue(
            "模式未知时点击不能猜下一个，且要按型号能力跳过自适应",
            w.contains("val next = if (usable) ModeCycle.next(mode, adaptiveOk, snapshot.modelNumber) else mode")
        )
        assertTrue(w.contains("snapshot.supportsAdaptive && model.supports(Capability.ADAPTIVE_AUDIO)"))
        assertTrue("模式未知时点击要改成打开 App", w.contains("if (usable) modeIntent(context, next, openControl, snapshot.updatedMs) else openAppIntent(context)"))
        assertTrue("打开 App 的 requestCode 要与通知/模式区分", w.contains("OPEN_REQUEST"))
        val strings = File(module(), "src/main/res/values/strings.xml").readText()
        assertTrue(strings.contains("name=\"widget_mode_reading\""))
    }

    /** 陈旧判定只在重绘时跑，而系统最小重绘 30 分钟 > 阈值 20 分钟：必须自己预约一次。 */
    @Test
    fun bothTilesScheduleTheirOwnStaleRepaint() {
        assertTrue(src("widget/AirPodsBatteryWidgetProvider.kt").contains("StaleRepaint.schedule("))
        assertTrue(src("widget/AirPodsModeWidgetProvider.kt").contains("StaleRepaint.schedule("))
        val helper = src("widget/StaleRepaint.kt")
        assertTrue(helper.contains("WidgetPresentation.STALE_AFTER_MS"))
    }

    /** 读不出快照 ≠ 已断开：只复用本次启动读成功的内容，旧启动不能复活。 */
    @Test
    fun anUnreadableSnapshotIsNotADisconnect() {
        val store = src("widget/BatterySnapshotStore.kt")
        assertTrue(store.contains("lastGood?.takeIf { boot >= 0 && it.bootCount == boot } ?: empty"))
        assertFalse("不许再就地覆盖目标文件（会留半截 JSON）", store.contains("target.writeText(json)"))
    }

    /** 快捷面板：一次失败不能永久挂在「模式未确认」。 */
    @Test
    fun aFinishedRequestClearsTheStaleFailure() {
        val feedback = QuickModeFeedback()
        feedback.requested(mode = 1, accepted = false, nowMs = 1_000L)
        assertTrue(feedback.failed)
        // 之后来一条正常推送（没有失败标记）→ 失败必须被清掉
        feedback.observe(connected = true, address = "AA:BB", reported = 2, status = null, nowMs = 2_000L)
        assertFalse("请求结束后失败标记要复位", feedback.failed)
        assertEquals(2, feedback.selected ?: -1)
    }
}
