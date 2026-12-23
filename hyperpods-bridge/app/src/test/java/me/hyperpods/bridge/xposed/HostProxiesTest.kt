package me.hyperpods.bridge.xposed

import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 20261030-stable2：挂到宿主上的动态代理监听器，`Object` 三件套必须有正常语义。
 * 用真实的 java.lang.reflect.Proxy 跑（行为测试，不读源码）。
 */
class HostProxiesTest {

    /** 形状同宿主的 Preference.OnPreferenceClickListener：一个返回 boolean 的方法。 */
    interface ClickListener {
        fun onPreferenceClick(pref: Any?): Boolean
    }

    private var clicks = 0

    /** 与 FeatureUiInjector.wireClick 同一写法的 handler。 */
    private fun listener(): ClickListener = Proxy.newProxyInstance(
        ClickListener::class.java.classLoader, arrayOf(ClickListener::class.java)
    ) { self, method, args ->
        HostProxies.objectMethod(self, method, args).let { if (it !== HostProxies.UNHANDLED) return@newProxyInstance it }
        if (method.name == "onPreferenceClick") {
            clicks++
            true
        } else null
    } as ClickListener

    @Test
    fun hashCodeAndEqualsNoLongerThrowOnTheHostSide() {
        val a = listener()
        val b = listener()
        // 旧写法：handler 返回 null → int / boolean 拆箱 NPE。
        assertEquals(System.identityHashCode(a), a.hashCode())
        assertTrue(a == a)
        assertFalse(a == b)
        assertFalse(a.equals(null))
    }

    @Test
    fun theListenerWorksInsideAHashSet() {
        val a = listener()
        val set = HashSet<Any>()
        set.add(a)
        set.add(a)
        assertEquals(1, set.size)
        assertTrue(set.remove(a))
    }

    @Test
    fun toStringIsReadable() {
        assertTrue(listener().toString().startsWith("HyperPodsProxy@"))
    }

    @Test
    fun theRealCallbackStillReachesTheHandler() {
        val a = listener()
        assertTrue(a.onPreferenceClick(null))
        assertEquals(1, clicks)
    }
}
