package me.hyperpods.bridge.xposed

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 20261021-battfix1：电量卡的四处「显示出假信息」。
 *
 * 没有 androidTest / Robolectric，注入链跑不起来，所以钉源码结构 ——
 * 与 `WidgetSurfaceTest` / `RenameCommitWiringTest` 同一手法。
 */
class BatteryDisplayHonestyTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private fun source(rel: String): String =
        File(module(), "src/main/java/me/hyperpods/bridge/xposed/" + rel).readText()

    /** 未知电量不许被画成满格，更不许盖掉宿主当前图标。 */
    @Test
    fun unknownLevelsDoNotRepaintTheHostIcon() {
        val icons = source("NativeBatteryIcons.kt")
        // 2026-10-21：原来"跳过"就完事，图标停在上一次的旧值（图标有电、文本「-」）。
        // 现在跳过前先把**宿主原图标还原**，判据本身没变：未知槽位绝不画新档位。
        val guard = icons.indexOf("if (levels[slot] !in 0..100) {")
        val paints = icons.indexOf("drawableName(levels[slot]")
        assertTrue("未知槽位必须在画之前就分出去", guard >= 0 && paints > guard)
        assertTrue("要还原宿主原图标", icons.contains("restoreSlot(root, idClass, name)"))
    }

    /** 充电位只增不减 + 无时间戳 = 服务被杀后宿主永远画闪电。 */
    @Test
    fun chargingBitsExpireAndAreResetOnRelease() {
        val src = source("BatteryUiInjector.kt")
        val presentation = source("ChargingPresentation.kt")
        assertTrue("充电标记有效期必须覆盖低频补推节拍且不超出原始读数寿命",
            presentation.contains("ChargingSignalFreshness.isFresh(") &&
                presentation.contains("BatteryFreshness.isFresh(") &&
                src.contains("chargingPresentation.remainingMs(SystemClock.elapsedRealtime()) > 0L"))
        assertTrue("广播要使用单调时钟校验并同步时间戳",
            src.contains("val now = SystemClock.elapsedRealtime()") &&
                src.contains("chargingAtMs = chargingPresentation.at"))
        assertTrue("判定要过 fresh", src.contains("private fun chargingOn(slot: Boolean)"))
        assertTrue("hook 不能直接读原始布尔", src.contains("chargeStr(chargingOn(chargingLeft))"))
        assertTrue("退出页面要复位",
            src.contains("chargingAtMs = 0L") && src.contains("chargingPresentation.reset()"))
    }

    /** 整页 decor 兜底时不许把任意数字改写成 "NN%"。 */
    @Test
    fun theDecorFallbackRootIsNeverUsedForPercentLabels() {
        val src = source("BatteryUiInjector.kt")
        assertTrue("要有 decor 跳过", src.contains("if (root === SettingsInjector.currentDecorView())"))
        assertTrue("跳过要留一行日志", src.contains("overlay 跳过：根视图是整页 decor"))
    }

    /** 唯一的「卡片里有什么」诊断必须真的输出，且成功后才置标志。 */
    @Test
    fun theOneOffCardDumpIsActuallyLogged() {
        val src = source("BatteryUiInjector.kt")
        val dump = src.substringAfter("private fun dumpLabels(").substringBefore("private fun idNameOf")
        assertTrue("要真的 log", dump.contains("log(sb.toString())"))
        assertTrue(
            "dumpedLabels 必须在输出之后才置",
            dump.indexOf("log(sb.toString())") < dump.indexOf("dumpedLabels = true")
        )
    }

    /** 失败日志不能每拍刷屏（动态 receiver 仍由低频安全轮询重试）。 */
    @Test
    fun repeatedFailuresAreLoggedOnce() {
        val src = source("BatteryUiInjector.kt")
        assertTrue("注册失败只记一次", src.contains("chargingReceiverFailures.add("))
        assertTrue("字段写入失败按名字只记一次", src.contains("chargingFieldFailures.add(name)"))
        assertTrue("轮询路径传 null 时不报「拿不到上下文」", src.contains("if (ctrl != null && !loggedNoStateCtx)"))
    }
}
