package me.hyperpods.bridge.xposed

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 20261021-a2dpbridge1：蓝牙侧桥接的六处「假成功 / 静默失效 / 越界重连」。
 *
 * 全是 Xposed 注入链里的代码（进程 = com.android.bluetooth），JVM 单测跑不起来，
 * 所以钉源码结构 —— 与 `WidgetSurfaceTest` / `RenameCommitWiringTest` 同一手法。
 */
class A2dpBridgeHonestyTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private val bridge: String
        get() = File(
            module(),
            "src/main/java/me/hyperpods/bridge/xposed/BluetoothA2dpBridge.kt"
        ).readText()

    /** 反射调用的返回值原来被丢弃，失败也打 applied=…（假成功）。 */
    @Test
    fun aRejectedPolicyWriteIsNotLoggedAsApplied() {
        assertTrue("invoke 要回传宿主结果", bridge.contains(": Boolean? {"))
        assertTrue("要按返回值分支", bridge.contains("if (policyResult == false)"))
        assertTrue("拒绝要留 W 日志", bridge.contains("rejected by the stack"))
    }

    /** 退避表的键必须归一：写过 \"A2DP\"、查的是 \"a2dp\"，于是重连 burst 从不受退避约束。 */
    @Test
    fun theFlapBackoffKeyIsNormalizedForBothPaths() {
        assertTrue("要有归一函数", bridge.contains("private fun profileTag(label: String): String = label.lowercase()"))
        assertTrue("写入时归一", bridge.contains("upAtMs[") && bridge.contains("profileTag(label)}"))
        assertTrue("查询时归一", bridge.contains("backoffUntilMs[") && bridge.contains("profileTag(tag)}"))
        assertFalse("不许再出现未归一的键", bridge.contains("upAtMs[\"\$addr|\$label\"]"))
    }

    /** 看门狗安装失败必须回滚 CAS，否则这个进程整个生命周期都没有看门狗。 */
    @Test
    fun aFailedWatchdogInstallCanBeRetried() {
        assertTrue(bridge.contains("watchdogInstalled.set(false)"))
    }

    /** Application 晚到时要重试注册（每进程只调一次 install）。 */
    @Test
    fun theRegisterPathRetriesWhenTheApplicationIsLate() {
        assertTrue(bridge.contains("REGISTER_MAX_ATTEMPTS"))
        assertTrue(bridge.contains("scheduleRegister(attempt + 1)"))
    }

    /** 换目标设备之后，旧地址上还在飞的重连 burst 必须作废。 */
    @Test
    fun aReconnectBurstStopsWhenTheTargetDeviceChanges() {
        assertTrue(bridge.contains("reconnect dropped for"))
        assertTrue("目标变更时要撤旧 burst", bridge.contains("cancelReconnects(previous)"))
    }

    /** 每个 (设备, profile) 同时在飞的 proxy 请求最多一个，避免监听器无限累积。 */
    @Test
    fun outstandingProxyRequestsAreBounded() {
        assertTrue(bridge.contains("if (!proxyRequests.add(proxyKey))"))
        assertTrue(bridge.contains("proxyRequests.remove(proxyKey)"))
        assertTrue("最新命令合并在申请限流之前", bridge.indexOf("profileCommands.offer(address, profileId, requested)") <
            bridge.indexOf("if (!proxyRequests.add(proxyKey))"))
        assertTrue("旧回调不能释放新票据", bridge.contains("proxyTickets[proxyKey] == token"))
    }
}
