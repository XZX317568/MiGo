package me.hyperpods.bridge.xposed

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-18 排查收尾（OI-K36 / OI-K38）。
 *
 * 结论：本机 HyperOS 4 的 Settings 里**没有** `plugin.settings.java.*` 这一族类（12 个 dex 里连字符串都不存在），
 * 那些 hook 注定失败、只会刷错误；真正生效的是 label-anchored 绘制。同理
 * `AdapterService.disconnectOtherProfile` 在本机 Bluetooth.apk 里不存在。
 */
class ObsoleteHooksTest {

    private fun source(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return File(dir, rel).readText()
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录（user.dir=" + System.getProperty("user.dir") + "）")
    }

    @Test
    fun theObsoleteAirPodsHelperNamespaceIsDetectedOnceInsteadOfSpammingErrors() {
        val battery = source("src/main/java/me/hyperpods/bridge/xposed/BatteryUiInjector.kt")
        assertTrue("要先判定老类族是否存在", battery.contains("legacyNamespacePresent"))
        assertTrue("说明白本机是什么类族", battery.contains("com.android.settings.bluetooth.tws"))
        assertTrue("跳过时要说清由谁负责", battery.contains("label-anchored"))
        assertTrue("hook 前必须短路", battery.contains("if (!legacyNamespacePresent(cl)) return"))
    }

    @Test
    fun hooksThatCannotExistOnThisBuildAreGone() {
        val bridge = source("src/main/java/me/hyperpods/bridge/xposed/BluetoothA2dpBridge.kt")
        assertFalse("本机没有的方法不要再挂", bridge.contains("\"com.android.bluetooth.btservice.AdapterService\" to \"disconnectOtherProfile\""))
        assertTrue("重复的 policy 日志要压掉", bridge.contains("lastPeerHoldsAudioLogged"))
    }
}
