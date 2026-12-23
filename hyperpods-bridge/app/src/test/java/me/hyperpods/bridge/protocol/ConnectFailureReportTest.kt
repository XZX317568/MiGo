package me.hyperpods.bridge.protocol

import java.io.File
import java.io.IOException
import org.junit.Assert.assertTrue
import org.junit.Test
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/**
 * OI-K37 / OI-K38：一次失败要能一眼分类，且"本地设不了策略"必须可见。
 */
class ConnectFailureReportTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录（user.dir=" + System.getProperty("user.dir") + "）")
    }

    @Test
    fun theSummaryCarriesAttemptSpentAndReason() {
        val first = ConnectFailureReport.describe(0, 812L, IOException("socket closed"))
        assertTrue(first, first.contains("attempt=1"))
        assertTrue(first, first.contains("spent=812ms"))
        assertTrue(first, first.contains("IOException: socket closed"))

        val later = ConnectFailureReport.describe(4, 1203L, IllegalStateException(""))
        assertTrue(later, later.contains("attempt=5"))
        assertTrue("空消息也要有占位，否则日志断在半截", later.contains("no message"))
    }

    @Test
    fun protocolLogsTheSummaryAndThePolicyOutcome() {
        val session = SourceTree.unit(SourceUnit.PROTOCOL_SESSION)
        assertTrue("socket 失败必须打一行摘要", session.contains("ConnectFailureReport.describe("))
        val profile = File(module(), "src/main/java/me/hyperpods/bridge/protocol/AudioProfileControl.kt").readText()
        assertTrue("成功要报", profile.contains("localSetPolicy profile="))
        assertTrue("失败要报，并说明以广播为准", profile.contains("以蓝牙进程侧广播为准"))
        // 2026-10-21：原来是 `policyLoggedOnce.putIfAbsent`，每个 profile 一辈子只记一条 ——
        // 后续**相反**的结果（包括真正的失败）全被吞掉，现场"有时不生效"没有日志。
        // 现在只在结果变化时记，失败一律 Log.w。
        assertTrue("结果变化要能再报", profile.contains("lastPolicyResult"))
        assertTrue("被栈拒绝要留 W 日志", profile.contains("rejected by the stack"))
        val bridge = File(module(), "src/main/java/me/hyperpods/bridge/xposed/BluetoothA2dpBridge.kt").readText()
        assertTrue("执行前要重读这台设备的状态", bridge.contains("proxy.getConnectionState(device)"))
        assertTrue("按设备与 profile 收敛唯一请求", bridge.contains("ProfileCommandQueue()"))
    }
}
