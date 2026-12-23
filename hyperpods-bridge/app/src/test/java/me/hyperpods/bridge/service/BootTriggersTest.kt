package me.hyperpods.bridge.service

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 开机 / 更新之后模块必须自己回来:
 *   · 重启后用户期望通知、小组件、连接都恢复;
 *   · 每次 `install -r` 都会杀进程,没有 MY_PACKAGE_REPLACED 服务就一直躺着,
 *     小组件的快照陈旧后还会自己翻成空环。
 */
class BootTriggersTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录（user.dir=" + System.getProperty("user.dir") + "）")
    }

    private fun read(rel: String): String = File(module(), rel).readText()

    private val manifest: String get() = read("src/main/AndroidManifest.xml")
    private val receiver: String get() = read("src/main/java/me/hyperpods/bridge/service/BootReceiver.kt")

    @Test
    fun onlyTheTwoRecoveryBroadcastsAreTriggers() {
        assertEquals(BootTriggers.Trigger.REBOOT, BootTriggers.of("android.intent.action.BOOT_COMPLETED"))
        assertEquals(BootTriggers.Trigger.APP_UPDATED, BootTriggers.of("android.intent.action.MY_PACKAGE_REPLACED"))
        assertNull(BootTriggers.of(null))
        assertNull(BootTriggers.of(""))
        assertNull(BootTriggers.of("android.intent.action.SCREEN_ON"))
    }

    @Test
    fun theManifestDeclaresBothActions() {
        for (action in BootTriggers.ACTIONS) {
            assertTrue("manifest 缺 $action", manifest.contains(action))
        }
        assertTrue("必须声明 MY_PACKAGE_REPLACED", manifest.contains("android.intent.action.MY_PACKAGE_REPLACED"))
    }

    @Test
    fun theReceiverGoesThroughThePureMapping() {
        assertTrue("接收器必须问 BootTriggers", receiver.contains("BootTriggers.of(intent?.action)"))
        assertFalse(
            "不允许只认 BOOT_COMPLETED 的早退（更新后就再也不恢复了）",
            receiver.contains("!= Intent.ACTION_BOOT_COMPLETED")
        )
    }

    @Test
    fun aRefusedStartStillLeavesTheForegroundServiceAlive() {
        assertTrue("首要路径仍是同 UID 的内部激活", receiver.contains("InternalControlService::class.java"))
        assertTrue("被系统拒绝时要能降级", receiver.contains("startForegroundService"))
    }

    /**
     * 降级路径下没有任何同 UID 事务来初始化协议后端，所以要预约一次重试；
     * 而通知那边必须如实写「控制桥接未启动」，不能写「未连接」。
     */
    @Test
    fun aRefusedStartIsRetriedOnceAndAnnouncedHonestly() {
        assertTrue("要预约一次重试", receiver.contains("scheduleRetry(context)"))
        assertTrue("重试动作要能被自己处理", receiver.contains("ACTION_RETRY"))
        assertTrue("重试只做一次，不许递归", receiver.contains("reschedule = false"))
        val presentation = read("src/main/java/me/hyperpods/bridge/service/NotificationPresentation.kt")
        assertTrue(presentation.contains("NOT_STARTED"))
        assertTrue(presentation.contains("R.string.notification_text_not_started"))
        val service = read("src/main/java/me/hyperpods/bridge/service/AirPodsControlService.kt")
        val card = service.substringAfter("private fun notificationCard()")
            .substringBefore("private fun enrichUiSnapshot(")
        assertTrue("通知无现有后端时返回未启动状态",
            card.contains("withBackendSnapshot(NotificationCardState())"))
        val capture = service.substringAfter("private inline fun <R> withBackendSnapshot(")
            .substringBefore("private inline fun withOptionalBackend(")
        assertTrue("通知只借用现有后端，不启动新后端",
            capture.contains("backendHolder.acquireExisting() ?: return fallback"))
    }
}
