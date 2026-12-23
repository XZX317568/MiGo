package me.hyperpods.bridge.xposed

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 20261022-deadchain1：保留但**未接线**的电量元数据链里"假成功 / 假日志"的守卫。
 *
 * 2026-11-22：`BatteryMetadataBridge` 已按用户在维护计划中的选择删除（`metagone1`），
 * 原属它的三条桥体断言随之移除；本类只保留 SecurityCenterBatteryHook 的诚实日志守卫。
 */
class DeadChainHonestyTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private fun src(rel: String): String =
        File(module(), "src/main/java/me/hyperpods/bridge/xposed/" + rel).readText()

    /** Bundle 版 query 没挂上时，日志不许说 hooked。 */
    @Test
    fun aFailedOverloadIsNotLoggedAsHooked() {
        val hook = src("SecurityCenterBatteryHook.kt")
        assertTrue(hook.contains("bundleOverloadHooked"))
        assertTrue(hook.contains("query(Bundle overload) NOT hooked"))
    }
}