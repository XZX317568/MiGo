package me.hyperpods.bridge.xposed

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * OI-K205：native hook 的「先查后装」必须是原子的。
 *
 * 本工程没有 androidTest / Robolectric，蓝牙 native 代码也无法在 JVM 里跑
 * （这正是它一直留到真机窗口的原因）。按既有做法（见 `HostCrashContainmentTest`）
 * 用源码结构钉住这一次的修法：两个目标各自一个安装权占位，失败要放掉。
 *
 * 背景：`hookLibrary` 有三个入口可能同时首次进入 —— 主线程的 `native_init`、dlopen 线程的
 * `on_library_loaded`、以及 `setSdpHook` / `installHooksNow` 的 JNI 调用。
 * 旧写法 `if (offset && !original_xxx) installOneHook(...)` 让两个线程各装一次，
 * 第二次会把第一次的跳转当成原函数拷进跳板 → `original_xxx` 指回 fake → 无限递归 → 蓝牙进程栈溢出。
 */
class NativeHookInstallClaimTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private val source: String by lazy {
        File(module(), "src/main/cpp/l2c_fcr_hook.cpp").readText()
    }

    /** 去掉注释，避免把说明文字当成代码断言。 */
    private val code: String by lazy {
        source.replace(Regex("/\\*[\\s\\S]*?\\*/|//[^\\n]*"), "")
    }

    @Test
    fun bothTargetsAreGuardedByAnAtomicClaim() {
        assertTrue(
            "chk 目标必须有安装权占位",
            code.contains("chkInstallClaimed.compare_exchange_strong")
        )
        assertTrue(
            "sdp 目标必须有安装权占位",
            code.contains("sdpInstallClaimed.compare_exchange_strong")
        )
    }

    @Test
    fun theUnguardedInstallCallIsGone() {
        // 旧写法：直接 any |= installOneHook(...)，前面没有占位。
        assertFalse(
            "chk 的安装必须包在占位里，不能再直接调用",
            code.contains("any |= installOneHook(target, (void *) fake_l2c_fcr_chk_chan_modes")
        )
        assertFalse(
            "sdp 的安装必须包在占位里，不能再直接调用",
            code.contains("any |= installOneHook(target, (void *) fake_BTA_DmSetLocalDiRecord")
        )
    }

    @Test
    fun aFailedInstallReleasesItsClaimSoRetryStillWorks() {
        // C10 的有界重试依赖「装失败还能再试」；占位不复位会让一次失败永久失效。
        assertTrue("chk 失败必须放掉占位", code.contains("if (!ok) chkInstallClaimed.store(false)"))
        assertTrue("sdp 失败必须放掉占位", code.contains("if (!ok) sdpInstallClaimed.store(false)"))
    }

    @Test
    fun noMutexIsUsedAcrossTheDlopenCallback() {
        // on_library_loaded 是在 dlopen 内部回调进来的，持锁再进 hook_func 可能与链接器锁互等。
        assertFalse("不要用 pthread_mutex", code.contains("pthread_mutex"))
        assertFalse("不要用 std::mutex", code.contains("std::mutex"))
        assertFalse("不要用 std::lock_guard", code.contains("std::lock_guard"))
    }

    @Test
    fun elfReadLoopsUntilCompleteAndHandlesEintr() {
        assertTrue("ELF 读取必须循环直到完整读完", code.contains("while (totalRead < file.size())"))
        assertTrue("ELF 读取必须处理 EINTR", code.contains("if (errno == EINTR) continue;"))
        assertTrue("getModuleBase 只有在未找到基址时才打印失败日志",
            code.contains("if (!base)") && code.contains("getModuleBase: failed to find base"))
    }

    @Test
    fun nativeJniTrafficAndPageSizeAreGuarded() {
        val platformJniFile = File(module(), "src/main/cpp/wechat_owned/owned/platform/platform_jni.cpp")
        if (platformJniFile.isFile) {
            val platformJni = platformJniFile.readText()
            val traffic = platformJni.substringAfter("jlong traffic(").substringBefore("bool bind(")
            assertTrue("platform_jni::traffic 必须判空 env / platform",
                traffic.contains("!env || env->ExceptionCheck() || !platform()"))
            val textFn = platformJni.substringAfter("bool text(").substringBefore("jlong preflight(")
            assertTrue("platform_jni::text 异常路径必须释放 UTF chars",
                textFn.contains("catch(...)") && textFn.contains("ReleaseStringUTFChars(value,chars)"))
        }
        val a64 = File(module(), "src/main/cpp/a64_inline_hook.cpp").readText()
        assertTrue("make_rwx 必须检查 sysconf(_SC_PAGESIZE) 返回值", a64.contains("if (page <= 0) return false;"))
    }
}
