package me.hyperpods.bridge.xposed

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-18 复现：弹窗由插件服务用显式 Intent 直接拉起 `MiuiFastConnectActivity`，
 * 绕过了 helper 的 `showFastConnectDialog` / `startConnectActivity`。
 * 这组测试钉住"Activity 层"的兜底，以及"已连着就不弹"这条判据。
 */
class FastConnectSheetGuardTest {

    private fun source(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return File(dir, rel).readText()
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录（user.dir=" + System.getProperty("user.dir") + "）")
    }

    private val guard: String
        get() = source("src/main/java/me/hyperpods/bridge/xposed/FastConnectSheetGuard.kt")

    @Test
    fun theSheetTheModelIntentIsSwallowedAndTheActivityIsFinishedAsBackstop() {
        assertTrue("要拦 startActivity", guard.contains("\"startActivity\""))
        assertTrue("要拦 startActivityForResult", guard.contains("\"startActivityForResult\""))
        assertTrue("以 ComponentName 精确匹配那个 Activity", guard.contains("MiuiFastConnectActivity"))
        assertTrue("还要在 onCreate/onResume 兜底 finish", guard.contains("activity.finish()"))
        assertTrue("必须走同一条策略", guard.contains("FastConnectInterruptionPolicy.shouldSuppressSheet("))
    }

    @Test
    fun anAlreadyConnectedPairSuppressesTheSheet() {
        assertTrue(
            "耳机连着就别弹「要不要连接」",
            FastConnectInterruptionPolicy.shouldSuppressSheet(mediaActive = false, profilesConnected = true)
        )
        assertTrue(
            "播放中要弹也不弹",
            FastConnectInterruptionPolicy.shouldSuppressSheet(mediaActive = true, profilesConnected = false)
        )
        assertFalse(
            "真没连上时的开盖弹窗必须保留",
            FastConnectInterruptionPolicy.shouldSuppressSheet(mediaActive = false, profilesConnected = false)
        )
    }

    /**
     * 多设备场景（2026-10-18 真机复现）：音频让给对端的瞬间媒体已暂停、A2DP 正在断，
     * 前两个条件都不成立 → 弹窗照样出来。第三条必须覆盖这一拍。
     */
    @Test
    fun yieldingAudioToAnotherDeviceAlsoSuppressesTheSheet() {
        assertTrue(
            "让出音频期间不弹「要不要连接」",
            FastConnectInterruptionPolicy.shouldSuppressSheet(
                mediaActive = false, profilesConnected = false, peerHoldsAudio = true
            )
        )
        assertTrue("两个入口都要问这条",
            source("src/main/java/me/hyperpods/bridge/xposed/FastConnectSheetGuard.kt")
                .contains("peerHoldsAudioActive()"))
        assertTrue("helper 层的三个入口也要带上",
            source("src/main/java/me/hyperpods/bridge/xposed/NativeFastConnectRepair.kt")
                .contains("peerHoldsAudioActive()"))
    }
}
