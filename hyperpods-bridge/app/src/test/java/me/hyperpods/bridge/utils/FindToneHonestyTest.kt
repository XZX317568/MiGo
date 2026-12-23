package me.hyperpods.bridge.utils

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 20261021-toneassist1：提示音的「静音假成功」与失败可见性。 */
class FindToneHonestyTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private val player: String
        // Windows checkout uses CRLF; synchronization is the contract, not line endings.
        get() = File(module(), "src/main/java/me/hyperpods/bridge/utils/AudioPlayer.kt").readText()
            .replace("\r\n", "\n")

    /** 两路增益都是 0 = 全零 PCM：路由会"确认成功"、isPlaying 三十秒，但一声不响。 */
    @Test
    fun aSilentRequestIsRejectedInsteadOfReportedAsPlaying() {
        assertTrue(player.contains("if (leftVolume <= 0f && rightVolume <= 0f)"))
        assertTrue(player.contains("both channels silent"))
    }

    /** 路由没确认就停掉时必须留原因与日志，否则用户只看到"没声音也没提示"。 */
    @Test
    fun anAutomaticStopExplainsItself() {
        assertTrue(player.contains("route not confirmed within"))
        assertTrue(player.contains("var lastFailureReason: String?"))
        assertTrue("utils 目录原来是零日志", player.contains("import android.util.Log"))
    }

    /**
     * 跨进程互斥：`AudioPlayer` 是进程内单例，App 页与设置注入页各有一份 —— 两边都点「查找」
     * 会同时有两路 2400Hz 灌进同一副耳机，而 App 的 stopAll() 停不掉设置进程那条。
     */
    @Test
    fun onlyOneProcessEverPlaysTheFindTone() {
        assertTrue("起播前要先请对方停下", player.contains("askPeerToStop(context, startedAt)"))
        assertTrue("要注册接收器", player.contains("ensurePeerStopReceiver(context)"))
        assertTrue("按 pid 忽略自己发的那条", player.contains("EXTRA_PEER_PID"))
        assertTrue("收到就要真的停下", player.contains("peer process asked us to stop the find tone"))
    }

    /** 确认之后不需要每 60ms 复核一次。 */
    @Test
    fun theConfirmedPollBacksOff() {
        assertTrue(player.contains("CONFIRMED_POLL_MS"))
        assertFalse(player.contains("!handler.postDelayed(task, ROUTE_POLL_MS)"))
    }

    @Test fun anOwnerTokenCannotStopAnotherSessionsTrack() {
        assertTrue("原Boolean入口必须保留", player.contains("fun playFindMyTone("))
        assertTrue("进程间安全停音入口必须保留", player.contains("fun stopAll()"))
        val start = player.substringAfter("internal fun playFindMyToneSession(")
            .substringBefore("internal fun stopSession(")
        assertTrue(start.contains("if (!playFindMyTone(context, targetAddress, leftVolume, rightVolume)) return null"))
        assertTrue(start.contains("return session.token"))
        assertTrue(player.contains("@Synchronized\n    internal fun playFindMyToneSession("))
        assertTrue(player.contains("@Synchronized\n    internal fun stopSession("))
        val stop = player.substringAfter("internal fun stopSession(candidate: Long): Boolean {")
            .substringBefore("internal fun isPlayingSession(")
        assertTrue(stop.indexOf("!session.isActive() || !session.isCurrent(candidate)") in
            0 until stop.indexOf("stopAllLocked()"))
        assertTrue(player.contains("session.isActive() && session.isCurrent(candidate)"))
        val replay = File(module(), "src/renderTest/java/me/hyperpods/bridge/ui/FindPlaybackOwnershipRenderTest.kt").readText()
        for (name in listOf("aStoppedOldActivityCannotEndTheNewOwnersSession",
            "aStaleRouteWatchClearsOnlyItsOldPresentation", "anIdleActivityCannotStopAnotherSessionByNavigating",
            "theCurrentOwnerStillStopsItsPlaybackWhenBackgrounded")) {
            assertTrue(name, replay.contains("fun $name("))
        }
    }
}
