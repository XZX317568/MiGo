package me.hyperpods.bridge.xposed

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Settings battery card: push/repaint events repair immediately; a low-frequency timer
 * remains as a safety net while hidden pages have no timer at all.
 *
 * HyperOS 4 rewrites its own placeholders and ten-percent values. Host method hooks, text-change
 * repair, and shared service snapshots handle those events; the periodic read is only a fallback.
 */
class BatteryPollPolicyTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录（user.dir=" + System.getProperty("user.dir") + "）")
    }

    private fun read(rel: String): String = File(module(), rel).readText()

    private val injector: String get() = read("src/main/java/me/hyperpods/bridge/xposed/BatteryUiInjector.kt")

    @Test
    fun aVisibleCardKeepsARealtimeRepairPathAndUsesALowFrequencyFallback() {
        assertEquals(BatteryPollPolicy.VISIBLE_MS, BatteryPollPolicy.nextDelayMs(visible = true))
        assertEquals(5_000L, BatteryPollPolicy.VISIBLE_MS)
        assertTrue(injector.contains("private fun queueHostTextRepair("))
        assertTrue(injector.contains("internal fun onServiceSnapshot("))
    }

    @Test
    fun anOffScreenPageStopsSchedulingUntilAVisibilityEvent() {
        assertEquals(BatteryPollPolicy.OFF_SCREEN_MS, BatteryPollPolicy.nextDelayMs(visible = false))
        assertEquals("离屏不再周期唤醒", 0L, BatteryPollPolicy.OFF_SCREEN_MS)
        assertTrue(injector.contains("if (!pagePaused && delay > 0L)"))
        assertTrue(injector.contains("fun onPageResumed()"))
    }

    @Test
    fun theInjectorAsksThePolicyInsteadOfHardCodingTheInterval() {
        assertTrue(injector.contains("BatteryPollPolicy.nextDelayMs"))
        assertTrue(injector.contains("nextPollDelayMs(ctx)"))
        assertFalse("旧的写死常量不应再出现", injector.contains("POLL_INTERVAL_MS"))
        assertTrue("可见性要同时看窗口可见与屏幕点亮", injector.contains("isShown") && injector.contains("isInteractive"))
    }

    @Test
    fun theSettingsSnapshotSubscriptionFeedsTheBatteryCardWithoutAnotherRead() {
        val settings = read("src/main/java/me/hyperpods/bridge/xposed/SettingsInjector.kt")
        val subscription = settings.substringAfter("snapshotSubscription = control?.let { api -> snapshotReader.subscribe(api) { state ->")
            .substringBefore("} }?.also { it.setActive(!pagePaused) }")
        assertTrue(subscription.contains("BatteryUiInjector.onServiceSnapshot(api, state)"))
    }
}
