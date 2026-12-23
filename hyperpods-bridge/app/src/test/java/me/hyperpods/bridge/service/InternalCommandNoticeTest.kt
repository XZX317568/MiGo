package me.hyperpods.bridge.service

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** 复核 L6：命令失败必须可见，不能只在日志里。 */
class InternalCommandNoticeTest {

    private val src = File("src/main/java/me/hyperpods/bridge/service/InternalControlService.kt").readText()

    @Test fun aFailedCommandUpdatesItsNotification() {
        assertTrue(src.contains("notification_text_command_failed"))
        assertTrue(src.contains("showCommandNotification"))
    }

    @Test fun theFailureTextStaysVisibleForAShortWhile() {
        assertTrue("失败文案要有停留时间", src.contains("FAILURE_NOTICE_MS"))
        assertTrue("finish 要因为失败文案而延后收服务", src.contains("failureNoticeUntilMs >"))
    }

    @Test fun widgetClicksShareTheForegroundLifetimeSoFailuresAreVisible() {
        val widget = File(
            "src/main/java/me/hyperpods/bridge/widget/AirPodsModeWidgetProvider.kt"
        ).readText()
        assertTrue(widget.contains("EXTRA_REQUIRE_FOREGROUND"))
    }

    @Test fun everyCommandFamilyReportsItsFinalFailure() {
        assertTrue(src.contains("val connectCode = control.requestConnect()"))
        for (result in listOf("first", "code")) {
            assertTrue("mode failures must report to both command and persistent-notification callers",
                Regex("if \\($result != AirPodsResult.OK\\) \\{\\s*noteCommandFailure\\($result\\)\\s*noteNotificationFailure\\(widgetIntent\\)")
                    .containsMatchIn(src))
        }
    }
}
