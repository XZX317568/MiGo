package me.hyperpods.bridge.head.comms

import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import org.junit.Assert.*
import org.junit.Test

class NativeSmsHookDispatcherTest {
    class Body { fun call(value: Int) = value }
    @Test fun suppliedOriginalPreservesReceiverArgumentsOrderEarlyReturnAndThrowable() {
        val method = Body::class.java.getDeclaredMethod("call", Int::class.javaPrimitiveType)
        val receiver = Body()
        for (scenario in 0..2) {
            XposedBridge.hooks.clear()
            val order = mutableListOf<String>()
            var entries = 0
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) { order += "before1"; param.args[0] = 7 }
                override fun afterHookedMethod(param: MethodHookParam) { order += "after1" }
            })
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    order += "before2"; if (scenario == 1) param.result = 9
                }
                override fun afterHookedMethod(param: MethodHookParam) { order += "after2" }
            })
            val result = runCatching {
                XposedBridge.invokeHookedWithOriginal(method, receiver, arrayOf(1)) { actual, args ->
                    entries++; assertSame(receiver, actual); assertEquals(7, args[0])
                    if (scenario == 2) throw IllegalStateException("native")
                    args[0]
                }
            }
            assertEquals(listOf("before1", "before2", "after2", "after1"), order)
            assertEquals(if (scenario == 1) 0 else 1, entries)
            if (scenario == 2) assertTrue(result.exceptionOrNull() is IllegalStateException)
            else assertEquals(if (scenario == 1) 9 else 7, result.getOrThrow())
        }
        XposedBridge.hooks.clear()
    }
}
