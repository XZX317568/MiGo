package me.hyperpods.bridge.xposed

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/**
 * 2026-10-20 审查 S3 族的资源/静默失效守卫。
 *
 * 这几条都是"注入进程里常驻"的代码，坏了不会崩、只会**慢慢地不对劲**
 * （内存越用越多 / 某功能装了一次之后永远不再尝试），且都在 junit + lint 的覆盖之外 ——
 * 所以用源码结构钉住。本工程无 androidTest / Robolectric，这是既有做法。
 */
class InjectorHygieneTest {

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

    /**
     * 按**花括号配对**截函数体。不能用"下一个成员声明"那种正则 ——
     * 函数体里的 KDoc/注释会误触发，实测把 body 截成了空串（本次改测试时就踩到）。
     */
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
        return code.substring(i)
    }

    @Test
    fun theHostControllerIsHeldWeakly() {
        val code = SourceTree.unit(SourceUnit.SETTINGS_INJECTOR)
        assertTrue(
            "AncController 必须用弱引用持有（强持有会把整棵宿主视图树钉在静态字段上）",
            code.contains("private var lastControllerRef: java.lang.ref.WeakReference<Any>? = null")
        )
        assertTrue(
            "对外仍以 lastController 呈现（调用点不变，=== 语义也不变）",
            code.contains("private var lastController: Any?")
        )
        assertTrue(
            "setter 必须包成 WeakReference",
            code.replace(" ", "").contains("lastControllerRef=value?.let{java.lang.ref.WeakReference(it)}")
        )
    }

    @Test
    fun oneShotInstallersResetTheirGateOnFailure() {
        val install = body(src("FastConnectSheetGuard.kt"), "fun install(classLoader: ClassLoader? = null) {")
        assertTrue("失败路径必须复位幂等闸", install.contains("installed.set(false)"))
        assertTrue(
            "复位后要说明「下次可重试」，否则日志看起来还是永久失败",
            install.contains("下次可重试")
        )
        // 复位必须发生在 catch 里，不能放在 try 末尾
        assertTrue(
            "set(false) 必须在 catch 分支内",
            install.indexOf("catch (t: Throwable)") in 0 until install.indexOf("installed.set(false)")
        )
    }

    @Test
    fun theChargingReceiverIsUnregisteredWhenThePageIsReleased() {
        val code = src("BatteryUiInjector.kt")
        assertTrue(
            "接收器必须持有到字段（否则释放路径拿不到它）",
            code.contains("private var chargingReceiver: BroadcastReceiver? = null")
        )
        assertTrue(
            "注销要用注册时的那个 Context",
            code.contains("private var chargingReceiverContext: Context? = null")
        )
        val release = body(code, "fun releasePage() {")
        assertTrue("releasePage 必须注销它", release.contains("unregisterReceiver(r)"))
        assertTrue("并复位幂等闸，允许下次重新注册", release.contains("chargingReceiverRegistered = false"))
        assertTrue("也要把记录清掉", release.contains("chargingReceiver = null"))
    }

    @Test
    fun releasePageStillClearsEverythingItDidBefore() {
        // 防止我这次"加注销"时把原有清理弄丢。
        val release = body(src("BatteryUiInjector.kt"), "fun releasePage() {")
        for (expected in listOf(
            "nativeIcons.clear()",
            "removeCallbacks(it)",
            "controllers.clear()",
            "removeTextChangedListener(w)",
            "watchers.clear()",
            "unbindService(connection)"
        )) {
            assertTrue("releasePage 仍应保留 " + expected, release.contains(expected))
        }
    }
}
