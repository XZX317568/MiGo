package me.hyperpods.bridge.xposed

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/**
 * 20261029-stable1：设置进程（com.android.settings）里的崩溃面与稳态日志。
 *
 * 这些入口由宿主框架**以后某个时刻**直接回调（布局监听、触摸、Looper 上的 Runnable、
 * 页面销毁），不在 Xposed hook 的栈帧里，没有任何框架兜底：抛一次就是设置闪退。
 * 未迁移部分保留静态宿主契约；本轮页面清理与控件回调由 renderTest 的实际回放覆盖。
 */
class HostCrashContainmentTest {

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

    /** 按花括号配对截函数体（与 InjectorHygieneTest 同一写法）。 */
    private fun body(code: String, sig: String): String {
        val i = code.indexOf(sig)
        assertTrue("找不到 " + sig, i >= 0)
        var depth = 0
        var started = false
        for (k in i until code.length) {
            when (code[k]) {
                '{' -> { depth++; started = true }
                '}' -> { depth--; if (started && depth == 0) return code.substring(i, k + 1) }
            }
        }
        throw AssertionError("花括号不配对：" + sig)
    }

    // ---- 稳态日志（真机实测的两处"必然耗电"） ----

    @Test
    fun batteryIconsLogOnlyRealRepaints() {
        val icons = src("NativeBatteryIcons.kt")
        val apply = body(icons, "fun apply(root: View")
        assertTrue("每轮先清零", apply.contains("lastRepainted = 0"))
        assertTrue("只数真的换了图的槽", apply.contains("if (painted) lastRepainted++"))
        // 失败判据仍按"画好了（含本来就对）"计数，不许被这次改动顺手改掉（iconsteady1）。
        assertTrue(apply.contains("if (painted || applied[view]?.resource == res) count++"))

        val injector = src("BatteryUiInjector.kt")
        assertFalse("稳态下 changed 恒 > 0，不能再用它决定打不打日志", injector.contains("if (changed > 0) log("))
        assertTrue(injector.contains("if (repainted > 0) logIconRepaint("))
        val gate = body(injector, "private fun logIconRepaint(")
        assertTrue("同一句要过时间窗闸", gate.contains("RepeatLogGate.shouldLog("))
        val release = body(injector, "fun releasePage() {")
        assertTrue("离开页面要清掉去重状态，下次进来第一行照打", release.contains("lastIconLog = null"))
    }

    // ---- 自适应强度控件：十几个非 hook 入口汇聚的五个点 ----

    @Test
    fun adaptiveStrengthEntryPointsNeverThrowIntoTheHost() {
        val code = src("NativeAdaptiveStrength.kt")
        val mount = body(code, "fun mount(row: ViewGroup, select: (Int) -> Boolean): Boolean {")
        assertTrue(mount.contains("mountUnsafe(row, select)"))
        assertTrue(mount.contains("catch (t: Throwable)"))
        assertTrue("失败退回宿主原生行", mount.contains("false"))
        for (sig in listOf("fun refresh() {", "fun cancelInput() {", "fun release() {")) {
            assertTrue(sig + " 必须整体兜底", body(code, sig).contains("catch (t: Throwable)"))
        }
        val route = code.substringAfter("fun routeTouch(").substringBefore("private fun routeTouchUnsafe")
        assertTrue("触摸路由必须兜底", route.contains("catch (t: Throwable)"))
        assertTrue("失败把这一下交还宿主", route.contains("routingTouch = false"))
        val release = body(code, "fun release() {")
        val tail = release.substringAfter("finally")
        assertTrue("引用必须在 finally 里清掉", tail.contains("widget = null") && tail.contains("nativeRow = null"))
        assertTrue("同一原因只记一行", body(code, "private fun fail(").contains("reason == lastFailure"))
    }

    // ---- 三处投递到主 Looper 的 Runnable / 状态闸 ----

    @Test
    fun loopedRunnablesAndTransitionsAreContained() {
        val battery = src("BatteryUiInjector.kt")
        assertTrue("绑定后的首次填充要兜底", battery.contains("first fill after bind failed"))
        val feature = src("NativeDeviceActions.kt")
        assertTrue("查找耳机 200 ms 自循环要兜底", feature.contains("find poll failed"))
        val transition = body(src("NativePreferenceNavigator.kt"), "private fun transition(change: () -> Unit) {")
        val beforeTry = transition.substringBefore("try {")
        assertFalse("savePosition 在 try 外抛出会让 transitioning 永远为 true（返回键被吞）",
            beforeTry.contains("savePosition()"))
        assertTrue(transition.substringAfter("try {").contains("savePosition()"))
    }

    // ---- 20261030-stable2：OI-K206 余项 ----

    /** 挂到宿主上的每一个动态代理监听器都要先处理 Object 三件套（新加的也逃不掉）。 */
    @Test
    fun everyHostProxyListenerAnswersObjectMethods() {
        val dir = File(module(), "src/main/java/me/hyperpods/bridge/xposed")
        var proxies = 0
        for (file in dir.listFiles { f -> f.extension == "kt" && f.name != "HostProxies.kt" }.orEmpty()) {
            val code = file.readText()
            val made = Regex("newProxyInstance\\(").findAll(code).count()
            val guarded = Regex("HostProxies\\.objectMethod\\(").findAll(code).count()
            assertEquals(file.name + "：每个 Proxy 都要接 HostProxies.objectMethod", made, guarded)
            proxies += made
        }
        assertTrue("没扫到代理，测试本身失效了", proxies >= 6)
    }

    @Test
    fun theNightRingIsNeverWrappedTwice() {
        val code = SourceTree.unit(SourceUnit.SETTINGS_INJECTOR)
        assertTrue(code.contains("iv.drawable?.takeIf { it !is SelectedModeRingDrawable }"))
        assertFalse(code.contains("iv.drawable?.let { iv.setImageDrawable(SelectedModeRingDrawable("))
    }

    @Test
    fun memberListingFailuresStayRetryable() {
        val settings = body(SourceTree.unit(SourceUnit.SETTINGS_INJECTOR), "private fun tryHookPluginClasses(cl: ClassLoader) {")
        assertTrue(settings.contains("runCatching { hookAncController(cl) }"))
        val battery = src("BatteryUiInjector.kt")
        val listing = battery.substringAfter("val methods = try {").substringBefore("for (method in methods)")
        assertTrue("列成员要在 try 里", listing.substringBefore("catch").contains("clazz.declaredMethods"))
        assertTrue("失败要放掉占位，下次还能挂", listing.substringAfter("catch").contains("hookedClasses.remove(key)"))
        assertFalse("不许再在 try 外直接遍历", battery.contains("for (method in clazz.declaredMethods)"))
    }

    @Test
    fun batteryBindingHasOneCooldownForEveryAttempt() {
        val battery = src("BatteryUiInjector.kt")
        val ensure = body(battery, "private fun ensureService(appContext: Context?) {")
        assertTrue(ensure.contains("BindRetryPolicy.decide("))
        assertTrue("每次尝试都记时刻", ensure.contains("lastRebindAt = now"))
        assertTrue("离开页面要清零，下次进页面立刻绑", body(battery, "fun releasePage() {").contains("lastRebindAt = 0L"))
        val tick = battery.substringAfter("val msg = \"poll tick failed: \$t\"").substringBefore("mainHandler.postDelayed(this")
        assertTrue("轮询失败日志要去重", tick.contains("RepeatLogGate.shouldLog("))
    }

}
