package me.hyperpods.bridge.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-20 审查 OI-K72：前台服务启动失败必须**看得见**。
 *
 * **缺陷原形**：`AirPodsControlService.startAsForeground()` 失败时只有 `Log.e` + `stopSelf()`。
 * 用户侧表现是「常驻通知没了、控制全没了」，而 App 里没有任何一处能解释原因 ——
 * 本项目六大坑里的「静默失效」族（没有持久错误位，只有一闪而过的日志）。
 *
 * 最常见真实原因是 `BLUETOOTH_CONNECT` 没授予（targetSdk 35 + connectedDevice 型前台服务必须要），
 * 所以这条接到「连接与排障」自检卡上，和蓝牙权限那行并列。
 */
class ForegroundServiceHealthTest {

    private val now = 1_700_000_000_000L

    @Test
    fun neverFailedCountsAsHealthy() {
        assertTrue(ForegroundServiceHealth.isHealthy(0L, 0L, now))
        assertTrue("有成功记录、无失败记录", ForegroundServiceHealth.isHealthy(0L, now - 1000, now))
    }

    @Test
    fun aRecentFailureWithNoLaterSuccessIsUnhealthy() {
        assertFalse(
            "刚失败过、之后没成功过 → 必须报红",
            ForegroundServiceHealth.isHealthy(lastFailureAtMs = now - 60_000, lastSuccessAtMs = 0L, nowMs = now)
        )
    }

    @Test
    fun aSuccessAfterTheFailureClearsIt() {
        assertTrue(
            "失败之后又成功过 → 已恢复",
            ForegroundServiceHealth.isHealthy(lastFailureAtMs = now - 60_000, lastSuccessAtMs = now - 30_000, nowMs = now)
        )
        assertTrue(
            "同一时刻算恢复（成功覆盖失败）",
            ForegroundServiceHealth.isHealthy(lastFailureAtMs = now, lastSuccessAtMs = now, nowMs = now)
        )
    }

    @Test
    fun anOldFailureIsNotHeldAgainstToday() {
        val stale = now - ForegroundServiceHealth.STALE_FAILURE_MS - 1
        assertTrue(
            "失败标记超过窗口就不作为当前依据（否则一次很久以前的失败会永远把卡片判红）",
            ForegroundServiceHealth.isHealthy(lastFailureAtMs = stale, lastSuccessAtMs = 0L, nowMs = now)
        )
        assertFalse(
            "刚好在窗口内仍然算",
            ForegroundServiceHealth.isHealthy(
                lastFailureAtMs = now - ForegroundServiceHealth.STALE_FAILURE_MS + 1,
                lastSuccessAtMs = 0L,
                nowMs = now
            )
        )
    }

    @Test
    fun aClockGoingBackwardsDoesNotCryWolf() {
        assertTrue(
            "墙钟被往回调过（用户改时间/时区）→ 记录不可信，宁可漏报也不要拿它判红",
            ForegroundServiceHealth.isHealthy(lastFailureAtMs = now + 60_000, lastSuccessAtMs = 0L, nowMs = now)
        )
    }

    // ── 接线守卫（本工程无 Robolectric，只能钉源码结构）──────────────────────

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private fun src(rel: String): String =
        File(module(), "src/main/java/me/hyperpods/bridge/$rel").readText()

    @Test
    fun theServicePersistsBothOutcomes() {
        val code = src("service/AirPodsControlService.kt")
        assertTrue("成功也要记（否则失败标记永远清不掉）", code.contains("recordForegroundStart(ok = true)"))
        assertTrue("两条失败分支都要记", code.split("recordForegroundStart(ok = false)").size - 1 == 2)
        assertTrue("成功时要清掉失败标记", code.contains(".remove(ForegroundServiceHealth.KEY_FAILED_AT)"))
        assertTrue(
            "写 prefs 本身绝不能把服务带崩",
            code.substringAfter("private fun recordForegroundStart").contains("runCatching")
        )
    }

    @Test
    fun theSelfCheckCardConsumesTheMarker() {
        val code = src("ui/DailyReadiness.kt")
        assertTrue("自检卡要有这一项", code.contains("FOREGROUND_SERVICE"))
        assertTrue("要读服务落下的时间戳", code.contains("ForegroundServiceHealth.PREFS_NAME"))
        assertTrue("判据必须来自纯逻辑类", code.contains("ForegroundServiceHealth.isHealthy("))
        assertTrue(
            "读取失败保持未知；不能拿缺少失败记录当成成功证据",
            code.substringAfter("private fun foregroundServiceOk").contains("getOrNull()") &&
                code.substringAfter("private fun foregroundServiceOk").contains("success > 0")
        )
        val strings = File(module(), "src/main/res/values/strings.xml").readText()
        assertTrue("要有对应的中文名", strings.contains("name=\"daily_item_foreground_service\""))
    }
}
