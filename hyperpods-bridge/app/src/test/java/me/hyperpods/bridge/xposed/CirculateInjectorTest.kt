package me.hyperpods.bridge.xposed

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 融合设备中心注入（2026-10-18）：只加一条入口，失败要安静退出。 */
class CirculateInjectorTest {

    private fun source(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return File(dir, rel).readText()
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private val injector: String
        get() = source("src/main/java/me/hyperpods/bridge/xposed/CirculateInjector.kt").replace("\r\n", "\n")

    @Test
    fun theEntryOnlyAddsOurOwnOverlayAndNeverTouchesTheHostsState() {
        assertTrue("挂在宿主 Activity 的生命周期上", injector.contains("CirculateWorldActivity"))
        assertTrue("类名对不上时要留诊断日志", injector.contains("hub activity seen: "))
        assertTrue("失败要安静退出", injector.contains("circulate injector skipped"))
        // 2026-10-19：噪声三格由我们接管后经 Binder 直调（宿主自己的门禁先把它拦死了）；
        // 但仍然不碰宿主的状态机 —— 不 hook 也不调用它的降噪控制器。
        assertTrue("只接管有明确目标地址的卡片", injector.contains("""NativeHubArt.targetAddress(root) ?: run {
            NativeHubTrace.record(root, "admission", "no-target"); return null
        }"""))
        assertTrue("目标必须持有当前支持授权", injector.contains("""DeviceSupport.enhancedLease(target) ?: run {
            NativeHubTrace.record(root, "admission", "no-lease"); return null
        }"""))
        val admission = injector.substringAfter("private fun readAdmission(").substringBefore("private fun owns(")
        assertTrue("准入只消费后台读取器的已验证快照", admission.contains("val snapshot = read.snapshot ?: run {"))
        assertFalse("准入不得在主线程查询 Binder", admission.contains("DeviceSupport.snapshot("))
        assertTrue("准入复用现有读取器", injector.contains("subscription = peerSnapshotReader.subscribe(api)"))
        assertTrue("读取后授权和卡片目标仍必须匹配", admission.contains(
            "DeviceSupport.isCurrentEnhanced(it) && NativeHubArt.targetAddress(root) == it.address"))
        assertTrue("模式通过带意图 token 的 Binder 下发", injector.contains("api.setExtendedConfigJson(me.hyperpods.bridge.backend.ScopedNoiseModeEditCodec.encode("))
        assertFalse("不得通过无地址广播绕过卡片身份", injector.contains("ModeBridgeReceiver.ACTION"))
        assertFalse("不得自动发现并重连其它设备", injector.contains("api.requestConnect()"))
        assertFalse("不得 hook/调用宿主的降噪控制器", injector.contains("HeadsetServiceController"))
        assertFalse("不得挂类加载路径", injector.contains("loadClass"))
    }

    @Test
    fun theXposedEntryRoutesTheHubAndTheScopeDeclaresIt() {
        val module = source("src/main/java/me/hyperpods/bridge/xposed/HyperPodsModule.kt")
        assertTrue("入口要认这个包名", module.contains("com.milink.service"))
        assertTrue("现代作用域清单要有它", source("src/main/resources/META-INF/xposed/scope.list").contains("com.milink.service"))
        assertTrue("推荐应用里要有它", source("src/main/res/values/arrays.xml").contains("com.milink.service"))
    }

    @Test
    fun thePanelIsReachableFromTheHubButInertOnLaunch() {
        val manifest = source("src/main/AndroidManifest.xml")
        val panel = source("src/main/java/me/hyperpods/bridge/ui/QuickSettingsActivity.kt")
        val block = manifest.substringAfter(".ui.QuickSettingsActivity").substringBefore("/>")
        assertTrue("快捷页要声明成 Activity", manifest.contains(".ui.QuickSettingsActivity"))
        assertTrue("宿主跨 UID 要能启动", block.contains("android:exported=\"true\""))
        assertFalse("不能从启动参数直接下发命令", panel.contains("getIntExtra(\"noise\""))
        assertTrue("旧入口跳转同一原生卡片", panel.contains("NativeHubLauncher.intent(this)"))
        assertFalse("兼容入口不另建控制订阅", panel.contains("registerCallback"))
    }
}
