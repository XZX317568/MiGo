package me.hyperpods.bridge.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The legacy addressless hub relay stays retired; native controls use scoped Binder calls. */
class ModeBridgeReceiverTest {

    private fun source(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return File(dir, rel).readText()
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    @Test
    fun retiredReceiverIsDisabledPrivateAndHasNoActionFilter() {
        val manifest = source("src/main/AndroidManifest.xml")
        val block = manifest.substringAfter("ModeBridgeReceiver").substringBefore("/>")
        assertTrue("退役接收器必须禁用", block.contains("android:enabled=\"false\""))
        assertTrue("旧命令不再跨进程可达", block.contains("android:exported=\"false\""))
        assertFalse("不再注册旧模式广播", manifest.contains("me.hyperpods.bridge.action.NOISE_FROM_HUB"))
    }

    @Test
    fun compatibilityReceiverCannotReconnectOrForwardCommands() {
        val receiver = source("src/main/java/me/hyperpods/bridge/service/ModeBridgeReceiver.kt")
        assertTrue(receiver.contains("const val ACTION = \"me.hyperpods.bridge.action.NOISE_FROM_HUB\""))
        assertTrue(receiver.contains("const val EXTRA_NOISE = \"noise_raw\""))
        for (forbidden in listOf("InternalControlService", "startService(", "startForegroundService(",
            "bindService(", "sendBroadcast(", "requestConnect(", "setNoiseMode")) {
            assertFalse("退役入口不能执行或转发命令: $forbidden", receiver.contains(forbidden))
        }
    }

    @Test
    fun theInjectorUsesTheAdmittedBinderSessionWithoutTheAddresslessRelay() {
        val injector = source("src/main/java/me/hyperpods/bridge/xposed/CirculateInjector.kt")
        assertTrue("后台先核实卡片原始会话的原子快照", injector.contains("val target = DeviceSupport.snapshot(api, lease)"))
        assertTrue("读取后主线程再次核对当前卡片", injector.contains("val current = currentModeRoot(work) ?: return@captureResult"))
        assertTrue("模式写入不能回到宿主主线程", injector.contains("if (!binderDispatch(send))"))
        assertTrue("点击通过带意图 token 的 Binder 下发", injector.contains("api.setExtendedConfigJson(me.hyperpods.bridge.backend.ScopedNoiseModeEditCodec.encode("))
        assertFalse("Binder 失联不能发送无地址中转命令", injector.contains("ModeBridgeReceiver.ACTION"))
        assertFalse("注入侧不发送模式广播", injector.contains("sendBroadcast("))
    }
}
