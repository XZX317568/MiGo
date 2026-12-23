package me.hyperpods.bridge.xposed

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-18 hubstable1 回退说明：上一版按「媒体在播」拒绝蓝牙栈的 HFP 连接请求，
 * 把系统页面需要的 HFP 也一起拒了，融合设备中心因此退化成空页。
 * 现在这层拦截**整体删除**：只保留本项目自己重连时机的克制，绝不改系统/用户/通话的 HFP。
 */
class HfpQuietPolicyTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录（user.dir=" + System.getProperty("user.dir") + "）")
    }

    private val bridge: String
        get() = File(module(), "src/main/java/me/hyperpods/bridge/xposed/BluetoothA2dpBridge.kt").readText()

    private val repair: String
        get() = File(module(), "src/main/java/me/hyperpods/bridge/xposed/NativeFastConnectRepair.kt").readText()

    @Test
    fun onlyOurOwnAutomaticRetryIsDeferred() {
        assertTrue(
            FastConnectInterruptionPolicy.shouldDeferAutomaticHfpRetry(mediaActive = true, audioModeNormal = true)
        )
        assertFalse(
            "通话/来电期间不放缓",
            FastConnectInterruptionPolicy.shouldDeferAutomaticHfpRetry(mediaActive = true, audioModeNormal = false)
        )
        assertFalse(
            "没在放声音时照常重连",
            FastConnectInterruptionPolicy.shouldDeferAutomaticHfpRetry(mediaActive = false, audioModeNormal = true)
        )
    }

    @Test
    fun theSystemHeadsetCallsAreNoLongerIntercepted() {
        assertFalse(
            "不能再挂 BluetoothHeadset/HeadsetService 的 connect",
            bridge.contains("hookHfpConnectRequests") || bridge.contains("hookHfpReconnectSuppression")
        )
        assertFalse("不能再用适配器全局状态判定", bridge.contains("hfpAlreadyConnected"))
        assertFalse("不能按方法名模糊匹配 Sony 控制器", repair.contains("hookSonyController"))
    }

    @Test
    fun ourWatchdogDoesNotFightPlaybackAndNeverResetsOnKeepAlive() {
        assertTrue("看门狗必须走放缓缓解", bridge.contains("shouldDeferAutomaticHfpRetry"))
        assertTrue("HFP 保活不能清退避", bridge.contains("if (action == ACTION && (doConnect || doDisconnect)) clearFlapState()"))
        assertTrue("HFP 掉线时播放中不抢", bridge.contains("media plays, not fighting it"))
        assertTrue("ACL 掉线时播放中只连 A2DP", bridge.contains("media plays, A2DP only"))
    }
}
