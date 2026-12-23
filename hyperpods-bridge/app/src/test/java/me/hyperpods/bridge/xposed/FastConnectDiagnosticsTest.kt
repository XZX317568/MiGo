package me.hyperpods.bridge.xposed

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 阶段 1C：超级岛「正在连接」误抑制判据。
 *
 * 用户报「正常使用时超级岛会突然显示正在连接」，但明确说"目前还没出现，出现时我告诉你"。
 * 所以本批**不改判据行为**，只做两件事：
 *   ① 把判据的三个入参各自的值记进日志（下次复现能直接定性）
 *   ② 把"注释自称的来源"与"实际传入的来源"不一致这件事钉住，防止有人顺手改掉又说不清
 *
 * 这些测试的价值是**防止误改**：这条路径没有真机证据，任何行为改动都可能把
 * "真没连上时的开盖弹窗"吞掉（误拦比不拦更糟，见 R17）。
 */
class FastConnectDiagnosticsTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录（user.dir=" + System.getProperty("user.dir") + "）")
    }

    private val repair: String
        get() = File(module(), "src/main/java/me/hyperpods/bridge/xposed/NativeFastConnectRepair.kt").readText()

    @Test
    fun theSuppressionJudgementStillUsesGlobalProfileState() {
        // 这是**故意的**：本批不改行为。真要改，得先有真机证据（见 OI 台账）。
        // 这条测试红了 = 有人改了判据来源。改之前请先读 NativeFastConnectRepair 里那段注释。
        assertTrue(
            "判据仍然必须传全局 profile 状态 —— 改它需要真机证据",
            repair.contains("FastConnectInterruptionPolicy.shouldSuppressSheet(music, globalProfiles, peerHolds)")
        )
        assertFalse(
            "不许把判据偷偷换成 localProfiles（那会吞掉真正需要的开盖弹窗）",
            repair.contains("shouldSuppressSheet(music, localProfiles")
        )
    }

    @Test
    fun allFourInputsAreLogged() {
        // 复现时的关键证据：四个值各是什么，以及 global/local 是否打架。
        assertTrue("要记录 music", repair.contains("m=\" + music"))
        assertTrue("要记录全局 profile", repair.contains("g=\" + globalProfiles"))
        assertTrue("要记录本进程事实", repair.contains("l=\" + localProfiles"))
        assertTrue("要记录对端持有音频", repair.contains("p=\" + peerHolds"))
        assertTrue("global 与 local 不一致时要标出来", repair.contains("global/local disagree"))
    }

    @Test
    fun theDiagnosticsAreThrottledByValueNotByTime() {
        // 这条路径在每次岛提示/弹窗时都会走；按时间节流会在关键时刻丢掉那一条。
        // 按**值变化**节流：稳态一行不刷，一变就记。
        assertTrue("签名比较必须存在", repair.contains("if (signature == lastInputsSignature) return"))
        assertFalse("不许按时间节流（会丢掉关键时刻那条）", repair.contains("now - lastInputsLogAt"))
    }

    @Test
    fun theDiagnosticsNeverChangeTheVerdict() {
        // 记日志是副作用，不许影响返回值：noteSuppressionInputs 的返回值必须被忽略。
        val call = repair.substringAfter("noteSuppressionInputs(music, globalProfiles, localProfiles, peerHolds)")
        assertTrue("诊断调用后必须原样返回策略判定", call.contains("FastConnectInterruptionPolicy.shouldSuppressSheet"))
    }

    @Test
    fun localProfilesUpExistsAndIsPopulatedByRealEvents() {
        // 诊断里读的是 localProfilesUp()：它必须真的被 A2DP/HFP 广播填充，不能是空壳。
        val bridge = File(module(), "src/main/java/me/hyperpods/bridge/xposed/BluetoothA2dpBridge.kt").readText()
        assertTrue("localProfilesUp 必须存在", bridge.contains("internal fun localProfilesUp("))
        assertTrue("必须有 CONNECTED 置位", bridge.contains("noteProfileUp(addr, stateProfile, true)"))
        assertTrue("必须有 DISCONNECTED 清位", bridge.contains("noteProfileUp(addr, stateProfile, false)"))
        assertTrue("ACL 掉线必须整条作废", bridge.contains("noteAclDown(addr)"))
    }
}