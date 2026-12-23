package me.hyperpods.bridge.ui

import me.hyperpods.bridge.ListeningModePresentation
import me.hyperpods.bridge.NoiseMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 面板上的"选中"必须来自耳机回报，请求被接受不等于切换成功。 */
class QuickModeFeedbackTest {

    private val feedback = QuickModeFeedback()

    @Test
    fun anAcceptedRequestIsOnlyPendingUntilTheHeadsetReports() {
        feedback.requested(NoiseMode.NOISE_CANCELLATION, accepted = true, nowMs = 0L)
        assertEquals(NoiseMode.NOISE_CANCELLATION, feedback.pending)
        assertFalse(feedback.failed)

        feedback.observe(true, "AA", NoiseMode.TRANSPARENCY, "Changing noise mode: 1", 100L)
        assertEquals("耳机还没切过去时，选中还是它自己的回报", NoiseMode.TRANSPARENCY, feedback.selected)
        assertEquals("仍在等待", NoiseMode.NOISE_CANCELLATION, feedback.pending)

        feedback.observe(true, "AA", NoiseMode.NOISE_CANCELLATION, null, 500L)
        assertEquals(NoiseMode.NOISE_CANCELLATION, feedback.selected)
        assertNull("确认之后不再挂起", feedback.pending)
    }

    @Test
    fun aFailureAndATimeoutAreBothVisible() {
        feedback.requested(NoiseMode.ADAPTIVE, accepted = true, nowMs = 0L)
        feedback.observe(true, "AA", NoiseMode.OFF, ListeningModePresentation.SEND_FAILED_STATUS, 10L)
        assertTrue(feedback.failed)
        assertNull(feedback.pending)

        feedback.clear()
        feedback.requested(NoiseMode.ADAPTIVE, accepted = true, nowMs = 0L)
        feedback.observe(true, "AA", NoiseMode.OFF, null, ListeningModePresentation.GRACE_MS + 1L)
        assertTrue("超时也要说清没确认", feedback.failed)

        feedback.clear()
        feedback.requested(NoiseMode.ADAPTIVE, accepted = false, nowMs = 0L)
        assertTrue("发送就失败要显示", feedback.failed)
    }

    @Test
    fun disconnectingOrSwitchingHeadsetsNeverShowsAStaleMode() {
        feedback.requested(NoiseMode.NOISE_CANCELLATION, accepted = true, nowMs = 0L)
        feedback.observe(true, "AA", NoiseMode.NOISE_CANCELLATION, null, 1L)
        assertEquals(NoiseMode.NOISE_CANCELLATION, feedback.selected)

        feedback.observe(false, "", NoiseMode.NOISE_CANCELLATION, null, 2L)
        assertNull("断开就不能再显示上一会话的模式", feedback.selected)

        feedback.observe(true, "BB", NoiseMode.TRANSPARENCY, null, 3L)
        assertEquals(NoiseMode.TRANSPARENCY, feedback.selected)
        assertNull("换了一副耳机，旧请求作废", feedback.pending)
    }

    @Test
    fun retiredPanelDoesNotRenderItsOwnBatteryOrMode() {
        val activity = java.io.File(moduleRoot(), "src/main/java/me/hyperpods/bridge/ui/QuickSettingsActivity.kt").readText()
        assertTrue(activity.contains("NativeHubLauncher.intent(this)"))
        assertFalse(activity.contains("activity_quick_settings"))
        assertFalse(activity.contains("renderControl"))
    }

    private fun moduleRoot(): java.io.File {
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (java.io.File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }
}
