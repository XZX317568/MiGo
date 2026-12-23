package me.hyperpods.bridge.xposed

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 20261021-hookisolate1：注入入口的隔离与快连回灌的健壮性。 */
class HookIsolationTest {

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

    /** 一批钩子里有一个名字失配时，开盖弹窗那条主链路仍要装上。 */
    @Test
    fun oneBadHookDoesNotSkipTheLidTrigger() {
        val repair = src("NativeFastConnectRepair.kt")
        assertTrue(repair.contains("part of the hooks failed"))
        assertTrue(repair.contains("airpods lid trigger install failed"))
    }

    /** native 三步各自独立：setSdpHook 失败不能连带跳过偏好查询。 */
    @Test
    fun theNativeInitStepsAreIsolated() {
        val moduleSrc = src("HyperPodsModule.kt")
        assertTrue(moduleSrc.contains("setSdpHook(\$enable)"))
        // 2026-10-27 hostwiring3（复核 M1）：真机入口改走有界重试；三步仍各自独立 try。
        assertTrue(moduleSrc.contains("BluetoothHooks.installVendorHookWithRetry()"))
        assertTrue(moduleSrc.contains("installVendorHookWithRetry: "))
        assertTrue(moduleSrc.contains("applyVendorPrefFromAppAsync: "))
    }

    /** 电量回灌：反射要包住、注销不依赖 Service。 */
    @Test
    fun theBatteryFeedSurvivesReflectionAndDestruction() {
        val feed = src("FastConnectBatteryFeed.kt")
        assertTrue("byAddress 的反射要包住", feed.contains("return@runCatching null"))
        assertTrue("注销用注册时的 Context", feed.contains("RECEIVER_CONTEXT"))
        assertTrue(feed.contains("fun uninstall(helper: Any)"))
        val record = feed.substringAfter("private fun record(").substringBefore("private fun ")
        assertTrue("优先按发布地址查记录", record.contains("byAddress(helper, address)"))
        assertTrue("弹窗目标兜底也必须同地址", record.contains("NativeFastConnectRepair.target(helper)?.takeIf { it.address.equals(address, true) } ?: return null"))
        assertFalse("不能因仅有一条记录就误接管", record.contains("singleOrNull"))
        assertTrue("回灌前再次核实电量 helper 的设备", feed.contains("if (!address.equals(reading.address, true)) return@safely"))
        assertTrue("找不到该设备记录时丢弃并留痕", feed.contains("battery feed dropped: no fast-connect record for this device"))
    }
}
