package me.hyperpods.bridge.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/** 20261021-toneassist1：内部命令服务的绑定/停止，与小爱浮层的让位。 */
class ControlServiceAndAssistantTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private fun src(rel: String): String =
        File(module(), "src/main/java/me/hyperpods/bridge/" + rel).readText()

    /** 普通断连保留系统注册，binding died/null 才显式解绑，不能用布尔值冒充解绑。 */
    @Test
    fun aDeadBindingCanBeRebuilt() {
        val s = src("service/InternalControlService.kt")
        val disconnected = s.substringAfter("override fun onServiceDisconnected")
            .substringBefore("override fun onNullBinding")
        assertFalse("普通断连不能丢失仍然有效的注册", disconnected.contains("bound = false"))
        assertTrue("未交付命令有超时边界", disconnected.contains("awaitBinding()"))
        val nullBinding = s.substringAfter("override fun onNullBinding").substringBefore("override fun onBindingDied")
        assertTrue("nullBinding 要显式解绑", nullBinding.contains("unbindControl()"))
    }

    /** stopSelfResult 只认最新的 startId；传旧 id 会让服务永不 stopSelf。 */
    @Test
    fun stopSelfUsesTheNewestStartId() {
        val s = src("service/InternalControlService.kt")
        assertTrue(s.contains("newestStartId"))
        assertTrue(s.contains("stopSelfResult(maxOf(startId, newestStartId))"))
    }

    /** binder 死掉时命令只重放一次，不能无限循环、也不能悄悄丢掉。 */
    @Test
    fun aDeadBinderRequeuesTheCommandExactlyOnce() {
        val s = src("service/InternalControlService.kt")
        assertTrue("要识别 binder 死亡", s.contains("t is android.os.RemoteException"))
        assertTrue("要只重放一次", s.contains("requeuedOnce.add(startId)"))
        assertTrue("重放要触发重新绑定", s.contains("postRebind()"))
        assertTrue("排队重绑要持有服务", s.contains("pending.isNotEmpty() || rebindPosted"))
        assertTrue("放弃时也要留日志", s.contains("dropped after one rebind attempt"))
    }

    /** OI-K85：前台化失败要让代理侧看得见（AIDL 追加在末尾）。 */
    @Test
    fun theProxyCanSeeAFailedForegroundStart() {
        val aidl = File(module(), "src/main/aidl/me/hyperpods/bridge/IAirPodsControl.aidl").readText()
        assertTrue("要有 getForegroundState", aidl.contains("int getForegroundState();"))
        assertTrue(
            "新方法必须追加在末尾（插中间会整体位移 Binder 事务码）",
            aidl.indexOf("int getForegroundState();") > aidl.indexOf("void notifyUiSurface(boolean visible);")
        )
        val s = src("service/AirPodsControlService.kt")
        assertTrue("服务要实现它", s.contains("override fun getForegroundState(): Int"))
        assertTrue("判据走 ForegroundServiceHealth（含成功覆盖失败与过期）", s.contains("ForegroundServiceHealth.isHealthy("))
        val injector = src("xposed/NativeFeaturePageSession.kt")
        assertTrue("注入页要说实话", injector.contains("UiCopy.foregroundNotRunning(ctx)"))
    }

    /** 小爱真起来了就要让开：黑色浮层不能压着它的透明面板。 */
    @Test
    fun theAssistantBridgeOverlayStepsAsideOnSuccess() {
        val a = src("ui/AssistantBridgeActivity.kt")
        assertTrue("成功后要把窗口背景变透明", a.contains("ColorDrawable(0x00000000)"))
        assertFalse("不许再无条件等 900ms 才 finish", a.contains("main.postDelayed({ finish() }, if (ok) 900 else 4000)"))
    }

    /** 「已唤醒」是结果而不是意图。 */
    @Test
    fun theAssistantLaunchDoesNotClaimSuccessUpFront() {
        val session = SourceTree.unit(SourceUnit.PROTOCOL_SESSION)
        assertFalse(session.contains("已唤醒手机助理"))
        assertTrue(session.contains("已请求手机助理"))
        val launcher = src("protocol/VoiceAssistantLauncher.kt")
        assertTrue("要看效果而不是 su 退出码", launcher.contains("awaitVoiceAssistantVisible"))
        assertFalse("bare code=0 不再算成功", launcher.contains("o.contains(\"code=0\")"))
    }
}
