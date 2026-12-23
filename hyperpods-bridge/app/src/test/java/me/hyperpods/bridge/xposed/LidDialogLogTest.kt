package me.hyperpods.bridge.xposed

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 20261022-lidlog1：真机 2026-10-22 排查踩过的坑 ——
 * `native dialog opened=false` 在"被抑制"和"真的调不起来"两种情况下是同一句话。
 */
class LidDialogLogTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private val src: String
        get() = File(
            module(),
            "src/main/java/me/hyperpods/bridge/xposed/AirPodsLidTrigger.kt"
        ).readText()

    /** 日志必须同时给出 shown 与 suppressed，才能区分"没弹"的两种原因。 */
    @Test
    fun theDialogLogDistinguishesSuppressedFromFailed() {
        assertTrue(
            "要带上 suppressed",
            src.contains("native dialog opened=\$shown suppressed=\$suppressed")
        )
        assertTrue("展示使用本次开盖的验证结果", src.contains("LidSheetPresentation.withOpening(event.verified)"))
        assertTrue("展示判据与日志一致", src.contains("NativeFastConnectRepair.openingBlockReason(context, event.verified)"))
        assertTrue("日志带上验证结果与拦截原因", src.contains("verified=\${event.verified} reason="))
        assertFalse("不许再打含糊的那句", src.contains("native dialog opened=\$shown for \${"))
    }
}
