package me.hyperpods.bridge.xposed

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 融合设备中心「噪声控制」接管的接线与安全守卫（2026-10-19 hubmode1）。
 *
 * 这里钉的是三件容易在重构里丢掉的事：
 *  1. 三个按钮的点击被我们接管（宿主自己的门禁在进入 setNoiseCancelling 之前就拦掉了）；
 *  2. 模式通过 Binder 下发，卡片地址及原始接管会话必须仍有效；
 *  3. 无地址旧广播入口保持禁用，不能绕开卡片会话校验。
 */
class HubModeBridgeWiringTest {

    private fun projectFile(rel: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val f = File(dir, rel)
            if (f.isFile) return f
            dir = dir.parentFile
        }
        error("file not found: $rel")
    }

    private fun source(path: String): String =
        projectFile("src/main/java/me/hyperpods/bridge/$path").readText().replace("\r\n", "\n")

    @Test
    fun `native noise buttons are taken over and painted by the host itself`() {
        val injector = source("xposed/CirculateInjector.kt")
        assertTrue("必须接管点击", injector.contains("setOnClickListener"))
        assertTrue("必须按文案映射模式", injector.contains("NoiseRowLabels.modeFor("))
        assertTrue("必须把高亮镜像到宿主自己的格子", injector.contains("isSelected = selected"))
        assertTrue("状态位不确定时两个都设（selector 可能用 activated）", injector.contains("isActivated = selected"))
        assertTrue("只接管自己挂过的格子，别重复包装", injector.contains("wiredCells"))
        assertTrue("高亮要能刷新宿主 drawable 状态", injector.contains("refreshDrawableState()"))
        assertFalse("不得为噪声控制自建按钮（要原生卡片原样）", injector.contains("Button(activity)"))
    }

    @Test
    fun `mode is delivered over binder only for the admitted card session`() {
        val injector = source("xposed/CirculateInjector.kt")
        // 2026-10-19 实测：MIUI 拒绝为这条广播拉起我们的进程（process is not permitted to auto start），
        // 后台点第二次就没反应了。所以主路径必须是 Binder。
        assertTrue("必须绑定控制服务", injector.contains("bindService("))
        assertTrue("必须走带 token 的 AIDL 下发", injector.contains("api.setExtendedConfigJson(me.hyperpods.bridge.backend.ScopedNoiseModeEditCodec.encode("))
        assertTrue("卡片必须有明确目标", injector.contains("""NativeHubArt.targetAddress(root) ?: run {
            NativeHubTrace.record(root, "admission", "no-target"); return null
        }"""))
        assertTrue("目标必须持有增强授权", injector.contains("""DeviceSupport.enhancedLease(target) ?: run {
            NativeHubTrace.record(root, "admission", "no-lease"); return null
        }"""))
        assertTrue("接管后仍需核实当前增强授权", injector.contains("DeviceSupport.isCurrentEnhanced(it)"))
        assertTrue("后台下发前必须核实同一地址、型号及会话", injector.contains("val target = DeviceSupport.snapshot(api, lease)"))
        assertTrue("读取后主线程再次核对窗口身份", injector.contains("val current = currentModeRoot(work) ?: return@captureResult"))
        assertTrue("模式写入必须进入有界后台执行器", injector.contains("if (!binderDispatch(send))"))
        assertFalse("宿主点击不能启动无地址自动重连", injector.contains("api.requestConnect()"))
        assertTrue("只对未连接做有界重试", injector.contains("ModeRetryPolicy.nextDelayMs("))
        assertFalse("Binder 失联不能退回无地址广播", injector.contains("ModeBridgeReceiver.ACTION"))
        assertFalse("注入侧不发送模式广播", injector.contains("sendBroadcast("))
    }

    @Test
    fun `retired addressless relay cannot bypass the admitted binder path`() {
        val manifest = projectFile("src/main/AndroidManifest.xml").readText()
        val receiverBlock = manifest.substringAfter("ModeBridgeReceiver").substringBefore("/>")
        assertTrue(receiverBlock.contains("android:exported=\"false\""))
        assertTrue(receiverBlock.contains("android:enabled=\"false\""))
        assertFalse(manifest.contains("me.hyperpods.bridge.action.NOISE_FROM_HUB"))

        val receiver = source("service/ModeBridgeReceiver.kt")
        assertFalse("旧中转不能启动控制服务", receiver.contains("InternalControlService"))
        assertFalse("旧中转不能启动前台服务", receiver.contains("startForegroundService("))
        assertFalse("旧中转不能绑定控制服务", receiver.contains("bindService("))
    }

    /**
     * 两次点击之间必须分代：旧的重试链在几秒后仍会调用一次 setNoiseMode，
     * 而服务端会把它当成新意图 —— 用户最后选的模式被先点的模式扳回去。
     */
    @Test
    fun `a newer tap cancels the older retry and failures are visible`() {
        val injector = source("xposed/CirculateInjector.kt")
        assertTrue("每次点击要开一代", injector.contains("val generation = ++modeTapGeneration"))
        assertTrue("重试要带自己那一代、意图 token 和原始授权", injector.contains("applyMode(root, context, mode, generation, token, attempt + 1, code, support)"))
        assertFalse("重试不得退回成全新意图", injector.contains("api.setNoiseMode(mode)"))
        assertTrue("过期点击、失效授权和已换卡片的重试必须退出", injector.contains("if (!owns(root) || support != ownedRoots[root] || generation != modeTapGeneration)"))
        assertTrue("退出接管时取消排队的重试和确认任务", injector.contains("pendingRootTasks.remove(root)?.forEach(handler::removeCallbacks)"))
        assertTrue("重试用尽要有可见提示", injector.contains("UiCopy.modeStandbyRetry"))
        assertTrue("失败要让镜像立刻纠正高亮", injector.contains("lastMode[root] = -1"))
    }

    @Test
    fun `standby channel gets a bounded retry instead of a silent drop`() {
        val service = source("service/InternalControlService.kt")
        assertTrue(service.contains("ModeRetryPolicy.nextDelayMs("))
        assertTrue("重试期间不能 stopSelf，否则会把自己连着的服务断掉", service.contains("activeRetries"))
        val policy = source("service/ModeRetryPolicy.kt")
        assertFalse(
            "只对未连接重试，其它错误绝不重发",
            policy.contains("ERR_PROTOCOL ->")
        )
    }
}
