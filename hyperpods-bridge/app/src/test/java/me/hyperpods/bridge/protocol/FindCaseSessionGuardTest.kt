package me.hyperpods.bridge.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier

/**
 * 保留既有调用入口的二进制契约。原五项源码字符串守卫已由
 * renderTest/FindCaseLifecycleReplayTest 的真实 BLE 回调、写帧和计时器回放替代。
 */
class FindCaseSessionGuardTest {

    private val finder = FindMyCaseSound::class.java

    @Test
    fun playKeepsItsAddressCallbackAndBooleanContract() {
        val method = finder.getMethod("play", String::class.java, Function1::class.java)
        assertEquals(Boolean::class.javaPrimitiveType, method.returnType)
        assertTrue(Modifier.isPublic(method.modifiers))
    }

    @Test
    fun contextConstructorRemainsPublic() {
        assertTrue(Modifier.isPublic(finder.getConstructor(android.content.Context::class.java).modifiers))
    }

    @Test
    fun stopAndBusyRemainParameterlessPublicMethods() {
        assertEquals(Void.TYPE, finder.getMethod("stop").returnType)
        assertEquals(Boolean::class.javaPrimitiveType, finder.getMethod("isBusy").returnType)
    }

}