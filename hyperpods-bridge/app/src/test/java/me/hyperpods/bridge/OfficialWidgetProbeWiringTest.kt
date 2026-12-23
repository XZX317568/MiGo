package me.hyperpods.bridge

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/**
 * 20261022-batteryprobe1：连上耳机 / 亮屏时读一次电量（方案 A）。
 *
 * 为什么要有这条链：官方「设备电量」小组件读的是 AACP 电量，而控制通道是**按需打开**的 ——
 * 不播放、不开页面时根本不会有电量，小组件只能空着（真机实测：钩子全装上了，值仍是 -1）。
 *
 * 这条测试只钉结构：光有探针请求、没有「读完就关」，就会退化成常驻会话（耗电）；
 * 光有触发、没有节流，连上 + 亮屏可能把盒里的耳机反复唤醒。
 */
class OfficialWidgetProbeWiringTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private fun src(rel: String): String = File(module(), "src/main/" + rel).readText()

    private val servicePath = "java/me/hyperpods/bridge/service/AirPodsControlService.kt"
    private val policyPath = "java/me/hyperpods/bridge/protocol/ControlConnectionPolicy.kt"
    private val backendPath = "java/me/hyperpods/bridge/backend/AirPodsBackend.kt"
    private val implPath = "java/me/hyperpods/bridge/backend/ProtocolAirPodsBackend.kt"

    /** 服务要真的在 A2DP 连上 / 亮屏时发一次探针，并且有节流与注销。 */
    @Test
    fun theServiceTriggersAProbeAndThrottlesIt() {
        val service = src(servicePath)
        assertTrue("要注册 A2DP 连上触发", service.contains("A2DP_CONNECTION_STATE_CHANGED"))
        assertTrue("HFP 先连上也要触发", service.contains("HEADSET_CONNECTION_STATE_CHANGED"))
        assertTrue("只起 ACL 时也要触发", service.contains("ACTION_ACL_CONNECTED"))
        assertTrue("要真的请求探针", service.contains("requestBatteryProbe("))
        assertTrue("亮屏时也要触发", service.contains("requestBatteryProbe(\"screen on\")"))
        assertTrue("控制待命要有保活节奏", service.contains("requestBatteryProbe(\"widget keep-fresh\")"))
        assertTrue("必须有节流常量", service.contains("PROBE_MIN_INTERVAL_MS"))
        assertTrue("必须在 onDestroy 注销接收器", service.contains("a2dpProbeReceiver?.let"))
    }

    /** 会话要把探针接到策略上，并在电量到达时收尾。 */
    @Test
    fun theSessionWiresProbeIntoThePolicy() {
        val session = SourceTree.unit(SourceUnit.PROTOCOL_SESSION)
        assertTrue("会话要有探针入口", session.contains("fun requestBatteryProbe(address: String? = null): Boolean"))
        assertTrue("请求要交给策略", session.contains("connectionPolicy.requestProbe("))
        assertTrue("电量到达要收尾", session.contains("connectionPolicy.noteBatteryReceived("))
        assertTrue("读到要关通道", session.contains("connectionPolicy.shouldCloseProbeSession("))
        assertTrue("要真的关 socket", session.contains("battery probe finished — releasing control channel"))
        // 10 分钟桌面上限靠连接期续读补上，否则稳定连着也会自己变空。
        // 只 grep 函数名会被它自己的声明满足：这里数调用点（定义 + 连接循环 + 探针入口 ≥3）。
        val renewSites = Regex("refreshBatteryIfStale\\(").findAll(session).count()
        assertTrue("续读要有真实调用点（含定义应 ≥3，实际 $renewSites）", renewSites >= 3)
        assertTrue("续读要按纯策略判定", session.contains("BatteryRefreshPolicy.shouldRefresh("))
        assertTrue("探针让出时保留读数", session.contains("closeSocket(preserveBatteryReading = true)"))
    }

    /** 待命期保活节拍必须短于桌面 TTL，且判据要能看到「撑不到下一次检查」。 */
    @Test
    fun theStandbyCadenceCoversTheNextCheck() {
        val service = src(servicePath)
        val found = Regex("WIDGET_KEEPFRESH_MS = ([0-9]+) \\* 60 \\* 1000L").find(service)
            ?: throw AssertionError("找不到 WIDGET_KEEPFRESH_MS")
        val minutes = found.groupValues[1].toLong()
        assertTrue("待命保活节拍必须短于 10 分钟桌面 TTL：${minutes}min", minutes < 10)
        assertTrue("判据要看剩余寿命而不是「现在还新鲜」",
            service.contains("val coversNextCheck = remaining > WIDGET_KEEPFRESH_MS"))
    }

    /** 策略的三个边界：窗口、冷却、被 cancel 时不生效。 */
    @Test
    fun thePolicyBoundsTheProbe() {
        val policy = src(policyPath)
        assertTrue("要有探针窗口", policy.contains("probeWindowMs"))
        assertTrue("要有冷却", policy.contains("probeCooldownMs"))
        assertTrue("cancel 要清掉探针", policy.contains("probeSatisfied = false"))
        assertTrue("读到时清链路宽限（否则关掉又被拉回）", policy.contains("linkUpAtMs = 0L"))
    }

    /** 后端接口与实现都要暴露它（否则服务调不到）。 */
    @Test
    fun theBackendExposesProbe() {
        assertTrue(src(backendPath).contains("fun requestBatteryProbe(address: String? = null): Boolean = false"))
        assertTrue(src(implPath).contains("override fun requestBatteryProbe(address: String?): Boolean = session.requestBatteryProbe(address)"))
    }
}
